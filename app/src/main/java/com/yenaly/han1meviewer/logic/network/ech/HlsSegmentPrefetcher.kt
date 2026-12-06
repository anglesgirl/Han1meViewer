package com.yenaly.han1meviewer.logic.network.ech

import android.content.Context
import android.net.Uri
import android.os.SystemClock
import android.util.Log
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.database.StandaloneDatabaseProvider
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.cache.CacheDataSource
import androidx.media3.datasource.cache.CacheKeyFactory
import androidx.media3.datasource.cache.CacheWriter
import androidx.media3.datasource.cache.LeastRecentlyUsedCacheEvictor
import androidx.media3.datasource.cache.SimpleCache
import androidx.media3.datasource.okhttp.OkHttpDataSource
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import java.io.File
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * HLS（m3u8）分片并行预取器（2026-12-05，用户令）。
 *
 * 背景：javchu 站拿到的视频是 m3u8（HLS），ExoPlayer 顺序下一个分片一个下，
 * CDN77 单连接慢，缓冲跟不上。MP4 的 4 线程 Range（ParallelRangeDataSource）
 * 不适用 m3u8——分片是独立的小文件，要并行下的是「后面几个分片」。
 *
 * 原理：播放器请求第 i 个分片时，3 线程并行下 i+1..i+3 进本地磁盘缓存
 * （SimpleCache），播放器随后请求直接读缓存（CacheDataSource 命中），
 * 不再向上游发请求。分片 URL 从 m3u8 清单里取（master 清单只记变体、
 * 不主动选，跟着 ExoPlayer 实际取的那个变体走）；#EXT-X-KEY / #EXT-X-MAP
 * 的 URI 也预取，首个分片解密不用等它现取。
 *
 * - 传输层与现在一致：预取走 OkHttp/H2（HDns + CdnHostRewriter），头
 *   （Referer 等）与播放器请求同一份。
 * - 预取失败不影响播放：CacheWriter 抛错只记日志，播放器请求该分片时
 *   CacheDataSource 命中失败会自己向上游再取一次。
 * - 只对本轮播放生效：release() 关线程池、清本轮状态；磁盘缓存（SimpleCache）
 *   是应用级单例、LRU 256MB，多轮播放共用。
 */
@OptIn(UnstableApi::class)
class HlsSegmentPrefetcher(
    context: Context,
    private val okHttpClient: OkHttpClient,
    private val cache: SimpleCache,
    headers: Map<String, String>,
) {

    /** 预取下载用的 CacheDataSource 工厂：读穿缓存、未命中走 OkHttp/H2 上游并写缓存。 */
    private val cacheDataSourceFactory: CacheDataSource.Factory =
        CacheDataSource.Factory()
            .setCache(cache)
            .setUpstreamDataSourceFactory(
                OkHttpDataSource.Factory(okHttpClient).apply {
                    setDefaultRequestProperties(headers)
                },
            )
            .setCacheKeyFactory(CacheKeyFactory.DEFAULT)
            .setFlags(CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR)

    private val executor: ExecutorService = Executors.newFixedThreadPool(THREAD_COUNT)

    /** 变体清单 URL → 有序分片 URL 表（只记 ExoPlayer 实际取过的变体）。 */
    private val playlists = HashMap<String, List<String>>()

    /** 本轮已提交/已完成预取的 URL（防重复提交）。 */
    private val inFlight = HashSet<String>()
    private val prefetched = HashSet<String>()

    @Volatile
    private var released = false

    /** master 清单里记下的变体 URL（仅记录，不主动取，等播放器自己选）。 */
    private val variantUrls = HashSet<String>()

    /**
     * 播放器刚取完一份 m3u8 清单（内容已读全）时调用。
     * master 清单只记变体；变体清单解析出分片表 + 密钥/初始化段并预取后者。
     */
    fun onPlaylist(playlistUrl: String, content: String) {
        if (released) return
        try {
            val base = playlistUrl.toHttpUrlOrNull() ?: return
            val lines = content.lines()
            val isMaster = lines.any { it.startsWith("#EXT-X-STREAM-INF") }
            if (isMaster) {
                synchronized(this) {
                    var i = 0
                    while (i < lines.size) {
                        if (lines[i].startsWith("#EXT-X-STREAM-INF") && i + 1 < lines.size) {
                            val ref = lines[i + 1].trim()
                            if (ref.isNotEmpty() && !ref.startsWith("#")) {
                                base.resolve(ref)?.toString()?.let { variantUrls.add(it) }
                            }
                            i += 2
                        } else {
                            i += 1
                        }
                    }
                }
                Log.i(TAG, "master playlist $playlistUrl variants=${variantUrls.size}")
                return
            }
            val segments = ArrayList<String>()
            val auxUris = ArrayList<String>()
            for (line in lines) {
                val trimmed = line.trim()
                when {
                    trimmed.startsWith("#EXT-X-KEY") || trimmed.startsWith("#EXT-X-MAP") -> {
                        extractUri(trimmed)?.let { ref ->
                            base.resolve(ref)?.toString()?.let { auxUris.add(it) }
                        }
                    }
                    trimmed.isNotEmpty() && !trimmed.startsWith("#") -> {
                        base.resolve(trimmed)?.toString()?.let { segments.add(it) }
                    }
                }
            }
            if (segments.isEmpty()) return
            synchronized(this) {
                playlists[playlistUrl] = segments
            }
            Log.i(TAG, "variant playlist $playlistUrl segments=${segments.size}")
            // 密钥/初始化段先下好，第一个分片解密不用等它现取。
            for (uri in auxUris) {
                prefetchOne(uri)
            }
        } catch (e: Exception) {
            Log.i(TAG, "onPlaylist parse failed $playlistUrl: ${e.message}")
        }
    }

    /**
     * 播放器请求某个分片时调用：在该分片所属的清单里定位下标，
     * 3 线程并行下后面 [PREFETCH_AHEAD] 个分片进缓存。
     */
    fun onSegmentRequested(segmentUrl: String) {
        if (released) return
        val (segments, index) = synchronized(this) {
            var found: List<String>? = null
            var foundIndex = -1
            for ((_, list) in playlists) {
                val i = list.indexOf(segmentUrl)
                if (i >= 0) {
                    found = list
                    foundIndex = i
                    break
                }
            }
            Pair(found, foundIndex)
        }
        if (segments == null || index < 0) return
        for (offset in 1..PREFETCH_AHEAD) {
            val next = index + offset
            if (next >= segments.size) break
            prefetchOne(segments[next])
        }
    }

    /** 提交一个分片/密钥的并行预取任务（已缓存/已提交的不重复下）。 */
    private fun prefetchOne(url: String) {
        synchronized(this) {
            if (released) return
            if (url in inFlight || url in prefetched) return
            inFlight.add(url)
        }
        executor.execute {
            val t0 = SystemClock.elapsedRealtime()
            try {
                val dataSpec = DataSpec(Uri.parse(url), 0, C.LENGTH_UNSET.toLong())
                // Media3 1.11.0 的 CacheWriter 吃的是 CacheDataSource（不是 Cache +
                // DataSource）：读穿它，未命中走上游、读到的字节顺手写进缓存。
                val cacheDataSource = cacheDataSourceFactory.createDataSource()
                CacheWriter(cacheDataSource, dataSpec, null, null).cache()
                synchronized(this) {
                    prefetched.add(url)
                }
                DiagLog.log("hls", "prefetch done ${DiagLog.sanitize(url)} ${SystemClock.elapsedRealtime() - t0}ms")
                Log.i(TAG, "prefetch done $url")
            } catch (e: Exception) {
                // 预取失败不影响播放；播放器请求时 CacheDataSource 会再取一次。
                DiagLog.log("hls", "prefetch FAIL ${e.javaClass.simpleName} ${SystemClock.elapsedRealtime() - t0}ms ${DiagLog.sanitize(url)}")
                Log.i(TAG, "prefetch failed $url: ${e.message}")
            } finally {
                synchronized(this) {
                    inFlight.remove(url)
                }
            }
        }
    }

    fun release() {
        released = true
        try {
            executor.shutdownNow()
        } catch (_: Exception) {
        }
        synchronized(this) {
            playlists.clear()
            inFlight.clear()
            prefetched.clear()
            variantUrls.clear()
        }
    }

    companion object {
        private const val TAG = "HlsSegmentPrefetcher"

        /** 并行预取线程数（与 MP4 的 4 线程分开，HLS 用 3 线程）。 */
        private const val THREAD_COUNT = 3

        /** 每次往前预取几个分片。 */
        private const val PREFETCH_AHEAD = 3

        /** 从 #EXT-X-KEY / #EXT-X-MAP 行里取 URI="..."。 */
        private val URI_PATTERN = Regex("""URI="([^"]+)"""")

        private fun extractUri(line: String): String? =
            URI_PATTERN.find(line)?.groupValues?.getOrNull(1)
    }
}

/**
 * HLS 磁盘缓存（应用级单例）。
 *
 * SimpleCache 同一个目录只能有一个实例，多建会冲突，所以这里单例持有、
 * 随应用生命周期存在、不主动 release。LRU 上限 256MB，旧分片自动淘汰。
 * 缓存键默认就是分片 URL（CacheKeyFactory.DEFAULT），预取写入与
 * CacheDataSource 读取用同一把键，命中才对得上。
 */
object HlsCache {
    private const val CACHE_MAX_BYTES = 256L * 1024L * 1024L

    @Volatile
    private var cache: SimpleCache? = null

    fun get(context: Context): SimpleCache {
        return cache ?: synchronized(this) {
            cache ?: SimpleCache(
                File(context.cacheDir, "hls-cache"),
                LeastRecentlyUsedCacheEvictor(CACHE_MAX_BYTES),
                StandaloneDatabaseProvider(context.applicationContext),
            ).also { cache = it }
        }
    }
}
