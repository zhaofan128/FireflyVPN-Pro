package org.example.fireflyvpn.network

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.util.Log
import io.nekohasekai.libbox.Libbox
import org.example.fireflyvpn.data.model.Node
import org.example.fireflyvpn.service.HeadlessPlatformInterface
import org.example.fireflyvpn.util.ClashApiSecret
import org.example.fireflyvpn.util.SingBoxConfigGenerator
import org.example.fireflyvpn.util.NodeCompatibility
import org.example.fireflyvpn.util.NodeStartupIsolation
import org.example.fireflyvpn.util.RejectedNode
import org.example.fireflyvpn.util.RuntimeLog
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/**
 * URL Test 管理器
 * 启动临时无头 sing-box 实例进行 HTTP 握手延迟测试
 * 不需要 VPN 权限，配置中没有 TUN inbound
 */
internal data class UrlTestStartResult(
    val started: Boolean,
    val nodes: List<Node>,
    val rejected: List<RejectedNode>
)

object UrlTestManager {
    
    private const val TAG = "UrlTestManager"
    const val CLASH_API_PORT = 19090
    
    private var commandServer: io.nekohasekai.libbox.CommandServer? = null
    private var isRunning = false
    private var runningNodes: List<Node> = emptyList()
    
    /**
     * 检测当前活动网络接口名称
     */
    private fun detectActiveInterface(context: Context): String? {
        try {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            // VPN 已连接时 activeNetwork 可能是 tun 接口；无头实例必须走物理网络，
            // 因此只在非 VPN 网络里挑（Wi-Fi/以太网优先于移动数据）。
            @Suppress("DEPRECATION")
            val candidates = cm.allNetworks.mapNotNull { network ->
                val caps = cm.getNetworkCapabilities(network) ?: return@mapNotNull null
                if (!caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) ||
                    !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
                ) return@mapNotNull null
                val score = when {
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> 3
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> 2
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> 1
                    else -> 0
                }
                network to score
            }
            val best = candidates.maxByOrNull { it.second }?.first ?: cm.activeNetwork ?: return null
            return cm.getLinkProperties(best)?.interfaceName
        } catch (e: Exception) {
            Log.e(TAG, "Failed to detect active interface", e)
            return null
        }
    }

    /**
     * 无头测速专用工作目录，与 VPN 的 filesDir/sing-box 隔离：
     * 测速期间用户若连接 VPN，两实例不会共用 cache.db/日志互相覆盖。
     * 注意 Libbox.setup 的路径是进程全局的，VPN 每次启动前都会重新 setup
     * 回自己的目录（BoxVpnService.initializeLibbox），因此这里改路径不会
     * 影响已运行的 VPN 实例；测速本身由 GlobalTestExecution 互斥串行化。
     */
    private fun workDir(context: Context): File =
        File(context.filesDir, "sing-box-urltest").apply { if (!exists()) mkdirs() }
    
    /**
     * 启动临时 sing-box 实例用于 URL 测试
     */
    @Synchronized
    internal fun start(context: Context, nodes: List<Node>): UrlTestStartResult {
        if (isRunning) {
            Log.w(TAG, "URL Test instance already running")
            return UrlTestStartResult(true, runningNodes, emptyList())
        }
        val rejected = mutableListOf<RejectedNode>()
        
        return try {
            Log.i(TAG, "Starting headless sing-box for URL test (${nodes.size} nodes)")
            
            // 检测活动网络接口
            val activeInterface = detectActiveInterface(context)
            Log.i(TAG, "Active interface: $activeInterface")
            
            val workDir = workDir(context)
            
            // 日志文件 - 用于调试
            val logFile = File(workDir, "urltest.log")
            if (logFile.exists()) logFile.delete()
            
            val tempDir = File(context.cacheDir, "sing-box-urltest").apply {
                if (!exists()) mkdirs()
            }
            val options = io.nekohasekai.libbox.SetupOptions().apply {
                basePath = workDir.absolutePath
                workingPath = workDir.absolutePath
                tempPath = tempDir.absolutePath
            }
            Libbox.setup(options)
            val compatible = NodeCompatibility.filterStructure(nodes)
            rejected += compatible.rejected
            if (compatible.nodes.isEmpty()) return UrlTestStartResult(false, emptyList(), rejected)
            
            // 生成测试配置 (无 TUN，有 ClashAPI，指定网络接口)
            val configGenerator = SingBoxConfigGenerator()
            
            // 创建 CommandServerHandler
            val serverHandler = object : io.nekohasekai.libbox.CommandServerHandler {
                override fun serviceStop() {
                    Log.d(TAG, "URL Test service stop requested")
                }
                override fun serviceReload() {}
                override fun getSystemProxyStatus(): io.nekohasekai.libbox.SystemProxyStatus {
                    return io.nekohasekai.libbox.SystemProxyStatus()
                }
                override fun setSystemProxyEnabled(enabled: Boolean) {}
                override fun writeDebugMessage(message: String?) {
                    Log.d(TAG, "Debug: $message")
                }
            }
            
            // 使用无头平台接口 (不需要 VPN/TUN)
            val platformInterface = HeadlessPlatformInterface(context)
            
            // 创建并启动 CommandServer
            runningNodes = NodeStartupIsolation.start(compatible.nodes,
                buildConfig = { candidates ->
                    configGenerator.generateUrlTestConfig(candidates, CLASH_API_PORT, activeInterface, logFile.absolutePath)
                },
                start = { configContent ->
                    commandServer = Libbox.newCommandServer(serverHandler, platformInterface)
                    commandServer?.start()
                    commandServer?.startOrReloadService(configContent, io.nekohasekai.libbox.OverrideOptions())
                },
                cleanup = { cleanup() },
                onRejected = { rejected += it })
            
            isRunning = true
            Log.i(TAG, "Headless sing-box started, ClashAPI at 127.0.0.1:$CLASH_API_PORT")
            UrlTestStartResult(true, runningNodes, rejected)
            
        } catch (e: Exception) {
            Log.e(TAG, "Failed to start headless sing-box", e)
            RuntimeLog.warn(TAG, "URL test engine failed after isolating ${rejected.size} incompatible nodes")
            cleanup()
            UrlTestStartResult(false, emptyList(), rejected)
        }
    }
    
    /**
     * 诊断：查询 ClashAPI /proxies 端点
     */
    fun diagnoseProxies(): String? {
        return try {
            val url = URL("http://127.0.0.1:$CLASH_API_PORT/proxies")
            val conn = url.openConnection() as HttpURLConnection
            conn.connectTimeout = 3000
            conn.readTimeout = 3000
            conn.setRequestProperty("Authorization", ClashApiSecret.authorizationHeader())
            val response = conn.inputStream.bufferedReader().readText()
            conn.disconnect()
            response
        } catch (e: Exception) {
            Log.e(TAG, "Failed to query /proxies", e)
            null
        }
    }
    
    /**
     * 读取 sing-box 核心日志文件（最后 100 行）
     */
    fun readLogFile(context: Context): String? {
        return try {
            val logFile = File(workDir(context), "urltest.log")
            if (logFile.exists()) {
                val lines = logFile.readLines()
                val last100 = lines.takeLast(100)
                last100.joinToString("\n")
            } else {
                Log.w(TAG, "Log file not found")
                null
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to read log file", e)
            null
        }
    }
    
    /**
     * 停止临时 sing-box 实例
     */
    @Synchronized
    fun stop() {
        if (!isRunning) return
        
        Log.i(TAG, "Stopping headless sing-box")
        cleanup()
    }
    
    private fun cleanup() {
        try {
            commandServer?.closeService()
        } catch (e: Exception) {
            Log.e(TAG, "Error closing service", e)
        }
        try {
            commandServer?.close()
        } catch (e: Exception) {
            Log.e(TAG, "Error closing command server", e)
        }
        commandServer = null
        isRunning = false
        runningNodes = emptyList()
    }
    
    fun isRunning(): Boolean = isRunning
}
