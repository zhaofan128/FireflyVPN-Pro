package org.example.fireflyvpn.service

import android.content.Context
import android.os.SystemClock
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.example.fireflyvpn.AppConfig
import org.example.fireflyvpn.data.local.AppDatabase
import org.example.fireflyvpn.data.model.DEFAULT_SUBSCRIPTION_GROUP_ID
import org.example.fireflyvpn.data.model.FAVORITES_NODE_GROUP_ID
import org.example.fireflyvpn.data.model.Node
import org.example.fireflyvpn.data.model.NodeSource
import org.example.fireflyvpn.data.model.VpnState
import org.example.fireflyvpn.data.repository.SettingsRepository
import org.example.fireflyvpn.network.NetworkClient
import org.example.fireflyvpn.util.RuntimeLog
import org.example.fireflyvpn.viewmodel.GlobalTestExecution
import java.net.InetSocketAddress
import java.net.Proxy
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** 监测实际 VPN 出口，并在确认故障后刷新节点和恢复连接。 */
class VpnConnectivityRecoveryManager(
    context: Context,
    private val scope: CoroutineScope
) {
    private val appContext = context.applicationContext
    private val settingsRepository = SettingsRepository(appContext)
    private val refresher = NodeRecoveryRefresher(appContext)
    private val started = AtomicBoolean(false)
    private var nextAutomaticRefreshAllowedAt = 0L
    private var nextHealthCheckUrlIndex = 0
    private val failedNodeIds = java.util.concurrent.ConcurrentHashMap<String, Long>()
    private val autoSwitchTimestamps = ArrayDeque<Long>()
    @Volatile private var cachedProbeClient: OkHttpClient? = null
    @Volatile private var cachedProbePort: Int = -1

    fun start() {
        if (!started.compareAndSet(false, true)) return
        scope.launch(Dispatchers.IO) {
            try {
                combine(
                    settingsRepository.vpnConnectivityRecoveryEnabled,
                    ServiceManager.vpnState,
                    ServiceManager.currentNode
                ) { enabled, state, node -> MonitorState(enabled, state, node) }
                    .collectLatest { monitorState ->
                        if (!monitorState.enabled ||
                            monitorState.vpnState != VpnState.CONNECTED ||
                            monitorState.node == null
                        ) {
                            return@collectLatest
                        }
                        try {
                            monitorConnectedNode(monitorState.node)
                        } catch (e: kotlinx.coroutines.CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            Log.e(TAG, "VPN health monitor failed", e)
                            RuntimeLog.warn(TAG, "VPN health monitor failed", e)
                        }
                    }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "VPN health monitor collector failed", e)
                RuntimeLog.warn(TAG, "VPN health monitor collector failed", e)
            }
        }
    }

    private suspend fun monitorConnectedNode(originalNode: Node) {
        delay(AppConfig.VPN_HEALTH_CHECK_INITIAL_DELAY_MS)
        while (currentCoroutineContext().isActive && ServiceManager.vpnState.value == VpnState.CONNECTED) {
            if (probe204ThroughVpn()) {
                delay(AppConfig.VPN_HEALTH_CHECK_INTERVAL_MS)
                continue
            }

            var consecutiveFailures = 1
            while (consecutiveFailures < AppConfig.VPN_HEALTH_CHECK_FAILURE_THRESHOLD) {
                delay(AppConfig.VPN_HEALTH_CHECK_RETRY_DELAY_MS)
                if (probe204ThroughVpn()) break
                consecutiveFailures++
            }
            if (consecutiveFailures < AppConfig.VPN_HEALTH_CHECK_FAILURE_THRESHOLD) {
                delay(AppConfig.VPN_HEALTH_CHECK_INTERVAL_MS)
                continue
            }

            val needsSourceRefresh = refresher.hasRefreshSource(originalNode)
            if (needsSourceRefresh && NetworkClient.createUnderlyingNetworkClient(appContext, 1_000L) == null) {
                RuntimeLog.info(TAG, "VPN recovery is waiting for a validated underlying network")
                delay(AppConfig.VPN_HEALTH_CHECK_INTERVAL_MS)
                continue
            }

            val recovered = recoverConnection(originalNode, needsSourceRefresh)
            if (recovered) return
            delay(AppConfig.VPN_HEALTH_CHECK_INTERVAL_MS)
        }
    }

    private suspend fun probe204ThroughVpn(): Boolean = withContext(Dispatchers.IO) {
        val socksPort = BoxVpnService.getInternalSocksPort() ?: return@withContext false
        // 复用同一个探测客户端，避免频繁新建连接池导致线程/内存持续增长
        val client = synchronized(this@VpnConnectivityRecoveryManager) {
            if (cachedProbePort != socksPort || cachedProbeClient == null) {
                cachedProbeClient?.connectionPool?.evictAll()
                cachedProbeClient = OkHttpClient.Builder()
                    .proxy(Proxy(Proxy.Type.SOCKS, InetSocketAddress("127.0.0.1", socksPort)))
                    .connectTimeout(AppConfig.VPN_HEALTH_CHECK_TIMEOUT_MS, TimeUnit.MILLISECONDS)
                    .readTimeout(AppConfig.VPN_HEALTH_CHECK_TIMEOUT_MS, TimeUnit.MILLISECONDS)
                    .writeTimeout(AppConfig.VPN_HEALTH_CHECK_TIMEOUT_MS, TimeUnit.MILLISECONDS)
                    .callTimeout(AppConfig.VPN_HEALTH_CHECK_TIMEOUT_MS, TimeUnit.MILLISECONDS)
                    .retryOnConnectionFailure(false)
                    .build()
                cachedProbePort = socksPort
            }
            cachedProbeClient!!
        }
        val urls = AppConfig.VPN_HEALTH_CHECK_URLS
        val url = urls[nextHealthCheckUrlIndex % urls.size]
        nextHealthCheckUrlIndex = (nextHealthCheckUrlIndex + 1) % urls.size
        val request = Request.Builder()
            .url(url)
            .header("Cache-Control", "no-cache")
            .header("User-Agent", AppConfig.HTTP_USER_AGENT)
            .get()
            .build()
        runCatching {
            // generate_204 正常返回 204，但部分代理/CDN 会返回 200 或 3xx 跳转；
            // 只认 204 会把实际可用的节点误判为故障并触发反复切换。
            client.newCall(request).execute().use { it.code in 200..399 }
        }.getOrDefault(false)
    }

    private suspend fun recoverConnection(originalNode: Node, needsSourceRefresh: Boolean): Boolean {
        if (GlobalTestExecution.mutex.isLocked) {
            RuntimeLog.info(TAG, "VPN recovery postponed because another test or refresh is running")
            return false
        }
        if (!GlobalTestExecution.tryBeginFetching("连接异常恢复中")) {
            RuntimeLog.info(TAG, "VPN recovery postponed because another refresh is running")
            return false
        }
        return try {
            if (!tryReserveRecoveryAction()) {
                RuntimeLog.info(TAG, "VPN recovery skipped to avoid rapid switching loop")
                return false
            }
            markNodeFailed(originalNode.id)
            val fallbackNode = findFallbackNode(originalNode)
            if (fallbackNode != null) {
                RuntimeLog.warn(
                    TAG,
                    "VPN probe failed; switching from ${originalNode.getDisplayName()} to ${fallbackNode.getDisplayName()}"
                )
                ServiceManager.notifyMessage(
                    "${originalNode.getDisplayName()} 连接异常，已自动切换到 ${fallbackNode.getDisplayName()}"
                )
                val ok = reconnect(fallbackNode)
                if (!ok) markNodeFailed(fallbackNode.id)
                return ok
            }
            if (!needsSourceRefresh) {
                RuntimeLog.warn(TAG, "VPN probe failed; reconnecting with the saved node configuration")
                ServiceManager.notifyMessage("VPN 连通性异常，正在使用当前节点原配置重连")
                return reconnect(originalNode)
            }

            if (SystemClock.elapsedRealtime() < nextAutomaticRefreshAllowedAt) {
                RuntimeLog.info(TAG, "VPN recovery refresh is cooling down")
                return false
            }
            nextAutomaticRefreshAllowedAt =
                SystemClock.elapsedRealtime() + AppConfig.VPN_RECOVERY_COOLDOWN_MS
            RuntimeLog.warn(TAG, "VPN 204 probe failed; refreshing current node source")
            ServiceManager.notifyMessage("VPN 连通性异常，正在直连刷新当前节点分组")
            val plan = refresher.prepareFor(originalNode).getOrElse { error ->
                Log.w(TAG, "Node refresh for VPN recovery failed", error)
                RuntimeLog.warn(TAG, "VPN recovery refresh failed", error)
                ServiceManager.notifyMessage("VPN 自动恢复失败：${error.message ?: "节点刷新失败"}")
                return false
            }
            if (plan == null) {
                ServiceManager.notifyMessage("当前节点没有订阅来源，正在使用原配置重连")
                return reconnect(originalNode)
            }

            val matchedNode = ReconnectNodeMatcher.findMatch(originalNode, plan.nodes)
            if (matchedNode == null) {
                RuntimeLog.warn(TAG, "VPN recovery could not match the previous node")
                ServiceManager.notifyMessage("未找到原连接节点，已保留旧节点数据和当前连接")
                return false
            }
            refresher.validateNodeConfiguration(matchedNode).getOrElse { error ->
                RuntimeLog.warn(TAG, "VPN recovery rejected an invalid refreshed node", error)
                ServiceManager.notifyMessage("刷新后的原节点配置无效，已保留旧节点数据和当前连接")
                return false
            }

            val reconnectNode = if (originalNode.source == org.example.fireflyvpn.data.model.NodeSource.FAVORITE) {
                matchedNode.copy(
                    id = originalNode.id,
                    source = originalNode.source,
                    subscriptionGroupId = originalNode.subscriptionGroupId,
                    favoriteSourceNodeId = matchedNode.id,
                    favoriteCreatedAt = originalNode.favoriteCreatedAt,
                    sortOrder = originalNode.sortOrder
                )
            } else {
                matchedNode
            }
            val committed = refresher.commit(
                plan = plan,
                refreshedFavorite = reconnectNode.takeIf {
                    originalNode.source == org.example.fireflyvpn.data.model.NodeSource.FAVORITE
                }
            )
            if (!committed) {
                ServiceManager.notifyMessage("分组已修改，已保留当前节点和连接")
                return false
            }
            if (originalNode.source == org.example.fireflyvpn.data.model.NodeSource.SUBSCRIPTION) {
                settingsRepository.setSelectedNodeGroupId(plan.group.id)
            }
            settingsRepository.setSelectedNodeId(reconnectNode.id)
            RuntimeLog.info(
                TAG,
                "VPN recovery matched node by ${ReconnectNodeMatcher.matchType(originalNode, matchedNode)}"
            )
            ServiceManager.notifyMessage("已匹配 ${reconnectNode.name}，正在自动重连")
            return reconnect(reconnectNode)
        } finally {
            GlobalTestExecution.endFetching()
        }
    }

    private fun tryReserveRecoveryAction(): Boolean {
        val now = SystemClock.elapsedRealtime()
        while (autoSwitchTimestamps.isNotEmpty() &&
            now - autoSwitchTimestamps.first() > AppConfig.VPN_AUTO_SWITCH_WINDOW_MS
        ) {
            autoSwitchTimestamps.removeFirst()
        }
        if (autoSwitchTimestamps.size >= AppConfig.VPN_AUTO_SWITCH_MAX_PER_WINDOW) return false
        if (autoSwitchTimestamps.isNotEmpty() &&
            now - autoSwitchTimestamps.last() < AppConfig.VPN_AUTO_SWITCH_MIN_INTERVAL_MS
        ) {
            return false
        }
        autoSwitchTimestamps.addLast(now)
        return true
    }

    private fun markNodeFailed(nodeId: String) {
        failedNodeIds[nodeId] = SystemClock.elapsedRealtime()
    }

    /** 当前节点确认不可用后，优先切换到同分组里延迟最低的备用节点。 */
    private suspend fun findFallbackNode(originalNode: Node): Node? {
        val now = SystemClock.elapsedRealtime()
        val expired = failedNodeIds.entries.filter {
            now - it.value > AppConfig.VPN_FAILED_NODE_COOLDOWN_MS
        }
        expired.forEach { failedNodeIds.remove(it.key, it.value) }
        val nodeDao = AppDatabase.getInstance(appContext).nodeDao()
        val candidates = when {
            originalNode.source == NodeSource.FAVORITE -> nodeDao.getFavoriteNodes().first()
            !originalNode.subscriptionGroupId.isNullOrBlank() ->
                nodeDao.getSubscriptionNodes(originalNode.subscriptionGroupId).first()
            else -> {
                val groupId = settingsRepository.selectedNodeGroupId.first()
                if (groupId == FAVORITES_NODE_GROUP_ID) nodeDao.getFavoriteNodes().first()
                else if (groupId == DEFAULT_SUBSCRIPTION_GROUP_ID) emptyList()
                else nodeDao.getSubscriptionNodes(groupId).first()
            }
        }
        val usable = candidates.filter { node ->
            node.id != originalNode.id &&
                !failedNodeIds.containsKey(node.id) &&
                node.isAvailable &&
                node.autoTestStatus != "CONFIG_FAILED" &&
                !(node.type == originalNode.type &&
                    node.server.equals(originalNode.server, ignoreCase = true) &&
                    node.port == originalNode.port)
        }
        return usable.filter { it.latency > 0 }.minByOrNull { it.latency }
            ?: usable.firstOrNull()
    }

    private suspend fun reconnect(node: Node): Boolean {
        return try {
            settingsRepository.setSelectedNodeId(node.id)
            val proxyMode = settingsRepository.proxyMode.first()
            ServiceManager.startVpn(appContext, node, proxyMode)
            true
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "Failed to auto reconnect VPN", e)
            RuntimeLog.error(TAG, "VPN auto reconnect failed", e)
            runCatching { ServiceManager.notifyError("自动重连失败，请手动重试或切换节点") }
            false
        }
    }

    private data class MonitorState(
        val enabled: Boolean,
        val vpnState: VpnState,
        val node: Node?
    )

    private companion object {
        const val TAG = "VpnRecovery"
    }
}

internal object ReconnectNodeMatcher {
    fun findMatch(original: Node, candidates: List<Node>): Node? {
        val exactConfigurationMatches = candidates.filter {
            normalizedConfiguration(it) == normalizedConfiguration(original)
        }
        if (exactConfigurationMatches.size == 1) return exactConfigurationMatches.single()

        val endpointMatches = candidates.filter {
            it.type == original.type &&
                normalizeServer(it.server) == normalizeServer(original.server) &&
                it.port == original.port
        }
        if (endpointMatches.size == 1) return endpointMatches.single()
        return endpointMatches.filter { sameName(it, original) }.singleOrNull()
    }

    fun matchType(original: Node, matched: Node): String =
        if (normalizedConfiguration(original) == normalizedConfiguration(matched)) {
            "configuration"
        } else {
            "protocol/address/port"
        }

    private fun sameName(first: Node, second: Node): Boolean =
        first.getDisplayName().trim().equals(second.getDisplayName().trim(), ignoreCase = true)

    private fun normalizeServer(value: String): String =
        value.trim().removePrefix("[").removeSuffix("]").lowercase()

    private fun normalizedConfiguration(node: Node): String =
        "${node.type.protocol}|${node.getRawLinkPlain().trim().substringBefore('#')}"
}
