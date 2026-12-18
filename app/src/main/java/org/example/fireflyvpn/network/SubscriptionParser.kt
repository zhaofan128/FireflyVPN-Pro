package org.example.fireflyvpn.network

import android.content.Context
import android.util.Base64
import android.util.Log
import com.google.gson.Gson
import com.google.gson.JsonObject
import org.example.fireflyvpn.AppConfig
import org.example.fireflyvpn.data.model.Node
import org.example.fireflyvpn.data.model.NodeType
import android.net.Uri
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Dns
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException
import java.net.InetAddress
import java.net.URLDecoder
import java.net.UnknownHostException
import java.util.concurrent.TimeUnit
import java.security.MessageDigest
import org.example.fireflyvpn.util.SingBoxConfigGenerator

/**
 * 订阅解析器 - 解析Base64编码的节点列表
 */
class SubscriptionParser(context: Context, private val clientOverride: OkHttpClient? = null) {

    private val appContext = context.applicationContext
    private val gson = Gson()
    private val configGenerator = SingBoxConfigGenerator()
    private val tag = "SubscriptionParser"
    private val apiService = clientOverride?.let(NetworkClient::createApiService) ?: NetworkClient.apiService
    private val fireflySubscriptionClient = FireflySubscriptionClient(context, clientOverride)

    private companion object {
        // 订阅内容上限：防恶意订阅用海量行/节点拖垮解析与入库。
        const val MAX_CONTENT_CHARS = 4 * 1024 * 1024
        const val MAX_LINES = 5_000
        const val MAX_LINE_CHARS = 8_192
        const val MAX_NODES = 2_000

        val SUPPORTED_SCHEMES = listOf(
            "vless", "vmess", "trojan", "hysteria2", "hy2", "anytls", "tuic",
            "naive", "naive+https", "wireguard", "ss", "socks", "socks5",
            "socks4", "socks4a", "http", "https"
        )
    }
    
    /**
     * 从订阅URL获取并解析节点列表
     */
    suspend fun fetchAndParse(
        url: String = AppConfig.SUBSCRIPTION_URL,
        userAgent: String = AppConfig.HTTP_USER_AGENT
    ): Result<List<Node>> {
        return try {
            val response = withTimeout(AppConfig.NODE_REQUEST_TIMEOUT_MS) {
                if (isTrustedFireflyUrl(url)) {
                    fireflySubscriptionClient.fetch(url, userAgent)
                } else {
                    withContext(Dispatchers.IO) { fetchCustomSubscription(url, userAgent) }
                }
            }
            val nodes = parseSubscription(response)
            Result.success(nodes)
        } catch (e: Exception) {
            Log.e(tag, "Failed to fetch subscription", e)
            Result.failure(e)
        }
    }
    
    /**
     * 解析订阅内容
     */
    fun parseSubscription(content: String): List<Node> {
        require(content.length <= MAX_CONTENT_CHARS) { "订阅内容过大" }
        Log.d(tag, "Original content length: ${content.length}")
        val normalized = content.trim()
        val finalContent = if (containsSupportedNodeLink(normalized)) {
            normalized
        } else {
            runCatching { decodeBase64Compat(normalized) }
                .getOrNull()
                ?.takeIf(::containsSupportedNodeLink)
                ?: normalized
        }
        
        require(finalContent.length <= MAX_CONTENT_CHARS) { "订阅内容过大" }
        val lines = finalContent.split("\n", "\r\n")
            .map { it.trim() }
            .filter { it.isNotEmpty() }
        require(lines.size <= MAX_LINES) { "订阅行数过多（上限 $MAX_LINES）" }
        require(lines.all { it.length <= MAX_LINE_CHARS }) { "订阅单行过长" }

        Log.d(tag, "Parsed ${lines.size} lines")

        val nodes = lines.mapNotNull { parseNodeLink(it) }
        require(nodes.size <= MAX_NODES) { "订阅节点过多（上限 $MAX_NODES）" }
        return nodes
    }

    /** Fetches the built-in catalog without flattening its server-defined groups. */
    suspend fun fetchAndParseFireflyCatalog(
        url: String = AppConfig.SUBSCRIPTION_URL,
        userAgent: String = AppConfig.HTTP_USER_AGENT
    ): Result<List<ParsedFireflySubscriptionGroup>> = runCatching {
        require(isTrustedFireflyUrl(url)) { "不是受信任的 Firefly 线路目录" }
        withTimeout(AppConfig.NODE_REQUEST_TIMEOUT_MS) {
            withContext(Dispatchers.IO) {
                fireflySubscriptionClient.fetchCatalogSubscriptions(url, userAgent).map { entry ->
                    ParsedFireflySubscriptionGroup(
                        sourceId = entry.sourceId,
                        name = entry.name,
                        nodes = entry.content?.let(::parseSubscription),
                        error = entry.error
                    )
                }
            }
        }
    }

    /** 获取单个内置目录分组，避免故障恢复时刷新无关分组。 */
    suspend fun fetchAndParseFireflyCatalogGroup(
        sourceId: String?,
        url: String = AppConfig.SUBSCRIPTION_URL,
        userAgent: String = AppConfig.HTTP_USER_AGENT
    ): Result<ParsedFireflySubscriptionGroup> = runCatching {
        if (PublicNodeCatalog.isPublicSourceId(sourceId)) {
            return@runCatching PublicNodeCatalog.loadGroup(appContext, this, sourceId, apiService)
                ?: throw IOException("内置备用节点分组不存在")
        }
        require(isTrustedFireflyUrl(url)) { "不是受信任的 Firefly 线路目录" }
        withTimeout(AppConfig.NODE_REQUEST_TIMEOUT_MS) {
            withContext(Dispatchers.IO) {
                val entry = fireflySubscriptionClient.fetchCatalogSubscription(url, userAgent, sourceId)
                ParsedFireflySubscriptionGroup(
                    sourceId = entry.sourceId,
                    name = entry.name,
                    nodes = entry.content?.let(::parseSubscription),
                    error = entry.error
                )
            }
        }
    }

    /**
     * 自定义订阅抓取（SSRF 防护）：
     * - 只允许 HTTPS。HTTP 明文订阅会被中间人篡改节点，且无用户显式
     *   允许的 UI 开关，故直接拒绝并提示改用 HTTPS（行为变更）。
     * - 拒绝私网/回环/链路本地/保留地址：字面 IP 在请求（含每跳重定向）
     *   前校验，域名在 DNS 解析结果上校验（防 DNS rebinding 的二次解析
     *   绕过，因为校验的就是 OkHttp 实际使用的解析结果）。
     * - 响应流式限长，与 NetworkClient 的订阅上限一致。
     */
    private fun fetchCustomSubscription(url: String, userAgent: String): String {
        val httpUrl = url.toHttpUrlOrNull() ?: throw IOException("订阅地址无效")
        requireCustomSubscriptionUrl(httpUrl)
        val base = clientOverride ?: NetworkClient.withUserAgent(OkHttpClient.Builder())
            .connectTimeout(AppConfig.NODE_REQUEST_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            .readTimeout(AppConfig.NODE_REQUEST_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            .build()
        val baseDns = base.dns
        val client = base.newBuilder()
            .dns(object : Dns {
                override fun lookup(hostname: String): List<InetAddress> {
                    val addresses = baseDns.lookup(hostname)
                    if (addresses.isEmpty() || addresses.any { !isPublicAddress(it) }) {
                        throw UnknownHostException("订阅域名解析到非公网地址，已拒绝: $hostname")
                    }
                    return addresses
                }
            })
            .addNetworkInterceptor(Interceptor { chain ->
                // 每一跳（含重定向）都重新校验，防 HTTPS 跳转到 HTTP/私网。
                requireCustomSubscriptionUrl(chain.request().url)
                chain.proceed(chain.request())
            })
            .build()
        val request = Request.Builder().url(httpUrl)
            .header("User-Agent", userAgent)
            .build()
        client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) throw IOException("订阅请求失败（HTTP ${response.code}）")
            val body = response.body ?: throw IOException("订阅响应为空")
            if (body.contentLength() > NetworkClient.MAX_SUBSCRIPTION_RESPONSE_BYTES) {
                throw IOException("订阅响应过大")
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
                    if (total > NetworkClient.MAX_SUBSCRIPTION_RESPONSE_BYTES) {
                        throw IOException("订阅响应过大")
                    }
                    output.write(buffer, 0, count)
                }
            }
            return output.toString(charset.name())
        }
    }

    private fun requireCustomSubscriptionUrl(url: okhttp3.HttpUrl) {
        if (!url.isHttps) {
            throw IOException("自定义订阅必须使用 HTTPS，HTTP 明文订阅已拒绝")
        }
        if (url.username.isNotEmpty() || url.password.isNotEmpty()) {
            throw IOException("订阅地址不应包含用户名/密码")
        }
        val host = url.host
        if (host.equals("localhost", ignoreCase = true) || host.endsWith(".local", ignoreCase = true)) {
            throw IOException("订阅地址指向本机/局域网，已拒绝")
        }
        literalAddress(host)?.let { address ->
            if (!isPublicAddress(address)) {
                throw IOException("订阅地址指向非公网 IP，已拒绝")
            }
        }
    }

    /** 仅当 host 是 IP 字面量时解析（不触发 DNS）。 */
    private fun literalAddress(host: String): InetAddress? {
        val isIpv4 = host.matches(Regex("""\d{1,3}(\.\d{1,3}){3}"""))
        val isIpv6 = host.contains(':')
        if (!isIpv4 && !isIpv6) return null
        return runCatching { InetAddress.getByName(host) }.getOrNull()
            ?: throw IOException("订阅地址 IP 无效")
    }

    private fun isPublicAddress(address: InetAddress): Boolean {
        if (address.isAnyLocalAddress || address.isLoopbackAddress ||
            address.isLinkLocalAddress || address.isSiteLocalAddress ||
            address.isMulticastAddress
        ) return false
        val bytes = address.address
        // IPv4-mapped IPv6（::ffff:a.b.c.d）按内嵌 IPv4 判定。
        val v4 = when {
            bytes.size == 4 -> bytes
            bytes.size == 16 && bytes.copyOfRange(0, 10).all { it == 0.toByte() } &&
                bytes[10] == 0xFF.toByte() && bytes[11] == 0xFF.toByte() ->
                bytes.copyOfRange(12, 16)
            else -> null
        }
        if (v4 != null) {
            val a = v4[0].toInt() and 0xFF
            val b = v4[1].toInt() and 0xFF
            val c = v4[2].toInt() and 0xFF
            return when {
                a == 0 || a == 10 || a == 127 -> false
                a == 100 && b in 64..127 -> false // CGNAT 100.64/10
                a == 169 && b == 254 -> false
                a == 172 && b in 16..31 -> false
                a == 192 && b == 0 && c == 0 -> false
                a == 192 && b == 0 && c == 2 -> false // TEST-NET-1
                a == 192 && b == 88 && c == 99 -> false
                a == 192 && b == 168 -> false
                a == 198 && b in 18..19 -> false // 基准测试 198.18/15
                a == 198 && b == 51 && c == 100 -> false // TEST-NET-2
                a == 203 && b == 0 && c == 113 -> false // TEST-NET-3
                a >= 224 -> false // 组播 + 保留
                else -> true
            }
        }
        if (bytes.size == 16) {
            val a = bytes[0].toInt() and 0xFF
            val b = bytes[1].toInt() and 0xFF
            if (a == 0xFF) return false // 组播
            if (a == 0xFE && (b and 0xC0) == 0x80) return false // fe80::/10
            if ((a and 0xFE) == 0xFC) return false // fc00::/7 ULA
            if (bytes.all { it == 0.toByte() }) return false // ::
            if (a == 0x20 && b == 0x01 && bytes[2] == 0x0D.toByte() &&
                bytes[3] == 0xB8.toByte()
            ) return false // 2001:db8::/32 文档段
            if (a == 0x01 && bytes.copyOfRange(1, 8).all { it == 0.toByte() }) {
                return false // 100::/64 丢弃段
            }
        }
        return true
    }

    private fun containsSupportedNodeLink(value: String): Boolean =
        SUPPORTED_SCHEMES.any { scheme -> value.contains("$scheme://", ignoreCase = true) }
    
    /**
     * 解析单个节点链接
     */
    fun parseNodeLink(link: String): Node? {
        return try {
            val lowerLink = link.lowercase()
            val node = when {
                lowerLink.startsWith("vless://") -> parseVlessLink(link)
                lowerLink.startsWith("vmess://") -> parseVmessLink(link)
                lowerLink.startsWith("trojan://") -> parseTrojanLink(link)
                lowerLink.startsWith("hysteria2://") || lowerLink.startsWith("hy2://") -> parseHysteria2Link(link)
                lowerLink.startsWith("anytls://") -> parseAnyTlsLink(link)
                lowerLink.startsWith("tuic://") -> parseTuicLink(link)
                lowerLink.startsWith("naive://") || lowerLink.startsWith("naive+https://") -> parseNaiveLink(link)
                lowerLink.startsWith("wireguard://") -> parseWireGuardLink(link)
                lowerLink.startsWith("ss://") -> parseShadowsocksLink(link)
                lowerLink.startsWith("socks://") || lowerLink.startsWith("socks5://") || lowerLink.startsWith("socks4://") || lowerLink.startsWith("socks4a://") -> parseSocksLink(link)
                lowerLink.startsWith("http://") || lowerLink.startsWith("https://") -> parseHttpLink(link)
                else -> null
            }
            // XHTTP/SplitHTTP and structurally invalid links are omitted individually.
            node?.also { configGenerator.validateNode(it) }
        } catch (e: Exception) {
            val scheme = link.substringBefore("://", "unknown")
            Log.e(tag, "Failed to parse link, scheme=$scheme, length=${link.length}", e)
            null
        }
    }
    
    /**
     * 解析 VLESS 链接
     * 格式: vless://uuid@host:port?params#name
     */
    private fun parseVlessLink(link: String): Node {
        val uri = Uri.parse(link)
        val name = URLDecoder.decode(uri.fragment ?: "VLESS Node", "UTF-8")
        val server = uri.host ?: ""
        val port = if (uri.port == -1) 80 else uri.port
        
        return Node(
            id = generateId(link),
            name = name,
            type = NodeType.VLESS,
            server = server,
            port = port,
            rawLink = link
        )
    }
    
    /**
     * 解析 VMess 链接
     * 格式: vmess://base64-encoded-json
     */
    private fun parseVmessLink(link: String): Node {
        // 部分订阅会在 vmess 链接后追加 #备注，直接参与 Base64 解码会导致节点被丢弃
        val base64Content = link.removePrefix("vmess://").substringBefore("#")
        val jsonStr = decodeBase64Compat(base64Content)
        val json = gson.fromJson(jsonStr, JsonObject::class.java)
        
        val name = json.get("ps")?.asString ?: "VMess Node"
        val server = json.get("add")?.asString ?: ""
        val port = json.get("port")?.asInt ?: json.get("port")?.asString?.toIntOrNull() ?: 443
        
        return Node(
            id = generateId(link),
            name = name,
            type = NodeType.VMESS,
            server = server,
            port = port,
            rawLink = link
        )
    }
    
    /**
     * 解析 Trojan 链接
     * 格式: trojan://password@host:port?params#name
     */
    private fun parseTrojanLink(link: String): Node {
        val uri = Uri.parse(link)
        val name = URLDecoder.decode(uri.fragment ?: "Trojan Node", "UTF-8")
        val server = uri.host ?: ""
        val port = if (uri.port == -1) 443 else uri.port
        
        return Node(
            id = generateId(link),
            name = name,
            type = NodeType.TROJAN,
            server = server,
            port = port,
            rawLink = link
        )
    }
    
    /**
     * 解析 Hysteria2 链接
     * 格式: hysteria2://password@host:port?params#name
     */
    private fun parseHysteria2Link(link: String): Node {
        val normalizedLink = link.replace("hy2://", "hysteria2://")
        val uri = Uri.parse(normalizedLink)
        val name = URLDecoder.decode(uri.fragment ?: "Hysteria2 Node", "UTF-8")
        val endpoint = parseHysteria2Endpoint(normalizedLink)
        val server = endpoint.first ?: (uri.host ?: "")
        val port = endpoint.second ?: if (uri.port == -1) 443 else uri.port
        
        return Node(
            id = generateId(link),
            name = name,
            type = NodeType.HYSTERIA2,
            server = server,
            port = port,
            rawLink = link
        )
    }

    /**
     * 解析 AnyTLS 链接
     * 格式: anytls://password@host:port?params#name
     */
    private fun parseAnyTlsLink(link: String): Node {
        val uri = Uri.parse(link)
        val name = URLDecoder.decode(uri.fragment ?: "AnyTLS Node", "UTF-8")
        val server = uri.host ?: ""
        val port = if (uri.port == -1) 443 else uri.port

        return Node(
            id = generateId(link),
            name = name,
            type = NodeType.ANYTLS,
            server = server,
            port = port,
            rawLink = link
        )
    }

    /**
     * 解析 TUIC 链接
     * 格式: tuic://uuid:password@host:port?params#name
     */
    private fun parseTuicLink(link: String): Node {
        val uri = Uri.parse(link)
        val name = URLDecoder.decode(uri.fragment ?: "TUIC Node", "UTF-8")
        val server = uri.host ?: ""
        val port = if (uri.port == -1) 443 else uri.port

        return Node(
            id = generateId(link),
            name = name,
            type = NodeType.TUIC,
            server = server,
            port = port,
            rawLink = link
        )
    }

    /**
     * 解析 Naive 链接
     * 格式: naive+https://username:password@host:port?params#name
     */
    private fun parseNaiveLink(link: String): Node {
        val uri = Uri.parse(link)
        val name = URLDecoder.decode(uri.fragment ?: "Naive Node", "UTF-8")
        val server = uri.host ?: ""
        val port = if (uri.port == -1) 443 else uri.port

        return Node(
            id = generateId(link),
            name = name,
            type = NodeType.NAIVE,
            server = server,
            port = port,
            rawLink = link
        )
    }

    /**
     * 解析 WireGuard 链接
     * 格式: wireguard://private_key@host:port?params#name
     */
    private fun parseWireGuardLink(link: String): Node {
        val uri = Uri.parse(link)
        val name = URLDecoder.decode(uri.fragment ?: "WireGuard Node", "UTF-8")
        val server = uri.host ?: ""
        val port = if (uri.port == -1) 51820 else uri.port

        return Node(
            id = generateId(link),
            name = name,
            type = NodeType.WIREGUARD,
            server = server,
            port = port,
            rawLink = link
        )
    }
    
    /**
     * 解析 Shadowsocks 链接
     * 格式: ss://base64(method:password)@host:port#name
     * 或: ss://base64(method:password@host:port)#name
     */
    private fun parseShadowsocksLink(link: String): Node {
        val uri = Uri.parse(link)
        val name = URLDecoder.decode(uri.fragment ?: "Shadowsocks Node", "UTF-8")
        
        var server = uri.host
        var port = uri.port
        
        // 如果host为空，说明整个部分都被base64编码了
        if (server == null) {
            val base64Part = link.removePrefix("ss://").substringBefore("#")
            val decoded = decodeBase64Compat(base64Part)
            // 格式: method:password@host:port
            val hostPort = decoded.substringAfter("@")
            server = hostPort.substringBefore(":")
            port = hostPort.substringAfter(":").toIntOrNull() ?: 443
        }
        
        return Node(
            id = generateId(link),
            name = name,
            type = NodeType.SHADOWSOCKS,
            server = server,
            port = if (port == -1) 443 else port,
            rawLink = link
        )
    }

    /**
     * 解析 Socks 链接
     * 格式: socks://user:pass@host:port#name
     * 也支持: socks5://... 和 socks4://...
     */
    private fun parseSocksLink(link: String): Node {
        val uri = Uri.parse(link)
        val name = URLDecoder.decode(uri.fragment ?: "Socks Node", "UTF-8")
        val server = uri.host ?: ""
        val port = if (uri.port == -1) 1080 else uri.port
        
        return Node(
            id = generateId(link),
            name = name,
            type = NodeType.SOCKS,
            server = server,
            port = port,
            rawLink = link
        )
    }
    
    /**
     * 解析 HTTP/HTTPS 代理链接
     * 格式: http://user:pass@host:port#name
     * 或: https://user:pass@host:port#name
     */
    private fun parseHttpLink(link: String): Node {
        val uri = Uri.parse(link)
        val name = URLDecoder.decode(uri.fragment ?: "HTTP Proxy", "UTF-8")
        val server = uri.host ?: ""
        val defaultPort = if (link.startsWith("https://")) 443 else 80
        val port = if (uri.port == -1) defaultPort else uri.port
        
        return Node(
            id = generateId(link),
            name = name,
            type = NodeType.HTTP,
            server = server,
            port = port,
            rawLink = link
        )
    }
    
    /**
     * 生成节点ID (MD5 hash)
     */
    private fun generateId(link: String): String {
        val md = MessageDigest.getInstance("MD5")
        val digest = md.digest(link.toByteArray())
        return digest.joinToString("") { "%02x".format(it) }
    }

    private fun isTrustedFireflyUrl(url: String): Boolean {
        // 与构建时配置的后端 origin 精确匹配（scheme/host/port 全等）才
        // 视为受信任：生产为 HTTPS，本地开发可为 http://127.0.0.1；
        // 用户自填的同名/私网地址不会因此获得设备凭据。
        val trusted = Uri.parse(AppConfig.SUBSCRIPTION_URL)
        val candidate = Uri.parse(url)
        return candidate.scheme.equals(trusted.scheme, ignoreCase = true) &&
            candidate.host.equals(trusted.host, ignoreCase = true) &&
            candidate.port == trusted.port
    }

    private fun decodeBase64Compat(rawValue: String): String {
        val normalized = rawValue.trim()
            .replace('-', '+')
            .replace('_', '/')
        val padding = (4 - normalized.length % 4) % 4
        val padded = normalized + "=".repeat(padding)
        return String(Base64.decode(padded, Base64.DEFAULT), Charsets.UTF_8)
    }

    private fun parseHysteria2Endpoint(link: String): Pair<String?, Int?> {
        val authority = link.substringAfter("@", "").substringBefore("?").substringBefore("#").trim()
        if (authority.isEmpty()) return null to null

        return if (authority.startsWith("[")) {
            val endBracket = authority.indexOf(']')
            if (endBracket <= 0) {
                null to null
            } else {
                val host = authority.substring(1, endBracket)
                val portSpec = authority.substring(endBracket + 1).removePrefix(":")
                host to parseFirstPort(portSpec)
            }
        } else {
            val lastColon = authority.lastIndexOf(':')
            if (lastColon <= 0) {
                authority to null
            } else {
                val host = authority.substring(0, lastColon)
                val portSpec = authority.substring(lastColon + 1)
                host to parseFirstPort(portSpec)
            }
        }
    }

    private fun parseFirstPort(portSpec: String): Int? {
        return portSpec
            .substringBefore(",")
            .substringBefore("-")
            .trim()
            .toIntOrNull()
    }
}

data class ParsedFireflySubscriptionGroup(
    val sourceId: String,
    val name: String,
    val nodes: List<Node>? = null,
    val error: Throwable? = null
)
