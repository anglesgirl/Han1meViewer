package com.yenaly.han1meviewer.logic.network.ech

import android.util.Log
import com.yenaly.han1meviewer.logic.prefs.Preferences
import com.yenaly.han1meviewer.util.ext.applicationContext
import java.io.File
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale

/**
 * 诊断日志（2026-12-06，用户令：定位“有的视频特别慢、加载不出来”）。
 *
 * 开关开时才写，默认关（正式版绝不能默认开）。开关一打开立刻开始记，
 * 不用重启 App——[enabled] 每次写日志时实时读偏好，不缓存。
 *
 * 写到应用 cacheDir 下的 han1meviewer-diag.log，每行一条：
 * `yyyy-MM-dd HH:mm:ss.SSS [tag] 内容`。文件超过约 2MB 时截掉头部旧内容
 * 只留后半。调用点只加日志，不改任何请求/播放行为。
 *
 * 隐私：绝不写 Cookie / Authorization / 完整带签名 URL——URL 只记
 * host + path，query 一律去掉（见 [sanitize]）。
 */
object DiagLog {

    private const val TAG = "DiagLog"
    private const val FILE_NAME = "han1meviewer-diag.log"

    /** 只含最新一次 session 的导出文件（cacheDir/han1meviewer-diag-latest.log）。 */
    private const val LATEST_FILE_NAME = "han1meviewer-diag-latest.log"

    /** 超过这个大小就截掉头部旧内容，只留后半（约 2MB 上限）。 */
    private const val MAX_BYTES = 2L * 1024 * 1024

    private val lock = Any()
    private val timeFormat = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.SSS", Locale.US)

    /** 每次实时读偏好，不缓存——开关打开立刻生效，不用重启。 */
    val enabled: Boolean
        get() = runCatching { Preferences.diagLogEnabled }.getOrDefault(false)

    fun log(tag: String, msg: String) {
        if (!enabled) return
        val line = "${LocalDateTime.now().format(timeFormat)} [$tag] $msg"
        try {
            synchronized(lock) {
                val file = logFile()
                if (file.length() > MAX_BYTES) trimFile(file)
                file.appendText(line + "\n")
            }
        } catch (e: Exception) {
            Log.w(TAG, "write diag log failed: ${e.message}")
        }
    }

    /** 日志文件（cacheDir/han1meviewer-diag.log）。 */
    fun logFile(): File = File(applicationContext.cacheDir, FILE_NAME)

    /** 有没有可分享的内容（文件存在且非空）。 */
    fun hasContent(): Boolean = runCatching {
        val f = logFile()
        f.exists() && f.length() > 0
    }.getOrDefault(false)

    /**
     * 导出用的文件：只含最新一次 session（最后一个 "=== diag log started ==="
     * 之后的行），写到 cacheDir/han1meviewer-diag-latest.log。
     * 找不到 marker 时回落整文件；文件不存在/为空/读失败时返回 null。
     * 磁盘上的完整日志文件不动（旧 session 留在文件里，以后想查还能查）。
     */
    fun latestSessionFile(): File? {
        val file = logFile()
        if (!file.exists() || file.length() == 0L) return null
        return try {
            val lines = file.readLines()
            if (lines.isEmpty()) return null
            val markerIdx = lines.indexOfLast { it.contains("=== diag log started ===") }
            if (markerIdx < 0) return file
            File(applicationContext.cacheDir, LATEST_FILE_NAME).apply {
                writeText(lines.subList(markerIdx, lines.size).joinToString("\n", postfix = "\n"))
            }
        } catch (_: Exception) {
            file
        }
    }

    fun clear() {
        runCatching { logFile().delete() }
    }

    /**
     * URL 脱敏：只留 scheme + host + path，query 与 fragment 一律去掉
     * （视频 URL 的 sign/token 类参数都在 query 里，绝不能进日志）。
     * 解析失败时截掉 '?' 之后的部分再返回。
     */
    fun sanitize(url: String): String {
        return runCatching {
            val u = java.net.URI(url)
            val host = u.host ?: return url.substringBefore('?').substringBefore('#')
            val path = u.rawPath?.ifEmpty { "/" } ?: "/"
            val scheme = u.scheme ?: "https"
            "$scheme://$host$path"
        }.getOrElse { url.substringBefore('?').substringBefore('#') }
    }

    /**
     * 文本脱敏：把文本里夹带的 URL 的 query/fragment 去掉（异常 message 可能含
     * 完整带签名 URL）。URL 本身走 [sanitize]。
     */
    fun sanitizeText(text: String): String {
        return text.replace(Regex("https?://[^\\s\"'<>]+")) { m -> sanitize(m.value) }
    }

    /** 截掉文件前半部分（从中点后第一个换行处起保留），失败则整个删掉。 */
    private fun trimFile(file: File) {
        try {
            val bytes = file.readBytes()
            if (bytes.size <= MAX_BYTES) return
            var cut = bytes.size / 2
            while (cut < bytes.size && bytes[cut] != '\n'.code.toByte()) cut++
            if (cut >= bytes.size) cut = bytes.size / 2
            file.writeBytes(bytes.copyOfRange(minOf(cut + 1, bytes.size), bytes.size))
        } catch (_: Exception) {
            runCatching { file.delete() }
        }
    }
}
