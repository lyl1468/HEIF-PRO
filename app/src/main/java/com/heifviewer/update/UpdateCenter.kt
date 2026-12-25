package com.heifviewer.update

import android.content.Context
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import com.heifviewer.BuildConfig
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

/**
 * 更新清单：由发版时的 `update.json` 提供，不依赖自建服务器。
 *
 * 字段示例：
 * ```json
 * {
 *   "versionCode": 590,
 *   "versionName": "1.5.303",
 *   "notes": "• 修复…\n• 新增…",
 *   "apkUrl": "https://github.com/<owner>/<repo>/releases/download/v1.5.303/HEIF-PRO-1.5.303.apk",
 *   "sha256": "<64 位小写 hex>",
 *   "size": 14614298,
 *   "fallbackUrl": "https://pan.baidu.com/s/xxxx?pwd=abcd"
 * }
 * ```
 */
data class UpdateManifest(
    val versionCode: Int,
    val versionName: String,
    val notes: String,
    val apkUrl: String,
    val sha256: String,
    val sizeBytes: Long,
    val fallbackUrl: String,
)

class UpdateConfigException(message: String) : IOException(message)
class UpdateHttpException(val code: Int) : IOException("HTTP $code")
class UpdateCancelledException : IOException("cancelled")
class UpdateVerifyException(message: String) : IOException(message)
class UpdateOfflineException : IOException("当前无网络，请检查网络连接")
class UpdateStorageException(message: String) : IOException(message)

/**
 * 检查更新 / 下载 APK 的唯一入口。
 *
 * - 主源默认是 GitHub Releases 的 `releases/latest/download/update.json`；
 *   备用链接来自清单的 `fallbackUrl` 或打包时注入的 [BuildConfig.UPDATE_FALLBACK_URL]；
 * - 只用系统 `HttpURLConnection` + `org.json`，不引第三方库；
 * - 正式包只允许 HTTPS；只有本机/局域网地址在调试时允许 HTTP，方便真机本地联调；
 * - 下载先写 `.part`，校验 SHA-256 与大小通过后才落成最终 APK。
 */
object UpdateCenter {

    private const val CONNECT_TIMEOUT_MS = 12_000
    private const val READ_TIMEOUT_MS = 20_000
    private const val BUFFER_SIZE = 64 * 1024
    private const val MAX_MANIFEST_BYTES = 128 * 1024
    private const val USER_AGENT = "HEIF-PRO-Updater/1.0 (Android)"
    private const val STORAGE_MARGIN_BYTES = 1024L * 1024L

    data class InstalledVersion(val versionCode: Int, val versionName: String)

    data class DownloadErrorInfo(val title: String, val message: String)

    fun manifestUrl(): String = BuildConfig.UPDATE_MANIFEST_URL.trim()

    fun configuredFallbackUrl(): String = BuildConfig.UPDATE_FALLBACK_URL.trim()

    fun installedVersion(context: Context): InstalledVersion = runCatching {
        val info = context.packageManager.getPackageInfo(context.packageName, 0)
        val code = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            info.longVersionCode.toInt()
        } else {
            @Suppress("DEPRECATION")
            info.versionCode
        }
        InstalledVersion(code, info.versionName.orEmpty())
    }.getOrElse { InstalledVersion(0, "") }

    /** 阻塞读取并解析更新清单；调用方放到工作线程。 */
    fun fetchManifest(context: Context): UpdateManifest {
        val url = manifestUrl()
        if (url.isBlank() || url.contains("CHANGE_ME", ignoreCase = true)) {
            throw UpdateConfigException("更新源尚未配置，请稍后再试")
        }
        val conn = openFollowing(url, accept = "application/json, text/plain, */*")
        try {
            val text = conn.inputStream.use { input ->
                val sb = StringBuilder()
                val reader = input.bufferedReader(Charsets.UTF_8)
                val buf = CharArray(4096)
                while (true) {
                    val n = reader.read(buf)
                    if (n < 0) break
                    sb.append(buf, 0, n)
                    if (sb.length > MAX_MANIFEST_BYTES) throw IOException("更新清单过大")
                }
                sb.toString()
            }
            return parseManifest(text, url)
        } finally {
            conn.disconnect()
        }
    }

    private fun parseManifest(text: String, manifestUrl: String): UpdateManifest {
        val root = runCatching { JSONObject(text) }.getOrElse {
            throw IOException("更新信息格式有误")
        }
        val versionCode = root.optInt("versionCode", -1)
        val versionName = root.optString("versionName", "").trim()
        if (versionCode <= 0 || versionName.isEmpty()) {
            throw IOException("更新信息缺少版本号")
        }
        val apkUrl = root.optString("apkUrl", "").trim()
        if (apkUrl.isEmpty()) throw IOException("更新信息缺少安装包地址")
        val sha256 = root.optString("sha256", "").trim().lowercase()
        if (!Regex("^[0-9a-f]{64}$").matches(sha256)) {
            throw UpdateVerifyException("更新清单缺少有效的 SHA-256 校验值")
        }
        var fallback = root.optString("fallbackUrl", "").trim()
        if (fallback.isEmpty()) fallback = configuredFallbackUrl()
        if (fallback.isNotEmpty() && !fallback.startsWith("https://") && !fallback.startsWith("http://")) {
            fallback = ""
        }
        val notes = root.optString("notes", root.optString("changelog", "")).trim()
        val size = root.optLong("size", 0L).coerceAtLeast(0L)
        return UpdateManifest(
            versionCode = versionCode,
            versionName = versionName,
            notes = notes,
            apkUrl = apkUrl,
            sha256 = sha256,
            sizeBytes = size,
            fallbackUrl = fallback,
        )
    }

    /**
     * 下载并校验安装包；返回可直接交给系统安装器的本地 APK。
     *
     * @param onProgress 已下载字节 / 总字节（总字节未知时可能为 -1）
     * @param cancelled 取消判断；一旦返回 true 会删除临时文件并抛出 [UpdateCancelledException]
     */
    fun downloadApk(
        context: Context,
        manifest: UpdateManifest,
        onProgress: (Long, Long) -> Unit,
        cancelled: () -> Boolean,
    ): File {
        if (!hasNetwork(context)) throw UpdateOfflineException()
        val dir = File(context.cacheDir, "updates").apply { mkdirs() }
        if (!dir.exists() || !dir.isDirectory || !dir.canWrite()) {
            throw UpdateStorageException("无法保存安装包，请检查存储空间")
        }
        val freeBytes = dir.usableSpace
        if (freeBytes > 0 && manifest.sizeBytes > 0 &&
            freeBytes < manifest.sizeBytes + STORAGE_MARGIN_BYTES
        ) {
            throw UpdateStorageException("存储空间不足，请清理后重试")
        }
        cleanupOldApks(dir)
        val safeVersion = manifest.versionName.replace(Regex("[^0-9A-Za-z._-]"), "_")
        val target = File(dir, "HEIF-PRO-$safeVersion.apk")
        val part = File(dir, "HEIF-PRO-$safeVersion.apk.part")
        if (part.exists()) part.delete()
        if (target.exists()) target.delete()
        if (cancelled()) throw UpdateCancelledException()

        val conn = openFollowing(
            manifest.apkUrl,
            accept = "application/vnd.android.package-archive, application/octet-stream, */*"
        )
        try {
            val headerTotal = conn.contentLengthLong
            val total = if (headerTotal > 0) headerTotal else manifest.sizeBytes
            onProgress(0L, total)
            var done = 0L
            var lastPost = 0L
            val out: FileOutputStream = try {
                FileOutputStream(part)
            } catch (e: IOException) {
                throw UpdateStorageException("无法保存安装包，请检查存储空间")
            }
            try {
                conn.inputStream.use { input ->
                    val buf = ByteArray(BUFFER_SIZE)
                    while (true) {
                        if (cancelled() || Thread.currentThread().isInterrupted) {
                            throw UpdateCancelledException()
                        }
                        val n = try {
                            input.read(buf)
                        } catch (e: IOException) {
                            if (!hasNetwork(context)) throw UpdateOfflineException()
                            throw e
                        }
                        if (n < 0) break
                        try {
                            out.write(buf, 0, n)
                        } catch (e: IOException) {
                            throw UpdateStorageException("无法保存安装包，请检查存储空间")
                        }
                        done += n
                        val now = System.currentTimeMillis()
                        if (now - lastPost >= 60L) {
                            onProgress(done, total)
                            lastPost = now
                        }
                    }
                }
                try {
                    out.flush()
                    out.close()
                } catch (e: IOException) {
                    throw UpdateStorageException("无法保存安装包，请检查存储空间")
                }
            } finally {
                runCatching { out.close() }
            }
            if (cancelled() || Thread.currentThread().isInterrupted) throw UpdateCancelledException()
            onProgress(done, total)

            if (manifest.sizeBytes > 0 && part.length() != manifest.sizeBytes) {
                throw UpdateVerifyException("安装包大小不一致，请重试")
            }
            val digest = try {
                sha256(part)
            } catch (e: IOException) {
                throw UpdateStorageException("无法保存安装包，请检查存储空间")
            }
            if (!digest.equals(manifest.sha256, ignoreCase = true)) {
                throw UpdateVerifyException("安装包校验失败，请重试")
            }
            if (target.exists()) target.delete()
            if (!part.renameTo(target)) {
                try {
                    part.copyTo(target, overwrite = true)
                    part.delete()
                } catch (e: IOException) {
                    throw UpdateStorageException("无法保存安装包，请检查存储空间")
                }
            }
            return target
        } catch (t: Throwable) {
            part.delete()
            if (t is UpdateCancelledException) {
                target.delete()
                throw t
            }
            if (t is IOException) throw t
            throw IOException(t.message ?: "下载失败", t)
        } finally {
            conn.disconnect()
        }
    }

    fun deleteDownloadedApk(file: File?) {
        runCatching { if (file != null && file.exists()) file.delete() }
    }

    /**
     * 下载失败提示分两类：
     * - 云盘备用下载能解决（网络 / HTTP / 校验失败）：统一提示「下载中断，请使用云盘下载」；
     * - 云盘也解决不了（无网络 / 存储不足 / 保存失败 / 地址异常）：提示具体原因。
     */
    fun describeDownloadError(context: Context, t: Throwable): DownloadErrorInfo = when (t) {
        is UpdateOfflineException -> DownloadErrorInfo("下载失败", "当前无网络，请检查网络连接")
        is UpdateStorageException -> DownloadErrorInfo(
            "下载失败",
            t.message ?: "无法保存安装包，请检查存储空间"
        )
        is UpdateConfigException -> DownloadErrorInfo("下载失败", "更新地址异常，请稍后重试")
        else -> if (!hasNetwork(context)) {
            DownloadErrorInfo("下载失败", "当前无网络，请检查网络连接")
        } else {
            DownloadErrorInfo("GitHub 下载失败", "下载中断，请使用云盘下载")
        }
    }

    fun hasNetwork(context: Context): Boolean {
        return try {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
                ?: return true
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                val network = cm.activeNetwork ?: return false
                val caps = cm.getNetworkCapabilities(network) ?: return false
                caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            } else {
                @Suppress("DEPRECATION")
                cm.activeNetworkInfo?.isConnected == true
            }
        } catch (t: Throwable) {
            true
        }
    }

    fun describeError(t: Throwable, downloading: Boolean = false): String = when (t) {
        is UpdateConfigException -> t.message ?: "更新源尚未配置"
        is UpdateHttpException -> when (t.code) {
            404 -> if (downloading) "安装包不存在或已被删除" else "当前没有可用的更新"
            in 500..599 -> "更新服务暂时不可用（${t.code}）"
            else -> "更新服务返回错误（${t.code}）"
        }
        is UpdateVerifyException -> t.message ?: "安装包校验失败，请重试"
        is java.net.SocketTimeoutException,
        is java.net.UnknownHostException,
        is java.net.ConnectException -> "无法连接更新服务，请检查网络后重试"
        else -> if (downloading) "下载失败，请检查网络后重试" else "检查更新失败，请稍后重试"
    }

    private fun cleanupOldApks(dir: File) {
        val cutoff = System.currentTimeMillis() - 3L * 24 * 3600 * 1000
        runCatching {
            dir.listFiles()?.forEach { f ->
                if ((f.name.endsWith(".apk") || f.name.endsWith(".part")) && f.lastModified() < cutoff) {
                    f.delete()
                }
            }
        }
    }

    private fun sha256(file: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buf = ByteArray(BUFFER_SIZE)
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                md.update(buf, 0, n)
            }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    private fun openFollowing(url: String, accept: String): HttpURLConnection {
        var current = URL(url)
        var redirects = 0
        while (true) {
            ensureAllowed(current)
            val conn = (current.openConnection() as HttpURLConnection).apply {
                instanceFollowRedirects = false
                connectTimeout = CONNECT_TIMEOUT_MS
                readTimeout = READ_TIMEOUT_MS
                requestMethod = "GET"
                setRequestProperty("User-Agent", USER_AGENT)
                setRequestProperty("Accept", accept)
                setRequestProperty("Cache-Control", "no-cache")
            }
            val code = conn.responseCode
            if (code in 300..399 && code != 304) {
                val loc = conn.getHeaderField("Location")
                conn.disconnect()
                if (loc.isNullOrBlank() || redirects >= 5) {
                    throw UpdateHttpException(code)
                }
                val next = URL(current, loc)
                ensureAllowed(next)
                current = next
                redirects++
                continue
            }
            if (code !in 200..299) {
                conn.disconnect()
                throw UpdateHttpException(code)
            }
            return conn
        }
    }

    private fun ensureAllowed(url: URL) {
        when (url.protocol.lowercase()) {
            "https" -> return
            "http" -> if (isLocalHost(url.host)) return
        }
        throw UpdateConfigException("更新地址必须使用 HTTPS")
    }

    /** 只给本机联调用：HTTP 仅允许 localhost / 局域网私有地址，正式源必须 HTTPS。 */
    private fun isLocalHost(host: String?): Boolean {
        val h = host?.lowercase()?.trim('[', ']') ?: return false
        if (h == "localhost" || h == "127.0.0.1" || h == "::1") return true
        if (h.startsWith("10.") || h.startsWith("192.168.")) return true
        if (h.startsWith("172.")) {
            val second = h.split('.').getOrNull(1)?.toIntOrNull() ?: return false
            return second in 16..31
        }
        return false
    }
}