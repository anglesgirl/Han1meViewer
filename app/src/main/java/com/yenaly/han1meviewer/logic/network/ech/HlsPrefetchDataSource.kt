package com.yenaly.han1meviewer.logic.network.ech

import android.net.Uri
import android.util.Log
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.HttpDataSource
import java.io.ByteArrayOutputStream

/**
 * HLS 预取观测层（2026-12-05，用户令）。
 *
 * 包在上游 HttpDataSource（OkHttp/H2 或 kathttp3）外面，只做两件事，
 * 不改任何字节、不改传输行为：
 * 1. 看到 .m3u8 清单：把内容攒下来，读全后交给 [HlsSegmentPrefetcher]
 *    解析出分片表（master 只记变体，不主动选）。
 * 2. 看到分片请求：通知预取器「播到第 i 个了」，由它 3 线程并行下
 *    i+1..i+3 进缓存。
 *
 * 实际的分片缓存读写在外层的 CacheDataSource：命中直接读缓存，
 * 未命中才走到这里、再走上游。本层只观测、不缓存、不预取，
 * 预取失败/解析失败都只记日志，播放不受影响。
 */
@OptIn(UnstableApi::class)
class HlsPrefetchDataSource(
    private val upstream: HttpDataSource,
    private val prefetcher: HlsSegmentPrefetcher,
) : BaseDataSource(true), HttpDataSource {

    private val requestProperties = HttpDataSource.RequestProperties()

    @Volatile
    private var dataSpec: DataSpec? = null

    @Volatile
    private var uri: Uri? = null

    @Volatile
    private var isPlaylist = false

    private var playlistBuffer: ByteArrayOutputStream? = null

    @Volatile
    private var playlistNotified = false

    override fun open(dataSpec: DataSpec): Long {
        this.dataSpec = dataSpec
        transferInitializing(dataSpec)
        val url = dataSpec.uri.toString()
        uri = dataSpec.uri
        isPlaylist = url.contains(".m3u8")
        playlistNotified = false
        playlistBuffer = if (isPlaylist) ByteArrayOutputStream() else null
        val length = upstream.open(dataSpec)
        if (!isPlaylist) {
            // 分片/密钥请求：通知预取器播到这一个了，触发后面 3 个并行预取。
            // 密钥 URI 也走这里（不是 .m3u8），同样触发预取，无害。
            try {
                prefetcher.onSegmentRequested(url)
            } catch (e: Exception) {
                Log.i(TAG, "onSegmentRequested failed: ${e.message}")
            }
        }
        transferStarted(dataSpec)
        return length
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        val n = upstream.read(buffer, offset, length)
        if (n > 0) {
            bytesTransferred(n)
            if (isPlaylist) {
                try {
                    playlistBuffer?.write(buffer, offset, n)
                } catch (_: Exception) {
                }
            }
        } else if (n == C.RESULT_END_OF_INPUT) {
            notifyPlaylistIfNeeded()
        }
        return n
    }

    override fun getUri(): Uri? = uri ?: upstream.uri

    override fun getResponseCode(): Int = upstream.responseCode

    override fun getResponseHeaders(): Map<String, List<String>> = upstream.responseHeaders

    override fun setRequestProperty(name: String, value: String) {
        requestProperties.set(name, value)
        upstream.setRequestProperty(name, value)
    }

    override fun clearRequestProperty(name: String) {
        requestProperties.remove(name)
        upstream.clearRequestProperty(name)
    }

    override fun clearAllRequestProperties() {
        requestProperties.clear()
        upstream.clearAllRequestProperties()
    }

    override fun close() {
        notifyPlaylistIfNeeded()
        try {
            upstream.close()
        } catch (_: Exception) {
        }
    }

    /** 清单读全（EOF 或 close）后把攒下的内容交给预取器解析，只发一次。 */
    private fun notifyPlaylistIfNeeded() {
        if (!isPlaylist || playlistNotified) return
        playlistNotified = true
        val content = try {
            playlistBuffer?.toString(Charsets.UTF_8.name())?.takeIf { it.isNotEmpty() }
        } catch (_: Exception) {
            null
        }
        playlistBuffer = null
        val url = uri?.toString() ?: return
        if (content == null) return
        try {
            prefetcher.onPlaylist(url, content)
        } catch (e: Exception) {
            Log.i(TAG, "onPlaylist failed: ${e.message}")
        }
    }

    class Factory(
        private val upstreamFactory: HttpDataSource.Factory,
        private val prefetcher: HlsSegmentPrefetcher,
    ) : HttpDataSource.BaseFactory() {
        override fun createDataSourceInternal(
            defaultRequestProperties: HttpDataSource.RequestProperties,
        ): HttpDataSource {
            val upstream = upstreamFactory.createDataSource()
            return HlsPrefetchDataSource(upstream, prefetcher)
        }
    }

    companion object {
        private const val TAG = "HlsPrefetchDataSource"
    }
}
