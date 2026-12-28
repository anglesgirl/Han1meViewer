package com.yenaly.han1meviewer.ui.player.kernel

import android.app.ActivityManager
import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.Surface
import androidx.annotation.OptIn
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.Timeline
import androidx.media3.common.VideoSize
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.cache.CacheDataSource
import androidx.media3.datasource.cache.CacheKeyFactory
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.LoadControl
import androidx.media3.exoplayer.hls.HlsMediaSource
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.media3.exoplayer.trackselection.AdaptiveTrackSelection
import androidx.media3.exoplayer.trackselection.DefaultTrackSelector
import androidx.media3.exoplayer.upstream.DefaultBandwidthMeter
import com.google.firebase.Firebase
import com.google.firebase.crashlytics.crashlytics
import com.yenaly.han1meviewer.constant.USER_AGENT
import com.yenaly.han1meviewer.logic.network.ech.DiagLog
import com.yenaly.han1meviewer.logic.network.ech.HlsCache
import com.yenaly.han1meviewer.logic.network.ech.HlsPrefetchDataSource
import com.yenaly.han1meviewer.logic.network.ech.HlsSegmentPrefetcher
import com.yenaly.han1meviewer.logic.network.ech.ParallelRangeDataSource
import com.yenaly.han1meviewer.logic.network.ech.VideoHttpClient
import okhttp3.OkHttpClient
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * 基于 Media3 ExoPlayer 的播放内核。
 *
 * 自旧版 `ExoMediaKernel`（JZVD `JZMediaInterface` 实现）迁移而来，保留其关键行为：
 * - 播放器实例构建与释放均在专用后台线程执行，避免阻塞主线程；
 * - 起播缓冲按设备 Java 堆分档限制（低内存设备防 OOM）；
 * - HLS（`.m3u8`）与普通媒体流自动选择对应 MediaSource；
 * - seek 超出已缓冲位置时回调 [KernelListener.onBuffering] 显示 loading。
 *
 * ### 线程模型
 * 所有公开方法在主线程调用；命令通过 [mediaHandler] 转发到播放器线程执行，
 * `isPlaying` / 位置等同步查询通过 [runOnPlayerThread] 以 300ms 超时等待结果。
 *
 * @param context 应用级 Context
 */
@OptIn(UnstableApi::class)
class ExoPlayerKernel(
    private val context: Context,
) : PlayerKernel {

    companion object {
        private const val TAG = "ExoPlayerKernel"

        private const val MIB = 1024 * 1024

        /** 起播只需要 1 秒缓冲，卡顿后重新起播需要 2 秒。 */
        private const val BUFFER_FOR_PLAYBACK_MS = 1_000
        private const val BUFFER_FOR_PLAYBACK_AFTER_REBUFFER_MS = 2_000

        /**
         * 按普通 Java 堆大小选择播放缓冲配置。
         *
         * Media3 默认会按 125 MB 视频 + 12.5 MB 音频准备缓冲，在 256 MB 堆的设备上，
         * 加上图片缓存后很容易直接 OOM。这里根据 `ActivityManager.memoryClass`
         * 分档限制缓冲，既照顾低内存设备，也尽量不牺牲大堆设备的播放体验。
         */
        private fun createLoadControl(context: Context): LoadControl {
            val memoryClassMb = context.getSystemService(ActivityManager::class.java)
                ?.memoryClass
                ?.takeIf { it > 0 }
                ?: 256

            // targetBufferBytes 是视频、音频、字幕等所有轨道的合计上限。
            val (targetBufferBytes, minBufferMs, maxBufferMs) = when {
                memoryClassMb <= 256 -> Triple(48 * MIB, 10_000, 20_000)
                memoryClassMb <= 384 -> Triple(64 * MIB, 15_000, 30_000)
                else -> Triple(96 * MIB, 20_000, 40_000)
            }
            Log.i(
                TAG,
                "memoryClass=${memoryClassMb}MB, " +
                        "targetBuffer=${targetBufferBytes / MIB}MB, " +
                        "bufferRange=${minBufferMs / 1_000}s-${maxBufferMs / 1_000}s",
            )

            return DefaultLoadControl.Builder()
                .setBufferDurationsMs(
                    minBufferMs,
                    maxBufferMs,
                    BUFFER_FOR_PLAYBACK_MS,
                    BUFFER_FOR_PLAYBACK_AFTER_REBUFFER_MS,
                )
                .setTargetBufferBytes(targetBufferBytes)
                // 优先按内存上限停止加载，避免低内存设备被缓冲撑爆。
                .setPrioritizeTimeOverSizeThresholds(false)
                .build()
        }
    }

    override var listener: KernelListener? = null

    private val mainHandler = Handler(Looper.getMainLooper())

    private var mediaHandler: Handler? = null
    private var mediaHandlerThread: HandlerThread? = null

    /** [prepare] 之前 setSurface 缓存的 surface，就绪后挂载。 */
    @Volatile
    private var pendingSurface: Surface? = null

    /** Surface 未就绪时暂存的媒体请求。 */
    @Volatile
    private var pendingPrepare: MediaRequest? = null

    @Volatile
    private var _exoPlayer: ExoPlayer? = null

    /** 本轮 HLS 播放的预取器（只 m3u8 用；MP4 用 ParallelRange，不共用）。 */
    @Volatile
    private var hlsPrefetcher: HlsSegmentPrefetcher? = null

    /** 本轮进入 BUFFERING 的时间（elapsedRealtime），用于算到 READY 的耗时；0 表示未在缓冲。 */
    @Volatile
    private var bufferingStartMs = 0L

    /** release 后置位，防止已 post 未构建的播放器泄漏。 */
    @Volatile
    private var released = false

    private var prevSeek = 0L

    @Volatile
    override var videoWidth: Int = 0
        private set

    @Volatile
    override var videoHeight: Int = 0
        private set

    private val exoListener = object : Player.Listener {

        override fun onRenderedFirstFrame() {
            DiagLog.log("player", "first frame rendered")
            mainHandler.post { listener?.onVideoFrameReady() }
        }

        override fun onVideoSizeChanged(videoSize: VideoSize) {
            // 显示尺寸 = 先按像素宽高比修正，再按旋转元数据换算宽高。
            // 带 unrotated 旋转标记的竖屏片源（如手机直拍、部分转码源）宽高互换，
            // 若忽略旋转，UI 按错误比例约束容器会拉伸/裁切画面。此前未处理
            // 旋转属于既有缺陷，与本次上游 MPV 画布误套是两个独立问题，
            // 本次一并修复：media3 1.11 的 VideoSize 已按旋转归一化，
            // unrotatedWidth/unrotatedHeight 是未旋转尺寸，width/height 是
            // 显示尺寸；若两者方向相反说明旋转了 90/270 度，直接以显示
            // 尺寸为准（width 已含 pixelWidthHeightRatio 修正）。
            val correctedWidth = videoSize.width * videoSize.pixelWidthHeightRatio
            val correctedHeight = videoSize.height.toFloat()
            val rotated = (videoSize.width > videoSize.height) !=
                (videoSize.unrotatedWidth > videoSize.unrotatedHeight)
            val realWidth = if (rotated) correctedHeight else correctedWidth
            val realHeight = if (rotated) correctedWidth else correctedHeight
            videoWidth = realWidth.toInt()
            videoHeight = realHeight.toInt()
            Log.i(
                TAG,
                "onVideoSizeChanged: realWidth=$realWidth, realHeight=$realHeight, " +
                    "unrotated=${videoSize.unrotatedWidth}x${videoSize.unrotatedHeight}",
            )
            mainHandler.post { listener?.onVideoSizeChanged(realWidth.toInt(), realHeight.toInt()) }
        }

        override fun onIsLoadingChanged(isLoading: Boolean) {
            pushBufferedPercent()
        }

        override fun onPlaybackStateChanged(playbackState: Int) {
            Log.i(TAG, "onPlaybackStateChanged: $playbackState")
            pushBufferedPercent()
            when (playbackState) {
                Player.STATE_BUFFERING -> {
                    bufferingStartMs = SystemClock.elapsedRealtime()
                    mainHandler.post { listener?.onBuffering() }
                }

                Player.STATE_READY -> {
                    if (bufferingStartMs > 0) {
                        DiagLog.log("player", "ready after buffering ${SystemClock.elapsedRealtime() - bufferingStartMs}ms")
                        bufferingStartMs = 0
                    }
                    Log.i(TAG, "STATE_READY reached")
                    runOnPlayerThread {
                        val pwr = _exoPlayer?.playWhenReady
                        Log.i(TAG, "STATE_READY playWhenReady=$pwr")
                        if (pwr == true) {
                            mainHandler.post {
                                Log.i(TAG, "notifying onPrepared+onPlaying")
                                listener?.onPrepared()
                                listener?.onPlaying()
                            }
                        } else {
                            // 暂停态就绪：补 onPaused，把暂停中远端 seek 触发的
                            // BUFFERING 恢复为 PAUSED（控制器带状态守卫，幂等）
                            mainHandler.post {
                                listener?.onPrepared()
                                listener?.onPaused()
                            }
                        }
                    }
                }

                Player.STATE_ENDED -> {
                    mainHandler.post { listener?.onCompleted() }
                }

                // STATE_IDLE：出错/停止后的空闲态，错误由 onPlayerError 上报，
                // 这里无需向控制器转发任何状态
                Player.STATE_IDLE -> Unit
            }
        }

        override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
            Log.i(
                TAG,
                "onPlayWhenReadyChanged: $playWhenReady, reason=$reason, " +
                        "playbackState=${_exoPlayer?.playbackState}"
            )
            if (_exoPlayer?.playbackState == Player.STATE_READY) {
                if (playWhenReady) {
                    mainHandler.post { listener?.onPlaying() }
                } else {
                    mainHandler.post { listener?.onPaused() }
                }
            }
        }

        override fun onPlayerError(error: PlaybackException) {
            Log.e(TAG, "onPlayerError: $error")
            DiagLog.log("player", "ERROR code=${error.errorCode} cause=${error.cause?.javaClass?.simpleName}")
            mainHandler.post { listener?.onError(error) }
        }

        override fun onPositionDiscontinuity(
            oldPosition: Player.PositionInfo,
            newPosition: Player.PositionInfo,
            reason: Int,
        ) {
            if (reason == Player.DISCONTINUITY_REASON_SEEK) {
                runOnPlayerThread {
                    val playing = _exoPlayer?.playWhenReady == true
                    mainHandler.post {
                        listener?.onSeekComplete()
                        if (playing) {
                            listener?.onPlaying()
                        } else {
                            // 暂停中 seek：把可能的 BUFFERING 拉回暂停态，
                            // 否则 UI 会一直转圈
                            listener?.onPaused()
                        }
                    }
                }
            }
        }

        override fun onTimelineChanged(timeline: Timeline, reason: Int) = Unit
    }

    private fun pushBufferedPercent() {
        val per = _exoPlayer?.bufferedPercentage ?: return
        mainHandler.post { listener?.onBufferedUpdate(per) }
    }

    override fun prepare(request: MediaRequest) {
        // release() 会清空 pendingSurface 与 listener，而控制器在 prepare 之前已把
        // 当前 surface 经 setSurface 缓存进来、监听也在 init 时挂好（首次起播与
        // 换清晰度都是如此），这里必须保住两者：surface 丢了会「有声无画」，
        // listener 丢了会收不到 READY 回调（UI 永久 loading、进度不动）。
        val surfaceToKeep = pendingSurface
        val listenerToKeep = listener
        if (surfaceToKeep == null) {
            // surface 未就绪：延迟到 setSurface 后再构建，避免无 surface 的
            // Surface 未就绪时先暂存媒体请求，待纹理可用后再初始化播放器。
            pendingPrepare = request
            released = false
            return
        }
        pendingPrepare = null
        release()
        pendingSurface = surfaceToKeep
        listener = listenerToKeep
        released = false
        Log.i(TAG, "prepare: ${request.url}")
        val thread = HandlerThread("ExoPlayerKernel").also { it.start() }
        val handler = Handler(thread.looper)
        mediaHandlerThread = thread
        mediaHandler = handler
        handler.post {
            if (released) {
                thread.quitSafely()
                return@post
            }
            // 构建兜底（2026-12-13）：此前 buildPlayer 无 try/catch，
            // 构建期任何异常（解码器/数据源/缓存初始化、非法 URL）都在
            // HandlerThread 上未捕获直接崩进程。失败改为走 onError，
            // UI 显示重试卡片，并留 DiagLog + Crashlytics non-fatal。
            val player = try {
                buildPlayer(request)
            } catch (e: Throwable) {
                Log.e(TAG, "buildPlayer failed", e)
                DiagLog.log(
                    "player",
                    "BUILD FAILED ${e.javaClass.simpleName}: ${e.message} url=${DiagLog.sanitize(request.url)}",
                )
                runCatching {
                    Firebase.crashlytics.recordException(e)
                }
                if (!released) {
                    mainHandler.post { listener?.onError(e) }
                }
                return@post
            }
            if (released) {
                // 构建期间页面已释放：自行释放，避免孤儿播放器（纯音频、无人可停）
                runCatching { player.release() }
                    .onFailure { Log.w(TAG, "Releasing orphan player failed", it) }
                thread.quitSafely()
                return@post
            }
            _exoPlayer = player
            runCatching { pendingSurface?.let { player.setVideoSurface(it) } }
                .onFailure {
                    Log.e(TAG, "setVideoSurface failed", it)
                    DiagLog.log("player", "SURFACE FAILED ${it.javaClass.simpleName}: ${it.message}")
                    mainHandler.post { listener?.onError(it) }
                }
            pendingSurface = null
            DiagLog.log("player", "kernel built, waiting ready")
        }
    }

    private fun buildPlayer(request: MediaRequest): ExoPlayer {
        val trackSelector = DefaultTrackSelector(
            context,
            AdaptiveTrackSelection.Factory(),
        )
        // 解码器回落（2026-12-13）：某些设备硬解初始化失败/不支持该编码时，
        // 默认不回落直接报错甚至 native 崩；开启后自动换下一个解码器。
        val renderersFactory = DefaultRenderersFactory(context)
            .setEnableDecoderFallback(true)
        val player = ExoPlayer.Builder(context, renderersFactory)
            .setTrackSelector(trackSelector)
            .setLoadControl(createLoadControl(context))
            .setBandwidthMeter(DefaultBandwidthMeter.Builder(context).build())
            .build()
        player.addListener(exoListener)

        val url = request.url
        val host = try {
            Uri.parse(url).host
        } catch (_: Exception) {
            null
        }
        // 播放器指纹（2026-12-05，用户问“是不是播放器的指纹不对”）：
        // MediaRequest 的 headers 默认是空的，视频请求之前没带 User-Agent，
        // OkHttp 默认发 "okhttp/4.x"，跟浏览器（Chrome/149 Mobile）不一样；
        // CDN/WAF 可能按 UA 做指纹识别，时而放行时而拦。统一补浏览器 UA，
        // 让 App 的请求指纹跟浏览器一致（H2、并行下载、HLS 预取全走这份头）。
        val headers = LinkedHashMap<String, String>(request.headers)
        if (!headers.keys.any { it.equals("User-Agent", ignoreCase = true) }) {
            headers["User-Agent"] = USER_AGENT
        }
        // 视频走法（2026-12-06，用户令移除全部 H3）：
        // 图片和视频都是 vdownload.hembed.com，媒体 CDN 本身不支持 ECH；
        // H3（kathttp3/quiche，QUIC）在用户网络上握手成功、传数据 30 秒读超时，
        // 同一节点 H2 却正常——QUIC/UDP 那条路扛不住持续传数据，全部移除，
        // 视频与图片一律走 OkHttp/H2（TCP）：ALPN 谈 H2（CDN77 支持），
        // 不支持 H2 时自动降到 HTTP/1.1。
        // 注意不能用裸 DefaultHttpDataSource（HttpURLConnection），它不走 CdnHostRewriter，
        // vdownload.hembed.com 会被移动按 SNI 封掉；H2 这路必须用 OkHttp + CdnHostRewriter + HDns。
        val httpDataSourceFactory = okHttpH2DataSourceFactory()
            .setDefaultRequestProperties(headers)
        val isHls = url.contains(".m3u8")
        DiagLog.log("player", "start type=${if (isHls) "hls" else "mp4"} route=okhttp-h2 url=${DiagLog.sanitize(url)}")
        // MP4（progressive）走 4 线程 Range 并行下载（2026-12-05，用户令）：
        // 底层仍是 OkHttp/H2（HDns + CdnHostRewriter），与 H2 视频源同一配置；
        // H3 已全部移除（2026-12-06）。m3u8（HLS）不走这里，
        // 分片并行是另一套（见下）。
        // HLS（m3u8）走分片并行预取（2026-12-05，用户令，javchu 站是 m3u8）：
        // 播到第 i 个分片时 3 线程并行下 i+1..i+3 进磁盘缓存（SimpleCache），
        // 播放器随后请求直接读缓存。链路：DefaultDataSource → CacheDataSource
        // （命中读缓存、未命中走上游）→ HlsPrefetchDataSource（只观测请求、
        // 通知预取器，不改字节）→ OkHttp/H2。
        // 预取失败不影响播放（CacheDataSource 未命中会自己向上游再取）。
        val dataSourceFactory = if (isHls) {
            try {
                hlsPrefetcher?.release()
            } catch (_: Exception) {
            }
            val prefetcher = HlsSegmentPrefetcher(
                context,
                okHttpH2Client(),
                HlsCache.get(context),
                headers,
            )
            hlsPrefetcher = prefetcher
            val prefetchFactory = HlsPrefetchDataSource.Factory(
                httpDataSourceFactory,
                prefetcher,
            ).setDefaultRequestProperties(headers)
            val cacheFactory = CacheDataSource.Factory()
                .setCache(HlsCache.get(context))
                .setUpstreamDataSourceFactory(prefetchFactory)
                .setCacheKeyFactory(CacheKeyFactory.DEFAULT)
                .setFlags(CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR)
            DefaultDataSource.Factory(context, cacheFactory)
        } else {
            DefaultDataSource.Factory(
                context,
                ParallelRangeDataSource.Factory(context, okHttpH2Client())
                    .setDefaultRequestProperties(headers),
            )
        }
        Log.i(TAG, "media source host=${host ?: "unknown"}")
        val mediaSource = if (isHls) {
            HlsMediaSource.Factory(dataSourceFactory)
                .createMediaSource(MediaItem.fromUri(url))
        } else {
            ProgressiveMediaSource.Factory(dataSourceFactory)
                .createMediaSource(MediaItem.fromUri(url))
        }

        player.repeatMode =
            if (request.looping) Player.REPEAT_MODE_ONE else Player.REPEAT_MODE_OFF
        player.setMediaSource(mediaSource)
        if (request.startPositionMs > 0) {
            player.seekTo(request.startPositionMs)
        }
        if (request.speed != 1.0f) {
            player.playbackParameters = PlaybackParameters(request.speed, 1.0f)
        }
        player.prepare()
        // startPaused（预加载）：就绪后保持暂停，只预缓冲并回报时长
        player.playWhenReady = !request.startPaused
        Log.i(TAG, "buildPlayer done, pendingSurface=$pendingSurface")
        mainHandler.post { listener?.onPreparing() }
        return player
    }

    /**
     * H2/TCP 视频源（2026-12-06，用户令移除全部 H3）：OkHttp + HDns + CdnHostRewriter。
     * H3（kathttp3/quiche，QUIC）在用户网络上握手成功、传数据 30 秒读超时，
     * 同一节点 H2 却正常，H3 已全部移除；OkHttp 默认 ALPN 谈 H2（CDN77 支持），
     * 不支持 H2 时自动降到 HTTP/1.1。
     * host 照样改写到 CDN77（CdnHostRewriter），绕移动 SNI 封锁；DNS 走 HDns
     * （阿里云解析选出的最快节点 IP）。媒体 CDN 不支持 ECH，这里不挂 ECH 传输层。
     */
    private fun okHttpH2DataSourceFactory(): androidx.media3.datasource.HttpDataSource.Factory {
        return OkHttpDataSource.Factory(okHttpH2Client())
    }

    /**
     * H2 视频客户端：OkHttp + HDns + CdnHostRewriter（与 ParallelRange 共用）。
     * 单例（VideoHttpClient）：之前每次调用都 new 一个 client，各自带连接池，
     * 探测暖好的连接换一次 prepare 就丢了，range 首字节每次重建连。
     * 现在全 App 视频请求共用一个池，探测暖好的 H2 连接 range 直接复用。
     */
    private fun okHttpH2Client(): OkHttpClient {
        return VideoHttpClient.client
    }

    override fun start() {
        mediaHandler?.post {
            _exoPlayer?.playWhenReady = true
        }
    }

    override fun pause() {
        mediaHandler?.post {
            _exoPlayer?.playWhenReady = false
        }
    }

    override fun seekTo(positionMs: Long) {
        mediaHandler?.post {
            val player = _exoPlayer ?: return@post
            if (positionMs != prevSeek) {
                if (positionMs >= player.bufferedPosition) {
                    // seek 目标超出已缓冲范围，显示 loading
                    mainHandler.post { listener?.onBuffering() }
                }
                // 不强制 playWhenReady：暂停中 seek 保持暂停。
                // 暂停中的远端 seek 会先进入 BUFFERING，seek 完成后由
                // onPositionDiscontinuity 的 onPaused 恢复暂停态。
                player.seekTo(positionMs)
                prevSeek = positionMs
            }
        }
    }

    override fun setSpeed(speed: Float) {
        mediaHandler?.post {
            _exoPlayer?.playbackParameters = PlaybackParameters(speed, 1.0f)
        }
    }

    override fun setLooping(looping: Boolean) {
        mediaHandler?.post {
            _exoPlayer?.repeatMode =
                if (looping) Player.REPEAT_MODE_ONE else Player.REPEAT_MODE_OFF
        }
    }

    override fun setSurface(surface: Surface?) {
        Log.i(TAG, "setSurface: $surface")
        pendingSurface = surface
        if (surface != null) {
            val deferred = pendingPrepare
            if (deferred != null) {
                // surface 迟到：补上被延迟的 prepare（pendingPrepare 非空即未 release）
                pendingPrepare = null
                prepare(deferred)
                return
            }
        }
        mediaHandler?.post {
            val player = _exoPlayer ?: return@post
            pendingSurface = null
            player.setVideoSurface(surface)
        }
    }

    override fun release() {
        released = true
        pendingSurface = null
        pendingPrepare = null
        listener = null
        val handler = mediaHandler
        val thread = mediaHandlerThread
        val player = _exoPlayer
        mediaHandler = null
        mediaHandlerThread = null
        _exoPlayer = null
        videoWidth = 0
        videoHeight = 0
        // HLS 预取器随播放器一起停：关线程池、清本轮状态（磁盘缓存是单例，不动）。
        try {
            hlsPrefetcher?.release()
        } catch (_: Exception) {
        }
        hlsPrefetcher = null
        if (handler == null || thread == null) {
            player?.release()
            return
        }
        // release 不能放到主线程里，界面会卡顿
        handler.post {
            try {
                // 执行时兜底读字段：构建块可能刚写入新实例（捕获时为 null）
                player?.release() ?: _exoPlayer?.release()
            } catch (_: Exception) {
            }
            // media3 的 release 会向本 looper 投递收尾消息，延迟退出避免死线程警告
            handler.postDelayed({
                handler.removeCallbacksAndMessages(null)
                thread.quitSafely()
            }, 500)
        }
    }

    /**
     * 在播放器线程同步执行 [block]，超时（300ms）返回 null。
     *
     * 供 `isPlaying` / 位置 / 时长等同步查询使用。
     */
    private inline fun <T> runOnPlayerThread(crossinline block: () -> T?): T? {
        val handler = mediaHandler ?: return null
        if (Looper.myLooper() == handler.looper) {
            return block()
        }

        val result = AtomicReference<T?>()
        val latch = CountDownLatch(1)
        handler.post {
            try {
                result.set(block())
            } finally {
                latch.countDown()
            }
        }
        val finished = latch.await(300, TimeUnit.MILLISECONDS)
        return if (finished) result.get() else null
    }

    override val isPlaying: Boolean
        get() = runOnPlayerThread { _exoPlayer?.playWhenReady } == true

    override val currentPositionMs: Long
        get() {
            val pos = runOnPlayerThread { _exoPlayer?.currentPosition }
            if (pos == null) Log.w(TAG, "currentPositionMs: runOnPlayerThread timed out/null")
            return pos ?: 0L
        }

    override val durationMs: Long
        get() {
            val dur = runOnPlayerThread { _exoPlayer?.duration }
            if (dur == null) Log.w(TAG, "durationMs: runOnPlayerThread timed out/null")
            return dur ?: 0L
        }
}
