package org.example.fireflyvpn.network

import android.content.Context
import android.net.ConnectivityManager
import android.os.Build
import android.net.NetworkCapabilities
import com.google.gson.GsonBuilder
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.ResponseBody
import retrofit2.Converter
import retrofit2.Retrofit
import retrofit2.converter.gson.GsonConverterFactory
import org.example.fireflyvpn.AppConfig
import java.lang.reflect.Type
import java.net.InetAddress
import java.util.concurrent.TimeUnit

object NetworkClient {

    fun withUserAgent(builder: OkHttpClient.Builder): OkHttpClient.Builder {
        return builder.addInterceptor { chain ->
            val original = chain.request()
            val request = if (original.header("User-Agent").isNullOrBlank()) {
                original.newBuilder()
                    .header("User-Agent", AppConfig.HTTP_USER_AGENT)
                    .build()
            } else {
                original
            }
            chain.proceed(request)
        }
    }
    
    private val okHttpClient = withUserAgent(OkHttpClient.Builder())
        // 禁止 HTTPS 重定向降级到 HTTP（订阅/公共节点/引导接口）。
        .followSslRedirects(false)
        .connectTimeout(30, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .writeTimeout(30, TimeUnit.SECONDS)
        .build()
    
    private val gson = GsonBuilder()
        .setLenient()
        .create()

    /**
     * 订阅响应的字符串转换器。流式读取并强制大小上限，避免恶意/被劫持的
     * 订阅源用超大响应耗尽内存（此前 `body.string()` 无上限全量载入）。
     */
    private val stringConverterFactory = object : Converter.Factory() {
        override fun responseBodyConverter(
            type: Type,
            annotations: Array<out Annotation>,
            retrofit: Retrofit
        ): Converter<ResponseBody, *>? {
            return if (type == String::class.java) {
                Converter<ResponseBody, String> { body -> readBoundedString(body) }
            } else {
                null
            }
        }
    }

    private fun readBoundedString(body: ResponseBody): String {
        val declared = body.contentLength()
        if (declared > MAX_SUBSCRIPTION_RESPONSE_BYTES) {
            throw java.io.IOException("订阅响应过大（上限 ${MAX_SUBSCRIPTION_RESPONSE_BYTES / 1024} KiB）")
        }
        val charset = body.contentType()?.charset(Charsets.UTF_8) ?: Charsets.UTF_8
        val output = java.io.ByteArrayOutputStream()
        body.byteStream().use { input ->
            val buffer = ByteArray(16 * 1024)
            var total = 0L
            while (true) {
                val count = input.read(buffer)
                if (count == -1) break
                total += count
                if (total > MAX_SUBSCRIPTION_RESPONSE_BYTES) {
                    throw java.io.IOException("订阅响应过大（上限 ${MAX_SUBSCRIPTION_RESPONSE_BYTES / 1024} KiB）")
                }
                output.write(buffer, 0, count)
            }
        }
        return output.toString(charset.name())
    }

    /** 自定义/公共订阅响应上限（后端合并订阅上限 2 MiB，留足余量）。 */
    const val MAX_SUBSCRIPTION_RESPONSE_BYTES: Long = 4L * 1024 * 1024
    
    private val retrofit = Retrofit.Builder()
        .baseUrl(AppConfig.API_BASE_URL + "/")
        .client(okHttpClient)
        .addConverterFactory(stringConverterFactory)
        .addConverterFactory(GsonConverterFactory.create(gson))
        .build()
    
    val apiService: ApiService = retrofit.create(ApiService::class.java)

    fun createApiService(client: OkHttpClient): ApiService = Retrofit.Builder()
        .baseUrl(AppConfig.API_BASE_URL + "/")
        .client(client)
        .addConverterFactory(stringConverterFactory)
        .addConverterFactory(GsonConverterFactory.create(gson))
        .build()
        .create(ApiService::class.java)

    /**
     * 当前是否存在可用的底层（非 VPN）网络，供健康检查在探测前判断：
     * 无底层网络时探测失败不能归咎于节点。
     *
     * 判定：INTERNET + NOT_VPN + NOT_SUSPENDED，且已 VALIDATED，或虽未
     * 验证但具备默认路由与 DNS。移动数据在部分地区系统验证端点不可达，
     * 网络长期无 VALIDATED 标记但实际可上网，严格要求 VALIDATED 会让
     * 恢复/刷新在移动数据下永远被判“无网”；反之飞行模式、无信号、数据
     * 被挂起时无任何候选网络，仍能正确判定为无网。
     */
    fun hasUsableUnderlyingNetwork(context: Context): Boolean =
        selectUnderlyingNetwork(context) != null

    /**
     * 选出最佳底层网络：绝不选 VPN 网络本身；VALIDATED 优先，其次按
     * 以太网 > Wi-Fi > 移动数据排序， captive portal 网络大幅降权，
     * 避免把流量钉在无外网的 Wi-Fi 上而放着可用的移动数据不用
     * （移动数据下全部节点超时的常见原因之一）。无可用网络返回 null。
     */
    @Suppress("DEPRECATION")
    fun selectUnderlyingNetwork(context: Context): android.net.Network? {
        val connectivityManager = context.getSystemService(ConnectivityManager::class.java)
            ?: return null
        return connectivityManager.allNetworks
            .mapNotNull { network ->
                val capabilities = connectivityManager.getNetworkCapabilities(network)
                    ?: return@mapNotNull null
                // NOT_SUSPENDED 为 API 28+ 能力位，旧系统上不存在该位，
                // 无条件要求会把所有网络误判为不可用，故按版本守卫。
                val suspended = Build.VERSION.SDK_INT >= Build.VERSION_CODES.P &&
                    !capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_SUSPENDED)
                if (!capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) ||
                    !capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN) ||
                    capabilities.hasTransport(NetworkCapabilities.TRANSPORT_VPN) ||
                    suspended
                ) {
                    return@mapNotNull null
                }
                val validated =
                    capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
                if (!validated) {
                    // 未验证网络还需具备默认路由与 DNS 才算“可用”，
                    // 排除刚连上、尚无 IP/路由的空壳网络。
                    val linkProperties = connectivityManager.getLinkProperties(network)
                        ?: return@mapNotNull null
                    val hasDefaultRoute = linkProperties.routes.any { it.isDefaultRoute }
                    if (!hasDefaultRoute || linkProperties.dnsServers.isEmpty()) {
                        return@mapNotNull null
                    }
                }
                var score = when {
                    capabilities.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> 3
                    capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> 2
                    capabilities.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> 1
                    else -> 0
                }
                if (validated) score += 100
                if (capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_CAPTIVE_PORTAL)) {
                    score -= 50
                }
                network to score
            }
            .maxWithOrNull(compareBy({ it.second }, { it.first.networkHandle }))
            ?.first
    }

    /**
     * 创建绑定到底层 Wi-Fi/移动网络的客户端，用于 VPN 出口失效后的节点恢复请求。
     * 返回 null 表示设备当前没有可用的非 VPN 网络。
     */
    fun createUnderlyingNetworkClient(context: Context, timeoutMs: Long): OkHttpClient? {
        val network = selectUnderlyingNetwork(context) ?: return null

        return withUserAgent(OkHttpClient.Builder())
            .socketFactory(network.socketFactory)
            .dns(object : Dns {
                override fun lookup(hostname: String): List<InetAddress> =
                    network.getAllByName(hostname).toList()
            })
            .connectTimeout(timeoutMs, TimeUnit.MILLISECONDS)
            .readTimeout(timeoutMs, TimeUnit.MILLISECONDS)
            .writeTimeout(timeoutMs, TimeUnit.MILLISECONDS)
            .callTimeout(timeoutMs, TimeUnit.MILLISECONDS)
            .build()
    }

    // OkHttpClient 用于延迟测试（更短的超时时间）
    val latencyTestClient = withUserAgent(OkHttpClient.Builder())
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(5, TimeUnit.SECONDS)
        .writeTimeout(5, TimeUnit.SECONDS)
        .build()
}
