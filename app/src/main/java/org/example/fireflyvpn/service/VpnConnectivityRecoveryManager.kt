package org.example.fireflyvpn.service

import android.content.Context
import android.os.SystemClock
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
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
import java.util.concurrent.atomic.AtomicInteger

/**
 * 监测实际 VPN 出口，并在确认故障后恢复连接。
 *
 * 防误判：每次探测前先检查底层（非 VPN）网络是否可用（VALIDATED，或未验证
 * 但有默认路由+DNS，见 [NetworkClient.hasUsableUnderlyingNetwork]）。无底层
 * 网络时探测失败不计数、不标记节点故障、不切换，只等待网络恢复——移动数据
 * 断流/Wi-Fi 无外网时不能把锅甩给节点。
 *
 * 防无限切换：一轮恢复最多依次试 [MAX_FALLBACK_ATTEMPTS_PER_ROUND] 个备用
 * 节点（外加至多一次订阅刷新/原节点重连），每次切换后必须等 CONNECTED 且
 * generate_204 出口探测成功才算成功；全部失败即熔断
 * [CIRCUIT_BREAKER_COOLDOWN_MS]，期间不再自动切换并明确提示用户，用户手动
 * 停止/切换/重连可立即重置熔断。时间窗内自动切换次数另有上限兜底。
 */
class VpnConnectivityRecoveryManager(
    context: Context,
    private val scope: CoroutineScope
) {
    private val appContext = context.applicationContext
    private val settingsRepository = SettingsRepository(appContext)
    private val refresher = NodeRecoveryRefresher(appContext)
    private val started = AtomicBoolean(false)
    private var nextAutomaticRefreshAllowedAt = 0L
    private val nextHealthCheckUrlIndex = AtomicInteger(0)
    private val failedNodeIds = java.util.concurrent.ConcurrentHashMap<String, Long>()
    private val autoSwitchTimestamps = ArrayDeque<Long>()
    @Volatile private var cachedProbeClient: OkHttpClient? = null
    @Volatile private var cachedProbePort: Int = -1

    /** 恢复轮次进行中标志：同一时刻只允许一轮，监控重复触发直接合并。 */
    private val recoveryInProgress = AtomicBoolean(false)
    /** 熔断截止时刻（elapsedRealtime）；0 表示未熔断。 */
    @Volatile private var circuitBreakerUntilElapsed = 0L
    @Volatile private var circuitBreakerNodeId: String? = null
    /** 恢复轮次期间观察到的手动停止时刻，用于区分手动停止与启动失败。 */
    @Volatile private var manualStopObservedAtElapsed = 0L

    private enum class ProbeResult { SUCCESS, FAILURE, UNDERLYING_UNAVAILABLE }

    private enum class VerifyOutcome { SUCCESS, FAILURE, MANUAL_INTERVENTION, UNDERLYING_UNAVAILABLE }

    private enum class RoundOutcome {
        RECOVERED, POSTPONED, CIRCUIT_BROKEN, MANUAL_INTERVENTION, UNDERLYING_UNAVAILABLE
    }

    fun start() {
        if (!started.compareAndSet(false, true)) return
        scope.launch(Dispatchers.IO) { observeManualReset() }
        scope.launch(Dispatchers.IO) {
            // 收集器异常后自动重启监控循环，绝不静默停摆。
            while (currentCoroutineContext().isActive) {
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
                            val node = monitorState.node
                            // 单节点监控异常后在本节点上重试，而不是等状态变化
                            // 才恢复（状态不变时 collectLatest 不会重发）。
                            while (currentCoroutineContext().isActive &&
                                ServiceManager.vpnState.value == VpnState.CONNECTED &&
                                ServiceManager.currentNode.value?.id == node.id
                            ) {
                                try {
                                    monitorConnectedNode(node)
                                    break
                                } catch (e: CancellationException) {
                                    throw e
                                } catch (e: Exception) {
                                    Log.e(TAG, "VPN health monitor failed, restarting", e)
                                    RuntimeLog.warn(TAG, "VPN health monitor failed, restarting", e)
                                    delay(MONITOR_RESTART_DELAY_MS)
                                }
                            }
                        }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.e(TAG, "VPN health monitor collector failed, restarting", e)
                    RuntimeLog.warn(TAG, "VPN health monitor collector failed, restarting", e)
                    delay(MONITOR_RESTART_DELAY_MS)
                }
            }
        }
    }

    /**
     * 熔断期间用户手动操作（停止/重连/切到其他节点）立即重置熔断与失败标记；
     * 恢复轮次期间的手动停止单独记录，供轮次识别并放弃继续切换。
     */
    private suspend fun observeManualReset() {
        while (currentCoroutineContext().isActive) {
            try {
                combine(
                    ServiceManager.vpnState,
                    ServiceManager.currentNode
                ) { state, node -> state to node }
                    .collect { (state, node) ->
                        if (state == VpnState.DISCONNECTING && recoveryInProgress.get()) {
                            manualStopObservedAtElapsed = SystemClock.elapsedRealtime()
                        }
                        if (circuitBreakerUntilElapsed <= SystemClock.elapsedRealtime()) {
                            return@collect
                        }
                        if (recoveryInProgress.get()) return@collect
                        val manualAction = when (state) {
                            VpnState.DISCONNECTING, VpnState.CONNECTING -> true
                            VpnState.CONNECTED -> node?.id != circuitBreakerNodeId
                            VpnState.DISCONNECTED -> false
                        }
                        if (manualAction) {
                            resetCircuitBreaker("manual user action")
                            failedNodeIds.clear()
                            synchronized(autoSwitchTimestamps) { autoSwitchTimestamps.clear() }
                        }
                    }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "Manual-reset observer failed, restarting", e)
                RuntimeLog.warn(TAG, "Manual-reset observer failed, restarting", e)
                delay(MONITOR_RESTART_DELAY_MS)
            }
        }
    }

    private suspend fun monitorConnectedNode(originalNode: Node) {
        delay(AppConfig.VPN_HEALTH_CHECK_INITIAL_DELAY_MS)
        var consecutiveFailures = 0
        while (currentCoroutineContext().isActive &&
            ServiceManager.vpnState.value == VpnState.CONNECTED &&
            ServiceManager.currentNode.value?.id == originalNode.id
        ) {
            when (probe204ThroughVpn()) {
                ProbeResult.SUCCESS -> {
                    consecutiveFailures = 0
                    if (circuitBreakerUntilElapsed > SystemClock.elapsedRealtime()) {
                        // 熔断停留的节点自己恢复了出口：解除熔断。
                        RuntimeLog.info(TAG, "VPN exit recovered on current node, clearing circuit breaker")
                        circuitBreakerUntilElapsed = 0L
                        circuitBreakerNodeId = null
                    }
                    delay(AppConfig.VPN_HEALTH_CHECK_INTERVAL_MS)
                    continue
                }
                ProbeResult.UNDERLYING_UNAVAILABLE -> {
                    // 底层网络故障：不计数、不标记节点、不切换，等网络回来。
                    consecutiveFailures = 0
                    RuntimeLog.info(TAG, "Underlying network unavailable, skipping node fault judgement")
                    delay(AppConfig.VPN_HEALTH_CHECK_INTERVAL_MS)
                    continue
                }
                ProbeResult.FAILURE -> consecutiveFailures++
            }
            if (consecutiveFailures < AppConfig.VPN_HEALTH_CHECK_FAILURE_THRESHOLD) {
                delay(AppConfig.VPN_HEALTH_CHECK_RETRY_DELAY_MS)
                continue
            }
            consecutiveFailures = 0

            if (circuitBreakerUntilElapsed > SystemClock.elapsedRealtime()) {
                val remainingSec =
                    (circuitBreakerUntilElapsed - SystemClock.elapsedRealtime()) / 1_000L
                RuntimeLog.info(
                    TAG,
                    "VPN exit still failing but auto-switch is circuit-broken (${remainingSec}s left)"
                )
                delay(AppConfig.VPN_HEALTH_CHECK_INTERVAL_MS)
                continue
            }
            if (recoveryInProgress.get()) {
                delay(AppConfig.VPN_HEALTH_CHECK_INTERVAL_MS)
                continue
            }

            val needsSourceRefresh = refresher.hasRefreshSource(originalNode)
            if (needsSourceRefresh &&
                NetworkClient.createUnderlyingNetworkClient(appContext, 1_000L) == null
            ) {
                RuntimeLog.info(TAG, "VPN recovery is waiting for a usable underlying network")
                delay(AppConfig.VPN_HEALTH_CHECK_INTERVAL_MS)
                continue
            }

            // 恢复轮次在独立 Job 中运行：切换节点引起的 CONNECTING/节点变化
            // 会让 collectLatest 取消本监控，但不能取消正在验证的轮次。
            // 本监控 join 等待只是为了轮次无果而返（推迟/熔断）时能继续监控；
            // join 被取消不影响轮次本身。
            val roundJob = launchRecoveryRound(originalNode, needsSourceRefresh)
            roundJob?.join()
            if (ServiceManager.vpnState.value == VpnState.CONNECTED &&
                ServiceManager.currentNode.value?.id == originalNode.id
            ) {
                delay(AppConfig.VPN_HEALTH_CHECK_INTERVAL_MS)
            }
        }
    }

    private suspend fun probe204ThroughVpn(): ProbeResult = withContext(Dispatchers.IO) {
        if (!NetworkClient.hasUsableUnderlyingNetwork(appContext)) {
            return@withContext ProbeResult.UNDERLYING_UNAVAILABLE
        }
        val socksPort = BoxVpnService.getInternalSocksPort()
            ?: return@withContext ProbeResult.FAILURE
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
        val url = urls[
            (nextHealthCheckUrlIndex.getAndIncrement() and Int.MAX_VALUE) % urls.size
        ]
        val request = Request.Builder()
            .url(url)
            .header("Cache-Control", "no-cache")
            .header("User-Agent", AppConfig.HTTP_USER_AGENT)
            .get()
            .build()
        val ok = runCatching {
            // generate_204 正常返回 204，但部分代理/CDN 会返回 200 或 3xx 跳转；
            // 只认 204 会把实际可用的节点误判为故障并触发反复切换。
            client.newCall(request).execute().use { it.code in 200..399 }
        }.getOrDefault(false)
        when {
            ok -> ProbeResult.SUCCESS
            // 探测期间底层网络掉线：这次失败不能归咎于节点。
            !NetworkClient.hasUsableUnderlyingNetwork(appContext) ->
                ProbeResult.UNDERLYING_UNAVAILABLE
            else -> ProbeResult.FAILURE
        }
    }

    private fun evictProbeConnections() {
        synchronized(this) { cachedProbeClient?.connectionPool?.evictAll() }
    }

    private fun launchRecoveryRound(originalNode: Node, needsSourceRefresh: Boolean): Job? {
        if (!recoveryInProgress.compareAndSet(false, true)) return null
        return scope.launch(Dispatchers.IO) {
            try {
                recoverRound(originalNode, needsSourceRefresh)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // 轮次异常也熔断，避免监控反复触发同一条失败路径形成循环。
                Log.e(TAG, "VPN recovery round failed", e)
                RuntimeLog.error(TAG, "VPN recovery round failed", e)
                tripCircuitBreaker(originalNode.id, attempts = 0)
            } finally {
                recoveryInProgress.set(false)
            }
        }
    }

    /**
     * 一轮有界恢复：依次试备用节点（每个都验证出口），再至多试一次订阅
     * 刷新或原节点重连；全部失败熔断并提示。手动干预/底层断网则放弃本轮
     * 且不熔断、不继续切换。
     */
    private suspend fun recoverRound(
        originalNode: Node,
        needsSourceRefresh: Boolean
    ): RoundOutcome {
        if (circuitBreakerUntilElapsed > SystemClock.elapsedRealtime()) {
            return RoundOutcome.POSTPONED
        }
        if (GlobalTestExecution.mutex.isLocked) {
            RuntimeLog.info(TAG, "VPN recovery postponed because another test or refresh is running")
            return RoundOutcome.POSTPONED
        }
        if (!GlobalTestExecution.tryBeginFetching("连接异常恢复中")) {
            RuntimeLog.info(TAG, "VPN recovery postponed because another refresh is running")
            return RoundOutcome.POSTPONED
        }
        val roundStartedAt = SystemClock.elapsedRealtime()
        return try {
            if (autoSwitchWindowExhausted()) {
                RuntimeLog.warn(TAG, "VPN auto-switch window exhausted, circuit-breaking")
                tripCircuitBreaker(originalNode.id, attempts = 0)
                return RoundOutcome.CIRCUIT_BROKEN
            }
            markNodeFailed(originalNode.id)
            var attempts = 0
            var lastAttemptedNodeId = originalNode.id

            val fallbackNodes = findFallbackNodes(originalNode)
            for (candidate in fallbackNodes.take(MAX_FALLBACK_ATTEMPTS_PER_ROUND)) {
                checkRoundInterruption(roundStartedAt, lastAttemptedNodeId)?.let { return it }
                val expectedCurrentNodeId = lastAttemptedNodeId
                attempts++
                lastAttemptedNodeId = candidate.id
                RuntimeLog.warn(
                    TAG,
                    "VPN probe failed; trying fallback ${candidate.getDisplayName()} " +
                        "(attempt $attempts/$MAX_FALLBACK_ATTEMPTS_PER_ROUND)"
                )
                ServiceManager.notifyMessage(
                    "${originalNode.getDisplayName()} 连接异常，正在尝试备用节点 " +
                        "${candidate.getDisplayName()}（第 $attempts 个）"
                )
                when (val outcome = reconnectAndVerify(
                    candidate, roundStartedAt, expectedCurrentNodeId
                )) {
                    VerifyOutcome.SUCCESS -> {
                        RuntimeLog.info(
                            TAG,
                            "Auto-switch verified: exit OK via ${candidate.getDisplayName()}"
                        )
                        circuitBreakerUntilElapsed = 0L
                        circuitBreakerNodeId = null
                        return RoundOutcome.RECOVERED
                    }
                    VerifyOutcome.FAILURE -> markNodeFailed(candidate.id)
                    VerifyOutcome.MANUAL_INTERVENTION -> return RoundOutcome.MANUAL_INTERVENTION
                    VerifyOutcome.UNDERLYING_UNAVAILABLE ->
                        return RoundOutcome.UNDERLYING_UNAVAILABLE
                }
            }

            if (needsSourceRefresh) {
                return recoverBySourceRefresh(
                    originalNode, attempts, lastAttemptedNodeId, roundStartedAt
                )
            }
            if (attempts == 0) {
                // 无备用、无订阅来源：原配置重连一次并验证，仍失败就熔断。
                checkRoundInterruption(roundStartedAt, lastAttemptedNodeId)?.let { return it }
                attempts++
                RuntimeLog.warn(TAG, "VPN probe failed; reconnecting with the saved node configuration")
                ServiceManager.notifyMessage("VPN 连通性异常，正在使用当前节点原配置重连")
                when (reconnectAndVerify(originalNode, roundStartedAt, originalNode.id)) {
                    VerifyOutcome.SUCCESS -> {
                        circuitBreakerUntilElapsed = 0L
                        circuitBreakerNodeId = null
                        return RoundOutcome.RECOVERED
                    }
                    VerifyOutcome.FAILURE -> Unit
                    VerifyOutcome.MANUAL_INTERVENTION -> return RoundOutcome.MANUAL_INTERVENTION
                    VerifyOutcome.UNDERLYING_UNAVAILABLE ->
                        return RoundOutcome.UNDERLYING_UNAVAILABLE
                }
            }

            tripCircuitBreaker(lastAttemptedNodeId, attempts)
            RoundOutcome.CIRCUIT_BROKEN
        } finally {
            GlobalTestExecution.endFetching()
        }
    }

    /** 备用节点都失败后的订阅刷新恢复；刷新/匹配/验证任一失败都熔断停下。 */
    private suspend fun recoverBySourceRefresh(
        originalNode: Node,
        fallbackAttempts: Int,
        lastAttemptedNodeId: String,
        roundStartedAt: Long
    ): RoundOutcome {
        if (SystemClock.elapsedRealtime() < nextAutomaticRefreshAllowedAt) {
            RuntimeLog.info(TAG, "VPN recovery refresh is cooling down")
            if (fallbackAttempts == 0) return RoundOutcome.POSTPONED
            tripCircuitBreaker(lastAttemptedNodeId, fallbackAttempts)
            return RoundOutcome.CIRCUIT_BROKEN
        }
        nextAutomaticRefreshAllowedAt =
            SystemClock.elapsedRealtime() + AppConfig.VPN_RECOVERY_COOLDOWN_MS
        RuntimeLog.warn(TAG, "VPN 204 probe failed; refreshing current node source")
        ServiceManager.notifyMessage("VPN 连通性异常，正在直连刷新当前节点分组")
        val plan = refresher.prepareFor(originalNode).getOrElse { error ->
            Log.w(TAG, "Node refresh for VPN recovery failed", error)
            RuntimeLog.warn(TAG, "VPN recovery refresh failed", error)
            ServiceManager.notifyMessage("VPN 自动恢复失败：${error.message ?: "节点刷新失败"}")
            tripCircuitBreaker(lastAttemptedNodeId, fallbackAttempts)
            return RoundOutcome.CIRCUIT_BROKEN
        }
        if (plan == null) {
            // 无订阅来源可刷：还没试过任何节点时原配置重连一次，否则熔断。
            if (fallbackAttempts > 0) {
                tripCircuitBreaker(lastAttemptedNodeId, fallbackAttempts)
                return RoundOutcome.CIRCUIT_BROKEN
            }
            checkRoundInterruption(roundStartedAt, lastAttemptedNodeId)?.let { return it }
            ServiceManager.notifyMessage("当前节点没有订阅来源，正在使用原配置重连")
            return when (reconnectAndVerify(originalNode, roundStartedAt, originalNode.id)) {
                VerifyOutcome.SUCCESS -> RoundOutcome.RECOVERED
                VerifyOutcome.FAILURE -> {
                    tripCircuitBreaker(originalNode.id, attempts = 1)
                    RoundOutcome.CIRCUIT_BROKEN
                }
                VerifyOutcome.MANUAL_INTERVENTION -> RoundOutcome.MANUAL_INTERVENTION
                VerifyOutcome.UNDERLYING_UNAVAILABLE -> RoundOutcome.UNDERLYING_UNAVAILABLE
            }
        }

        val matchedNode = ReconnectNodeMatcher.findMatch(originalNode, plan.nodes)
        if (matchedNode == null) {
            RuntimeLog.warn(TAG, "VPN recovery could not match the previous node")
            ServiceManager.notifyMessage("未找到原连接节点，已保留旧节点数据和当前连接")
            tripCircuitBreaker(lastAttemptedNodeId, fallbackAttempts)
            return RoundOutcome.CIRCUIT_BROKEN
        }
        refresher.validateNodeConfiguration(matchedNode).getOrElse { error ->
            RuntimeLog.warn(TAG, "VPN recovery rejected an invalid refreshed node", error)
            ServiceManager.notifyMessage("刷新后的原节点配置无效，已保留旧节点数据和当前连接")
            tripCircuitBreaker(lastAttemptedNodeId, fallbackAttempts)
            return RoundOutcome.CIRCUIT_BROKEN
        }

        val reconnectNode = if (originalNode.source == NodeSource.FAVORITE) {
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
                originalNode.source == NodeSource.FAVORITE
            }
        )
        if (!committed) {
            ServiceManager.notifyMessage("分组已修改，已保留当前节点和连接")
            tripCircuitBreaker(lastAttemptedNodeId, fallbackAttempts)
            return RoundOutcome.CIRCUIT_BROKEN
        }
        if (originalNode.source == NodeSource.SUBSCRIPTION) {
            settingsRepository.setSelectedNodeGroupId(plan.group.id)
        }
        settingsRepository.setSelectedNodeId(reconnectNode.id)
        RuntimeLog.info(
            TAG,
            "VPN recovery matched node by ${ReconnectNodeMatcher.matchType(originalNode, matchedNode)}"
        )
        checkRoundInterruption(roundStartedAt, lastAttemptedNodeId)?.let { return it }
        ServiceManager.notifyMessage("已匹配 ${reconnectNode.name}，正在自动重连")
        return when (reconnectAndVerify(reconnectNode, roundStartedAt, lastAttemptedNodeId)) {
            VerifyOutcome.SUCCESS -> {
                circuitBreakerUntilElapsed = 0L
                circuitBreakerNodeId = null
                RoundOutcome.RECOVERED
            }
            VerifyOutcome.FAILURE -> {
                markNodeFailed(reconnectNode.id)
                tripCircuitBreaker(reconnectNode.id, fallbackAttempts + 1)
                RoundOutcome.CIRCUIT_BROKEN
            }
            VerifyOutcome.MANUAL_INTERVENTION -> RoundOutcome.MANUAL_INTERVENTION
            VerifyOutcome.UNDERLYING_UNAVAILABLE -> RoundOutcome.UNDERLYING_UNAVAILABLE
        }
    }

    /**
     * 每次切换前检查：底层断网或用户已手动干预（停止/切到轮次外节点）时
     * 放弃本轮。返回非 null 表示应立即结束本轮。
     */
    private fun checkRoundInterruption(
        roundStartedAt: Long,
        lastAttemptedNodeId: String
    ): RoundOutcome? {
        if (!NetworkClient.hasUsableUnderlyingNetwork(appContext)) {
            RuntimeLog.info(TAG, "Underlying network lost during recovery, aborting round")
            return RoundOutcome.UNDERLYING_UNAVAILABLE
        }
        if (manualStopObservedAtElapsed >= roundStartedAt ||
            ServiceManager.vpnState.value == VpnState.DISCONNECTING
        ) {
            RuntimeLog.info(TAG, "Manual stop during recovery, aborting round")
            return RoundOutcome.MANUAL_INTERVENTION
        }
        val currentNodeId = ServiceManager.currentNode.value?.id
        if (currentNodeId != null && currentNodeId != lastAttemptedNodeId &&
            ServiceManager.vpnState.value != VpnState.DISCONNECTED
        ) {
            RuntimeLog.info(TAG, "Manual node switch during recovery, aborting round")
            return RoundOutcome.MANUAL_INTERVENTION
        }
        return null
    }

    /**
     * 切换到候选节点并验证出口真的通：等 CONNECTED 且当前节点为候选，
     * 再做 generate_204 探测，探测成功才算恢复成功。启动失败（DISCONNECTED）、
     * 连接超时、探测全失败都算候选失败；手动停止/切走、底层断网单独区分，
     * 不标记候选故障、不继续切换。
     */
    private suspend fun reconnectAndVerify(
        node: Node,
        roundStartedAt: Long,
        expectedCurrentNodeId: String
    ): VerifyOutcome {
        enforceAutoSwitchMinInterval()
        // 切换前当前节点应仍是上一个尝试的节点；若已被用户切走则放弃本轮。
        checkRoundInterruption(roundStartedAt, expectedCurrentNodeId)?.let { interruption ->
            return when (interruption) {
                RoundOutcome.MANUAL_INTERVENTION -> VerifyOutcome.MANUAL_INTERVENTION
                else -> VerifyOutcome.UNDERLYING_UNAVAILABLE
            }
        }
        recordAutoSwitchAttempt()
        evictProbeConnections()
        if (!reconnect(node)) return VerifyOutcome.FAILURE

        val deadline = SystemClock.elapsedRealtime() + CONNECT_WAIT_TIMEOUT_MS
        while (SystemClock.elapsedRealtime() < deadline) {
            if (manualStopObservedAtElapsed >= roundStartedAt ||
                ServiceManager.vpnState.value == VpnState.DISCONNECTING
            ) {
                return VerifyOutcome.MANUAL_INTERVENTION
            }
            val state = ServiceManager.vpnState.value
            val currentNodeId = ServiceManager.currentNode.value?.id
            when {
                state == VpnState.CONNECTED && currentNodeId == node.id -> {
                    return verifyExitThroughVpn(node, roundStartedAt)
                }
                state == VpnState.DISCONNECTED -> return VerifyOutcome.FAILURE
                currentNodeId != null && currentNodeId != node.id &&
                    (state == VpnState.CONNECTING || state == VpnState.CONNECTED) ->
                    return VerifyOutcome.MANUAL_INTERVENTION
            }
            delay(CONNECT_POLL_INTERVAL_MS)
        }
        RuntimeLog.warn(TAG, "Timed out waiting for ${node.getDisplayName()} to connect")
        return VerifyOutcome.FAILURE
    }

    private suspend fun verifyExitThroughVpn(node: Node, roundStartedAt: Long): VerifyOutcome {
        repeat(VERIFY_PROBE_ATTEMPTS) { attempt ->
            when (probe204ThroughVpn()) {
                ProbeResult.SUCCESS -> {
                    // 探测期间用户可能已手动切走/停止：成功不能记在候选头上，
                    // 更不能据此继续轮次。
                    if (manualStopObservedAtElapsed >= roundStartedAt ||
                        ServiceManager.vpnState.value != VpnState.CONNECTED ||
                        ServiceManager.currentNode.value?.id != node.id
                    ) {
                        return VerifyOutcome.MANUAL_INTERVENTION
                    }
                    return VerifyOutcome.SUCCESS
                }
                ProbeResult.UNDERLYING_UNAVAILABLE ->
                    return VerifyOutcome.UNDERLYING_UNAVAILABLE
                ProbeResult.FAILURE -> {
                    if (attempt < VERIFY_PROBE_ATTEMPTS - 1) {
                        delay(VERIFY_PROBE_RETRY_DELAY_MS)
                    }
                }
            }
        }
        return VerifyOutcome.FAILURE
    }

    /** 自动切换最小间隔防抖：上次切换太近时等够间隔再切。 */
    private suspend fun enforceAutoSwitchMinInterval() {
        val waitMs = synchronized(autoSwitchTimestamps) {
            val last = autoSwitchTimestamps.lastOrNull() ?: return
            AppConfig.VPN_AUTO_SWITCH_MIN_INTERVAL_MS -
                (SystemClock.elapsedRealtime() - last)
        }
        if (waitMs > 0) delay(waitMs)
    }

    private fun recordAutoSwitchAttempt() {
        synchronized(autoSwitchTimestamps) {
            autoSwitchTimestamps.addLast(SystemClock.elapsedRealtime())
            pruneAutoSwitchTimestampsLocked()
        }
    }

    private fun autoSwitchWindowExhausted(): Boolean = synchronized(autoSwitchTimestamps) {
        pruneAutoSwitchTimestampsLocked()
        autoSwitchTimestamps.size >= AppConfig.VPN_AUTO_SWITCH_MAX_PER_WINDOW
    }

    private fun pruneAutoSwitchTimestampsLocked() {
        val now = SystemClock.elapsedRealtime()
        while (autoSwitchTimestamps.isNotEmpty() &&
            now - autoSwitchTimestamps.first() > AppConfig.VPN_AUTO_SWITCH_WINDOW_MS
        ) {
            autoSwitchTimestamps.removeFirst()
        }
    }

    private fun tripCircuitBreaker(nodeId: String?, attempts: Int) {
        val alreadyBroken = circuitBreakerUntilElapsed > SystemClock.elapsedRealtime()
        circuitBreakerUntilElapsed =
            SystemClock.elapsedRealtime() + CIRCUIT_BREAKER_COOLDOWN_MS
        circuitBreakerNodeId = nodeId
        val cooldownMinutes = CIRCUIT_BREAKER_COOLDOWN_MS / 60_000L
        RuntimeLog.error(
            TAG,
            "Auto-switch circuit broken after $attempts attempt(s), " +
                "cooling down ${cooldownMinutes}min"
        )
        if (!alreadyBroken) {
            val reason = if (attempts > 0) {
                "已尝试 $attempts 个节点均无法上网"
            } else {
                "短时间内已多次自动切换仍无法上网"
            }
            ServiceManager.notifyMessage(
                "自动切换已停止：$reason。" +
                    "请检查网络或手动选择节点；${cooldownMinutes} 分钟内不再自动切换，" +
                    "手动操作可立即重置。"
            )
        }
    }

    private fun resetCircuitBreaker(reason: String) {
        circuitBreakerUntilElapsed = 0L
        circuitBreakerNodeId = null
        RuntimeLog.info(TAG, "Auto-switch circuit breaker reset: $reason")
    }

    private fun markNodeFailed(nodeId: String) {
        failedNodeIds[nodeId] = SystemClock.elapsedRealtime()
    }

    /**
     * 同分组备用节点候选（按优先级排序）：
     * 排除原节点、近期已失败、不可用、CORE_CRASH/CONFIG_FAILED 配置失败节点、
     * 与原节点同端点节点，并按端点去重，避免把尝试次数浪费在同一服务器上。
     * 排序：延迟新鲜（[LATENCY_FRESH_MS] 内测过）且低者优先，其次陈旧延迟，
     * 未测节点最后——陈旧低延迟不代表现在可用。
     */
    private suspend fun findFallbackNodes(originalNode: Node): List<Node> {
        val now = SystemClock.elapsedRealtime()
        val expired = failedNodeIds.entries.filter {
            now - it.value > FAILED_NODE_COOLDOWN_MS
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
        val wallNow = System.currentTimeMillis()
        val usable = candidates.filter { node ->
            node.id != originalNode.id &&
                !failedNodeIds.containsKey(node.id) &&
                node.isAvailable &&
                node.latency != -2 &&
                node.autoTestStatus != "CORE_CRASH" &&
                node.autoTestStatus != "CONFIG_FAILED" &&
                !(node.type == originalNode.type &&
                    node.server.equals(originalNode.server, ignoreCase = true) &&
                    node.port == originalNode.port)
        }.distinctBy { "${it.type}|${it.server.lowercase()}|${it.port}" }

        fun freshnessTier(node: Node): Int = when {
            node.latency > 0 && node.lastTestedAt > 0 &&
                wallNow - node.lastTestedAt <= LATENCY_FRESH_MS -> 0
            node.latency > 0 -> 1
            else -> 2
        }
        return usable.sortedWith(
            compareBy<Node> { freshnessTier(it) }
                .thenBy { if (it.latency > 0) it.latency else Int.MAX_VALUE }
                .thenByDescending { it.lastTestedAt }
        )
    }

    private suspend fun reconnect(node: Node): Boolean {
        return try {
            settingsRepository.setSelectedNodeId(node.id)
            val proxyMode = settingsRepository.proxyMode.first()
            ServiceManager.startVpn(appContext, node, proxyMode)
            true
        } catch (e: CancellationException) {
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
        /** 一轮恢复最多依次尝试的备用节点数。 */
        const val MAX_FALLBACK_ATTEMPTS_PER_ROUND = 3
        /** 熔断冷却：期间不再自动切换，手动操作可重置。 */
        const val CIRCUIT_BREAKER_COOLDOWN_MS = 10 * 60_000L
        /** 自动恢复标记的失败节点冷却（长于熔断冷却，下一轮先试没试过的节点）。 */
        const val FAILED_NODE_COOLDOWN_MS = 15 * 60_000L
        /** 延迟新鲜度窗口：窗口内测得的低延迟优先于陈旧低延迟。 */
        const val LATENCY_FRESH_MS = 30 * 60_000L
        const val CONNECT_WAIT_TIMEOUT_MS = 20_000L
        const val CONNECT_POLL_INTERVAL_MS = 250L
        const val VERIFY_PROBE_ATTEMPTS = 3
        const val VERIFY_PROBE_RETRY_DELAY_MS = 1_500L
        const val MONITOR_RESTART_DELAY_MS = 5_000L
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
