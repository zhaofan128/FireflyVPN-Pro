package org.example.fireflyvpn.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Intent
import android.net.VpnService
import android.os.Build
import android.os.Looper
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.room.withTransaction
import io.nekohasekai.libbox.Libbox
import kotlinx.coroutines.*
import org.example.fireflyvpn.AppConfig
import org.example.fireflyvpn.MainActivity
import org.example.fireflyvpn.R
import org.example.fireflyvpn.data.local.AppDatabase
import org.example.fireflyvpn.data.local.NodeDao
import org.example.fireflyvpn.data.model.Node
import org.example.fireflyvpn.data.model.FAVORITES_NODE_GROUP_ID
import org.example.fireflyvpn.data.model.NodeSource
import org.example.fireflyvpn.data.model.ProxyMode
import org.example.fireflyvpn.data.model.TunStackMode
import org.example.fireflyvpn.data.repository.SettingsRepository
import org.example.fireflyvpn.rules.model.RuleRoutingOptions
import org.example.fireflyvpn.network.FireflyUsageReporter
import org.example.fireflyvpn.util.LanProxyConfig
import org.example.fireflyvpn.util.SingBoxConfigGenerator
import org.example.fireflyvpn.util.RuleManager
import org.example.fireflyvpn.util.RuntimeLog
import org.example.fireflyvpn.util.NodeCompatibility
import org.example.fireflyvpn.util.NodeStartupIsolation
import org.example.fireflyvpn.util.RejectedNode
import java.io.File
import java.io.IOException
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * VPN服务 - 使用sing-box核心
 */
class BoxVpnService : VpnService() {
    private enum class TrafficSource {
        WAITING_FOR_CORE,
        SING_BOX_STATUS,
        TRAFFIC_STATS
    }

    companion object {
        private const val TAG = "BoxVpnService"
        private const val KEY_PENDING_START_NODE = "pending_start_node"
        private const val CORE_STATUS_FRESH_MS = 3_500L
        private const val CORE_STATUS_STARTUP_GRACE_MS = 6_000L
        private const val SLOW_CORE_SHUTDOWN_MS = 2_000L
        
        const val ACTION_START = "org.example.fireflyvpn.START_VPN"
        const val ACTION_STOP = "org.example.fireflyvpn.STOP_VPN"
        const val ACTION_RESTART = "org.example.fireflyvpn.RESTART_VPN"
        const val EXTRA_NODE_ID = "node_id"
        const val EXTRA_NODE_RAW_LINK = "node_raw_link"
        const val EXTRA_NODE_NAME = "node_name"
        const val EXTRA_PROXY_MODE = "proxy_mode"
        
        @Volatile var isRunning = false
            private set
        
        var currentNodeName: String? = null
            private set

        @Volatile
        var currentNodeId: String? = null
            private set
            
        // 褰撳墠娴侀噺缁熻
        var uploadSpeed: Long = 0L
            private set
        var downloadSpeed: Long = 0L
            private set
        var uploadTotal: Long = 0L
            private set
        var downloadTotal: Long = 0L
            private set

        // 静态引用方便外部调用 (注意内存泄漏风险，但在单进程VPN服务中通常可控，或者在onDestroy置空)
        private var instance: BoxVpnService? = null
        @Volatile private var currentLanProxyHttpPort: Int? = null
        @Volatile private var currentLanProxySocksPort: Int? = null
        @Volatile private var currentInternalSocksPort: Int? = null
        
        fun selectNode(nodeId: String) {
            instance?.selectNodeInternal(nodeId)
        }

        /**
         * 返回主 VPN 核心的本机 SOCKS 端口。
         * 仅用于让应用内测试复用当前 VPN 实例，避免另起核心造成重复或缺失统计。
         */
        fun getInternalSocksPort(): Int? {
            return currentInternalSocksPort?.takeIf { isRunning }
        }
    }
    
    @Volatile private var commandServer: io.nekohasekai.libbox.CommandServer? = null
    @Volatile private var platformInterface: BoxPlatformInterface? = null
    private val configGenerator = SingBoxConfigGenerator()
    private val usageReporter by lazy { FireflyUsageReporter(applicationContext) }
    private val serviceScope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private var startJob: Job? = null
    private var stopJob: Job? = null
    private var restartJob: Job? = null
    // 各 Job 登记时的生命周期代次（lifecycleLock 保护）。join 只等代次
    // 更旧的操作：新启动 join 旧停止、旧停止又 join 新启动会互相等待
    // 死锁（连接后 1 秒断开/卡死），按代次定向 join 打破环。
    private var startJobGeneration = 0L
    private var stopJobGeneration = 0L
    private var restartJobGeneration = 0L
    /** 重启连点合并标志（Job 登记前也生效，防并发调用竞态）。 */
    private val restartInProgress = AtomicBoolean(false)
    private var lastStartId = 0
    private val isStopping = AtomicBoolean(false)

    /**
     * 生命周期串行化：start/stop/restart 的核心操作都必须持有 [lifecycleMutex]，
     * 绝不并发进出核心。代次 [lifecycleGeneration] 在每次 start/stop 时递增，
     * 排队中或执行中的旧操作发现代次已变（或正在停止）必须放弃，stop 后
     * 不得复活、连点不得并发、旧节点不得在停止后短暂连上。
     * [lifecycleLock] 只保护 Job 引用与代次的读写（短临界区，不阻塞）。
     */
    private val lifecycleMutex = Mutex()
    private val lifecycleLock = Any()
    private val lifecycleGeneration = AtomicLong(0L)

    private fun isLifecycleCurrent(generation: Long): Boolean =
        generation == lifecycleGeneration.get() && !isStopping.get()
    private val startGuardPrefs by lazy { getSharedPreferences("vpn_start_guard", MODE_PRIVATE) }
    private val resourceLock = Any()
    private val notificationLock = Any()
    @Volatile private var notificationUpdatesEnabled = false
    @Volatile private var currentUsageSessionId: String? = null
    @Volatile private var startedBySystem = false
    
    override fun onCreate() {
        super.onCreate()
        instance = this
        createNotificationChannel()
    }
    
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        lastStartId = startId
        val action = intent?.action
        when {
            action == SERVICE_INTERFACE || (intent == null && isManagedBySystem()) -> {
                startedBySystem = true
                if (isStopping.get() || (!isRunning && startJob?.isActive != true)) {
                    ServiceManager.notifyConnecting()
                    startVpn()
                }
            }
            action == ACTION_START -> startVpn(intent)
            action == ACTION_STOP -> {
                if (isManagedBySystem()) {
                    ServiceManager.notifyMessage("请在 Android 系统设置中关闭始终开启 VPN")
                } else {
                    ServiceManager.notifyDisconnecting()
                    stopVpn()
                }
            }
            action == ACTION_RESTART -> {
                // restartVpn 内部做串行排队与连点合并，这里只挡停止中/未运行。
                if (isRunning && !isStopping.get()) restartVpn()
            }
            else -> {
                // 未知 action：先作废排队中的启动/重启，再启动前台服务然后停止
                synchronized(lifecycleLock) {
                    lifecycleGeneration.incrementAndGet()
                    startJob?.cancel()
                    restartJob?.cancel()
                }
                startForegroundNotification("正在停止...")
                stopSelf()
            }
        }
        // 系统会单独发起始终开启 VPN 的启动请求。
        return START_NOT_STICKY
    }

    private fun isManagedBySystem(): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) isAlwaysOn else startedBySystem

    private fun startVpn(intent: Intent? = null) {
        val systemStart = intent == null
        val notificationTitle = intent?.getStringExtra(EXTRA_NODE_NAME) ?: "正在恢复 VPN…"
        startForegroundNotification(notificationTitle)
        RuntimeLog.info(TAG, "VPN start requested")

        // 新启动作废一切排队中的旧启动/重启：取消而非只 join，否则旧启动
        // 排队结束后仍会把旧节点短暂连上。代次递增同时让正在执行原生
        // 初始化、取消不掉的旧操作在发布状态前发现自己已过期并清理放弃。
        val generation: Long
        val previousStart: Job?
        val previousRestart: Job?
        val previousStop: Job?
        synchronized(lifecycleLock) {
            generation = lifecycleGeneration.incrementAndGet()
            // 新启动意图作废停止中状态：此前 isStopping 只在停止清理
            // 结束时清零，停止未收尾就点连接会被 isLifecycleCurrent
            // 判 superseded 直接放弃，表现为连接 1 秒断开。停止清理
            // 仍由下方 join previousStop 等它真正完成，不并发进核心。
            if (isStopping.getAndSet(false)) {
                Log.d(TAG, "Start supersedes in-progress stop (gen=$generation)")
            }
            previousStart = startJob
            previousRestart = restartJob
            previousStop = stopJob?.takeIf { it.isActive && stopJobGeneration < generation }
            if (stopJob?.isActive == true && previousStop == null) {
                Log.w(TAG, "Skip joining newer stop job to avoid deadlock (gen=$generation, stopGen=$stopJobGeneration)")
            }
            previousStart?.cancel()
            previousRestart?.cancel()
        }
        val job = serviceScope.launch {
            var lifecycleLocked = false
            try {
                // 等被取消的旧操作真正退出（原生调用取消不掉，必须等它收尾），
                // 再持生命周期锁串行执行；停止清理同理。
                withContext(NonCancellable) {
                    previousStart?.join()
                    previousRestart?.join()
                    previousStop?.join()
                }
                ensureActive()
                lifecycleMutex.lock()
                lifecycleLocked = true
                if (!isLifecycleCurrent(generation)) {
                    Log.d(TAG, "Start superseded before execution, aborting (gen=$generation)")
                    return@launch
                }
                if (previousStop != null) {
                    withContext(Dispatchers.Main) { startForegroundNotification(notificationTitle) }
                }

                val settingsRepo = SettingsRepository(application)
                val requestedNodeId = if (systemStart) {
                    check(settingsRepo.isUserAgreementAccepted.first()) {
                        "请先打开流萤并同意用户协议"
                    }
                    checkNotNull(settingsRepo.vpnRestoreNodeId.first()) {
                        "请先打开流萤，选择节点并连接一次"
                    }
                } else {
                    intent?.getStringExtra(EXTRA_NODE_ID)
                }
                val nodeDao = AppDatabase.getInstance(application).nodeDao()
                val requestedNode = requestedNodeId?.let { nodeDao.getNodeById(it) }
                if (requestedNodeId != null) {
                    checkNotNull(requestedNode) { "所选节点已不存在，请打开流萤重新选择" }
                }
                val nodeName = requestedNode?.name ?: intent?.getStringExtra(EXTRA_NODE_NAME) ?: "自动选择"
                val rawLink = requestedNode?.getRawLinkPlain() ?: intent?.getStringExtra(EXTRA_NODE_RAW_LINK)
                require(rawLink != null) { "没有可用节点" }
                val proxyMode = intent?.getStringExtra(EXTRA_PROXY_MODE)?.let { mode ->
                    ProxyMode.entries.firstOrNull { it.name == mode }
                } ?: settingsRepo.proxyMode.first()
                val rawNodes = loadNodesForVpnStart(nodeDao, settingsRepo, requestedNode, rawLink)
                val selectedNodeId = requestedNode?.id ?: rawNodes
                    .firstOrNull { nodeName != "自动选择" && it.getRawLinkPlain() == rawLink }?.id
                require(rawNodes.isNotEmpty()) { "没有可用节点" }
                val activeNode = rawNodes.firstOrNull { it.id == selectedNodeId }
                withContext(Dispatchers.Main) { ServiceManager.notifyConnecting(activeNode) }

                val keepLanProxyPort = isRunning
                if (keepLanProxyPort) stopVpnInternal()

                // 读取绕过局域网设置
                val bypassLan = try {
                    settingsRepo.bypassLan.first()
                } catch (e: Exception) {
                    true // 默认开启
                }

                // 读取 IPv6 路由模式
                val ipv6Mode = try {
                    settingsRepo.ipv6RoutingMode.first()
                } catch (e: Exception) {
                    org.example.fireflyvpn.data.model.IPv6RoutingMode.DISABLED  // 默认禁用
                }
                val vpnMtu = try {
                    settingsRepo.vpnMtu.first()
                } catch (e: Exception) {
                    AppConfig.VPN_MTU
                }
                val tunStackMode = try {
                    settingsRepo.tunStackMode.first()
                } catch (e: Exception) {
                    TunStackMode.GVISOR
                }
                val ruleOptions = try {
                    settingsRepo.ruleRoutingOptions.first()
                } catch (e: Exception) {
                    RuleRoutingOptions()
                }
                val hysteria2UploadMbps = try {
                    settingsRepo.hysteria2UploadMbps.first()
                } catch (e: Exception) {
                    AppConfig.HYSTERIA2_DEFAULT_BANDWIDTH_MBPS
                }
                val hysteria2DownloadMbps = try {
                    settingsRepo.hysteria2DownloadMbps.first()
                } catch (e: Exception) {
                    AppConfig.HYSTERIA2_DEFAULT_BANDWIDTH_MBPS
                }
                disableNodeFromCrashedStart()
                val compatibleNodes = filterCoreCompatibleNodes(rawNodes, hysteria2UploadMbps, hysteria2DownloadMbps)
                require(compatibleNodes.isNotEmpty()) { "当前分组没有兼容的节点" }
                require(selectedNodeId == null || compatibleNodes.any { it.id == selectedNodeId }) { "所选节点配置不兼容，请选择其他节点" }
                // 只把当前节点交给核心：整组节点一次性启动时，任意一个坏节点都可能让
                // 核心在初始化阶段 abort（表现为点连接闪退）。切换节点时再重启核心即可。
                val activeStartNode = compatibleNodes.firstOrNull { it.id == selectedNodeId }
                    ?: compatibleNodes.minByOrNull { if (it.latency > 0) it.latency else Int.MAX_VALUE }
                    ?: compatibleNodes.first()
                val allNodes = listOf(activeStartNode)
                val effectiveNodeId = activeStartNode.id
                Log.d(TAG, "Generating config with ${allNodes.size} node(s), selected: $effectiveNodeId")
                RuntimeLog.info(TAG, "使用单节点启动：${activeStartNode.name}")
                val lanProxy = readLanProxyConfig(settingsRepo, keepConfiguredPort = keepLanProxyPort)
                val internalSocksPort = pickFreeInternalSocksPort(lanProxy)
                
                Log.d(TAG, "Generating config with ${allNodes.size} nodes, selected: $effectiveNodeId, bypassLan: $bypassLan, ipv6Mode: $ipv6Mode, mtu: $vpnMtu, lanProxy: ${lanProxy.enabled}:http=${lanProxy.port},socks=${lanProxy.socksPort}, internalSocks=$internalSocksPort")

                // 3. 确保规则集文件存在（从 assets 拷贝兜底）
                RuleManager.ensureRuleSets(application)

                // 4. 生成sing-box配置。进核心前再查代次：读取设置期间若用户
                // 已停止或改连其他节点，本次启动必须放弃，不能短暂连上旧节点。
                if (!isLifecycleCurrent(generation)) {
                    Log.d(TAG, "Start superseded before core init, aborting (gen=$generation)")
                    return@launch
                }
                markPendingStartNode(activeStartNode.id)
                startWithNodeIsolation(
                    allNodes, effectiveNodeId, nodeName, internalSocksPort,
                    restoreSelection = systemStart, generation = generation,
                    ipv6Mode = ipv6Mode
                ) { candidates ->
                    configGenerator.generateConfig(
                        candidates,
                        effectiveNodeId,
                        proxyMode,
                        bypassLan,
                        ipv6Mode,
                        vpnMtu,
                        lanProxy,
                        internalSocksPort,
                        hysteria2UploadMbps,
                        hysteria2DownloadMbps,
                        tunStackMode,
                        ruleOptions
                    )
                }
                
            } catch (e: CancellationException) {
                Log.d(TAG, "Start cancelled/superseded (gen=$generation, current=${lifecycleGeneration.get()}, stopping=${isStopping.get()})")
                throw e
            } catch (e: Exception) {
                if (!isLifecycleCurrent(generation)) {
                    // 已被更新的启动/停止取代：只记录，绝不能报错或 stopVpn
                    // 把新操作一起杀掉。
                    Log.w(TAG, "Superseded start failed, ignoring (gen=$generation)", e)
                } else {
                    Log.e(TAG, "Failed to start VPN", e)
                    RuntimeLog.error(TAG, "VPN start failed", e)
                    withContext(Dispatchers.Main) {
                        ServiceManager.notifyError("VPN启动失败: ${e.message}")
                    }
                    stopVpn()
                }
            } finally {
                if (lifecycleLocked) lifecycleMutex.unlock()
            }
        }
        synchronized(lifecycleLock) {
            // 仅当仍是最新代次时登记为当前 startJob，避免覆盖更新的启动。
            if (generation == lifecycleGeneration.get()) {
                startJob = job
                startJobGeneration = generation
            } else {
                Log.d(TAG, "Start not registered, superseded (gen=$generation, current=${lifecycleGeneration.get()})")
            }
        }
    }

    /**
     * 初始化核心。调用方必须持有生命周期锁（start/restart 串行队列），
     * 因此这里不会与另一次初始化并发；覆盖 platformInterface/commandServer
     * 前先释放旧资源，部分创建失败也立即清理，杜绝旧核心/监控泄漏叠加。
     */
    private suspend fun initializeLibbox(
        configContent: String,
        ipv6Mode: org.example.fireflyvpn.data.model.IPv6RoutingMode
    ) {
        withContext(Dispatchers.IO) {
            cleanupResources()
            try {
                // 设置工作目录
                val workDir = File(filesDir, "sing-box")
                if (!workDir.exists()) {
                    workDir.mkdirs()
                }

                // libbox 1.13.x 使用 SetupOptions
                val options = io.nekohasekai.libbox.SetupOptions().apply {
                    basePath = workDir.absolutePath
                    workingPath = workDir.absolutePath
                    tempPath = cacheDir.absolutePath
                }
                Libbox.setup(options)

                // 读取配置文件内容
                Log.d(TAG, "Config content length: ${configContent.length}")

                // 创建平台接口并启动网络监控（先建本地引用，成功后再在锁内发布）
                val newPlatformInterface = BoxPlatformInterface(this@BoxVpnService, ipv6Mode)
                newPlatformInterface.startNetworkMonitor()
                synchronized(resourceLock) { platformInterface = newPlatformInterface }

                // 创建 CommandServerHandler
                val serverHandler = object : io.nekohasekai.libbox.CommandServerHandler {
                    override fun serviceStop() {
                        stopVpn()
                    }
                    override fun serviceReload() {
                        restartVpn()
                    }
                    override fun getSystemProxyStatus(): io.nekohasekai.libbox.SystemProxyStatus {
                        return io.nekohasekai.libbox.SystemProxyStatus()
                    }
                    override fun setSystemProxyEnabled(enabled: Boolean) {
                        // Android 不支持系统代理设置
                    }
                    override fun writeDebugMessage(message: String?) {
                        Log.d(TAG, "Debug: $message")
                    }
                }

                // 创建 CommandServer（替代旧版 BoxService）
                val newCommandServer = Libbox.newCommandServer(serverHandler, newPlatformInterface)
                synchronized(resourceLock) { commandServer = newCommandServer }
                newCommandServer.start()

                // 启动或重载 sing-box 服务实例
                val overrideOptions = io.nekohasekai.libbox.OverrideOptions()
                RuntimeLog.info(TAG, "启动核心：配置 ${configContent.length} 字节")
                newCommandServer.startOrReloadService(configContent, overrideOptions)
                RuntimeLog.info(TAG, "核心启动返回")
                deleteLegacyConfigFile()

                // 启动流量监控和组状态监控
                startCommandClient()
                startTrafficMonitor()
                
                Log.d(TAG, "VPN started successfully with libbox")
                RuntimeLog.info(TAG, "VPN started successfully")
                
            } catch (e: Exception) {
                Log.e(TAG, "Failed to initialize libbox", e)
                RuntimeLog.error(TAG, "Failed to initialize libbox", e)
                // 部分创建的平台接口/CommandServer 立即释放，不等上层重试清理；
                // cleanupResources 原子摘除引用，与 onDestroy 并发也只关一次。
                cleanupResources()
                throw e
            }
        }
    }

    // Command Client 相关
    private var commandClientJob: kotlinx.coroutines.Job? = null
    @Volatile private var commandClient: io.nekohasekai.libbox.CommandClient? = null
    @Volatile private var currentTrafficSource: TrafficSource = TrafficSource.WAITING_FOR_CORE
    @Volatile private var lastSingBoxTrafficStatusAt: Long = 0L
    @Volatile private var trafficStatsFallbackActive = false
    private var trafficMonitorStartedAt = 0L
    private var fallbackUploadTotalOffset = 0L
    private var fallbackDownloadTotalOffset = 0L
    
    private fun startCommandClient() {
        // 覆盖前先取消旧任务并断开旧客户端，避免多次初始化泄漏连接与协程。
        val previous = synchronized(resourceLock) {
            val captured = commandClientJob to commandClient
            commandClientJob = null
            commandClient = null
            captured
        }
        previous.first?.cancel()
        runCatching { previous.second?.disconnect() }
        val job = serviceScope.launch {
            try {
                delay(1000)  // 等待服务启动

                // 检查服务是否仍在运行，避免在 VPN 已停止后尝试连接
                if (!isRunning) {
                    Log.d(TAG, "Command client skipped: VPN already stopped")
                    return@launch
                }
                
                val options = io.nekohasekai.libbox.CommandClientOptions().apply {
                    addCommand(Libbox.CommandLog)
                    addCommand(Libbox.CommandGroup) // 监听组变化（延迟测试结果）
                    addCommand(Libbox.CommandStatus)
                    statusInterval = 1_000_000_000L // 1秒，用于流量状态更新
                }
                
                val handler = object : io.nekohasekai.libbox.CommandClientHandler {
                    override fun connected() {
                         Log.d(TAG, "Command client connected")
                    }
                    override fun disconnected(message: String?) {
                        Log.d(TAG, "Command client disconnected: $message")
                    }
                    override fun writeStatus(message: io.nekohasekai.libbox.StatusMessage?) {
                        if (message == null) return
                        handleSingBoxTrafficStatus(message)
                    }
                    
                    override fun writeGroups(message: io.nekohasekai.libbox.OutboundGroupIterator?) {
                        if (message == null) return
                        try {
                            val delaysByNodeId = linkedMapOf<String, Int>()
                            // The same node appears in selector and urltest groups; persist it once.
                            while (message.hasNext()) {
                                val group = message.next()
                                if (group.type == "urltest" || group.type == "selector") {
                                    // 打印当前选中的节点
                                    Log.i(TAG, "Group ${group.tag} selected: ${group.selected}")
                                    
                                    val items = group.items
                                    while (items.hasNext()) {
                                        val item = items.next()
                                        // item.tag 是节点ID
                                        // item.urlTestDelay 是延迟 (ms)
                                        
                                        if (item.urlTestDelay > 0) {
                                            delaysByNodeId[item.tag] = item.urlTestDelay
                                        }
                                    }
                                }
                            }
                            if (delaysByNodeId.isNotEmpty()) {
                                serviceScope.launch {
                                    val database = org.example.fireflyvpn.data.local.AppDatabase.getInstance(application)
                                    val testedAt = System.currentTimeMillis()
                                    database.withTransaction {
                                        val nodeDao = database.nodeDao()
                                        delaysByNodeId.forEach { (nodeId, latency) ->
                                            nodeDao.updateCoreLatencyIfChanged(nodeId, latency, testedAt)
                                        }
                                    }
                                }
                            }
                        } catch (e: Exception) {
                            Log.e(TAG, "Error parsing groups", e)
                        }
                    }
                    
                    override fun clearLogs() {}
                    override fun setDefaultLogLevel(level: Int) {}
                    override fun writeLogs(messageList: io.nekohasekai.libbox.LogIterator?) {
                        if (messageList == null) return
                        try {
                            while (messageList.hasNext()) {
                                val message = messageList.next()?.toString().orEmpty()
                                val lower = message.lowercase()
                                when {
                                    lower.contains("error") ||
                                        lower.contains("fatal") ||
                                        lower.contains("panic") -> RuntimeLog.error("sing-box", message)
                                    lower.contains("warn") -> RuntimeLog.warn("sing-box", message)
                                }
                            }
                        } catch (e: Exception) {
                            RuntimeLog.warn(TAG, "Failed to collect sing-box logs", e)
                        }
                    }
                    override fun initializeClashMode(modeList: io.nekohasekai.libbox.StringIterator?, currentMode: String?) {}
                    override fun updateClashMode(newMode: String?) {}
                    override fun writeConnectionEvents(events: io.nekohasekai.libbox.ConnectionEvents?) {}
                }

                // 再次检查，因为创建 handler 可能有些耗时
                if (!isRunning) {
                    Log.d(TAG, "Command client skipped: VPN stopped during setup")
                    return@launch
                }
                
                val newClient = io.nekohasekai.libbox.CommandClient(handler, options)
                // 发布前确认自己仍是当前任务：清理/新初始化已把 commandClientJob
                // 摘除或替换时，本地客户端直接断开，绝不覆盖发布造成泄漏/复活。
                val selfJob = currentCoroutineContext()[Job]
                val published = synchronized(resourceLock) {
                    if (commandClientJob === selfJob && isRunning) {
                        commandClient = newClient
                        true
                    } else {
                        false
                    }
                }
                if (!published) {
                    runCatching { newClient.disconnect() }
                    Log.d(TAG, "Command client discarded: superseded during setup")
                    return@launch
                }
                newClient.connect()
                Log.d(TAG, "Command client started")

            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // 只在服务仍在运行时记录错误，否则静默忽略
                if (isRunning) {
                    Log.e(TAG, "Error starting command client", e)
                    RuntimeLog.warn(TAG, "Command client failed to start", e)
                }
            }
        }
        synchronized(resourceLock) { commandClientJob = job }
    }
    
    private fun selectNodeInternal(nodeId: String) {
        serviceScope.launch {
            try {
                if (nodeId == currentNodeId) {
                    commandClient?.selectOutbound("proxy", nodeId)
                    Log.d(TAG, "Selected node in current config: $nodeId")
                    return@launch
                }
                // 当前配置只包含启动时的节点，切换节点需要重启核心
                val node = AppDatabase.getInstance(application).nodeDao().getNodeById(nodeId) ?: return@launch
                val mode = SettingsRepository(application).proxyMode.first()
                Log.d(TAG, "Restarting VPN with node: ${node.name}")
                withContext(Dispatchers.Main) {
                    ServiceManager.startVpn(application, node, mode)
                }
            } catch (e: Exception) {
                Log.e(TAG, "Failed to select node", e)
                RuntimeLog.error(TAG, "Failed to select outbound node", e)
            }
        }
    }

    // Traffic Monitor (使用 TrafficStats)
    private var trafficMonitorJob: kotlinx.coroutines.Job? = null

    // 上次流量记录（用于计算速度）
    private var lastTxBytes = 0L
    private var lastRxBytes = 0L
    private var lastUpdateTime = 0L

    // 连接开始时的流量基准
    private var baseTxBytes = 0L
    private var baseRxBytes = 0L
    
    private fun startTrafficMonitor() {
        // 覆盖前取消旧监控协程，避免多次初始化叠加多个流量循环。
        trafficMonitorJob?.cancel()
        trafficMonitorJob = null
        currentTrafficSource = TrafficSource.WAITING_FOR_CORE
        lastSingBoxTrafficStatusAt = 0L
        trafficStatsFallbackActive = false
        trafficMonitorStartedAt = System.currentTimeMillis()
        fallbackUploadTotalOffset = 0L
        fallbackDownloadTotalOffset = 0L
        uploadSpeed = 0L
        downloadSpeed = 0L
        uploadTotal = 0L
        downloadTotal = 0L
        Log.i(TAG, "Traffic source -> ${TrafficSource.WAITING_FOR_CORE.name}")
        // 记录连接开始时的流量基准
        val uid = android.os.Process.myUid()
        baseTxBytes = android.net.TrafficStats.getUidTxBytes(uid)
        baseRxBytes = android.net.TrafficStats.getUidRxBytes(uid)
        lastTxBytes = baseTxBytes
        lastRxBytes = baseRxBytes
        lastUpdateTime = System.currentTimeMillis()
        
        trafficMonitorJob = serviceScope.launch {
            while (isActive) {
                delay(1000) // 每秒更新一次
                
                try {
                    val currentTime = System.currentTimeMillis()
                    val singBoxFresh =
                        lastSingBoxTrafficStatusAt > 0L &&
                            (currentTime - lastSingBoxTrafficStatusAt) <= CORE_STATUS_FRESH_MS
                    val waitingForFirstCoreStatus =
                        lastSingBoxTrafficStatusAt == 0L &&
                            (currentTime - trafficMonitorStartedAt) < CORE_STATUS_STARTUP_GRACE_MS
                    val currentTxBytes = android.net.TrafficStats.getUidTxBytes(uid)
                    val currentRxBytes = android.net.TrafficStats.getUidRxBytes(uid)
                    
                    if (currentTxBytes != android.net.TrafficStats.UNSUPPORTED.toLong() &&
                        currentRxBytes != android.net.TrafficStats.UNSUPPORTED.toLong()) {
                        if (singBoxFresh) {
                            // 保持基准更新，避免切回 TrafficStats 时速度突刺
                            lastTxBytes = currentTxBytes
                            lastRxBytes = currentRxBytes
                            lastUpdateTime = currentTime
                            trafficStatsFallbackActive = false
                            continue
                        }
                        if (waitingForFirstCoreStatus) {
                            // 启动阶段只等待核心，不能先发布一帧 UID 流量，否则 UI 会闪现
                            // 本应用自身及本地回环产生的、并不属于 VPN 核心的数据。
                            baseTxBytes = currentTxBytes
                            baseRxBytes = currentRxBytes
                            lastTxBytes = currentTxBytes
                            lastRxBytes = currentRxBytes
                            lastUpdateTime = currentTime
                            continue
                        }

                        if (!trafficStatsFallbackActive) {
                            // 从最后一份核心累计值继续计数，避免用整个 UID 会话值覆盖核心值。
                            baseTxBytes = currentTxBytes
                            baseRxBytes = currentRxBytes
                            lastTxBytes = currentTxBytes
                            lastRxBytes = currentRxBytes
                            lastUpdateTime = currentTime
                            fallbackUploadTotalOffset = uploadTotal
                            fallbackDownloadTotalOffset = downloadTotal
                            uploadSpeed = 0L
                            downloadSpeed = 0L
                            trafficStatsFallbackActive = true
                            updateTrafficSource(TrafficSource.TRAFFIC_STATS, "sing-box status stale")
                            continue
                        }
                        
                        val cm = getSystemService(android.content.Context.CONNECTIVITY_SERVICE) as android.net.ConnectivityManager
                        val activeNetwork = cm.activeNetwork
                        val isConnected = activeNetwork != null
                        
                        val timeDelta = (currentTime - lastUpdateTime) / 1000.0
                        if (timeDelta > 0) {
                            // 计算速度 (bytes per second)
                            val txSpeed = ((currentTxBytes - lastTxBytes) / timeDelta).toLong()
                            val rxSpeed = ((currentRxBytes - lastRxBytes) / timeDelta).toLong()

                            // 避免显示负数，且如果网络断开则强制为0 (避免 Loopback/Retry 流量被计入)
                            if (isConnected) {
                                uploadSpeed = if (txSpeed >= 0) txSpeed else 0
                                downloadSpeed = if (rxSpeed >= 0) rxSpeed else 0

                                // 仅在有网络时计算总流量（避免断网重连产生的无效流量被计入）
                                val txTotal = currentTxBytes - baseTxBytes
                                val rxTotal = currentRxBytes - baseRxBytes
                                 
                                uploadTotal = fallbackUploadTotalOffset + txTotal.coerceAtLeast(0L)
                                downloadTotal = fallbackDownloadTotalOffset + rxTotal.coerceAtLeast(0L)

                                // 仅在有网络时更新基准值
                                lastTxBytes = currentTxBytes
                                lastRxBytes = currentRxBytes
                                lastUpdateTime = currentTime
                            } else {
                                uploadSpeed = 0
                                downloadSpeed = 0
                                // 无网络时：不更新 lastBytes/baseBytes，这样断网期间的"幽灵流量"不会被计入
                                // 同时重置基准到当前值，确保恢复网络后从0开始计算新增流量（可选）
                                // 如果希望恢复网络后继续累加，可以注释掉下面两行
                                // baseTxBytes = currentTxBytes
                                // baseRxBytes = currentRxBytes
                            }

                            // 通知 UI 更新
                            withContext(Dispatchers.Main) {
                                if (!isRunning || isStopping.get()) return@withContext
                                ServiceManager.notifyStateChange()
                                // 同时更新通知栏
                                currentNodeName?.let { updateNotification(it) }
                            }
                        }
                    }
                } catch (e: Exception) {
                    Log.e(TAG, "Error updating traffic stats", e)
                }
            }
        }
        
        Log.d(TAG, "Traffic monitor started in hybrid mode (prefer sing-box status, fallback TrafficStats)")
    }
    
    private fun stopTrafficMonitor() {
        trafficMonitorJob?.cancel()
        trafficMonitorJob = null
        lastSingBoxTrafficStatusAt = 0L
        trafficMonitorStartedAt = 0L
        trafficStatsFallbackActive = false
        fallbackUploadTotalOffset = 0L
        fallbackDownloadTotalOffset = 0L
        currentTrafficSource = TrafficSource.WAITING_FOR_CORE
        Log.d(TAG, "Traffic monitor stopped")
    }

    private fun handleSingBoxTrafficStatus(message: io.nekohasekai.libbox.StatusMessage) {
        try {
            if (!isRunning || isStopping.get() || !message.trafficAvailable) return

            lastSingBoxTrafficStatusAt = System.currentTimeMillis()
            trafficStatsFallbackActive = false
            updateTrafficSource(TrafficSource.SING_BOX_STATUS, "writeStatus")

            uploadSpeed = message.uplink.coerceAtLeast(0L)
            downloadSpeed = message.downlink.coerceAtLeast(0L)
            uploadTotal = message.uplinkTotal.coerceAtLeast(0L)
            downloadTotal = message.downlinkTotal.coerceAtLeast(0L)

            serviceScope.launch(Dispatchers.Main) {
                if (!isRunning || isStopping.get()) return@launch
                ServiceManager.notifyStateChange()
                currentNodeName?.let { updateNotification(it) }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Failed to parse sing-box status traffic, fallback TrafficStats: ${e.message}")
        }
    }

    private fun updateTrafficSource(source: TrafficSource, reason: String) {
        if (currentTrafficSource == source) return
        currentTrafficSource = source
        Log.i(TAG, "Traffic source -> ${source.name} ($reason)")
        RuntimeLog.info(TAG, "Traffic statistics source changed: source=${source.name}, reason=$reason")
    }

    private fun logConfigForDebug(config: String) {
        // 避免日志过长，只打印前1000字符
        if (config.length > 1000) {
             Log.d(TAG, "Config content (truncated): ${config.substring(0, 1000)}...")
        } else {
             Log.d(TAG, "Config content: $config")
        }
    }
    
    private fun deleteLegacyConfigFile() {
        try {
            val configFile = File(File(filesDir, "sing-box"), "config.json")
            if (configFile.exists() && !configFile.delete()) {
                Log.w(TAG, "Failed to delete legacy config file: ${configFile.absolutePath}")
            }
        } catch (e: Exception) {
            Log.w(TAG, "Error deleting legacy config file", e)
        }
    }

    private suspend fun loadNodesForVpnStart(
        nodeDao: NodeDao,
        settingsRepo: SettingsRepository,
        requestedNode: Node?,
        rawLink: String
    ): List<Node> {
        val categoryNodes = loadNodesForCurrentCategory(nodeDao, settingsRepo)
        if (requestedNode != null && categoryNodes.any { it.id == requestedNode.id }) {
            return categoryNodes
        }
        if (requestedNode == null && (rawLink.isBlank() || categoryNodes.any { it.getRawLinkPlain() == rawLink })) {
            return categoryNodes
        }

        val selectedNode = requestedNode ?: nodeDao.getAllNodes().first().firstOrNull { it.getRawLinkPlain() == rawLink }
            ?: return categoryNodes
        Log.d(TAG, "Selected node is outside current category, using source=${selectedNode.source}")
        return if (selectedNode.source == NodeSource.FAVORITE) {
            nodeDao.getFavoriteNodes().first()
        } else {
            selectedNode.subscriptionGroupId?.let { nodeDao.getSubscriptionNodes(it).first() }
                ?: listOf(selectedNode)
        }
    }

    private suspend fun loadNodesForCurrentCategory(
        nodeDao: NodeDao,
        settingsRepo: SettingsRepository
    ): List<Node> {
        val groupId = settingsRepo.selectedNodeGroupId.first()
        return if (groupId == FAVORITES_NODE_GROUP_ID) {
            nodeDao.getFavoriteNodes().first()
        } else {
            nodeDao.getSubscriptionNodes(groupId).first()
        }
    }

    private fun setupLibboxForConfigCheck() {
        val workDir = File(filesDir, "sing-box")
        if (!workDir.exists()) workDir.mkdirs()
        val options = io.nekohasekai.libbox.SetupOptions().apply {
            basePath = workDir.absolutePath
            workingPath = workDir.absolutePath
            tempPath = cacheDir.absolutePath
        }
        Libbox.setup(options)
    }

    private suspend fun filterCoreCompatibleNodes(nodes: List<Node>, uploadMbps: Int, downloadMbps: Int): List<Node> {
        // 只做结构校验：原生 checkConfig 遇到个别节点会直接 abort 进程，
        // 真正不兼容的节点交给 startOrReloadService 报错后由 NodeStartupIsolation 剔除。
        val candidates = nodes.filter { it.autoTestStatus != "CORE_CRASH" }
        val result = NodeCompatibility.filterStructure(candidates, uploadMbps, downloadMbps)
        result.rejected.forEach { recordIncompatibleNode(it) }
        RuntimeLog.info(TAG, "结构校验完成：可用 ${result.nodes.size}/${nodes.size}")
        return result.nodes
    }

    /** 记录“即将用某个节点启动核心”；若进程被核心 abort，下次启动可据此禁用该节点。 */
    private fun markPendingStartNode(nodeId: String) {
        // 必须同步落盘：核心 abort 时进程会立即退出，apply() 的异步写入可能丢失
        runCatching { startGuardPrefs.edit().putString(KEY_PENDING_START_NODE, nodeId).commit() }
    }

    private fun clearPendingStartNode() {
        runCatching { startGuardPrefs.edit().remove(KEY_PENDING_START_NODE).apply() }
    }

    /** 上一次启动没有走到成功回调就退出了，说明该节点会让核心崩溃，标记并跳过。 */
    private suspend fun disableNodeFromCrashedStart() {
        val pending = runCatching { startGuardPrefs.getString(KEY_PENDING_START_NODE, null) }.getOrNull()
            ?: return
        clearPendingStartNode()
        runCatching {
            val dao = AppDatabase.getInstance(application).nodeDao()
            dao.updateLatency(pending, -1, false, System.currentTimeMillis())
            dao.updateAutoTestStatus(pending, false, "CORE_CRASH", System.currentTimeMillis())
        }
        RuntimeLog.warn(TAG, "上次连接异常退出，已自动禁用节点 $pending")
    }

    private suspend fun recordIncompatibleNode(rejection: RejectedNode) {
        val dao = org.example.fireflyvpn.data.local.AppDatabase.getInstance(application).nodeDao()
        dao.updateLatency(rejection.node.id, -1, false, System.currentTimeMillis())
        dao.updateAutoTestStatus(rejection.node.id, false, "CONFIG_FAILED", System.currentTimeMillis())
        RuntimeLog.warn(TAG, "Skipped incompatible node id=${rejection.node.id}: ${rejection.reason}")
    }

    private suspend fun startWithNodeIsolation(
        nodes: List<Node>,
        selectedNodeId: String?,
        nodeName: String,
        internalSocksPort: Int,
        restoreSelection: Boolean = false,
        generation: Long,
        ipv6Mode: org.example.fireflyvpn.data.model.IPv6RoutingMode,
        buildConfig: (List<Node>) -> String
    ) {
        val rejected = mutableListOf<RejectedNode>()
        try {
            val startedNodes = NodeStartupIsolation.start(nodes, selectedNodeId, buildConfig,
                start = { config ->
                    deleteLegacyConfigFile()
                    initializeLibbox(config, ipv6Mode)
                },
                cleanup = { cleanupResources() },
                onRejected = { rejected += it })
            if (!isLifecycleCurrent(generation)) {
                // 原生初始化期间用户已停止/改连：核心刚起来也必须立即拆掉，
                // 绝不发布 CONNECTED 复活。抛 Cancellation 让上层静默收尾，
                // 排队中的 stop/新启动随后持锁完成清理或启动。
                Log.d(TAG, "Core started for superseded generation, tearing down (gen=$generation)")
                cleanupResources()
                throw CancellationException("VPN start superseded")
            }
            if (selectedNodeId != null) {
                val settings = SettingsRepository(application)
                try {
                    settings.setLastConnectedVpnNodeId(selectedNodeId)
                    if (restoreSelection) settings.setSelectedNodeId(selectedNodeId)
                } catch (e: IOException) {
                    RuntimeLog.warn(TAG, "Could not save VPN node selection", e)
                }
            }
            // 发布在主线程与 stopVpn 的代次递增串行化：要么先发布后被停止
            // 正常拆掉，要么发现已过期而根本不发布，不存在中间复活窗口。
            val published = withContext(Dispatchers.Main) {
                if (!isLifecycleCurrent(generation)) {
                    false
                } else {
                    currentInternalSocksPort = internalSocksPort
                    currentNodeName = startedNodes.firstOrNull()?.name ?: nodeName
                    currentNodeId = selectedNodeId
                    currentUsageSessionId = usageReporter.newSessionId()
                    isRunning = true
                    clearPendingStartNode()
                    ServiceManager.notifyConnected(startedNodes.firstOrNull())
                    true
                }
            }
            if (!published) {
                Log.d(TAG, "Publish aborted for superseded generation (gen=$generation)")
                cleanupResources()
                throw CancellationException("VPN start superseded")
            }
            usageReporter.flushAsync()
            val dao = org.example.fireflyvpn.data.local.AppDatabase.getInstance(application).nodeDao()
            startedNodes.forEach { dao.clearConfigFailure(it.id) }
            if (rejected.isNotEmpty()) {
                withContext(Dispatchers.Main) {
                    ServiceManager.notifyMessage("已跳过 ${rejected.size} 个启动不兼容的节点")
                }
            }
        } finally {
            withContext(NonCancellable + Dispatchers.IO) {
                // 正常失败（Java 异常）会走到这里，说明进程没崩，清掉崩溃标记；
                // 只有原生 abort 时才会残留标记，供下次启动禁用该节点。
                clearPendingStartNode()
                rejected.forEach { recordIncompatibleNode(it) }
            }
        }
    }

    private fun stopVpn() {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            serviceScope.launch(Dispatchers.Main) { stopVpn() }
            return
        }
        val stopStartTime = System.currentTimeMillis()
        Log.d(TAG, "Stopping VPN - start")
        RuntimeLog.info(TAG, "VPN stop requested")

        if (!isStopping.compareAndSet(false, true)) {
            Log.d(TAG, "Stopping VPN skipped: stop already in progress")
            return
        }
        val stopStartId = lastStartId
        // 代次递增 + 取消排队中的启动/重启：停止后旧操作不得复活，
        // 排队启动不得在停止后把旧节点短暂连上。正在原生初始化的操作
        // 取消不掉，但会在发布前发现代次过期并自行拆掉核心。
        val stopGeneration: Long
        val pendingStart: Job?
        val pendingRestart: Job?
        synchronized(lifecycleLock) {
            stopGeneration = lifecycleGeneration.incrementAndGet()
            // 只 join 代次更旧的启动/重启：更新的启动正在 join 本次
            // 停止（previousStop），反向再 join 它必然死锁。更新的
            // 操作照样取消，它会在发布前发现代次过期自行拆核心，
            // 本次清理靠 lifecycleMutex 与它串行，不并发进核心。
            pendingStart = startJob?.takeIf { startJobGeneration < stopGeneration }
            pendingRestart = restartJob?.takeIf { restartJobGeneration < stopGeneration }
            if (startJob != null && pendingStart == null) {
                Log.w(TAG, "Stop cancels newer start without joining (stopGen=$stopGeneration, startGen=$startJobGeneration)")
            }
            if (restartJob != null && pendingRestart == null) {
                Log.w(TAG, "Stop cancels newer restart without joining (stopGen=$stopGeneration, restartGen=$restartJobGeneration)")
            }
            startJob?.cancel()
            restartJob?.cancel()
        }
        notificationUpdatesEnabled = false

        // TUN 必须是关闭请求到达后的第一个阻塞操作。命令客户端或网络监控的
        // JNI 调用都不能排在它前面，否则它们一旦卡住，系统 VPN 图标也会一直保留。
        val hadTun = try {
            platformInterface?.closeTun() == true
        } catch (e: Exception) {
            Log.e(TAG, "Error closing TUN immediately", e)
            false
        }
        Log.d(TAG, "TUN closed in ${System.currentTimeMillis() - stopStartTime}ms")

        if (hadTun) {
            forceDeactivateVpnInterface()
        }

        // 停止状态采集。活动连接必须在核心仍存活时由清理协程按顺序关闭，
        // 不能另起协程，否则 onDestroy() 取消 serviceScope 后关闭请求会丢失。
        stopTrafficMonitor()

        try {
            platformInterface?.prepareForVpnShutdown()
            Log.d(TAG, "Underlying network detached in ${System.currentTimeMillis() - stopStartTime}ms")
        } catch (e: Exception) {
            Log.e(TAG, "Error detaching underlying network", e)
        }

        // 立即停止前台服务（在主线程同步执行，不等待协程）
        // 这可能有助于加快 VPN 图标消失，因为系统可以更早地开始清理
        removeVpnNotification()
        Log.d(TAG, "Foreground stopped in ${System.currentTimeMillis() - stopStartTime}ms")

        val job = serviceScope.launch {
            // 等被取消的启动/重启真正退出后，持生命周期锁串行清理；
            // 期间新启动只能排队等锁，不会与清理并发进出核心。
            withContext(NonCancellable) {
                pendingStart?.join()
                pendingRestart?.join()
            }
            lifecycleMutex.withLock {
                stopVpnInternal(stopStartId)
            }
        }
        synchronized(lifecycleLock) {
            stopJob = job
            stopJobGeneration = stopGeneration
        }
    }
    
    private fun restartVpn() {
        // 连点合并：已有重启排队/执行时直接忽略后续请求，绝不并发重启。
        // 重启不递增代次（它延续当前连接意图），但捕获当前代次：期间用户
        // 停止或改连其他节点会递增代次并取消本任务，重启不得在 stop 后复活。
        val generation: Long
        val previousStart: Job?
        val previousStop: Job?
        synchronized(lifecycleLock) {
            if (isStopping.get()) {
                Log.d(TAG, "Restart ignored: VPN is stopping")
                return
            }
            if (restartJob?.isActive == true || !restartInProgress.compareAndSet(false, true)) {
                Log.d(TAG, "Restart ignored: already in progress")
                return
            }
            generation = lifecycleGeneration.get()
            previousStart = startJob?.takeIf { it.isActive }
            previousStop = stopJob?.takeIf { it.isActive }
        }
        Log.d(TAG, "Restarting VPN")
        RuntimeLog.info(TAG, "VPN restart requested")

        val job = serviceScope.launch {
            var lifecycleLocked = false
            try {
                // 串行队列：等排在前面的启动/停止完成，再持生命周期锁执行。
                withContext(NonCancellable) {
                    previousStart?.join()
                    previousStop?.join()
                }
                ensureActive()
                lifecycleMutex.lock()
                lifecycleLocked = true
                if (!isLifecycleCurrent(generation)) {
                    Log.d(TAG, "Restart superseded before execution, aborting (gen=$generation)")
                    return@launch
                }
                // 持锁后才保存当前配置，避免排队期间节点已变还重启旧节点
                val savedNodeName = currentNodeName
                val activeNode = ServiceManager.currentNode.value
                withContext(Dispatchers.Main) { ServiceManager.notifyConnecting(activeNode) }

                // 立即关闭 TUN，确保状态栏 VPN 图标尽快消失
                try {
                    platformInterface?.closeTun()
                } catch (e: Exception) {
                    Log.e(TAG, "Error closing TUN immediately", e)
                }

                // 停止当前连接
                stopVpnInternal()

                // 短暂延迟确保资源完全释放
                delay(500)

                // 重新启动（使用当前节点）
                if (savedNodeName != null) {
                    // 通知 UI 更新
                    withContext(Dispatchers.Main) {
                        updateNotification(savedNodeName)
                    }

                    // 获取节点信息并重新连接
                    val nodeDao = AppDatabase.getInstance(application).nodeDao()
                    val settingsRepo = SettingsRepository(application)
                    val rawNodes = try {
                        val latestNode = activeNode?.let { nodeDao.getNodeById(it.id) }
                        if (activeNode == null) {
                            loadNodesForCurrentCategory(nodeDao, settingsRepo)
                        } else if (latestNode != null) {
                            loadNodesForVpnStart(nodeDao, settingsRepo, latestNode, latestNode.getRawLinkPlain())
                        } else {
                            emptyList()
                        }
                    } catch (e: Exception) {
                        emptyList<Node>()
                    }
                
                    if (rawNodes.isNotEmpty()) {
                        // 读取代理模式
                        val proxyMode = try {
                            settingsRepo.proxyMode.first()
                        } catch (e: Exception) {
                            ProxyMode.SMART
                        }

                        // 读取绕过局域网设置
                        val bypassLan = try {
                            settingsRepo.bypassLan.first()
                        } catch (e: Exception) {
                            true
                        }

                        // 读取 IPv6 路由模式
                        val ipv6Mode = try {
                            settingsRepo.ipv6RoutingMode.first()
                        } catch (e: Exception) {
                            org.example.fireflyvpn.data.model.IPv6RoutingMode.DISABLED
                        }
                        val vpnMtu = try {
                            settingsRepo.vpnMtu.first()
                        } catch (e: Exception) {
                            AppConfig.VPN_MTU
                        }
                        val tunStackMode = try {
                            settingsRepo.tunStackMode.first()
                        } catch (e: Exception) {
                            TunStackMode.GVISOR
                        }
                        val ruleOptions = try {
                            settingsRepo.ruleRoutingOptions.first()
                        } catch (e: Exception) {
                            RuleRoutingOptions()
                        }
                        val hysteria2UploadMbps = try {
                            settingsRepo.hysteria2UploadMbps.first()
                        } catch (e: Exception) {
                            AppConfig.HYSTERIA2_DEFAULT_BANDWIDTH_MBPS
                        }
                        val hysteria2DownloadMbps = try {
                            settingsRepo.hysteria2DownloadMbps.first()
                        } catch (e: Exception) {
                            AppConfig.HYSTERIA2_DEFAULT_BANDWIDTH_MBPS
                        }
                        val lanProxy = readLanProxyConfig(settingsRepo, keepConfiguredPort = true)
                        val internalSocksPort = pickFreeInternalSocksPort(lanProxy)

                        // 获取选中的节点
                        val selectedNodeId = activeNode?.id ?: try {
                            settingsRepo.selectedNodeId.first()?.takeIf { selectedId ->
                                rawNodes.any { it.id == selectedId }
                            }
                        } catch (e: Exception) {
                            null
                        }

                        // 确保规则集文件存在
                        setupLibboxForConfigCheck()
                        val allNodes = filterCoreCompatibleNodes(rawNodes, hysteria2UploadMbps, hysteria2DownloadMbps)
                        if (allNodes.isEmpty()) {
                            Log.e(TAG, "No core compatible nodes available during restart")
                            RuntimeLog.error(TAG, "VPN restart failed: no core compatible nodes available")
                            if (isLifecycleCurrent(generation)) {
                                withContext(Dispatchers.Main) {
                                    ServiceManager.notifyError("\u5f53\u524d\u8282\u70b9\u5217\u8868\u6ca1\u6709\u6838\u5fc3\u652f\u6301\u7684\u8282\u70b9")
                                }
                                stopVpn()
                            }
                            return@launch
                        }
                        if (selectedNodeId != null && allNodes.none { it.id == selectedNodeId }) {
                            Log.e(TAG, "Selected node is not core compatible during restart: $selectedNodeId")
                            RuntimeLog.error(TAG, "VPN restart failed: selected node is not core compatible")
                            if (isLifecycleCurrent(generation)) {
                                withContext(Dispatchers.Main) {
                                    ServiceManager.notifyError("\u6240\u9009\u8282\u70b9\u914d\u7f6e\u4e0d\u88ab\u6838\u5fc3\u652f\u6301")
                                }
                                stopVpn()
                            }
                            return@launch
                        }

                        RuleManager.ensureRuleSets(application)

                        if (!isLifecycleCurrent(generation)) {
                            Log.d(TAG, "Restart superseded before core init, aborting (gen=$generation)")
                            return@launch
                        }
                        val restartNode = allNodes.firstOrNull { it.id == selectedNodeId } ?: allNodes.first()
                        markPendingStartNode(restartNode.id)
                        startWithNodeIsolation(
                            listOf(restartNode), restartNode.id, savedNodeName, internalSocksPort,
                            generation = generation, ipv6Mode = ipv6Mode
                        ) { candidates ->
                            configGenerator.generateConfig(
                                candidates,
                                restartNode.id,
                                proxyMode,
                                bypassLan,
                                ipv6Mode,
                                vpnMtu,
                                lanProxy,
                                internalSocksPort,
                                hysteria2UploadMbps,
                                hysteria2DownloadMbps,
                                tunStackMode,
                                ruleOptions
                            )
                        }
                    }
                }
                if (!isRunning && isLifecycleCurrent(generation)) stopVpn()
            } catch (error: CancellationException) {
                Log.d(TAG, "Restart cancelled/superseded (gen=$generation, current=${lifecycleGeneration.get()}, stopping=${isStopping.get()})")
                throw error
            } catch (error: Exception) {
                if (!isLifecycleCurrent(generation)) {
                    Log.w(TAG, "Superseded restart failed, ignoring (gen=$generation)", error)
                } else {
                    RuntimeLog.error(TAG, "VPN restart failed", error)
                    withContext(Dispatchers.Main) { ServiceManager.notifyError("VPN重启失败: ${error.message}") }
                    stopVpn()
                }
            } finally {
                if (lifecycleLocked) lifecycleMutex.unlock()
                restartInProgress.set(false)
            }
        }
        synchronized(lifecycleLock) {
            if (restartJob?.isActive != true) {
                restartJob = job
                restartJobGeneration = generation
            }
        }
    }

    /**
     * libbox 会复制 Android 返回的 TUN fd。部分旧核心/gVisor 连接关闭后仍可能短暂
     * 持有该副本，使 Android 继续认为旧 VPN 接口处于活动状态。建立一个无路由的
     * 临时接口会让系统立即停用旧接口；随后马上关闭临时 fd，完成确定性的 teardown。
     */
    private fun forceDeactivateVpnInterface() {
        val startedAt = System.currentTimeMillis()
        try {
            val teardownTun = Builder()
                .setSession(getString(R.string.app_name))
                .addAddress("10.255.255.1", 32)
                .establish()

            if (teardownTun == null) {
                Log.w(TAG, "Temporary teardown TUN was not established")
                return
            }
            teardownTun.close()
            Log.d(
                TAG,
                "VPN interface force-deactivated in ${System.currentTimeMillis() - startedAt}ms"
            )
        } catch (e: Exception) {
            // 系统撤销 VPN 授权或并发切换其他 VPN 时 establish() 允许失败；
            // 原有的核心关闭流程仍会继续执行。
            Log.w(TAG, "Failed to force-deactivate VPN interface", e)
        }
    }

    private fun pickFreeInternalSocksPort(lanProxy: LanProxyConfig): Int {
        repeat(20) {
            val port = ServerSocket(0).use { it.localPort }
            val conflictsWithLanProxy = lanProxy.enabled &&
                (port == lanProxy.port || port == lanProxy.socksPort)
            if (!conflictsWithLanProxy) {
                return port
            }
        }
        throw IllegalStateException("无法分配内部测速代理端口")
    }

    private suspend fun readLanProxyConfig(
        settingsRepo: SettingsRepository,
        keepConfiguredPort: Boolean = false
    ): LanProxyConfig {
        val enabled = runCatching { settingsRepo.lanProxyEnabled.first() }.getOrDefault(false)
        if (!enabled) {
            currentLanProxyHttpPort = null
            currentLanProxySocksPort = null
            return LanProxyConfig()
        }

        val configuredPort = runCatching { settingsRepo.lanProxyPort.first() }
            .getOrDefault(AppConfig.LAN_PROXY_DEFAULT_PORT)
            .coerceIn(AppConfig.LAN_PROXY_MIN_PORT, AppConfig.LAN_PROXY_MAX_PORT)
        val autoPort = runCatching { settingsRepo.lanProxyAutoPort.first() }.getOrDefault(true)
        val configuredSocksPort = lanProxySocksPortFor(configuredPort)
        val keepExistingPorts = keepConfiguredPort &&
            currentLanProxyHttpPort == configuredPort &&
            currentLanProxySocksPort == configuredSocksPort
        val actualPort = if (autoPort && !keepExistingPorts && !canBindLanProxyPorts(configuredPort)) {
            findAvailableLanProxyPort(configuredPort)
        } else {
            configuredPort
        }
        if (autoPort && actualPort != configuredPort) {
            runCatching { settingsRepo.setLanProxyPort(actualPort) }
        }
        val socksPort = lanProxySocksPortFor(actualPort)
        currentLanProxyHttpPort = actualPort
        currentLanProxySocksPort = socksPort

        return LanProxyConfig(
            enabled = true,
            port = actualPort,
            socksPort = socksPort,
            // 鉴权强制开启；密码经 ensure 生成/迁移为强随机并加密存储。
            authEnabled = true,
            username = runCatching { settingsRepo.lanProxyUsername.first() }.getOrDefault("firefly"),
            password = settingsRepo.ensureLanProxyPassword()
        )
    }

    private fun findAvailableLanProxyPort(startPort: Int): Int {
        val start = startPort.coerceIn(AppConfig.LAN_PROXY_MIN_PORT, AppConfig.LAN_PROXY_MAX_PORT)
        for (port in start..AppConfig.LAN_PROXY_MAX_PORT) {
            if (canBindLanProxyPorts(port)) return port
        }
        for (port in AppConfig.LAN_PROXY_MIN_PORT until start) {
            if (canBindLanProxyPorts(port)) return port
        }
        return start
    }

    private fun canBindLanProxyPorts(httpPort: Int): Boolean {
        val socksPort = lanProxySocksPortFor(httpPort)
        return httpPort != socksPort && canBindPort(httpPort) && canBindPort(socksPort)
    }

    private fun lanProxySocksPortFor(httpPort: Int): Int {
        return if (httpPort < AppConfig.LAN_PROXY_MAX_PORT) {
            httpPort + 1
        } else {
            AppConfig.LAN_PROXY_MIN_PORT
        }
    }

    private fun canBindPort(port: Int): Boolean {
        return runCatching {
            ServerSocket().use { socket ->
                socket.reuseAddress = false
                socket.bind(InetSocketAddress("0.0.0.0", port))
            }
        }.isSuccess
    }
    
    private fun cleanupResources() {
        try {
            currentInternalSocksPort = null
            // 先原子摘除资源引用，onDestroy 或重复回调只能看到 null，不会并发执行
            // 第二次核心关闭。平台和核心的实际关闭仍在锁外进行，避免长时间持锁。
            val resources = synchronized(resourceLock) {
                commandClientJob?.cancel()
                commandClientJob = null
                val captured = Triple(platformInterface, commandServer, commandClient)
                platformInterface = null
                commandServer = null
                commandClient = null
                captured
            }
            val pi = resources.first
            val server = resources.second
            val client = resources.third

            // 0. 最优先关闭 TUN 接口，确保系统状态栏 VPN 图标立即消失
            try {
                pi?.closeTun()
            } catch (e: Exception) {
                Log.e(TAG, "Error closing TUN", e)
            }
            
            // 1. 停止流量监控
            stopTrafficMonitor()

            // 2. 停止 Network Monitor
            pi?.prepareForVpnShutdown()

            // 3. 核心仍存活时先同步关闭活动连接。特别是分应用代理中的浏览器
            // 长连接，否则异步关闭请求可能被 onDestroy() 取消，gVisor 会继续
            // 持有 libbox 复制的 TUN fd，导致系统 VPN 图标延迟消失。
            val connectionsShutdownStartedAt = System.currentTimeMillis()
            try {
                client?.closeConnections()
            } catch (e: Exception) {
                Log.d(TAG, "Active connection close failed during shutdown", e)
            } finally {
                Log.d(
                    TAG,
                    "Active connections closed in ${System.currentTimeMillis() - connectionsShutdownStartedAt}ms"
                )
            }

            // 4. 关闭 sing-box 服务，释放核心复制的 TUN fd
            val coreShutdownStartedAt = System.currentTimeMillis()
            try {
                server?.closeService()
            } catch (e: Exception) {
                Log.e(TAG, "Error closing service", e)
            } finally {
                val elapsed = System.currentTimeMillis() - coreShutdownStartedAt
                Log.d(TAG, "sing-box service closed in ${elapsed}ms")
                if (elapsed >= SLOW_CORE_SHUTDOWN_MS) {
                    RuntimeLog.warn(TAG, "Slow sing-box shutdown: ${elapsed}ms")
                }
            }

            // 5. 服务端关闭后再断开命令通道，避免 closeConnections 与
            // closeService 并发竞争同一个 CommandServer。
            try {
                client?.disconnect()
            } catch (e: Exception) {
                Log.d(TAG, "Command client disconnect failed", e)
            }
            try {
                server?.close()
            } catch (e: Exception) {
                Log.e(TAG, "Error closing commandServer", e)
            }
            deleteLegacyConfigFile()
            
            Log.d(TAG, "Resources cleaned up")
        } catch (e: Exception) {
            Log.e(TAG, "Error cleaning up resources", e)
        }
    }
    
    private suspend fun stopVpnInternal(stopStartId: Int? = null) {
        var stopFailure: Throwable? = null
        try {
            runCatching { finishUsageSession() }
                .onFailure { Log.w(TAG, "Failed to finish usage session during VPN shutdown", it) }
            // 切换到 IO 线程执行清理，避免主线程卡顿（如果 cleanup 耗时）
            // 但对于 onDestroy，我们必须同步清理
            withContext(Dispatchers.IO) {
                cleanupResources()
            }

        } catch (e: Exception) {
            stopFailure = e
            Log.e(TAG, "Error stopping VPN", e)
            RuntimeLog.error(TAG, "Error stopping VPN", e)
        } finally {
            // 即使某个原生清理调用抛出异常，也必须结束 DISCONNECTING 状态。
            withContext(NonCancellable + Dispatchers.Main) {
                isRunning = false
                if (isStopping.get()) removeVpnNotification()
                isStopping.set(false)
                currentNodeName = null
                currentNodeId = null
                uploadSpeed = 0L
                downloadSpeed = 0L
                uploadTotal = 0L
                downloadTotal = 0L

                if (stopStartId != null) {
                    // 新启动可能已在等待清理完成，只结束本次停止对应的请求。
                    val startIdToStop = if (startJob?.isActive == true) stopStartId else lastStartId
                    stopSelfResult(startIdToStop)
                }
                // 通知UI更新
                ServiceManager.notifyStateChange()
            }
        }

        if (stopFailure == null) {
            Log.d(TAG, "VPN stopped")
            RuntimeLog.info(TAG, "VPN stopped")
        }
    }
    
    override fun onRevoke() {
        Log.d(TAG, "VPN revoked by system")
        ServiceManager.notifyDisconnecting()
        stopVpn()
    }
    
    override fun onDestroy() {
        Log.d(TAG, "onDestroy")
        removeVpnNotification()
        finishUsageSession()
        // 作废一切排队/执行中的生命周期操作，防止销毁后发布 CONNECTED 复活
        synchronized(lifecycleLock) { lifecycleGeneration.incrementAndGet() }
        // 立即取消所有协程
        serviceScope.cancel()

        // 确保资源被清理（特别是 TUN 接口）
        // 即使 stopVpnInternal 正在运行，这里再次调用也是安全的（已做空判断）
        cleanupResources()

        // 更新状态
        isRunning = false
        isStopping.set(false)
        if (instance == this) {
            instance = null
        }

        // 通知 UI (防止 UI 停留在已连接状态)
        // 注意：onDestroy 后 ServiceManager可能无法立即通知到已销毁的 Activity，但 StateFlow 会更新
        ServiceManager.notifyStateChange(preserveConnecting = false)
        
        super.onDestroy()
    }

    private fun finishUsageSession() {
        val sessionId = currentUsageSessionId ?: return
        currentUsageSessionId = null
        usageReporter.enqueueAndFlush(sessionId, uploadTotal, downloadTotal)
    }
    
    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                AppConfig.NOTIFICATION_CHANNEL_ID,
                getString(R.string.vpn_notification_channel),
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "VPN服务通知"
                setShowBadge(false)
            }
            
            val notificationManager = getSystemService(NotificationManager::class.java)
            notificationManager.createNotificationChannel(channel)
        }
    }
    
    private fun createNotification(nodeName: String): Notification {
        return buildNotification(nodeName, uploadSpeed, downloadSpeed)
    }

    private fun startForegroundNotification(nodeName: String) = synchronized(notificationLock) {
        startForeground(AppConfig.NOTIFICATION_ID, createNotification(nodeName))
        notificationUpdatesEnabled = true
    }

    private fun removeVpnNotification() = synchronized(notificationLock) {
        // 与通知更新使用同一把锁，防止排队的流量回调在移除后重新发布通知。
        notificationUpdatesEnabled = false
        try {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } catch (e: Exception) {
            Log.w(TAG, "Failed to stop foreground notification", e)
        }
        try {
            getSystemService(NotificationManager::class.java).cancel(AppConfig.NOTIFICATION_ID)
        } catch (e: Exception) {
            Log.w(TAG, "Failed to cancel VPN notification", e)
        }
    }
    
    private fun buildNotification(nodeName: String, upSpeed: Long, downSpeed: Long): Notification {
        val pendingIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        
        val stopIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, BoxVpnService::class.java).apply {
                action = ACTION_STOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        
        val restartIntent = PendingIntent.getService(
            this,
            2,
            Intent(this, BoxVpnService::class.java).apply {
                action = ACTION_RESTART
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        // 格式化速度显示
        val upSpeedStr = ServiceManager.formatSpeed(upSpeed)
        val downSpeedStr = ServiceManager.formatSpeed(downSpeed)

        // 构建通知内容 - 默认显示速度，展开显示总流量
        val contentText = "上传 $upSpeedStr  下载 $downSpeedStr"
        
        return NotificationCompat.Builder(this, AppConfig.NOTIFICATION_CHANNEL_ID)
            .setContentTitle(nodeName)
            .setContentText(contentText)
            .setStyle(NotificationCompat.BigTextStyle()
                .bigText("上传 $upSpeedStr   累计 ${ServiceManager.formatTraffic(uploadTotal)}\n下载 $downSpeedStr   累计 ${ServiceManager.formatTraffic(downloadTotal)}"))
            .setSmallIcon(R.drawable.ic_vpn_key)
            .setContentIntent(pendingIntent)
            .apply {
                if (!isManagedBySystem()) addAction(R.drawable.ic_vpn_key, "断开连接", stopIntent)
            }
            .addAction(R.drawable.ic_vpn_key, "重置连接", restartIntent)
            .setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setOnlyAlertOnce(true) // 更新时不发出声音
            .build()
    }
    
    /**
     * 更新通知内容（带宽信息）
     */
    private fun updateNotification(nodeName: String) = synchronized(notificationLock) {
        if (!notificationUpdatesEnabled || !isRunning || isStopping.get()) return@synchronized
        
        val notification = buildNotification(nodeName, uploadSpeed, downloadSpeed)
        val notificationManager = getSystemService(NotificationManager::class.java)
        notificationManager.notify(AppConfig.NOTIFICATION_ID, notification)
    }
    
    /**
     * 提供给 BoxPlatformInterface 调用的 VPN Builder
     */
    fun createVpnBuilder(): Builder {
        return Builder()
    }
}
