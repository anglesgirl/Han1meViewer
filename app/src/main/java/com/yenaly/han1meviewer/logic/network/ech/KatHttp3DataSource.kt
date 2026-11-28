package com.yenaly.han1meviewer.logic.network.ech

import android.content.Context
import android.net.Uri
import android.util.Log
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.PlaybackException
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.datasource.HttpDataSource
import dev.kathttp3.KatHttp3Call
import dev.kathttp3.KatHttp3Header
import dev.kathttp3.KatHttp3Request
import dev.kathttp3.KatHttp3StreamEvent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * Media3 [HttpDataSource]，底层走 kathttp3（原生 H3/QUIC），顶掉 CronetDataSource。
 *
 * 桥接方式：ExoPlayer 的 open/read/close 是同步阻塞调用，kathttp3 的
 * executeStreaming 是协程 Flow——用后台协程收集事件流进阻塞队列，
 * read() 再从队列取字节；close() 取消调用。
 *
 * - Range：按 DataSpec.position/length 发 `Range: bytes=`，206 才算成功（position>0 时）；
 * - 重定向：kathttp3 默认跟随（followRedirects，max 10）；
 * - host 改写：与 CdnHostRewriter 同一张表（vdownload.hembed.com → 1497203185.rsc.cdn77.org），
 *   vdownload-8 绝不改写（证书只有它自己）；
 * - 按请求回落：H3 传输层打不开（不支持 H3 的源站如 vdownload-8、握手失败、超时）时，
 *   改用 DefaultHttpDataSource（OkHttp/TCP）重开同一个 DataSpec；HTTP 状态码类错误
 *   （非 2xx、Range 不满足）是服务器明确回答，不回落。
 * - 失败时抛 [HttpDataSource.HttpDataSourceException]，由 ExoPlayer 按既有逻辑处理；
 *   开关关掉时调用方回落 DefaultHttpDataSource（见 ExoPlayerKernel）。
 */
@OptIn(UnstableApi::class)
class KatHttp3DataSource(
    private val context: Context,
    private val defaultRequestProperties: HttpDataSource.RequestProperties,
) : BaseDataSource(true), HttpDataSource {

    private val requestProperties = HttpDataSource.RequestProperties()

    @Volatile
    private var dataSpec: DataSpec? = null

    @Volatile
    private var call: KatHttp3Call? = null

    /** 回落到 TCP 后用的 DefaultHttpDataSource；走 kathttp3 时为 null。 */
    @Volatile
    private var fallbackDataSource: DefaultHttpDataSource? = null

    @Volatile
    private var scope: CoroutineScope? = null

    @Volatile
    private var collectorJob: Job? = null

    /** open() 等响应头的门闩（响应头一到即放行）；每次 open() 重建，收集器只碰自己那一代的。 */
    @Volatile
    private var headersLatch = CountDownLatch(1)

    private val headersRef = AtomicReference<KatHttp3StreamEvent.Headers?>()
    private val openErrorRef = AtomicReference<Throwable?>()
    private val streamErrorRef = AtomicReference<Throwable?>()

    /** 响应体分片队列；流结束时放入 [EOF] 哨兵；每次 open() 重建。 */
    @Volatile
    private var bodyQueue = LinkedBlockingQueue<ByteArray>()

    /** open() 代次：旧收集器被取消后，其 finally 可能晚到，只允许当前代碰共享状态。 */
    private val generation = AtomicLong(0)

    @Volatile
    private var currentChunk: ByteArray? = null

    @Volatile
    private var currentChunkPos = 0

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
        try {
            return openViaKatHttp3(dataSpec, url, headers)
        } catch (e: KatHttp3TransportException) {
            // H3 传输层打不开（vdownload-8 这类不支持 H3 的源站、握手失败、超时）：
            // Cronet 会自动回落 TCP，kathttp3 是纯 H3 没有这个能力，这里手动回落。
            Log.i(TAG, "KatHttp3 open failed, fallback to OkHttp/TCP: $url (${e.message})")
            closeQuietly()
            return openViaFallback(dataSpec, headers)
        }
    }

    private fun openViaKatHttp3(
        dataSpec: DataSpec,
        url: String,
        headers: List<KatHttp3Header>,
    ): Long {
        val client = KatHttp3MediaClient.getOrNull(context)
            ?: throw KatHttp3TransportException("KatHttp3 unavailable")
        val request = KatHttp3Request(method = "GET", url = url, headers = headers)
        val newScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        scope = newScope
        // 这一代的门闩与队列：收集器捕获它们，取消后的 finally 只碰自己这代的对象，
        // 不会误放行下一代 open() 的等待、也不会往下一代队列里塞哨兵。
        val gen = generation.incrementAndGet()
        val latch = headersLatch
        val queue = bodyQueue
        try {
            val c = client.executeStreaming(request)
            call = c
            collectorJob = newScope.launch { collectEvents(c, gen, latch, queue) }
        } catch (e: Exception) {
            closeQuietly()
            throw KatHttp3TransportException(e)
        }
        // 等响应头（kathttp3 握手 + 首包，30 秒上限）。
        val gotHeaders = latch.await(HEADERS_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        openErrorRef.get()?.let { error ->
            closeQuietly()
            throw KatHttp3TransportException(error)
        }
        if (!gotHeaders) {
            closeQuietly()
            throw KatHttp3TransportException("KatHttp3 response headers timeout")
        }
        val headersEvent = headersRef.get()
            ?: run {
                closeQuietly()
                throw KatHttp3TransportException("KatHttp3 no response headers")
            }
        responseCode = headersEvent.status
        responseHeaders = headersEvent.headers
            .groupBy({ it.name.lowercase() }, { it.value })
        if (headersEvent.status !in 200..299) {
            closeQuietly()
            throw HttpDataSource.InvalidResponseCodeException(
                headersEvent.status,
                null,
                null,
                responseHeaders,
                dataSpec,
                ByteArray(0),
            )
        }
        // 要了 Range 却回 200：服务端不支持 Range，seek 会错，直接报错（与 DefaultHttpDataSource 同策略）。
        if (dataSpec.position > 0 && headersEvent.status != 206) {
            closeQuietly()
            throw HttpDataSource.HttpDataSourceException(
                "KatHttp3 Range not satisfied: HTTP ${headersEvent.status}",
                dataSpec,
                PlaybackException.ERROR_CODE_IO_UNSPECIFIED,
                HttpDataSource.HttpDataSourceException.TYPE_OPEN,
            )
        }
        val contentLength = responseHeaders["content-length"]
            ?.firstOrNull()?.toLongOrNull() ?: LENGTH_UNSET
        bytesRemaining = if (dataSpec.length != LENGTH_UNSET) dataSpec.length else contentLength
        opened = true
        transferStarted(dataSpec)
        transferStartedFlag = true
        Log.i(TAG, "KatHttp3 open h3 $url status=${headersEvent.status} bytesRemaining=$bytesRemaining")
        return bytesRemaining
    }

    /**
     * H3 打不开时回落 TCP：用 DefaultHttpDataSource（OkHttp/TCP）重开同一个 DataSpec，
     * Range 与请求头原样带过去（Range 由 DefaultHttpDataSource 按 DataSpec 自己补，
     * 这里只传合并后的其他请求头）。成功后 read()/close() 都走它；再失败就如实抛错。
     */
    private fun openViaFallback(
        dataSpec: DataSpec,
        headers: List<KatHttp3Header>,
    ): Long {
        val props = HttpDataSource.RequestProperties()
        for (header in headers) {
            if (!header.name.equals("Range", ignoreCase = true)) {
                props.set(header.name, header.value)
            }
        }
        val factory = DefaultHttpDataSource.Factory()
        factory.setDefaultRequestProperties(props)
        val fallback = factory.createDataSource()
        val length = try {
            fallback.open(dataSpec)
        } catch (e: Exception) {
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
        Log.i(TAG, "fallback open tcp $uri status=$responseCode bytesRemaining=$bytesRemaining")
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
        val chunk = currentChunk?.takeIf { currentChunkPos < it.size } ?: run {
            val next = try {
                bodyQueue.poll(READ_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                throw HttpDataSource.HttpDataSourceException.createForIOException(
                    IOException(e),
                    requireDataSpec(),
                    HttpDataSource.HttpDataSourceException.TYPE_READ,
                )
            }
            if (next == null) {
                throw HttpDataSource.HttpDataSourceException(
                    "KatHttp3 read timeout",
                    requireDataSpec(),
                    PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT,
                    HttpDataSource.HttpDataSourceException.TYPE_READ,
                )
            }
            if (next === EOF) {
                streamErrorRef.get()?.let { error ->
                    throw HttpDataSource.HttpDataSourceException.createForIOException(
                        IOException(error),
                        requireDataSpec(),
                        HttpDataSource.HttpDataSourceException.TYPE_READ,
                    )
                }
                return C.RESULT_END_OF_INPUT
            }
            currentChunk = next
            currentChunkPos = 0
            next
        }
        val remaining = bytesRemaining
        val maxByRemaining = if (remaining == LENGTH_UNSET) length
        else minOf(length.toLong(), remaining).toInt()
        val toCopy = minOf(maxByRemaining, chunk.size - currentChunkPos)
        chunk.copyInto(buffer, offset, currentChunkPos, currentChunkPos + toCopy)
        currentChunkPos += toCopy
        if (bytesRemaining != LENGTH_UNSET) bytesRemaining -= toCopy
        bytesTransferred(toCopy)
        return toCopy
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
        try {
            call?.cancel()
        } catch (_: Exception) {
        }
        try {
            collectorJob?.cancel()
        } catch (_: Exception) {
        }
        try {
            scope?.cancel()
        } catch (_: Exception) {
        }
        call = null
        collectorJob = null
        scope = null
        // 放行可能还在等响应头的 open()，并让 read() 走到 EOF。
        headersLatch.countDown()
        bodyQueue.offer(EOF)
    }

    /** 同一实例可多次 open()（seek 会复用），每次开流前把上一次的残留状态清掉，并换新门闩/队列。 */
    private fun resetPerOpenState() {
        try {
            fallbackDataSource?.close()
        } catch (_: Exception) {
        }
        fallbackDataSource = null
        headersLatch = CountDownLatch(1)
        bodyQueue = LinkedBlockingQueue()
        headersRef.set(null)
        openErrorRef.set(null)
        streamErrorRef.set(null)
        currentChunk = null
        currentChunkPos = 0
        bytesRemaining = LENGTH_UNSET
        responseCode = -1
        responseHeaders = emptyMap()
        uri = null
        transferStartedFlag = false
        opened = false
    }

    private suspend fun collectEvents(
        call: KatHttp3Call,
        gen: Long,
        latch: CountDownLatch,
        queue: LinkedBlockingQueue<ByteArray>,
    ) {
        try {
            call.events.collect { event ->
                when (event) {
                    is KatHttp3StreamEvent.Headers -> {
                        if (gen == generation.get()) headersRef.set(event)
                        latch.countDown()
                    }
                    is KatHttp3StreamEvent.Body -> {
                        // kathttp3 侧已有字节级流控（maxStreamingBufferedBytesPerStream），
                        // 队列不会无界增长；消费停滞会先触发它自己的超时。
                        queue.offer(event.bytes)
                    }
                }
            }
        } catch (e: Throwable) {
            // 只有当前代才写共享错误状态；过期代的 finally 只放行自己那一代的门闩。
            if (gen == generation.get()) {
                if (latch.count > 0) openErrorRef.set(e) else streamErrorRef.set(e)
            }
        } finally {
            latch.countDown()
            queue.offer(EOF)
        }
    }

    /**
     * 请求头合并（优先级从低到高）：Factory 默认 → 实例属性 → DataSpec；
     * 再按 DataSpec.position/length 补 Range（与 DefaultHttpDataSource 同规则）。
     */
    private fun buildHeaders(dataSpec: DataSpec): List<KatHttp3Header> {
        val merged = LinkedHashMap<String, String>()
        merged.putAll(defaultRequestProperties.snapshot)
        merged.putAll(requestProperties.snapshot)
        merged.putAll(dataSpec.httpRequestHeaders)
        if (!merged.containsKey("Range") &&
            (dataSpec.position > 0 || dataSpec.length != LENGTH_UNSET)
        ) {
            val end = if (dataSpec.length != LENGTH_UNSET) {
                (dataSpec.position + dataSpec.length - 1).toString()
            } else {
                ""
            }
            merged["Range"] = "bytes=${dataSpec.position}-$end"
        }
        return merged.entries.mapNotNull { (name, value) ->
            // KatHttp3Header 构造器对非法名字/值直接抛错，先过滤掉，避免整个请求崩掉。
            if (name.isBlank() || name.any { it <= ' ' || it == ':' } ||
                value.any { it == '\r' || it == '\n' }
            ) {
                Log.w(TAG, "skip invalid header: $name")
                null
            } else {
                KatHttp3Header(name, value)
            }
        }
    }

    /** vdownload.hembed.com → 1497203185.rsc.cdn77.org（与 CdnHostRewriter 同一张表）。 */
    private fun rewriteHost(url: String): String {
        val httpUrl = url.toHttpUrlOrNull() ?: return url
        val alt = CdnHostRewriter.ALTERNATE_HOSTS[httpUrl.host.lowercase()] ?: return url
        return httpUrl.newBuilder().host(alt).build().toString()
    }

    private fun requireDataSpec(): DataSpec =
        dataSpec ?: throw IllegalStateException("KatHttp3DataSource not opened")

    class Factory(private val context: Context) : HttpDataSource.BaseFactory() {
        override fun createDataSourceInternal(
            defaultRequestProperties: HttpDataSource.RequestProperties,
        ): HttpDataSource {
            return KatHttp3DataSource(context.applicationContext, defaultRequestProperties)
        }
    }

    companion object {
        private const val TAG = "KatHttp3DataSource"
        private const val HEADERS_TIMEOUT_SECONDS = 30L
        private const val READ_TIMEOUT_SECONDS = 30L

        /**
         * 未知长度（-1）。注意 Media3 的 `C.LENGTH_UNSET` 是 Int，不能直接与
         * DataSpec.length（Long）比较；这里用同值的 Long 常量。
         */
        private const val LENGTH_UNSET = -1L

        /** 流结束哨兵：零长数组，正常分片不会是零长。 */
        private val EOF = ByteArray(0)
    }
}

/** kathttp3 传输层打不开（连接/握手/超时/客户端不可用），open() 捕获后回落 TCP。HTTP 状态码类错误不走这里。 */
private class KatHttp3TransportException : IOException {
    constructor(message: String) : super(message)
    constructor(cause: Throwable) : super(cause)
}
