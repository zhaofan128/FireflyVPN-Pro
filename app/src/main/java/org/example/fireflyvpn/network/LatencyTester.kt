package org.example.fireflyvpn.network

import android.util.Log
import kotlinx.coroutines.*
import org.example.fireflyvpn.data.model.Node
import org.example.fireflyvpn.data.model.NodeType
import org.example.fireflyvpn.util.ClashApiSecret
import org.example.fireflyvpn.util.NodeCompatibility
import org.example.fireflyvpn.util.RuntimeLog
import java.net.HttpURLConnection
import java.net.URL

/**
 * 节点延迟测试器
 * 支持 TCPing (Socket) 和 URL Test (ClashAPI HTTP)
 */
class LatencyTester {
    
    private val tag = "LatencyTester"

    private data class UrlTestAttemptResult(
        val result: LatencyResult,
        val shouldRetry: Boolean
    )
    
    data class LatencyResult(
        val nodeId: String,
        val latency: Int,
        val isAvailable: Boolean,
        val configurationError: String? = null,
        /**
         * 结果未知（UDP 节点不适用 TCPing、节点不在当前 ClashAPI 配置中、
         * ClashAPI 本身无响应、DNS/本地网络异常等）。未知结果禁止写库，
         * 不能把节点标为不可用，也不能覆盖此前已知的延迟。
         */
        val isInconclusive: Boolean = false,
        /** 是否为超时类失败（区别于端口拒绝/配置错误），供“整组超时疑似网络问题”守卫使用。 */
        val timedOut: Boolean = false
    )

    /**
     * 纯 UDP 协议没有 TCP 端口可探：Hysteria2/TUIC/WireGuard 必然 TCPing 超时，
     * 之前会被整组误标不可用。VLESS/VMess/Trojan 的 quic 传输、SS 的 network=udp 同理。
     */
    private fun isUdpOnlyNode(node: Node): Boolean {
        if (node.type == NodeType.HYSTERIA2 || node.type == NodeType.TUIC ||
            node.type == NodeType.WIREGUARD
        ) return true
        val link = node.getRawLinkPlain()
        if (Regex("[?&](type|network|transport)=quic(&|#|$)", RegexOption.IGNORE_CASE)
                .containsMatchIn(link)
        ) return true
        if (node.type == NodeType.SHADOWSOCKS &&
            Regex("[?&]network=udp(&|#|$)", RegexOption.IGNORE_CASE).containsMatchIn(link)
        ) return true
        return false
    }

    private fun udpSkipResult(node: Node): LatencyResult {
        Log.d(tag, "<<< TCPing SKIP (UDP protocol): ${node.name} (${node.type})")
        return LatencyResult(node.id, -1, node.isAvailable, isInconclusive = true)
    }
    
    // ==================== TCPing (Socket) ====================
    
    /**
     * 测试单个节点 - Socket 连接测试
     * 如果连接成功或被拒绝(RST)，都视为网络连通
     */
    private suspend fun testNodeSimple(node: Node, timeoutMs: Long): LatencyResult {
        Log.d(tag, ">>> TCPing: ${node.name} (${node.server}:${node.port})")
        val budgetMs = timeoutMs.coerceAtLeast(500L)
        val deadline = System.currentTimeMillis() + budgetMs

        // 先解析全部地址再逐个尝试：移动网双栈下 DNS 常把不可达的 IPv6 排在前面，
        // 只连第一个地址会把 v4 正常的节点整组误判超时。DNS 失败多为本地网络/
        // 运营商解析问题（污染、IPv6-only+DNS64 异常），标未知不写库。
        val addresses = try {
            java.net.InetAddress.getAllByName(node.server).distinct()
        } catch (e: java.net.UnknownHostException) {
            Log.w(tag, "<<< TCPing DNS FAILED (inconclusive): ${node.name}, ${e.message}")
            return LatencyResult(node.id, -1, node.isAvailable, isInconclusive = true)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(tag, "<<< TCPing RESOLVE FAILED (inconclusive): ${node.name}, ${e.message}")
            return LatencyResult(node.id, -1, node.isAvailable, isInconclusive = true)
        }
        if (addresses.isEmpty()) {
            return LatencyResult(node.id, -1, node.isAvailable, isInconclusive = true)
        }

        var sawTimeout = false
        var sawRefused = false
        var sawUnreachable = false
        for ((index, address) in addresses.withIndex()) {
            val remainingMs = deadline - System.currentTimeMillis()
            if (remainingMs <= 0) {
                sawTimeout = true
                break
            }
            // 给后续地址留出预算，避免第一个地址吃掉全部超时。
            val attemptTimeoutMs = if (index == addresses.lastIndex) remainingMs
            else maxOf(700L, remainingMs / (addresses.size - index)).coerceAtMost(remainingMs)
            val socket = java.net.Socket()
            try {
                val connectStart = System.currentTimeMillis()
                socket.connect(
                    java.net.InetSocketAddress(address, node.port),
                    attemptTimeoutMs.toInt()
                )
                val elapsed = (System.currentTimeMillis() - connectStart).toInt()
                val finalLatency = if (elapsed < 1) 1 else elapsed
                Log.d(tag, "<<< TCPing OK: ${node.name}, ${finalLatency}ms via $address")
                return LatencyResult(node.id, finalLatency, true)
            } catch (e: java.net.ConnectException) {
                // 端口被 RST/refused 只说明主机可达，代理服务并未在该端口运行，
                // 之前把它视为“可用”会把死节点标成绿色并参与自动择优。
                sawRefused = true
                Log.w(tag, "<<< TCPing REFUSED: ${node.name} via $address, ${e.message}")
            } catch (e: java.net.SocketTimeoutException) {
                sawTimeout = true
                Log.w(tag, "<<< TCPing TIMEOUT: ${node.name} via $address")
            } catch (e: java.net.NoRouteToHostException) {
                // 本地无路由（移动网切换/IPv6-only 无 NAT64 等），与节点无关，标未知。
                sawUnreachable = true
                Log.w(tag, "<<< TCPing NO ROUTE (inconclusive): ${node.name} via $address")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val message = e.message.orEmpty()
                if (message.contains("Network is unreachable", ignoreCase = true) ||
                    message.contains("No route to host", ignoreCase = true)
                ) {
                    sawUnreachable = true
                    Log.w(tag, "<<< TCPing UNREACHABLE (inconclusive): ${node.name}, $message")
                } else {
                    sawTimeout = true
                    Log.e(tag, "<<< TCPing FAILED: ${node.name}, error=$message")
                }
            } finally {
                runCatching { socket.close() }
            }
        }

        return when {
            // 全部地址都被拒绝：主机可达但端口无服务，确凿不可用。
            sawRefused && !sawTimeout && !sawUnreachable ->
                LatencyResult(node.id, -2, false)
            sawTimeout -> LatencyResult(node.id, -2, false, timedOut = true)
            else -> LatencyResult(node.id, -1, node.isAvailable, isInconclusive = true)
        }
    }
    
    /**
     * 批量 TCPing - 并发执行
     */
    suspend fun testAllNodes(
        nodes: List<Node>,
        timeoutMs: Long = org.example.fireflyvpn.AppConfig.TCPING_TEST_TIMEOUT,
        concurrency: Int = org.example.fireflyvpn.AppConfig.TCPING_CONCURRENCY,
        onProgress: ((completed: Int, total: Int) -> Unit)? = null
    ): List<LatencyResult> = withContext(Dispatchers.IO) {
        Log.d(tag, "========== TCPing START: ${nodes.size} nodes ==========")
        RuntimeLog.info(tag, "TCPing 准备：${nodes.size} 个节点，开始结构校验")
        val rejected = NodeCompatibility.filterStructure(nodes).rejected.associateBy { it.node.id }
        RuntimeLog.info(tag, "TCPing 结构校验完成：兼容 ${nodes.size - rejected.size}，跳过 ${rejected.size}")
        
        val semaphore = kotlinx.coroutines.sync.Semaphore(concurrency.coerceAtLeast(1))
        val completedCount = java.util.concurrent.atomic.AtomicInteger(0)
        val totalCount = nodes.size
        
        val deferredResults = nodes.map { node ->
            async {
                semaphore.acquire()
                try {
                    val failure = rejected[node.id]
                    val result = when {
                        failure != null -> LatencyResult(node.id, -1, false, failure.reason)
                        isUdpOnlyNode(node) -> udpSkipResult(node)
                        else -> testNodeSimple(node, timeoutMs.coerceAtLeast(500L))
                    }
                    val current = completedCount.incrementAndGet()
                    onProgress?.invoke(current, totalCount)
                    result
                } finally {
                    semaphore.release()
                }
            }
        }
        
        val results = deferredResults.awaitAll()
        Log.d(tag, "========== TCPing END: ${results.size} results ==========")
        RuntimeLog.info(tag, "TCPing 完成：${results.size} 个结果")
        results
    }
    
    // 保持接口兼容
    suspend fun testNode(
        node: Node,
        timeoutMs: Long = org.example.fireflyvpn.AppConfig.TCPING_TEST_TIMEOUT
    ): LatencyResult = withContext(Dispatchers.IO) {
        val failure = NodeCompatibility.checkStructure(node)
        when {
            failure != null -> LatencyResult(node.id, -1, false, failure.reason)
            isUdpOnlyNode(node) -> udpSkipResult(node)
            else -> testNodeSimple(node, timeoutMs)
        }
    }
    
    // ==================== URL Test (ClashAPI) ====================
    
    companion object {
        // 已移至 AppConfig
    }
    
    /**
     * 通过 ClashAPI 测试单个节点的 HTTP 握手延迟
     * 需要 VPN 已连接（sing-box 运行中）
     */
    private suspend fun urlTestNodeOnce(
        node: Node,
        clashApiPort: Int,
        targetUrl: String,
        timeoutMs: Long
    ): UrlTestAttemptResult = withContext(Dispatchers.IO) {
        try {
            Log.d(tag, ">>> URL Test: ${node.name} (${node.id})")
            
            val encodedId = java.net.URLEncoder.encode(node.id, "UTF-8")
            val encodedTargetUrl = java.net.URLEncoder.encode(targetUrl, "UTF-8")
            val timeout = timeoutMs.coerceAtLeast(500L).toInt()
            
            val apiUrl = "http://127.0.0.1:$clashApiPort/proxies/$encodedId/delay?url=$encodedTargetUrl&timeout=$timeout"
            
            val connection = URL(apiUrl).openConnection() as HttpURLConnection
            connection.connectTimeout = timeout + 1000
            connection.readTimeout = timeout + 1000
            connection.requestMethod = "GET"
            connection.setRequestProperty("Authorization", ClashApiSecret.authorizationHeader())
            
            try {
                val responseCode = connection.responseCode
                
                if (responseCode == 200) {
                    val responseBody = connection.inputStream.bufferedReader().readText()
                    // Response: {"delay": 123}
                    val delayMatch = Regex("\"delay\"\\s*:\\s*(\\d+)").find(responseBody)
                    val delay = delayMatch?.groupValues?.get(1)?.toIntOrNull()
                    
                    if (delay != null && delay > 0) {
                        Log.d(tag, "<<< URL Test OK: ${node.name}, ${delay}ms")
                        UrlTestAttemptResult(
                            result = LatencyResult(node.id, delay, true),
                            shouldRetry = false
                        )
                    } else {
                        // 200 但无有效 delay：核心响应异常，不能据此判节点死。
                        Log.w(tag, "<<< URL Test invalid delay: ${node.name}, response=$responseBody")
                        UrlTestAttemptResult(
                            result = LatencyResult(node.id, -1, node.isAvailable, isInconclusive = true),
                            shouldRetry = false
                        )
                    }
                } else {
                    val errorBody = try { connection.errorStream?.bufferedReader()?.readText() } catch (e: Exception) { null }
                    Log.w(tag, "<<< URL Test HTTP $responseCode: ${node.name}, error=$errorBody")
                    when (responseCode) {
                        // 503/504 是核心对该出站的真实延迟测试失败（节点在配置内），可判不可用。
                        503, 504 -> UrlTestAttemptResult(
                            result = LatencyResult(node.id, -2, false, timedOut = true),
                            shouldRetry = true
                        )
                        // 404=节点不在当前 sing-box 配置中（已连接时配置只有当前节点，
                        // 整组测试其余节点必然 404）；其余 4xx/5xx 是 API/核心问题。
                        // 这些都与节点本身无关，标未知、禁止写库标死。
                        else -> UrlTestAttemptResult(
                            result = LatencyResult(node.id, -1, node.isAvailable, isInconclusive = true),
                            shouldRetry = responseCode >= 500
                        )
                    }
                }
            } finally {
                connection.disconnect()
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // 连不上本机 ClashAPI（引擎已退出/端口被占）或读超时：是测速通道问题，
            // 不是节点问题。标未知，避免引擎一死整组节点被写成不可用。
            Log.e(tag, "<<< URL Test API FAILED (inconclusive): ${node.name}, error=${e.message}")
            UrlTestAttemptResult(
                result = LatencyResult(node.id, -1, node.isAvailable, isInconclusive = true),
                shouldRetry = true
            )
        }
    }

    private suspend fun urlTestNode(
        node: Node,
        clashApiPort: Int,
        targetUrl: String,
        timeoutMs: Long,
        retryCount: Int
    ): LatencyResult = withContext(Dispatchers.IO) {
        var lastResult = LatencyResult(node.id, -1, node.isAvailable, isInconclusive = true)
        repeat(retryCount.coerceAtLeast(0) + 1) { attempt ->
            val attemptResult = urlTestNodeOnce(node, clashApiPort, targetUrl, timeoutMs)
            lastResult = attemptResult.result
            if (lastResult.isAvailable || !attemptResult.shouldRetry || attempt >= retryCount) {
                return@withContext lastResult
            }
            Log.w(tag, "URL Test retry ${attempt + 1}/$retryCount: ${node.name} (${node.id})")
        }
        lastResult
    }
    
    /**
     * 批量 URL Test - 并发执行 (通过 ClashAPI)
     * @param clashApiPort ClashAPI 端口 (已连接且只测配置内节点=9090, 无头整组=19090)
     */
    suspend fun urlTestAllNodes(
        nodes: List<Node>,
        clashApiPort: Int = 9090,
        targetUrl: String = org.example.fireflyvpn.AppConfig.URL_TEST_URL,
        timeoutMs: Long = org.example.fireflyvpn.AppConfig.URL_TEST_TIMEOUT,
        retryCount: Int = org.example.fireflyvpn.AppConfig.URL_TEST_RETRY_COUNT,
        concurrency: Int = org.example.fireflyvpn.AppConfig.URL_TEST_CONCURRENCY,
        onProgress: ((completed: Int, total: Int) -> Unit)? = null
    ): List<LatencyResult> = withContext(Dispatchers.IO) {
        Log.d(tag, "========== URL Test START: ${nodes.size} nodes (port=$clashApiPort) ==========")
        RuntimeLog.info(tag, "URL Test 准备：${nodes.size} 个节点，开始结构校验")
        val rejected = NodeCompatibility.filterStructure(nodes).rejected.associateBy { it.node.id }
        RuntimeLog.info(tag, "URL Test 结构校验完成：跳过 ${rejected.size} 个节点")
        
        val semaphore = kotlinx.coroutines.sync.Semaphore(concurrency.coerceAtLeast(1))
        val completedCount = java.util.concurrent.atomic.AtomicInteger(0)
        val totalCount = nodes.size
        
        val deferredResults = nodes.map { node ->
            async {
                semaphore.acquire()
                try {
                    val failure = rejected[node.id]
                    val result = if (failure == null) urlTestNode(node, clashApiPort, targetUrl, timeoutMs, retryCount)
                    else LatencyResult(node.id, -1, false, failure.reason)
                    val current = completedCount.incrementAndGet()
                    onProgress?.invoke(current, totalCount)
                    result
                } finally {
                    semaphore.release()
                }
            }
        }
        
        val results = deferredResults.awaitAll()
        Log.d(tag, "========== URL Test END: ${results.size} results ==========")
        results
    }
}
