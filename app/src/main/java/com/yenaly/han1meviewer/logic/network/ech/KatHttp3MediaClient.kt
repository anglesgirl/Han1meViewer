package com.yenaly.han1meviewer.logic.network.ech

import android.content.Context
import android.util.Log
import com.yenaly.han1meviewer.constant.HANIME_BACKUP_MEDIA_CDN_HOST
import com.yenaly.han1meviewer.constant.HANIME_MEDIA_CDN_HOST
import com.yenaly.han1meviewer.logic.network.DohConfig
import com.yenaly.han1meviewer.logic.network.HDns
import dev.kathttp3.DnsResolver
import dev.kathttp3.DohResolver
import dev.kathttp3.KatHttp3Client
import dev.kathttp3.KatHttp3ClientConfig
import dev.kathttp3.PlatformDnsResolver
import dev.kathttp3.ResolvedAddress
import java.net.Inet4Address

/**
 * 媒体（视频 + 图片）专用 kathttp3 客户端：原生 H3（ngtcp2 + nghttp3 + BoringSSL），顶掉 Cronet。
 *
 * 分工（2026-11-28 用户定，Conscrypt 不动）：
 * - kathttp3 只做 H3（QUIC），服务视频与图片的 GET；
 * - 主站 API / 登录 / POST / Cookie 与 WebView 仍走 OkHttp + Conscrypt ECH，那条也是这里失败时的兜底。
 *
 * 媒体 host（vdownload.hembed.com / 1497203185.rsc.cdn77.org）本身不支持 ECH，
 * 所以视频只吃 H3；ECH 由 kathttp3 内置 DoH 从 HTTPS 记录取 ech= 交给 BoringSSL，
 * 对支持 ECH 的 host 自动生效（与 bangumi-ech 的 BgmEchH3 同一机制）。
 */
object KatHttp3MediaClient {
    private const val TAG = "KatHttp3Media"

    @Volatile
    private var client: KatHttp3Client? = null

    @Volatile
    private var buildFailed = false

    fun getOrNull(context: Context): KatHttp3Client? {
        client?.let { return it }
        if (buildFailed) return null
        synchronized(this) {
            client?.let { return it }
            if (buildFailed) return null
            return try {
                build(context.applicationContext).also { client = it }
            } catch (e: Exception) {
                Log.w(TAG, "KatHttp3Client build failed", e)
                buildFailed = true
                null
            }
        }
    }

    private fun build(context: Context): KatHttp3Client {
        val config = KatHttp3ClientConfig(
            resolver = MediaCdnResolver(),
            connectTimeoutMillis = 10_000,
            requestTimeoutMillis = 30_000,
            // 视频流式传输：单流缓冲放宽到 4MB（默认 1MB），连接总预算 32MB（默认 16MB），
            // 避免 ExoPlayer 大块读取时触发消费停滞超时。
            maxStreamingBufferedBytesPerStream = 4L * 1024 * 1024,
            maxStreamingBufferedBytesPerConnection = 32L * 1024 * 1024,
        )
        return KatHttp3Client(config, context)
    }

    /**
     * 解析器：媒体 CDN host 走 HDns（选区节点 IP 优先，否则走用户 DoH），与旧 Cronet
     * 的 host_resolver_rules 同一逻辑，只是改由 kathttp3 的 resolver 承接；
     * 其他 host 走 kathttp3 内置 DoH（查 HTTPS 记录取 ech= 做 ECH），DoH 关了则走系统 DNS。
     */
    private class MediaCdnResolver : DnsResolver {
        private val dohResolver: DnsResolver by lazy {
            DohConfig.resolveUrl()?.let { DohResolver(endpoint = it) } ?: PlatformDnsResolver()
        }
        private val hDns = HDns()

        override fun resolve(host: String, port: Int): List<ResolvedAddress> {
            val lower = host.lowercase()
            if (lower == HANIME_MEDIA_CDN_HOST.lowercase() ||
                lower == HANIME_BACKUP_MEDIA_CDN_HOST.lowercase()
            ) {
                // 媒体 CDN：HDns.lookup 对该 host 已返回选区节点 IP（或 DoH 结果），
                // ECH 不取——该 host 不支持 ECH，取了也无用。
                runCatching { hDns.lookup(host) }.getOrNull()
                    ?.sortedByDescending { it is Inet4Address }
                    ?.map { ResolvedAddress(it.hostAddress, port) }
                    ?.takeIf { it.isNotEmpty() }
                    ?.let { return it }
                // HDns 失败时回落到 DoH（仍取 ech=，无妨）。
            }
            return dohResolver.resolve(host, port)
        }
    }
}
