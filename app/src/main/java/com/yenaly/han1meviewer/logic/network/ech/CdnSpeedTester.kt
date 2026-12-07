package com.yenaly.han1meviewer.logic.network.ech

import com.yenaly.han1meviewer.constant.HANIME_BACKUP_MEDIA_CDN_HOST
import com.yenaly.han1meviewer.constant.CDN_REGION_NODES
import com.yenaly.han1meviewer.constant.CdnRegionNode
import com.yenaly.han1meviewer.constant.USER_AGENT
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.net.InetAddress
import java.util.concurrent.TimeUnit

/**
 * 单个 CDN 节点的测速结果。
 * @param latencyMs HTTPS 首字节毫秒数（TLS 握手 + 服务器响应头），null = 超时/失败
 */
data class CdnSpeedResult(
    val region: String,
    val ip: String,
    val latencyMs: Long?,
)

/**
 * 媒体 CDN 节点测速器：把 [CDN_REGION_NODES] 里的全部 IP 列出来并发测速，
 * 按延迟从小到大排好，失败的排最后。调用方用最快的一个当媒体 CDN 节点。
 *
 * 测的是 HTTPS 首字节时间，不是 TCP 连通延迟（2026-12-08 改）：
 * TCP 连得快不等于首字节快——节点负载高时 TLS 握手/首字节照样慢，
 * 而视频起播等的就是首字节（探测 1 字节要 1.3–4.3 秒、range 首字节
 * 2–6 秒，瓶颈都在首字节）。对每个候选 IP 直接连 IP、SNI 用 CDN 域名，
 * 发 1 字节 Range 请求，量到响应头（即首字节）的时间；超时 3000ms。
 * 响应码不限（200/206/404/403 都算数，只要头到了就说明节点能出数据）。
 */
object CdnSpeedTester {

    /**
     * 并发测全部节点，返回按延迟升序的结果；[onResult] 每测完一个 IP 就回调一次，
     * 供界面逐个刷新（测速中显示 ...）。
     */
    suspend fun testAll(
        nodes: List<CdnRegionNode> = CDN_REGION_NODES,
        timeoutMs: Int = 3000,
        onResult: ((CdnSpeedResult) -> Unit)? = null,
    ): List<CdnSpeedResult> = withContext(Dispatchers.IO) {
        val targets = nodes.flatMap { node -> node.ips.map { ip -> node.region to ip } }
        val results = targets.map { (region, ip) ->
            async {
                val result = CdnSpeedResult(region, ip, testFirstByteLatency(ip, timeoutMs))
                onResult?.invoke(result)
                result
            }
        }.awaitAll()
        // 延迟从小到大；超时/失败（null）排最后。
        results.sortedBy { it.latencyMs ?: Long.MAX_VALUE }
    }

    /** 最快的一个，全部失败时返回 null。 */
    fun fastest(results: List<CdnSpeedResult>): CdnSpeedResult? =
        results.firstOrNull { it.latencyMs != null }

    /**
     * 对单个 IP 测 HTTPS 首字节：直连该 IP（DNS 直接返回候选 IP，
     * 不走系统 DNS / HDns，避免测到别的节点），SNI 与证书校验都用
     * CDN 域名（与视频请求走的域名一致），发 1 字节 Range 请求，
     * execute() 返回时响应头已到，即首字节时间。不跟随跳转（只量
     * 本节点的响应）。任何响应码都算成功；连不上/握手失败/超时返回 null。
     */
    private fun testFirstByteLatency(ip: String, timeoutMs: Int): Long? {
        return try {
            val client = OkHttpClient.Builder()
                .connectTimeout(timeoutMs.toLong(), TimeUnit.MILLISECONDS)
                .readTimeout(timeoutMs.toLong(), TimeUnit.MILLISECONDS)
                .followRedirects(false)
                .followSslRedirects(false)
                .dns { _ -> listOf(InetAddress.getByName(ip)) }
                .build()
            // 与视频请求同一 UA：节点按 UA 做指纹/限流时，测到的才是视频的真实待遇。
            val request = Request.Builder()
                .url("https://$HANIME_BACKUP_MEDIA_CDN_HOST/")
                .header("Range", "bytes=0-0")
                .header("User-Agent", USER_AGENT)
                .build()
            val start = android.os.SystemClock.elapsedRealtime()
            client.newCall(request).execute().use {
                // 响应头到了就是首字节；不读 body。
            }
            android.os.SystemClock.elapsedRealtime() - start
        } catch (e: Exception) {
            null
        }
    }
}
