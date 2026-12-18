package org.example.fireflyvpn

import android.app.Application
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import org.example.fireflyvpn.data.local.AppDatabase
import org.example.fireflyvpn.service.VpnConnectivityRecoveryManager
import org.example.fireflyvpn.util.RuleManager
import org.example.fireflyvpn.util.RuntimeLog
import org.example.fireflyvpn.util.SignatureVerifier

class VpnApplication : Application() {
    
    private val applicationScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    @Volatile
    private var connectivityRecoveryManager: VpnConnectivityRecoveryManager? = null
    
    override fun onCreate() {
        super.onCreate()
        
        if (!BuildConfig.DEBUG && BuildConfig.RELEASE_CERT_SHA256.isNotEmpty()) {
            SignatureVerifier.verifySignature(this, BuildConfig.RELEASE_CERT_SHA256)
        }
        
        instance = this
        RuntimeLog.init(this)
        RuntimeLog.info("App", "Application started")

        val defaultCrashHandler = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            runCatching {
                RuntimeLog.error("Crash", "Uncaught exception on ${thread.name}", throwable)
            }
            defaultCrashHandler?.uncaughtException(thread, throwable)
        }

        // 冷启动不在主线程打开 SQLCipher：数据库预热与健康监控启动都放到 IO
        // 线程。预热后 UI/ViewModel 再取数据库实例只是读缓存，不再同步开库；
        // 预热失败不阻塞启动，真正用库时仍会走隔离备份重建流程并抛错提示。
        applicationScope.launch(Dispatchers.IO) {
            runCatching { AppDatabase.getInstance(this@VpnApplication) }
                .onFailure {
                    Log.w("VpnApplication", "Background database warm-up failed", it)
                    RuntimeLog.warn("AppDatabase", "Background database warm-up failed", it)
                }
            runCatching {
                val manager = VpnConnectivityRecoveryManager(this@VpnApplication, applicationScope)
                connectivityRecoveryManager = manager
                manager.start()
            }.onFailure {
                Log.w("VpnApplication", "Failed to start VPN connectivity recovery", it)
                RuntimeLog.warn("VpnRecovery", "Failed to start VPN connectivity recovery", it)
            }
        }

        // 后台更新规则集（不阻塞启动，失败不影响使用）
        applicationScope.launch(Dispatchers.IO) {
            try {
                RuleManager.updateRuleSets(this@VpnApplication)
            } catch (e: Exception) {
                Log.w("VpnApplication", "Background rule set update failed", e)
                RuntimeLog.warn("RuleManager", "Background rule set update failed", e)
            }
        }
    }
    
    companion object {
        lateinit var instance: VpnApplication
            private set
    }
}
