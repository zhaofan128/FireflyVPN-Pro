package org.example.fireflyvpn.network

import android.content.Context
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.os.Build
import android.os.SystemClock
import android.util.Log
import androidx.core.content.pm.PackageInfoCompat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.OkHttpClient
import org.example.fireflyvpn.BuildConfig
import org.example.fireflyvpn.data.model.UpdateInfo
import java.io.DataInputStream
import java.io.File
import java.io.IOException
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.SocketTimeoutException
import java.net.UnknownHostException

enum class DownloadStatus {
    IDLE, DOWNLOADING, PAUSED, COMPLETED, ERROR, CANCELED
}

data class DownloadState(
    val status: DownloadStatus = DownloadStatus.IDLE,
    val progress: Int = 0,
    val speed: String = "0 KB/s",
    val downloadedBytes: Long = 0,
    val totalBytes: Long = 0,
    val error: String? = null,
    val file: File? = null,
    val consecutiveFailures: Int = 0
)

object DownloadManager {
    private const val TAG = "DownloadManager"
    private const val ZIP_LOCAL_HEADER = 0x504B0304

    /** 更新包大小上限（现网 APK 约百 MB 量级，留足余量防磁盘填满）。 */
    const val MAX_APK_BYTES: Long = 512L * 1024 * 1024
    private val client = NetworkClient.withUserAgent(OkHttpClient.Builder())
        .followSslRedirects(false)
        .build()
    private val downloadLock = Mutex()
    private val stateLock = Any()

    private val _downloadState = MutableStateFlow(DownloadState())
    val downloadState = _downloadState.asStateFlow()

    private class Attempt {
        var call: Call? = null
        var stopStatus: DownloadStatus? = null
    }

    private var activeAttempt: Attempt? = null
    private var partialFile: File? = null
    private var consecutiveFailures = 0

    suspend fun startDownload(context: Context, update: UpdateInfo) = withContext(Dispatchers.IO) {
        downloadLock.withLock { download(context.applicationContext, update) }
    }

    private suspend fun download(context: Context, update: UpdateInfo) {
        val finalFile = updateFile(context, update)
        val partial = File(finalFile.parentFile, "${finalFile.name}.part.apk")
        val attempt = Attempt()
        val coroutineContext = currentCoroutineContext()
        synchronized(stateLock) {
            activeAttempt = attempt
            partialFile = partial
            _downloadState.value = DownloadState(status = DownloadStatus.DOWNLOADING)
        }

        try {
            requireHttpsUpdateUrl(update.downloadUrl)
            if (!isValidApk(context, finalFile, update.versionCode.toLong())) {
                if (finalFile.isFile) finalFile.delete()
                val transfer = ApkDownloadTransfer { request ->
                    val call = client.newCall(request)
                    synchronized(stateLock) {
                        checkRunning(attempt)
                        attempt.call = call
                    }
                    call.execute()
                }

                var lastUpdateAt = 0L
                var lastDownloaded = 0L
                transfer.download(update.downloadUrl, partial, checkRunning = {
                    coroutineContext.ensureActive()
                    synchronized(stateLock) { checkRunning(attempt) }
                }) { downloaded, total ->
                    val now = SystemClock.elapsedRealtime()
                    if (now - lastUpdateAt >= 500L || downloaded < lastDownloaded) {
                        synchronized(stateLock) {
                            if (attempt.stopStatus == null) {
                                val progress = if (total > 0L) (downloaded * 100.0 / total).toInt() else 0
                                val speed = if (lastUpdateAt > 0L && downloaded >= lastDownloaded) {
                                    calculateSpeed(downloaded - lastDownloaded, now - lastUpdateAt)
                                } else {
                                    "0 KB/s"
                                }
                                _downloadState.value = DownloadState(
                                    status = DownloadStatus.DOWNLOADING,
                                    progress = progress.coerceIn(0, 100),
                                    speed = speed,
                                    downloadedBytes = downloaded,
                                    totalBytes = total
                                )
                            }
                        }
                        lastUpdateAt = now
                        lastDownloaded = downloaded
                    }
                }

                if (!isValidApk(context, partial, update.versionCode.toLong())) {
                    ApkDownloadTransfer.discardPartial(partial)
                    throw IOException("安装包损坏、签名与当前应用不一致或与更新版本不符，请重新下载")
                }

                coroutineContext.ensureActive()
                synchronized(stateLock) {
                    checkRunning(attempt)
                    if (!partial.renameTo(finalFile)) throw IOException("无法保存安装包")
                    ApkDownloadTransfer.discardPartial(partial)
                    complete(finalFile)
                }
            } else {
                coroutineContext.ensureActive()
                synchronized(stateLock) {
                    checkRunning(attempt)
                    ApkDownloadTransfer.discardPartial(partial)
                    complete(finalFile)
                }
            }
        } catch (error: CancellationException) {
            synchronized(stateLock) {
                if (attempt.stopStatus == null) stop(attempt, DownloadStatus.PAUSED)
            }
            throw error
        } catch (error: Exception) {
            synchronized(stateLock) {
                if (attempt.stopStatus == null) {
                    Log.e(TAG, "Download error", error)
                    if (!isNetworkError(error)) consecutiveFailures++
                    _downloadState.value = _downloadState.value.copy(
                        status = DownloadStatus.ERROR,
                        error = error.message,
                        consecutiveFailures = consecutiveFailures
                    )
                }
            }
        } finally {
            synchronized(stateLock) {
                when (attempt.stopStatus) {
                    DownloadStatus.PAUSED -> _downloadState.value = _downloadState.value.copy(status = DownloadStatus.PAUSED)
                    DownloadStatus.CANCELED -> ApkDownloadTransfer.discardPartial(partial)
                    else -> Unit
                }
                activeAttempt = null
            }
        }
    }

    fun pauseDownload() = synchronized(stateLock) {
        if (_downloadState.value.status == DownloadStatus.DOWNLOADING) {
            activeAttempt?.let { attempt -> stop(attempt, DownloadStatus.PAUSED) }
        }
    }

    fun cancelDownload() = synchronized(stateLock) {
        val attempt = activeAttempt
        if (attempt == null) {
            partialFile?.let(ApkDownloadTransfer::discardPartial)
        } else {
            stop(attempt, DownloadStatus.CANCELED)
        }
        consecutiveFailures = 0
        _downloadState.value = DownloadState(status = DownloadStatus.CANCELED)
    }

    fun resetState() = synchronized(stateLock) {
        activeAttempt?.let { attempt -> stop(attempt, DownloadStatus.IDLE) }
        consecutiveFailures = 0
        _downloadState.value = DownloadState()
    }

    suspend fun isApkReady(context: Context, update: UpdateInfo): File? = withContext(Dispatchers.IO) {
        val file = updateFile(context, update)
        file.takeIf { isValidApk(context, it, update.versionCode.toLong()) }
    }

    private fun updateFile(context: Context, update: UpdateInfo): File {
        val version = update.version.replace(Regex("[^A-Za-z0-9._-]"), "_")
        return File(context.externalCacheDir ?: context.cacheDir, "update_$version.apk")
    }

    /**
     * 更新地址强制 HTTPS（防中间人替换安装包）；仅 DEBUG 构建允许
     * 本机回环 HTTP 供本地联调，正式包无此例外。重定向降级由
     * followSslRedirects(false) 拦截。下载后仍须验签（见 isValidApk），
     * HTTPS 与签名校验缺一不可：前者防传输篡改，后者防服务器/镜像
     * 本身被攻破时下发他人签名的包。
     */
    internal fun requireHttpsUpdateUrl(url: String) {
        val uri = android.net.Uri.parse(url)
        val isHttps = uri.scheme.equals("https", ignoreCase = true)
        val isDebugLoopback = BuildConfig.DEBUG &&
            uri.scheme.equals("http", ignoreCase = true) &&
            (uri.host == "127.0.0.1" || uri.host.equals("localhost", ignoreCase = true))
        if (!isHttps && !isDebugLoopback) {
            throw IOException("更新地址必须使用 HTTPS，已拒绝下载")
        }
        if (uri.host.isNullOrBlank()) throw IOException("更新地址无效")
    }

    internal fun isValidApk(context: Context, file: File, versionCode: Long): Boolean {
        if (!file.isFile || file.length() !in 1..MAX_APK_BYTES) return false
        return runCatching {
            if (DataInputStream(file.inputStream()).use { it.readInt() } != ZIP_LOCAL_HEADER) return false
            @Suppress("DEPRECATION")
            val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                PackageManager.GET_SIGNING_CERTIFICATES
            } else {
                PackageManager.GET_SIGNATURES
            }
            val archive = context.packageManager.getPackageArchiveInfo(file.absolutePath, flags) ?: return false
            if (archive.packageName != context.packageName ||
                PackageInfoCompat.getLongVersionCode(archive) != versionCode
            ) return false
            // 签名证书必须与当前应用一致（含密钥轮换历史），否则不提示安装。
            val current = context.packageManager.getPackageInfo(context.packageName, flags)
            val archiveDigests = signingCertDigests(archive)
            val currentDigests = signingCertDigests(current)
            archiveDigests.isNotEmpty() && currentDigests.containsAll(archiveDigests)
        }.getOrDefault(false)
    }

    private fun signingCertDigests(info: PackageInfo): Set<String> {
        val signatures = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val signingInfo = info.signingInfo ?: return emptySet()
            buildList {
                addAll(signingInfo.apkContentsSigners.orEmpty())
                if (!signingInfo.hasMultipleSigners()) {
                    addAll(signingInfo.signingCertificateHistory.orEmpty())
                }
            }
        } else {
            @Suppress("DEPRECATION")
            info.signatures?.toList().orEmpty()
        }
        val digest = java.security.MessageDigest.getInstance("SHA-256")
        return signatures.map { signature ->
            digest.digest(signature.toByteArray())
                .joinToString("") { "%02x".format(it) }
        }.toSet()
    }

    private fun complete(file: File) {
        consecutiveFailures = 0
        file.parentFile?.listFiles()?.forEach { cached ->
            if (cached != file && cached.isFile && managedUpdateFile.matches(cached.name)) cached.delete()
        }
        val size = file.length()
        _downloadState.value = DownloadState(
            status = DownloadStatus.COMPLETED,
            progress = 100,
            downloadedBytes = size,
            totalBytes = size,
            file = file
        )
    }

    private fun stop(attempt: Attempt, status: DownloadStatus) {
        if (attempt.stopStatus != DownloadStatus.CANCELED) attempt.stopStatus = status
        attempt.call?.cancel()
    }

    private fun checkRunning(attempt: Attempt) {
        if (attempt.stopStatus != null) throw IOException("Download stopped")
    }

    private fun isNetworkError(error: Exception): Boolean =
        error is UnknownHostException || error is ConnectException || error is NoRouteToHostException ||
            error is SocketTimeoutException || error.message.orEmpty().contains("Unable to resolve host", ignoreCase = true) ||
            error.message.orEmpty().contains("No address associated", ignoreCase = true)

    private fun calculateSpeed(bytesDiff: Long, timeMs: Long): String {
        if (timeMs <= 0L) return "0 KB/s"
        val bytesPerSec = bytesDiff * 1000.0 / timeMs
        return when {
            bytesPerSec >= 1024 * 1024 -> String.format("%.1f MB/s", bytesPerSec / (1024 * 1024))
            bytesPerSec >= 1024 -> String.format("%.1f KB/s", bytesPerSec / 1024)
            else -> "${bytesPerSec.toLong()} B/s"
        }
    }

    private val managedUpdateFile = Regex("update_[A-Za-z0-9._-]+\\.(apk|temp|apk\\.resume)")
}
