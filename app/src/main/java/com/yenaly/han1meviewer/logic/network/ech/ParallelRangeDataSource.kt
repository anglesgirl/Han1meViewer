package com.yenaly.han1meviewer.logic.network.ech

import android.content.Context
import android.net.Uri
import android.os.SystemClock
import android.util.Log
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.HttpDataSource
import androidx.media3.datasource.okhttp.OkHttpDataSource
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * MP4（progressive）4 线程分段并行下载 DataSource（2026-12-05，用户令）。
 *
 * 原理：把文件按字节切成 4 段，每段一个线程用 HTTP Range 并行下载（OkHttp/H2，
 * 与 H2 视频源同一配置：HDns + CdnHostRewriter），写到 cacheDir 临时文件；
 * read() 按顺序从临时文件取字节，取不到就等（30 秒上限）。CDN77 单连接慢，
 * 4 路并行能把总带宽跑起来。
 *
 * - 只用于 MP4（ProgressiveMediaSource）；m3u8（HLS）不走这里（分片并行是另一套）。
 * - Range 不支持 / 拿不到总长度 / 探测失败时，内部回落单线程 OkHttpDataSource，
 *   播放不受影响（与视频单线程源的回落同策略）。
 * - seek 时 ExoPlayer 会重新 open()：取消旧下载、删旧临时文件、从新位置重切 4 段。
 * - 临时文件只在播放期间存在，close() 即删；大文件不进内存，不会 OOM。
 */
@OptIn(UnstableApi::class)
class ParallelRangeDataSource(
    private val context: Context,
    private val okHttpClient: OkHttpClient,
    private val defaultRequestProperties: HttpDataSource.RequestProperties,
) : BaseDataSource(true), HttpDataSource {

    private val requestProperties = HttpDataSource.RequestProperties()

    @Volatile
    private var dataSpec: DataSpec? = null

    @Volatile
    private var uri: Uri? = null

    @Volatile
    private var responseCode = -1

    @Volatile
    private var responseHeaders: Map<String, List<String>> = emptyMap()

    @Volatile
    private var bytesRemaining: Long = LENGTH_UNSET

    @Volatile
    private var opened = false

    private val closed = AtomicBoolean(false)

    /** 回落到单线程后用的 OkHttpDataSource；并行下载时为 null。 */
    @Volatile
    private var fallbackDataSource: OkHttpDataSource? = null

    /** 并行下载用的临时文件（cacheDir）；回落时为 null。 */
    @Volatile
    private var tempFile: File? = null

    @Volatile
    private var tempRaf: RandomAccessFile? = null

    /** 4 段的 [start, end)（文件内偏移，相对于 DataSpec.position）。 */
    @Volatile
    private var ranges: List<LongRange> = emptyList()

    /** 每段已下载字节数（从段首起连续）；read() 靠它判断某段字节是否已就绪。 */
    private val rangeProgress = Array(THREAD_COUNT) { AtomicLong(0) }

    /** open() 代数：每次 open() +1。下载线程只认自己那一代的 RAF 与错误，
     * 旧代线程写新文件、旧代错误污染新 open，是“有时能播有时不能播”的根因。 */
    private val openGeneration = AtomicLong(0)

    @Volatile
    private var currentGeneration: Long = 0

    @Volatile
    private var executor: ExecutorService? = null

    @Volatile
    private var readPos: Long = 0

    @Volatile
    private var totalBytes: Long = 0

    private val downloadError = AtomicReference<Throwable?>()

    /** 下载进度变化时 notify；read() 等数据时 wait 在这把锁上。 */
    private val progressLock = Object()

    /**
     * 探测专用客户端：只取 1 字节，超时必须短（连接 3 秒 / 读取 5 秒）——
     * 节点不通时几秒就认失败回落单线程，别让用户干等几十秒（2026-12-06
     * 真机日志：共用 client 15s/30s 超时下探测拖到 49 秒才失败）。
     * 从共用的 okHttpClient 派生（newBuilder），DNS（HDns）与拦截器
     * （CdnHostRewriter）原样保留，只改超时；视频下载本身仍用 okHttpClient。
     */
    private val probeClient: OkHttpClient by lazy {
        okHttpClient.newBuilder()
            .connectTimeout(3, TimeUnit.SECONDS)
            .readTimeout(5, TimeUnit.SECONDS)
            .build()
    }

    /** 最近一次探测失败的原因（异常类名 / http=状态码 / no-content-range 等），仅用于诊断日志。 */
    @Volatile
    private var lastProbeReason: String? = null

    /** 最近一次探测的协商协议（h2 / http/1.1），仅用于诊断日志：判断首字节慢是没复用上还是节点本身慢。 */
    @Volatile
    private var lastProbeProtocol: String? = null

    /** 本次 open() 开始的时间（elapsedRealtime），首字节/首读日志的计时起点。 */
    @Volatile
    private var openStartMs: Long = 0

    /** read() 是否已返回过数据（只记一次首读时间；seek 重开后重新记）。 */
    @Volatile
    private var firstReadLogged = false

    override fun open(dataSpec: DataSpec): Long {
        openStartMs = SystemClock.elapsedRealtime()
        this.dataSpec = dataSpec
        closed.set(false)
        resetPerOpenState()
        transferInitializing(dataSpec)
        val url = rewriteHost(dataSpec.uri.toString())
        uri = Uri.parse(url)
        val headers = buildHeaders(dataSpec)
        val probeStart = SystemClock.elapsedRealtime()
        val cachedTotal = cachedProbeTotal(url)
        val total = cachedTotal ?: probeTotalLength(url, dataSpec, headers)?.also { putProbeCache(url, it) }
        val probeMs = SystemClock.elapsedRealtime() - probeStart
        if (total == null) {
            // Range 不支持 / 拿不到总长度：回落单线程，不影响播放。
            DiagLog.log("mp4", "probe FAIL ${probeMs}ms reason=${lastProbeReason ?: "?"} -> single-thread ${DiagLog.sanitize(url)}")
            Log.i(TAG, "Range not supported, fallback to single-thread OkHttp: $url")
            return openViaFallback(dataSpec)
        }
        val end = if (dataSpec.length != LENGTH_UNSET) {
            dataSpec.position + dataSpec.length
        } else {
            total
        }
        val toDownload = end - dataSpec.position
        if (toDownload <= 0) {
            DiagLog.log("mp4", "probe ok total=$total ${probeMs}ms but toDownload=$toDownload -> single-thread ${DiagLog.sanitize(url)}")
            return openViaFallback(dataSpec)
        }
        // 文件太小就不值得 4 线程（每段 < 256KB），直接单线程。
        if (toDownload < MIN_PARALLEL_BYTES) {
            DiagLog.log("mp4", "probe ok total=$total ${probeMs}ms small file ${toDownload}B -> single-thread ${DiagLog.sanitize(url)}")
            return openViaFallback(dataSpec)
        }
        val opened = openViaParallel(dataSpec, url, headers, total, toDownload)
        DiagLog.log("mp4", "parallel open total=$toDownload ranges=${ranges.size} probe=${probeMs}ms${if (cachedTotal != null) " cached" else " proto=${lastProbeProtocol ?: "?"}"} ${DiagLog.sanitize(url)}")
        return opened
    }

    /**
     * 探测结果内存缓存：完整 URL（脱敏前，只放内存不落盘）→ 总长度。
     * 预加载与起播是两个内核/两个 DataSource 实例，实例级缓存跨不过去，
     * 只有进程级缓存能让第二次 open 省掉约 1 秒探测。只记探测成功的；
     * 万一缓存的总长度不对，range 请求失败走现有回落单线程。
     */
    private fun cachedProbeTotal(url: String): Long? {
        val entry = probeCache[url] ?: return null
        if (SystemClock.elapsedRealtime() - entry.probedAtMs > PROBE_CACHE_TTL_MS) {
            probeCache.remove(url)
            return null
        }
        return entry.totalBytes
    }

    private fun putProbeCache(url: String, totalBytes: Long) {
        if (probeCache.size > PROBE_CACHE_MAX_ENTRIES) probeCache.clear()
        probeCache[url] = ProbeEntry(totalBytes, SystemClock.elapsedRealtime())
    }

    /**
     * 探测总长度：发 `Range: bytes=<pos>-<pos>`（只取 1 字节），读
     * `Content-Range: bytes <first>-<last>/<total>` 里的 total。
     * 回 206 且有 total 才算支持 Range；否则回 null（回落单线程）。
     * 探测只取 1 字节，走探测专用 probeClient（3s/5s 短超时），不走共用的
     * okHttpClient（15s/30s，节点不通会拖几十秒）。
     * 失败原因记进 [lastProbeReason]（异常类名 / http 状态码 / 无 Content-Range 等）。
     */
    private fun probeTotalLength(
        url: String,
        dataSpec: DataSpec,
        headers: Map<String, String>,
    ): Long? {
        lastProbeReason = null
        val requestBuilder = Request.Builder().url(url)
        for ((name, value) in headers) {
            if (!name.equals("Range", ignoreCase = true)) {
                requestBuilder.header(name, value)
            }
        }
        requestBuilder.header("Range", "bytes=${dataSpec.position}-${dataSpec.position}")
        return try {
            probeClient.newCall(requestBuilder.build()).execute().use { response ->
                if (response.code != 206) {
                    lastProbeReason = "http=${response.code}"
                    return null
                }
                val contentRange = response.header("Content-Range")
                if (contentRange == null) {
                    lastProbeReason = "no-content-range"
                    return null
                }
                // 形如 "bytes 0-0/12345678"
                val total = contentRange.substringAfterLast('/').toLongOrNull()
                if (total == null) {
                    lastProbeReason = "bad-content-range"
                    return null
                }
                if (total <= 0) {
                    lastProbeReason = "total=$total"
                    return null
                }
                responseCode = response.code
                responseHeaders = response.headers.toMultimap()
                // 协商到的协议：h2 才能多路复用、range 复用探测的连接；
                // http/1.1 时每路 range 都得单独建连，首字节慢就另有原因。
                lastProbeProtocol = response.protocol.toString()
                total
            }
        } catch (e: Exception) {
            lastProbeReason = e.javaClass.simpleName
            Log.i(TAG, "probe total length failed: ${e.message}")
            null
        }
    }

    private fun openViaParallel(
        dataSpec: DataSpec,
        url: String,
        headers: Map<String, String>,
        totalSize: Long,
        toDownload: Long,
    ): Long {
        val file = File(context.cacheDir, "parallel-range-${UUID.randomUUID()}.tmp")
        val raf = try {
            RandomAccessFile(file, "rw").apply { setLength(toDownload) }
        } catch (e: Exception) {
            DiagLog.log("mp4", "temp file create FAIL -> single-thread ${DiagLog.sanitize(url)}")
            Log.i(TAG, "create temp file failed, fallback: ${e.message}")
            return openViaFallback(dataSpec)
        }
        tempFile = file
        tempRaf = raf
        totalBytes = toDownload
        // 新一代：旧代下载线程看到代数不对就停，不写新文件、不报旧错。
        val generation = openGeneration.incrementAndGet()
        currentGeneration = generation
        // 4 段尽量均分，最后一段收尾。
        val perRange = (toDownload + THREAD_COUNT - 1) / THREAD_COUNT
        val list = ArrayList<LongRange>(THREAD_COUNT)
        var start = 0L
        for (i in 0 until THREAD_COUNT) {
            val end = minOf(start + perRange, toDownload)
            if (start >= end) break
            list.add(start until end)
            start = end
        }
        ranges = list
        val exec = Executors.newFixedThreadPool(list.size)
        executor = exec
        for ((index, range) in list.withIndex()) {
            exec.execute { downloadRange(index, range, url, headers, dataSpec.position, generation, raf) }
        }
        bytesRemaining = toDownload
        opened = true
        transferStarted(dataSpec)
        Log.i(TAG, "parallel open $url total=$toDownload ranges=${list.size}")
        return bytesRemaining
    }

    /** 下一段：Range bytes=<绝对位置>-<绝对位置>，边读边写临时文件对应偏移。
     * 只写自己那一代的 RAF（构造时传入），代数变了（seek/重开）立刻停，
     * 绝不写新 open 的文件；报错也只在自己还是当前代时才记。 */
    private fun downloadRange(
        index: Int,
        range: LongRange,
        url: String,
        headers: Map<String, String>,
        basePosition: Long,
        generation: Long,
        raf: RandomAccessFile,
    ) {
        val rangeStart = basePosition + range.first
        val rangeEnd = basePosition + range.last + 1 // LongRange 是闭区间，转半开
        val requestBuilder = Request.Builder().url(url)
        for ((name, value) in headers) {
            if (!name.equals("Range", ignoreCase = true)) {
                requestBuilder.header(name, value)
            }
        }
        requestBuilder.header("Range", "bytes=$rangeStart-${rangeEnd - 1}")
        val rangeLength = rangeEnd - rangeStart
        val t0 = SystemClock.elapsedRealtime()
        try {
            okHttpClient.newCall(requestBuilder.build()).execute().use { response ->
                if (response.code != 206) {
                    throw IOException("Range request HTTP ${response.code}")
                }
                val body = response.body ?: throw IOException("Empty body for range $index")
                val source = body.source()
                val buf = ByteArray(64 * 1024)
                var written = 0L
                var firstDataLogged = false
                while (!closed.get() && generation == currentGeneration) {
                    val n = source.read(buf)
                    if (n == -1) break
                    synchronized(raf) {
                        raf.seek(range.first + written)
                        raf.write(buf, 0, n)
                    }
                    if (!firstDataLogged) {
                        firstDataLogged = true
                        DiagLog.log("mp4", "range $index first-data ${SystemClock.elapsedRealtime() - openStartMs}ms after open proto=${response.protocol}")
                    }
                    written += n
                    rangeProgress[index].set(written)
                    synchronized(progressLock) { progressLock.notifyAll() }
                }
                if (written >= rangeLength) {
                    DiagLog.log("mp4", "range $index done ${written}B ${SystemClock.elapsedRealtime() - t0}ms")
                }
            }
        } catch (e: Exception) {
            if (!closed.get() && generation == currentGeneration) {
                downloadError.compareAndSet(null, e)
                synchronized(progressLock) { progressLock.notifyAll() }
                DiagLog.log("mp4", "range $index FAIL ${e.javaClass.simpleName} ${SystemClock.elapsedRealtime() - t0}ms")
                Log.i(TAG, "range $index download failed: ${e.message}")
            }
        }
    }

    /**
     * 并行下载中途失败/超时：停掉并行、删临时文件，从当前读位置（basePosition +
     * readPos）起用单线程 OkHttp 续下，之后 read() 全部走 fallback。
     * 返回本次 read() 应给播放器的数据（直接从 fallback 读一笔）。
     */
    private fun switchToFallbackAndRead(buffer: ByteArray, offset: Int, length: Int, reason: String): Int {
        DiagLog.log("mp4", "parallel $reason -> single-thread resume at readPos=$readPos")
        val spec = requireDataSpec()
        val fallback = synchronized(progressLock) {
            fallbackDataSource?.let { return it.read(buffer, offset, length) }
            // 停并行、清临时文件（注意：不能调 close()，它会置 closed=true 导致
            // 整个 DataSource 认为已关闭；这里只停下载线程与文件）。
            try {
                executor?.shutdownNow()
            } catch (_: Exception) {
            }
            executor = null
            try {
                tempRaf?.close()
            } catch (_: Exception) {
            }
            tempRaf = null
            try {
                tempFile?.delete()
            } catch (_: Exception) {
            }
            tempFile = null
            val factory = OkHttpDataSource.Factory(okHttpClient)
            val props = LinkedHashMap<String, String>()
            props.putAll(defaultRequestProperties.snapshot)
            props.putAll(requestProperties.snapshot)
            factory.setDefaultRequestProperties(props)
            val ds = factory.createDataSource()
            val resumeSpec = spec.buildUpon()
                .setPosition(spec.position + readPos)
                .setLength(if (bytesRemaining == LENGTH_UNSET) LENGTH_UNSET else bytesRemaining)
                .build()
            try {
                ds.open(resumeSpec)
            } catch (e: Exception) {
                try {
                    ds.close()
                } catch (_: Exception) {
                }
                throw HttpDataSource.HttpDataSourceException.createForIOException(
                    IOException(e),
                    spec,
                    HttpDataSource.HttpDataSourceException.TYPE_READ,
                )
            }
            fallbackDataSource = ds
            uri = ds.uri
            responseCode = ds.responseCode
            responseHeaders = ds.responseHeaders
            ds
        }
        val n = fallback.read(buffer, offset, length)
        if (n > 0) {
            logFirstReadOnce()
            readPos += n
            if (bytesRemaining != LENGTH_UNSET) bytesRemaining -= n
            bytesTransferred(n)
        }
        return n
    }

    /** read() 第一次返回数据时记一行（只记一次；seek 重开后重新记）。 */
    private fun logFirstReadOnce() {
        if (!firstReadLogged) {
            firstReadLogged = true
            DiagLog.log("mp4", "first-read ${SystemClock.elapsedRealtime() - openStartMs}ms after open")
        }
    }

    private fun openViaFallback(dataSpec: DataSpec): Long {
        val factory = OkHttpDataSource.Factory(okHttpClient)
        val props = LinkedHashMap<String, String>()
        props.putAll(defaultRequestProperties.snapshot)
        props.putAll(requestProperties.snapshot)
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
        DiagLog.log("mp4", "single-thread open status=$responseCode bytesRemaining=$bytesRemaining ${DiagLog.sanitize(uri.toString())}")
        Log.i(TAG, "fallback open single-thread $uri status=$responseCode bytesRemaining=$bytesRemaining")
        return bytesRemaining
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        fallbackDataSource?.let { fallback ->
            val n = fallback.read(buffer, offset, length)
            if (n > 0) {
                logFirstReadOnce()
                if (bytesRemaining != LENGTH_UNSET) bytesRemaining -= n
                bytesTransferred(n)
            }
            return n
        }
        if (bytesRemaining == 0L) return C.RESULT_END_OF_INPUT
        val toRead = minOf(length.toLong(), bytesRemaining).toInt()
        if (toRead <= 0) return C.RESULT_END_OF_INPUT
        // 等 [readPos, readPos+toRead) 的字节全部就绪（30 秒上限）。
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(READ_TIMEOUT_SECONDS)
        synchronized(progressLock) {
            while (!isAvailable(readPos, readPos + toRead)) {
                downloadError.get()?.let { error ->
                    // 并行下载失败（比如某段 Range 被拒）：不要直接抛错杀播放，
                    // 回落单线程 OkHttp 从当前读位置续下（网页就是单线程，能播）。
                    Log.i(TAG, "parallel download failed, fallback to single-thread: ${error.message}")
                    return switchToFallbackAndRead(buffer, offset, length, "range-error")
                }
                if (closed.get()) return C.RESULT_END_OF_INPUT
                val remaining = deadline - System.nanoTime()
                if (remaining <= 0) {
                    // 等数据超时：并行可能卡住了，同样回落单线程续下。
                    Log.i(TAG, "parallel read timeout, fallback to single-thread")
                    return switchToFallbackAndRead(buffer, offset, length, "read-timeout-30s")
                }
                try {
                    progressLock.wait(TimeUnit.NANOSECONDS.toMillis(remaining))
                } catch (e: InterruptedException) {
                    Thread.currentThread().interrupt()
                    throw HttpDataSource.HttpDataSourceException.createForIOException(
                        IOException(e),
                        requireDataSpec(),
                        HttpDataSource.HttpDataSourceException.TYPE_READ,
                    )
                }
            }
        }
        val raf = tempRaf ?: return C.RESULT_END_OF_INPUT
        val n = synchronized(raf) {
            raf.seek(readPos)
            raf.read(buffer, offset, toRead)
        }
        if (n <= 0) return C.RESULT_END_OF_INPUT
        logFirstReadOnce()
        readPos += n
        bytesRemaining -= n
        bytesTransferred(n)
        return n
    }

    /** [from, to) 是否已全部下载就绪（每段从段首连续下载，进度即连续前缀）。 */
    private fun isAvailable(from: Long, to: Long): Boolean {
        for ((index, range) in ranges.withIndex()) {
            val overlapStart = maxOf(from, range.first)
            val overlapEnd = minOf(to, range.last + 1)
            if (overlapStart >= overlapEnd) continue
            val need = overlapEnd - range.first
            if (rangeProgress[index].get() < need) return false
        }
        return true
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
        opened = false
    }

    private fun closeQuietly() {
        try {
            executor?.shutdownNow()
        } catch (_: Exception) {
        }
        executor = null
        synchronized(progressLock) { progressLock.notifyAll() }
        try {
            tempRaf?.close()
        } catch (_: Exception) {
        }
        tempRaf = null
        try {
            tempFile?.delete()
        } catch (_: Exception) {
        }
        tempFile = null
    }

    /** seek 会复用同一实例重新 open()：清掉上一轮的下载与临时文件。 */
    private fun resetPerOpenState() {
        closeQuietly()
        closed.set(false)
        try {
            fallbackDataSource?.close()
        } catch (_: Exception) {
        }
        fallbackDataSource = null
        ranges = emptyList()
        for (progress in rangeProgress) progress.set(0)
        downloadError.set(null)
        firstReadLogged = false
        readPos = 0
        totalBytes = 0
        bytesRemaining = LENGTH_UNSET
        responseCode = -1
        responseHeaders = emptyMap()
        uri = null
        opened = false
    }

    private fun buildHeaders(dataSpec: DataSpec): Map<String, String> {
        val merged = LinkedHashMap<String, String>()
        merged.putAll(defaultRequestProperties.snapshot)
        merged.putAll(requestProperties.snapshot)
        merged.putAll(dataSpec.httpRequestHeaders)
        return merged
    }

    /** vdownload.hembed.com → 1497203185.rsc.cdn77.org（与 CdnHostRewriter 同一张表）。 */
    private fun rewriteHost(url: String): String {
        val httpUrl = url.toHttpUrlOrNull() ?: return url
        val alt = CdnHostRewriter.ALTERNATE_HOSTS[httpUrl.host.lowercase()] ?: return url
        return httpUrl.newBuilder().host(alt).build().toString()
    }

    private fun requireDataSpec(): DataSpec =
        dataSpec ?: throw IllegalStateException("ParallelRangeDataSource not opened")

    class Factory(
        private val context: Context,
        private val okHttpClient: OkHttpClient,
    ) : HttpDataSource.BaseFactory() {
        override fun createDataSourceInternal(
            defaultRequestProperties: HttpDataSource.RequestProperties,
        ): HttpDataSource {
            return ParallelRangeDataSource(
                context.applicationContext,
                okHttpClient,
                defaultRequestProperties,
            )
        }
    }

    companion object {
        private const val TAG = "ParallelRangeDataSource"
        private const val THREAD_COUNT = 4
        private const val READ_TIMEOUT_SECONDS = 30L
        private const val LENGTH_UNSET = -1L
        /** 小于 1MB 不值得 4 线程，直接单线程。 */
        private const val MIN_PARALLEL_BYTES = 1024L * 1024L
        /** 探测结果缓存 TTL：5 分钟（CDN 节点 IP 会变，别缓存太久）。 */
        private const val PROBE_CACHE_TTL_MS = 5 * 60 * 1000L
        /** 探测缓存上限条数，超了整清（内存缓存，宁可丢了重探）。 */
        private const val PROBE_CACHE_MAX_ENTRIES = 128
        /** 探测结果缓存（进程级，见 [cachedProbeTotal]）。 */
        private val probeCache = ConcurrentHashMap<String, ProbeEntry>()

        private data class ProbeEntry(val totalBytes: Long, val probedAtMs: Long)
    }
}
