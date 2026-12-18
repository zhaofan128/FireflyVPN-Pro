package org.example.fireflyvpn.util.crypto

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import java.security.SecureRandom

private val Context.installIdentityDataStore: DataStore<Preferences> by
    preferencesDataStore(name = "install_identity")

/**
 * 随机安装 ID（P0-4）：不再由 ANDROID_ID / Widevine / 机型等硬件信号派生，
 * 改为首次使用时用 SecureRandom 生成并持久化到 DataStore。清除数据或重装
 * 即得到新 ID，服务端无法跨安装关联同一设备。
 *
 * 旧 ID 迁移说明：旧硬件派生 ID 不迁移、不保留——迁移等于继续保留硬件指纹。
 * 升级后服务端会把本机视为新设备：旧 token 与新 deviceId 不匹配返回 401 后，
 * 走 FireflySubscriptionClient 现有的恢复注册路径重新 enroll。代价是按旧 ID
 * 记录的服务端状态（配额/封禁等）不会延续，这是去指纹化的预期取舍。
 *
 * 对外格式不变：仍为 64 位小写 SHA-256 hex，服务端校验无需改动。
 */
class DeviceIdentityManager(context: Context) {
    private val appContext = context.applicationContext

    @Volatile
    private var cachedInstallId: String? = null

    fun getDeviceId(): String = cachedInstallId ?: synchronized(this) {
        cachedInstallId ?: loadOrCreateInstallId().also { cachedInstallId = it }
    }

    // 调用方为同步网络路径（与 BoxPlatformInterface 读设置一致用 runBlocking）。
    private fun loadOrCreateInstallId(): String = runBlocking {
        val stored = appContext.installIdentityDataStore.data.first()[INSTALL_ID_KEY]
        if (InstallIdentity.isValid(stored)) {
            stored!!
        } else {
            val created = InstallIdentity.newId()
            appContext.installIdentityDataStore.edit { it[INSTALL_ID_KEY] = created }
            created
        }
    }

    private companion object {
        val INSTALL_ID_KEY = stringPreferencesKey("install_id")
    }
}

internal object InstallIdentity {
    private val ID_PATTERN = Regex("^[0-9a-f]{64}$")

    fun isValid(value: String?): Boolean = value != null && ID_PATTERN.matches(value)

    fun newId(random: SecureRandom = SecureRandom()): String {
        val material = ByteArray(32).also(random::nextBytes)
        return CryptoV2Encoding.sha256Hex(material)
    }
}
