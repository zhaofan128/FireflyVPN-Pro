package org.example.fireflyvpn.service

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.VpnService
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.example.fireflyvpn.data.model.Node
import org.example.fireflyvpn.data.model.ProxyMode
import org.example.fireflyvpn.data.model.VpnState

/**
 * VPN服务管理器 - 单例
 */
object ServiceManager {

    private const val TAG = "ServiceManager"
    /** CONNECTING 超过此时长仍无结果，判定启动丢失并回滚状态，避免 UI 永久卡住。 */
    private const val CONNECTING_TIMEOUT_MS = 45_000L
    private const val DISCONNECTING_TIMEOUT_MS = 15_000L

    private val watchdogScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var stateWatchdogJob: Job? = null
    private var stateWatchdogGeneration = 0L

    private val _vpnState = MutableStateFlow(VpnState.DISCONNECTED)
    val vpnState: StateFlow<VpnState> = _vpnState.asStateFlow()
    
    private val _currentNode = MutableStateFlow<Node?>(null)
    val currentNode: StateFlow<Node?> = _currentNode.asStateFlow()
    
    private val _errorMessage = MutableStateFlow<String?>(null)
    val errorMessage: StateFlow<String?> = _errorMessage.asStateFlow()
    
    // 流量统计
    private val _uploadSpeed = MutableStateFlow(0L)
    val uploadSpeed: StateFlow<Long> = _uploadSpeed.asStateFlow()
    
    private val _downloadSpeed = MutableStateFlow(0L)
    val downloadSpeed: StateFlow<Long> = _downloadSpeed.asStateFlow()
    
    private val _uploadTotal = MutableStateFlow(0L)
    val uploadTotal: StateFlow<Long> = _uploadTotal.asStateFlow()
    
    private val _downloadTotal = MutableStateFlow(0L)
    val downloadTotal: StateFlow<Long> = _downloadTotal.asStateFlow()
    
    // 服务运行状态
    private val _isServiceRunning = MutableStateFlow(false)
    val isServiceRunning: StateFlow<Boolean> = _isServiceRunning.asStateFlow()
    
    // 移动网络提醒
    private val _cellularWarning = MutableStateFlow<String?>(null)
    val cellularWarning: StateFlow<String?> = _cellularWarning.asStateFlow()
    
    const val VPN_PERMISSION_REQUEST_CODE = 1001
    
    /**
     * 准备VPN权限
     * @return 若需请求权限，则为 true；若已就绪，则为 false
     */
    fun prepareVpn(activity: Activity): Boolean {
        val intent = VpnService.prepare(activity)
        return if (intent != null) {
            activity.startActivityForResult(intent, VPN_PERMISSION_REQUEST_CODE)
            true
        } else {
            false
        }
    }
    
    /**
     * 启动VPN连接
     */
    fun startVpn(context: Context, node: Node, proxyMode: ProxyMode) {
        val previousState = _vpnState.value
        val previousNode = _currentNode.value
        notifyConnecting(node)
        try {
            val intent = Intent(context, BoxVpnService::class.java).apply {
                action = BoxVpnService.ACTION_START
                putExtra(BoxVpnService.EXTRA_NODE_ID, node.id)
                putExtra(BoxVpnService.EXTRA_NODE_NAME, node.name)
                putExtra(BoxVpnService.EXTRA_PROXY_MODE, proxyMode.name)
            }

            // 使用 startForegroundService 启动前台服务
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        } catch (e: Exception) {
            // 启动请求本身失败（如后台启动限制）时回滚状态，绝不能卡在 CONNECTING：
            // 旧连接还在就恢复旧状态，否则回到 DISCONNECTED 并提示错误。
            Log.e(TAG, "Failed to dispatch VPN start", e)
            cancelStateWatchdog()
            if (BoxVpnService.isRunning && previousState == VpnState.CONNECTED) {
                _currentNode.value = previousNode
                _vpnState.value = VpnState.CONNECTED
            } else {
                _currentNode.value = null
                _vpnState.value = VpnState.DISCONNECTED
                _isServiceRunning.value = BoxVpnService.isRunning
            }
            _errorMessage.value = "VPN启动失败: ${e.message ?: "无法启动服务"}"
        }
    }

    /**
     * 停止VPN连接
     */
    fun stopVpn(context: Context) {
        try {
            val intent = Intent(context, BoxVpnService::class.java).apply {
                action = BoxVpnService.ACTION_STOP
            }
            context.startService(intent)
        } catch (e: Exception) {
            // 停止请求发不出去时按核心真实状态回滚，不假装已断开也不卡中间态。
            Log.e(TAG, "Failed to dispatch VPN stop", e)
            cancelStateWatchdog()
            _vpnState.value =
                if (BoxVpnService.isRunning) VpnState.CONNECTED else VpnState.DISCONNECTED
            if (!BoxVpnService.isRunning) _currentNode.value = null
            _isServiceRunning.value = BoxVpnService.isRunning
            _errorMessage.value = "VPN停止失败: ${e.message ?: "无法停止服务"}"
        }
    }

    internal fun notifyConnecting(node: Node? = null) {
        _errorMessage.value = null
        _currentNode.value = node
        _vpnState.value = VpnState.CONNECTING
        scheduleStateWatchdog(VpnState.CONNECTING, CONNECTING_TIMEOUT_MS) {
            if (BoxVpnService.isRunning) {
                // 核心其实已起来，只是成功通知丢失：补发 CONNECTED。
                _vpnState.value = VpnState.CONNECTED
                _isServiceRunning.value = true
            } else {
                Log.w(TAG, "CONNECTING timed out, rolling back to DISCONNECTED")
                _currentNode.value = null
                _vpnState.value = VpnState.DISCONNECTED
                _isServiceRunning.value = false
                _errorMessage.value = "连接超时，请重试或切换节点"
            }
        }
    }

    internal fun notifyDisconnecting() {
        _vpnState.value = VpnState.DISCONNECTING
        scheduleStateWatchdog(VpnState.DISCONNECTING, DISCONNECTING_TIMEOUT_MS) {
            Log.w(TAG, "DISCONNECTING timed out, reconciling with core state")
            _vpnState.value =
                if (BoxVpnService.isRunning) VpnState.CONNECTED else VpnState.DISCONNECTED
            if (!BoxVpnService.isRunning) _currentNode.value = null
            _isServiceRunning.value = BoxVpnService.isRunning
        }
    }

    /** 核心确认启动成功时发布 CONNECTED，并记录实际启动的节点。 */
    internal fun notifyConnected(node: Node?) {
        cancelStateWatchdog()
        if (node != null) _currentNode.value = node
        _vpnState.value = VpnState.CONNECTED
        _isServiceRunning.value = true
    }

    /**
     * 中间态看门狗：CONNECTING/DISCONNECTING 若在超时内没有被后续状态取代，
     * 执行回滚。每次调度递增代次，旧看门狗即使未被及时取消也不会误触发。
     */
    private fun scheduleStateWatchdog(
        expectedState: VpnState,
        timeoutMs: Long,
        onTimeout: () -> Unit
    ) {
        val generation = synchronized(this) {
            stateWatchdogJob?.cancel()
            ++stateWatchdogGeneration
        }
        val job = watchdogScope.launch {
            delay(timeoutMs)
            val stillCurrent = synchronized(this@ServiceManager) {
                generation == stateWatchdogGeneration
            }
            if (stillCurrent && _vpnState.value == expectedState) {
                onTimeout()
            }
        }
        synchronized(this) {
            if (generation == stateWatchdogGeneration) {
                stateWatchdogJob = job
            } else {
                job.cancel()
            }
        }
    }

    private fun cancelStateWatchdog() {
        synchronized(this) {
            stateWatchdogGeneration++
            stateWatchdogJob?.cancel()
            stateWatchdogJob = null
        }
    }
    
    /**
     * 通知状态变化（由BoxVpnService调用）
     */
    fun notifyStateChange(preserveConnecting: Boolean = true) {
        if (BoxVpnService.isRunning) {
            cancelStateWatchdog()
            _vpnState.value = VpnState.CONNECTED
            // 更新流量统计
            _uploadSpeed.value = BoxVpnService.uploadSpeed
            _downloadSpeed.value = BoxVpnService.downloadSpeed
            _uploadTotal.value = BoxVpnService.uploadTotal
            _downloadTotal.value = BoxVpnService.downloadTotal
            _isServiceRunning.value = true
        } else {
            if (preserveConnecting && _vpnState.value == VpnState.CONNECTING) {
                // 新启动已在排队（节点可能尚未确定，如系统恢复启动）：保留
                // CONNECTING，卡死风险由 notifyConnecting 的看门狗兜底。
                _isServiceRunning.value = false
                _uploadSpeed.value = 0L
                _downloadSpeed.value = 0L
                return
            }
            cancelStateWatchdog()
            _vpnState.value = VpnState.DISCONNECTED
            _currentNode.value = null
            _uploadSpeed.value = 0L
            _downloadSpeed.value = 0L
            _isServiceRunning.value = false
        }
    }
    
    /**
     * 通知错误（由BoxVpnService调用）
     */
    fun notifyError(message: String) {
        cancelStateWatchdog()
        _errorMessage.value = message
        _vpnState.value = VpnState.DISCONNECTED
        _currentNode.value = null
        _uploadSpeed.value = 0L
        _downloadSpeed.value = 0L
        _isServiceRunning.value = BoxVpnService.isRunning
    }

    /** 发布不改变 VPN 状态的提示消息。 */
    fun notifyMessage(message: String) {
        _errorMessage.value = message
    }
    
    /**
     * 清除错误消息
     */
    fun clearError() {
        _errorMessage.value = null
    }
    
    /**
     * 通知切换到移动网络（由 BoxPlatformInterface 调用）
     */
    fun notifyCellularNetwork() {
        if (_isServiceRunning.value || _vpnState.value == VpnState.CONNECTING) {
            _cellularWarning.value = "使用移动网络中，请注意流量消耗"
        }
    }
    
    /**
     * 清除移动网络提醒
     */
    fun clearCellularWarning() {
        _cellularWarning.value = null
    }
    
    /**
     * 检查VPN是否正在运行
     */
    fun isRunning(): Boolean = BoxVpnService.isRunning
    
    /**
     * 获取当前连接的节点名称
     */
    fun getCurrentNodeName(): String? = BoxVpnService.currentNodeName
    
    /**
     * 格式化速度显示
     */
    fun formatSpeed(bytesPerSecond: Long): String {
        return when {
            bytesPerSecond < 1024 -> "${bytesPerSecond} B/s"
            bytesPerSecond < 1024 * 1024 -> "%.1f KB/s".format(bytesPerSecond / 1024.0)
            bytesPerSecond < 1024 * 1024 * 1024 -> "%.1f MB/s".format(bytesPerSecond / (1024.0 * 1024))
            else -> "%.2f GB/s".format(bytesPerSecond / (1024.0 * 1024 * 1024))
        }
    }
    
    /**
     * 格式化流量显示
     */
    fun formatTraffic(bytes: Long): String {
        return when {
            bytes < 1024 -> "${bytes} B"
            bytes < 1024 * 1024 -> "%.1f KB".format(bytes / 1024.0)
            bytes < 1024 * 1024 * 1024 -> "%.1f MB".format(bytes / (1024.0 * 1024))
            else -> "%.2f GB".format(bytes / (1024.0 * 1024 * 1024))
        }
    }
}
