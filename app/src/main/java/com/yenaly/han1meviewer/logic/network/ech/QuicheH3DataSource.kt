package com.yenaly.han1meviewer.logic.network.ech

import android.content.Context
import android.net.Uri
import android.os.SystemClock
import android.util.Log
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.PlaybackException
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.datasource.HttpDataSource
import com.yenaly.han1meviewer.constant.USER_AGENT
import com.yenaly.han1meviewer.logic.network.HDns
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.io.IOException
import java.net.Inet4Address
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Media3 [HttpDataSource]，底层走 quiche（原生 H3/QUIC），顶掉 kathttp3。
 *
 * 分工（2026-12-06 用户定）：quiche 只做纯 H3，不带 ECH——媒体 CDN 本身不支持
 * ECH，ECH 仍由 Conscrypt 在 H2 路上管。
 *
 * 桥接方式：ExoPlayer 的 open/read/close 是同步阻塞调用，JNI 的 open/read
 * 也是同步阻塞的，直接调，不用协程中转（比 KatHttp3DataSource 的队列桥简单）。
 *
 * - Range：按 DataSpec.position/length 发 `Range: bytes=`，206 才算成功（position>0 时）；
 * - 重定向：quiche 不自动跟随，3xx 按 HTTP 状态码错误处理（与旧实现不同，CDN77
 *   的媒体地址不重定向，遇到了再补）；
 * - host 改写：与 CdnHostRewriter 同一张表（vdownload.hembed.com → 1497203185.rsc.cdn77.org），
 *   vdownload-8 绝不改写（证书只有它自己）；
 * - peer IP：HDns.lookup 拿选区节点 IP（IPv4 优先），QUIC 直连该 IP，SNI/证书用改写后 host；
 * - 按请求回落：H3 传输层打不开（不支持 H3 的源站如 vdownload-8、握手失败、超时）时，
 *   改用 DefaultHttpDataSource（OkHttp/TCP）重开同一个 DataSpec；HTTP 状态码类错误
 *   （非 2xx、Range 不满足）是服务器明确回答，不回落。
 * - 失败时抛 [HttpDataSource.HttpDataSourceException]，由 ExoPlayer 按既有逻辑处理；
 *   开关关掉时调用方回落 DefaultHttpDataSource（见 ExoPlayerKernel）。
 */
@OptIn(UnstableApi::class)
class QuicheH3DataSource(
    context: Context,
    private val defaultRequestProperties: HttpDataSource.RequestProperties,
) : BaseDataSource(true), HttpDataSource {

    private val requestProperties = HttpDataSource.RequestProperties()

    @Volatile
    private var dataSpec: DataSpec? = null

    /** 回落到 TCP 后用的 DefaultHttpDataSource；走 quiche 时为 null。 */
    @Volatile
    private var fallbackDataSource: DefaultHttpDataSource? = null

    /** quiche 流句柄（nativeOpen 返回）；未打开时为 0。 */
    @Volatile
    private var handle: Long = 0

    /** read() 的复用暂存区（JNI 一次最多填满它，再拷进 ExoPlayer 的 buffer）。 */
    private val scratch = ByteArray(READ_CHUNK_SIZE)

    @Volatile
    private var currentChunk: ByteArray? = null

    @Volatile
    private var currentChunkPos = 0

    @Volatile
    private var currentChunkSize = 0

    @Volatile
    private var bytesRemaining: Long = LENGTH_UNSET

    @Volatile
    private var responseCode = -1

    @Volatile
    private var responseHeaders: Map<String, List<String>> = emptyMap()

    @Volatile
    private var uri: Uri? = null

    @Volatile
    private var transferStartedFlag = false

    /** open() 完成的时间（elapsedRealtime），用于算首字节耗时。 */
    @Volatile
    private var openCompletedMs = 0L

    /** 首字节已记过（每轮 open 只记一次）。 */
    @Volatile
    private var firstDataLogged = false

    @Volatile
    private var opened = false

    private val closed = AtomicBoolean(false)

    override fun open(dataSpec: DataSpec): Long {
        this.dataSpec = dataSpec
        closed.set(false)
        resetPerOpenState()
        transferInitializing(dataSpec)
        val url = rewriteHost(dataSpec.uri.toString())
        uri = Uri.parse(url)
        val headers = buildHeaders(dataSpec)
        openCompletedMs = 0
        firstDataLogged = false
        val start = SystemClock.elapsedRealtime()
        try {
            return openViaQuiche(dataSpec, url, headers)
        } catch (e: QuicheH3TransportException) {
            // H3 传输层打不开（vdownload-8 这类不支持 H3 的源站、握手失败、超时）：
            // quiche 是纯 H3 没有自动回落能力，这里手动回落 TCP。
            // reason 直接取 e.message：抛错时已把 nativeLastError()（空时用
            // openErrorMessage(h)）的结果写进去了（见 openViaQuiche），
            // 这里再读 nativeLastError() 可能已被其他并发连接覆盖，不准。
            DiagLog.log("h3", "open FAIL ${e.javaClass.simpleName} ${SystemClock.elapsedRealtime() - start}ms reason=${DiagLog.sanitizeText(e.message ?: "?")} -> fallback tcp ${DiagLog.sanitize(url)}")
            Log.i(TAG, "Quiche open failed, fallback to OkHttp/TCP: $url (${e.message})")
            closeQuietly()
            return openViaFallback(dataSpec, headers)
        } catch (e: HttpDataSource.HttpDataSourceException) {
            // 服务器明确回答了非 2xx / Range 不满足：不回落，如实抛错。
            DiagLog.log("h3", "open HTTP-error ${e.javaClass.simpleName} ${SystemClock.elapsedRealtime() - start}ms ${DiagLog.sanitize(url)}")
            throw e
        }
    }

    private fun openViaQuiche(
        dataSpec: DataSpec,
        url: String,
        headers: Map<String, String>,
    ): Long {
        val t0 = SystemClock.elapsedRealtime()
        if (!QuicheH3.ensureLoaded()) {
            throw QuicheH3TransportException("Quiche unavailable")
        }
        val httpUrl = url.toHttpUrlOrNull()
            ?: throw QuicheH3TransportException("bad url: $url")
        val host = httpUrl.host
        // peer IP：HDns.lookup（媒体 CDN 返回选区节点 IP，IPv4 优先）。
        val peerIp = runCatching { HDns().lookup(host) }
            .getOrNull()
            ?.sortedByDescending { it is Inet4Address }
            ?.firstOrNull()
            ?.hostAddress
            ?: throw QuicheH3TransportException("HDns lookup failed: $host")
        val path = buildString {
            append(httpUrl.encodedPath.ifEmpty { "/" })
            httpUrl.encodedQuery?.let { append("?").append(it) }
        }
        val rangeStart = if (dataSpec.position > 0 || dataSpec.length != LENGTH_UNSET) {
            dataSpec.position
        } else {
            -1L
        }
        val rangeEnd = if (dataSpec.length != LENGTH_UNSET) {
            dataSpec.position + dataSpec.length - 1
        } else {
            -1L
        }
        val referer = headers.entries.firstOrNull {
            it.key.equals("Referer", ignoreCase = true)
        }?.value ?: ""
        val userAgent = headers.entries.firstOrNull {
            it.key.equals("User-Agent", ignoreCase = true)
        }?.value ?: USER_AGENT

        val h = QuicheH3.nativeOpen(host, peerIp, path, rangeStart, rangeEnd, referer, userAgent)
        if (h <= 0) {
            val detail = QuicheH3.nativeLastError().ifEmpty { QuicheH3.openErrorMessage(h) }
            if (h == QuicheH3.ERR_HTTP_STATUS.toLong()) {
                // 服务器明确回答了非 2xx：不回落，按状态码报错。
                // Rust 侧已清掉流，状态码在错误信息里（"HTTP <code>"）。
                val status = Regex("HTTP (\\d+)").find(detail)?.groupValues?.getOrNull(1)
                    ?.toIntOrNull() ?: -1
                throw HttpDataSource.InvalidResponseCodeException(
                    status,
                    null,
                    null,
                    emptyMap(),
                    dataSpec,
                    ByteArray(0),
                )
            }
            throw QuicheH3TransportException("Quiche open $detail (code=$h)")
        }
        handle = h
        responseCode = QuicheH3.nativeGetStatus(h)
        if (responseCode !in 200..299) {
            closeQuietly()
            throw HttpDataSource.InvalidResponseCodeException(
                responseCode,
                null,
                null,
                emptyMap(),
                dataSpec,
                ByteArray(0),
            )
        }
        // 要了 Range 却回 200：服务端不支持 Range，seek 会错，直接报错（与 DefaultHttpDataSource 同策略）。
        if (dataSpec.position > 0 && responseCode != 206) {
            closeQuietly()
            throw HttpDataSource.HttpDataSourceException(
                "Quiche Range not satisfied: HTTP $responseCode",
                dataSpec,
                PlaybackException.ERROR_CODE_IO_UNSPECIFIED,
                HttpDataSource.HttpDataSourceException.TYPE_OPEN,
            )
        }
        val contentLength = QuicheH3.nativeGetContentLength(h)
        val contentType = QuicheH3.nativeGetContentType(h)
        val headersMap = LinkedHashMap<String, List<String>>()
        if (contentLength >= 0) headersMap["content-length"] = listOf(contentLength.toString())
        if (contentType.isNotEmpty()) headersMap["content-type"] = listOf(contentType)
        responseHeaders = headersMap
        bytesRemaining = if (dataSpec.length != LENGTH_UNSET) dataSpec.length else contentLength
        opened = true
        transferStarted(dataSpec)
        transferStartedFlag = true
        openCompletedMs = SystemClock.elapsedRealtime()
        Log.i(TAG, "Quiche open h3 $url status=$responseCode bytesRemaining=$bytesRemaining peer=$peerIp")
        DiagLog.log("h3", "open ${DiagLog.sanitize(url)} status=$responseCode bytesRemaining=$bytesRemaining peer=$peerIp ${SystemClock.elapsedRealtime() - t0}ms")
        return bytesRemaining
    }

    /**
     * H3 打不开时回落 TCP：用 DefaultHttpDataSource（OkHttp/TCP）重开同一个 DataSpec，
     * Range 与请求头原样带过去（Range 由 DefaultHttpDataSource 按 DataSpec 自己补，
     * 这里只传合并后的其他请求头）。成功后 read()/close() 都走它；再失败就如实抛错。
     */
    private fun openViaFallback(
        dataSpec: DataSpec,
        headers: Map<String, String>,
    ): Long {
        val t0 = SystemClock.elapsedRealtime()
        val props = LinkedHashMap<String, String>()
        for ((name, value) in headers) {
            if (!name.equals("Range", ignoreCase = true)) {
                props[name] = value
            }
        }
        val factory = DefaultHttpDataSource.Factory()
        factory.setDefaultRequestProperties(props)
        val fallback = factory.createDataSource()
        val length = try {
            fallback.open(dataSpec)
        } catch (e: Exception) {
            // 回落走的是 TCP（DefaultHttpDataSource），不是 quiche：这里没有
            // nativeLastError 可记，记异常本身的 message（同样只记类名看不出原因）。
            DiagLog.log("h3", "fallback tcp open FAIL ${e.javaClass.simpleName} ${SystemClock.elapsedRealtime() - t0}ms reason=${DiagLog.sanitizeText(e.message ?: "?")}")
            try {
                fallback.close()
            } catch (_: Exception) {
            }
            throw e
        }
        fallbackDataSource = fallback
        uri = fallback.uri
        responseCode = fallback.responseCode
        responseHeaders = fallback.responseHeaders
        bytesRemaining = length
        opened = true
        transferStarted(dataSpec)
        transferStartedFlag = true
        openCompletedMs = SystemClock.elapsedRealtime()
        Log.i(TAG, "fallback open tcp $uri status=$responseCode bytesRemaining=$bytesRemaining")
        DiagLog.log("h3", "fallback tcp open ${DiagLog.sanitize(uri.toString())} status=$responseCode ${SystemClock.elapsedRealtime() - t0}ms")
        return bytesRemaining
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        // 回落到 TCP 后，读都走 DefaultHttpDataSource；它自己管剩余量与 EOF，
        // 这里只把外层传输记账（带宽估算）同步一下。
        fallbackDataSource?.let { fallback ->
            val n = fallback.read(buffer, offset, length)
            if (n > 0) {
                if (bytesRemaining != LENGTH_UNSET) bytesRemaining -= n
                bytesTransferred(n)
            }
            return n
        }
        if (bytesRemaining == 0L) return C.RESULT_END_OF_INPUT
        val chunk = currentChunk?.takeIf { currentChunkPos < currentChunkSize } ?: run {
            val n = nativeReadChunk()
            if (n == 0) return C.RESULT_END_OF_INPUT
            currentChunk = scratch
            currentChunkPos = 0
            currentChunkSize = n
            scratch
        }
        if (!firstDataLogged) {
            firstDataLogged = true
            DiagLog.log("h3", "first-data ${SystemClock.elapsedRealtime() - openCompletedMs}ms after open")
        }
        val remaining = bytesRemaining
        val maxByRemaining = if (remaining == LENGTH_UNSET) length
        else minOf(length.toLong(), remaining).toInt()
        val toCopy = minOf(maxByRemaining, currentChunkSize - currentChunkPos)
        chunk.copyInto(buffer, offset, currentChunkPos, currentChunkPos + toCopy)
        currentChunkPos += toCopy
        if (bytesRemaining != LENGTH_UNSET) bytesRemaining -= toCopy
        bytesTransferred(toCopy)
        return toCopy
    }

    /**
     * 从 quiche 流读一截（最多 [READ_CHUNK_SIZE] 字节）进 [scratch]。
     * 返回字节数；0 表示流结束；负数是 JNI 错误码（转异常抛出）。
     */
    private fun nativeReadChunk(): Int {
        val h = handle
        if (h <= 0) {
            throw HttpDataSource.HttpDataSourceException(
                "Quiche not opened",
                requireDataSpec(),
                PlaybackException.ERROR_CODE_IO_UNSPECIFIED,
                HttpDataSource.HttpDataSourceException.TYPE_READ,
            )
        }
        val n = QuicheH3.nativeRead(h, scratch)
        if (n < 0) {
            val detail = QuicheH3.nativeLastError().ifEmpty { QuicheH3.readErrorMessage(n) }
            DiagLog.log("h3", "read FAIL code=$n")
            throw HttpDataSource.HttpDataSourceException(
                "Quiche read $detail (code=$n)",
                requireDataSpec(),
                PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT,
                HttpDataSource.HttpDataSourceException.TYPE_READ,
            )
        }
        return n
    }

    override fun getUri(): Uri? = uri

    override fun getResponseCode(): Int = responseCode

    override fun getResponseHeaders(): Map<String, List<String>> = responseHeaders

    override fun setRequestProperty(name: String, value: String) {
        requestProperties.set(name, value)
    }

    override fun clearRequestProperty(name: String) {
        requestProperties.remove(name)
    }

    override fun clearAllRequestProperties() {
        requestProperties.clear()
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        closeQuietly()
        try {
            fallbackDataSource?.close()
        } catch (_: Exception) {
        }
        fallbackDataSource = null
        if (transferStartedFlag) {
            transferStartedFlag = false
            transferEnded()
        }
        opened = false
    }

    private fun closeQuietly() {
        val h = handle
        handle = 0
        if (h > 0) {
            try {
                QuicheH3.nativeClose(h)
            } catch (_: Exception) {
            }
        }
    }

    /** 同一实例可多次 open()（seek 会复用），每次开流前把上一次的残留状态清掉。 */
    private fun resetPerOpenState() {
        try {
            fallbackDataSource?.close()
        } catch (_: Exception) {
        }
        fallbackDataSource = null
        val h = handle
        handle = 0
        if (h > 0) {
            try {
                QuicheH3.nativeClose(h)
            } catch (_: Exception) {
            }
        }
        currentChunk = null
        currentChunkPos = 0
        currentChunkSize = 0
        bytesRemaining = LENGTH_UNSET
        responseCode = -1
        responseHeaders = emptyMap()
        uri = null
        transferStartedFlag = false
        opened = false
    }

    /**
     * 请求头合并（优先级从低到高）：Factory 默认 → 实例属性 → DataSpec；
     * 再按 DataSpec.position/length 补 Range（与 DefaultHttpDataSource 同规则）。
     */
    private fun buildHeaders(dataSpec: DataSpec): Map<String, String> {
        val merged = LinkedHashMap<String, String>()
        merged.putAll(defaultRequestProperties.snapshot)
        merged.putAll(requestProperties.snapshot)
        merged.putAll(dataSpec.httpRequestHeaders)
        if (!merged.keys.any { it.equals("Range", ignoreCase = true) } &&
            (dataSpec.position > 0 || dataSpec.length != LENGTH_UNSET)
        ) {
            val end = if (dataSpec.length != LENGTH_UNSET) {
                (dataSpec.position + dataSpec.length - 1).toString()
            } else {
                ""
            }
            merged["Range"] = "bytes=${dataSpec.position}-$end"
        }
        return merged
    }

    /** vdownload.hembed.com → 1497203185.rsc.cdn77.org（与 CdnHostRewriter 同一张表）。 */
    private fun rewriteHost(url: String): String {
        val httpUrl = url.toHttpUrlOrNull() ?: return url
        val alt = CdnHostRewriter.ALTERNATE_HOSTS[httpUrl.host.lowercase()] ?: return url
        return httpUrl.newBuilder().host(alt).build().toString()
    }

    private fun requireDataSpec(): DataSpec =
        dataSpec ?: throw IllegalStateException("QuicheH3DataSource not opened")

    class Factory(private val context: Context) : HttpDataSource.BaseFactory() {
        override fun createDataSourceInternal(
            defaultRequestProperties: HttpDataSource.RequestProperties,
        ): HttpDataSource {
            return QuicheH3DataSource(context.applicationContext, defaultRequestProperties)
        }
    }

    companion object {
        private const val TAG = "QuicheH3DataSource"

        /**
         * 未知长度（-1）。注意 Media3 的 `C.LENGTH_UNSET` 是 Int，不能直接与
         * DataSpec.length（Long）比较；这里用同值的 Long 常量。
         */
        private const val LENGTH_UNSET = -1L

        /** 单次 JNI 读的最大字节数（ExoPlayer 的 read 请求一般不超过 64KB）。 */
        private const val READ_CHUNK_SIZE = 64 * 1024
    }
}

/** quiche 传输层打不开（连接/握手/超时/客户端不可用），open() 捕获后回落 TCP。HTTP 状态码类错误不走这里。 */
private class QuicheH3TransportException : IOException {
    constructor(message: String) : super(message)
    constructor(cause: Throwable) : super(cause)
}
