package org.example.fireflyvpn.util

import android.content.Context
import android.system.Os
import android.util.Log
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import io.nekohasekai.libbox.Libbox
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.example.fireflyvpn.AppConfig
import org.example.fireflyvpn.rules.data.RuleRegistry
import org.example.fireflyvpn.rules.model.ManagedRule
import org.example.fireflyvpn.rules.model.RuleCategory
import org.example.fireflyvpn.rules.model.RuleUpdateStage
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.UUID
import java.util.concurrent.locks.ReentrantLock
import java.util.zip.InflaterInputStream
import kotlin.concurrent.withLock

/** 管理 APK 内置及运行时更新的 sing-box SRS 规则文件。 */
object RuleManager {
    private const val TAG = "RuleManager"
    private const val RULE_SET_DIRECTORY = "rule-sets"
    private const val LEGACY_DIRECTORY = "sing-box"
    private const val MIN_RULE_BYTES = 8L

    // 规则集热更新上限（现网最大约 1.7 MiB，留足余量）。
    // 未完成（标注）：上游未提供哈希清单/签名，ManagedRule 也无
    // expectedSha256 字段，故只能做 HTTPS + SRS 结构校验，无法做
    // 内容完整性验签；镜像被攻破时仍可能下发结构合法的恶意规则。
    private const val MAX_RULE_DOWNLOAD_BYTES = 16L * 1024 * 1024
    private const val MAX_RULE_DECOMPRESSED_BYTES = 64L * 1024 * 1024
    private const val MAX_RULE_REDIRECTS = 5
    private val fileLock = ReentrantLock()
    private val validatedFiles = mutableMapOf<File, FileVersion>()

    private data class FileVersion(val inode: Long, val size: Long, val modifiedAt: Long)

    const val GEOIP_CN_FILE = "geoip-cn.srs"
    const val GEOSITE_CN_FILE = "geosite-cn.srs"
    const val ANTI_AD_FILE = "anti-ad.srs"
    const val AD_RULES_FILE = "adrules.srs"

    /** sing-box 工作目录是 filesDir/sing-box，因此规则使用相邻目录的相对路径。 */
    fun configPath(fileName: String): String = "../$RULE_SET_DIRECTORY/$fileName"

    fun ruleSetDirectory(context: Context): File = File(context.filesDir, RULE_SET_DIRECTORY)

    fun ruleFile(context: Context, rule: ManagedRule): File? =
        rule.fileName?.let { File(ruleSetDirectory(context), it) }

    private fun ensureRuleDirectory(context: Context): File = ruleSetDirectory(context).apply {
        mkdirs()
        check(isDirectory) { "Unable to create rule-set directory" }
    }

    /**
     * 确保离线规则可用；旧版本文件会优先迁移，再回退到 APK assets。
     *
     * 逐项处理、永不抛错：某个规则集损坏且无法修复（或被用户禁用、当前模式
     * 根本不用）时只跳过该项并记录日志，不能因为一个广告规则文件坏了就
     * 阻断整个 VPN 连接。返回修复后实际可用的规则 ID 集合，调用方生成
     * 配置时应据此只引用可用规则集（见 usableRuleIds）。
     */
    suspend fun ensureRuleSets(context: Context): Set<String> = withContext(Dispatchers.IO) {
        val available = mutableSetOf<String>()
        val directory = runCatching { ensureRuleDirectory(context) }
            .onFailure { Log.e(TAG, "Rule-set directory unavailable; skipping all rule sets", it) }
            .getOrNull() ?: return@withContext available

        fileLock.withLock {
            RuleRegistry.fileRules.forEach { rule ->
                val fileName = rule.fileName ?: return@forEach
                runCatching {
                    val target = File(directory, fileName)
                    if (isUsableRuleFile(target)) {
                        available += rule.id
                        return@runCatching
                    }
                    val legacy = File(File(context.filesDir, LEGACY_DIRECTORY), fileName)
                    val migrated = hasRuleHeader(legacy) && copyFileAtomically(legacy, target)
                    if (migrated || copyAssetAtomically(context, fileName, target)) {
                        if (isUsableRuleFile(target)) {
                            available += rule.id
                        } else {
                            Log.w(TAG, "Rule set $fileName still unusable after restore; skipping it")
                        }
                    } else {
                        Log.w(TAG, "Rule set $fileName missing/corrupt and could not be restored; skipping it")
                    }
                }.onFailure {
                    Log.w(TAG, "Failed to ensure rule set $fileName; skipping it", it)
                }
            }
        }
        available
    }

    /** 当前磁盘上实际可用的文件规则 ID（供配置生成过滤掉损坏/缺失的规则集）。 */
    fun usableRuleIds(context: Context): Set<String> = fileLock.withLock {
        RuleRegistry.fileRules
            .filter { rule -> ruleFile(context, rule)?.let(::isUsableRuleFile) == true }
            .mapTo(mutableSetOf()) { it.id }
    }

    /** 保留原有启动更新行为，但只更新两项系统规则，避免启动时下载大型广告规则。 */
    suspend fun updateRuleSets(context: Context): Boolean = withContext(Dispatchers.IO) {
        RuleRegistry.rules
            .filter { it.category == RuleCategory.SYSTEM && it.updateable }
            .map { updateRuleInternal(context, it) {}.isSuccess }
            .all { it }
    }

    suspend fun updateRule(
        context: Context,
        ruleId: String,
        onStage: (RuleUpdateStage) -> Unit = {}
    ): Result<File> = withContext(Dispatchers.IO) {
        val rule = RuleRegistry.find(ruleId)
            ?: return@withContext Result.failure(IllegalArgumentException("Unknown rule: $ruleId"))
        updateRuleInternal(context, rule, onStage)
    }

    suspend fun restoreBuiltIn(
        context: Context,
        ruleId: String,
        onStage: (RuleUpdateStage) -> Unit = {}
    ): Result<File> = withContext(Dispatchers.IO) {
        val rule = RuleRegistry.find(ruleId)
            ?: return@withContext Result.failure(IllegalArgumentException("Unknown rule: $ruleId"))
        val fileName = rule.fileName
            ?: return@withContext Result.failure(IllegalArgumentException("Rule has no built-in file"))
        val target = requireNotNull(ruleFile(context, rule))
        onStage(RuleUpdateStage.RESTORING)
        runCatching {
            ensureRuleDirectory(context)
            check(copyAssetAtomically(context, fileName, target))
            target
        }.onFailure { Log.e(TAG, "Failed to restore $fileName", it) }
    }

    internal fun hasRuleHeader(file: File): Boolean {
        if (!file.isFile || file.length() < MIN_RULE_BYTES) return false
        return runCatching {
            val header = ByteArray(4)
            FileInputStream(file).use { input -> input.read(header) == header.size } &&
                header[0] == 'S'.code.toByte() &&
                header[1] == 'R'.code.toByte() &&
                header[2] == 'S'.code.toByte() &&
                header[3].toInt() > 0
        }.getOrDefault(false)
    }

    private fun fileVersion(file: File): FileVersion {
        val stat = Os.stat(file.absolutePath)
        return FileVersion(stat.st_ino, stat.st_size, file.lastModified())
    }

    private fun isUsableRuleFile(file: File): Boolean {
        if (!hasRuleHeader(file)) return false
        return runCatching {
            val version = fileVersion(file)
            if (validatedFiles[file] != version) {
                checkRuleFile(file)
                validatedFiles[file] = version
            }
            true
        }.onFailure { Log.w(TAG, "Existing rule set could not be loaded: ${file.name}", it) }
            .getOrDefault(false)
    }

    private fun checkRuleFile(file: File) {
        check(file.length() <= MAX_RULE_DOWNLOAD_BYTES) { "Rule set file too large" }
        check(hasRuleHeader(file)) { "Invalid SRS header" }
        file.inputStream().buffered().use { input ->
            check(input.skip(4) == 4L) { "Incomplete SRS header" }
            // Consume the zlib footer so a truncated stream or bad checksum also fails validation.
            InflaterInputStream(input).use { payload ->
                val buffer = ByteArray(16 * 1024)
                var decompressed = 0L
                while (true) {
                    val count = payload.read(buffer)
                    if (count == -1) break
                    decompressed += count
                    // 防解压炸弹：结构合法但膨胀巨大的 SRS 直接拒绝。
                    check(decompressed <= MAX_RULE_DECOMPRESSED_BYTES) {
                        "Rule set decompressed size exceeds limit"
                    }
                }
            }
        }

        val ruleSet = JsonObject().apply {
            addProperty("tag", "local-rule")
            addProperty("type", "local")
            addProperty("format", "binary")
            addProperty("path", file.absolutePath)
        }
        val config = JsonObject().apply {
            add("log", JsonObject().apply { addProperty("disabled", true) })
            add("route", JsonObject().apply {
                add("rule_set", JsonArray().apply { add(ruleSet) })
            })
        }
        Libbox.checkConfig(config.toString())
    }

    private fun updateRuleInternal(
        context: Context,
        rule: ManagedRule,
        onStage: (RuleUpdateStage) -> Unit
    ): Result<File> = runCatching {
        val fileName = requireNotNull(rule.fileName) { "Rule is not file based" }
        val remoteUrl = requireNotNull(rule.remoteUrl) { "Rule is not updateable" }
        require(rule.updateable) { "Rule is not updateable" }
        val directory = ensureRuleDirectory(context)
        val target = File(directory, fileName)
        val temporary = File(directory, "$fileName.${UUID.randomUUID()}.tmp")

        onStage(RuleUpdateStage.CHECKING)
        try {
            onStage(RuleUpdateStage.DOWNLOADING)
            download(remoteUrl, temporary)
            onStage(RuleUpdateStage.VERIFYING)
            publishRuleFile(temporary, target)
            Log.i(TAG, "Updated $fileName (${target.length()} bytes)")
            target
        } finally {
            if (temporary.exists() && !temporary.delete()) {
                Log.w(TAG, "Failed to remove temporary rule file: ${temporary.name}")
            }
        }
    }.onFailure { Log.e(TAG, "Failed to update ${rule.fileName}; current file is unchanged", it) }

    private fun download(url: String, target: File) {
        var current = URL(url)
        var redirects = 0
        while (true) {
            // 强制 HTTPS，且每一跳重定向都重新校验，防降级到 HTTP。
            check(current.protocol.equals("https", ignoreCase = true)) {
                "Rule update URL must use HTTPS: ${current.protocol}"
            }
            val connection = (current.openConnection() as HttpURLConnection).apply {
                connectTimeout = 15_000
                readTimeout = 45_000
                requestMethod = "GET"
                instanceFollowRedirects = false
                setRequestProperty("User-Agent", AppConfig.HTTP_USER_AGENT)
            }
            try {
                connection.connect()
                val code = connection.responseCode
                if (code in 301..308) {
                    check(++redirects <= MAX_RULE_REDIRECTS) { "Too many rule redirects" }
                    val location = connection.getHeaderField("Location")
                        ?: error("Rule redirect without Location")
                    current = URL(current, location)
                    continue
                }
                check(code == HttpURLConnection.HTTP_OK) { "HTTP $code" }
                val declared = connection.contentLengthLong
                check(declared < 0 || declared <= MAX_RULE_DOWNLOAD_BYTES) {
                    "Rule set download too large: $declared"
                }
                connection.inputStream.use { input ->
                    FileOutputStream(target).use { output ->
                        val buffer = ByteArray(64 * 1024)
                        var total = 0L
                        while (true) {
                            val count = input.read(buffer)
                            if (count == -1) break
                            total += count
                            check(total <= MAX_RULE_DOWNLOAD_BYTES) {
                                "Rule set download exceeds limit"
                            }
                            output.write(buffer, 0, count)
                        }
                        output.fd.sync()
                    }
                }
                return
            } finally {
                connection.disconnect()
            }
        }
    }

    private fun copyAssetAtomically(context: Context, fileName: String, target: File): Boolean =
        runCatching {
            val temporary = File(target.parentFile, "$fileName.${UUID.randomUUID()}.tmp")
            try {
                context.assets.open("rule-sets/$fileName").use { input ->
                    FileOutputStream(temporary).use { output ->
                        input.copyTo(output, bufferSize = 64 * 1024)
                        output.fd.sync()
                    }
                }
                publishRuleFile(temporary, target)
            } finally {
                if (temporary.exists()) temporary.delete()
            }
            true
        }.onFailure { Log.e(TAG, "Failed to restore asset $fileName", it) }
            .getOrDefault(false)

    private fun copyFileAtomically(source: File, target: File): Boolean = runCatching {
        val temporary = File(target.parentFile, "${target.name}.${UUID.randomUUID()}.tmp")
        try {
            source.inputStream().use { input ->
                FileOutputStream(temporary).use { output ->
                    input.copyTo(output, bufferSize = 64 * 1024)
                    output.fd.sync()
                }
            }
            publishRuleFile(temporary, target)
        } finally {
            if (temporary.exists()) temporary.delete()
        }
        true
    }.onFailure { Log.e(TAG, "Failed to migrate ${source.name}", it) }.getOrDefault(false)

    /** Linux/Android rename(2) 会在同一文件系统内原子替换目标文件。 */
    internal fun publishRuleFile(source: File, target: File) = fileLock.withLock {
        check(source.parentFile?.canonicalPath == target.parentFile?.canonicalPath)
        checkRuleFile(source)
        val version = fileVersion(source)
        Os.rename(source.absolutePath, target.absolutePath)
        validatedFiles[target] = version
    }
}
