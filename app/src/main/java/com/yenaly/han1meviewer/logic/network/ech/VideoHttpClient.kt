package com.yenaly.han1meviewer.logic.network.ech

import com.yenaly.han1meviewer.logic.network.HDns
import okhttp3.OkHttpClient
import java.util.concurrent.TimeUnit

/**
 * 视频（MP4/HLS）共用的 OkHttp 客户端（单例，2026-12-08，首字节优化）。
 *
 * 之前 ExoPlayerKernel.okHttpH2Client() 每次调用都 new 一个 client，
 * 每个 client 自带连接池 + 线程池：探测暖好的连接、预加载建好的连接，
 * 换一次 prepare 就全丢了（新 client 新池），range 首字节每次都得
 * 重新建连（TCP+TLS），在用户网络上一次建连就要 1–4 秒。
 * 单例之后全 App 的视频请求共用一个池：探测暖好的 H2 连接 range
 * 直接复用（多路复用），跨视频、跨 prepare 都能复用。
 * OkHttpClient 本就是设计成单例共用的（线程安全）；HDns 与
 * CdnHostRewriter 都是无状态/调用时读偏好的，并发调用没问题。
 */
object VideoHttpClient {

    /** 共用的视频客户端：15s/30s 超时，HDns + CdnHostRewriter。 */
    val client: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .dns(HDns())
            .addInterceptor(CdnHostRewriter())
            .build()
    }

    /**
     * 探测专用派生 client：与 [client] 共享同一个连接池（newBuilder
     * 只复制配置，池是同一个），只把超时改短（连接 3 秒 / 读取 5 秒）。
     * 探测暖好的连接 range 能直接复用；节点不通时几秒就认失败，
     * 不会拖到主 client 的 15s/30s。
     */
    fun probeClient(): OkHttpClient = client.newBuilder()
        .connectTimeout(3, TimeUnit.SECONDS)
        .readTimeout(5, TimeUnit.SECONDS)
        .build()
}
