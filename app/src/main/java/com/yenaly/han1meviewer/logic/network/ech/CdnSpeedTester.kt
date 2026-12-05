package com.yenaly.han1meviewer.logic.network.ech

import com.yenaly.han1meviewer.constant.CDN_REGION_NODES
import com.yenaly.han1meviewer.constant.CdnRegionNode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.withContext
import java.net.InetSocketAddress
import java.net.Socket

/**
 * 单个 CDN 节点的测速结果。
 * @param latencyMs TCP 443 延迟毫秒数，null = 超时/失败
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
 * 测速就是一次 TCP 连接（复用 NetworkSettingsScreen.testTcpLatency 的写法），
 * 不发应用层数据，只量连通延迟；超时 3000ms。
 */
object CdnSpeedTester {

    /**
     * 并发测全部节点，返回按延迟升序的结果；[onResult] 每测完一个 IP 就回调一次，
     * 供界面逐个刷新（测速中显示 ...）。
     */
    suspend fun testAll(
        nodes: List<CdnRegionNode> = CDN_REGION_NODES,
        port: Int = 443,
        timeoutMs: Int = 3000,
        onResult: ((CdnSpeedResult) -> Unit)? = null,
    ): List<CdnSpeedResult> = withContext(Dispatchers.IO) {
        val targets = nodes.flatMap { node -> node.ips.map { ip -> node.region to ip } }
        val results = targets.map { (region, ip) ->
            async {
                val result = CdnSpeedResult(region, ip, testTcpLatency(ip, port, timeoutMs))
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

    private fun testTcpLatency(host: String, port: Int, timeoutMs: Int): Long? {
        return try {
            val start = android.os.SystemClock.elapsedRealtime()
            Socket().use { socket ->
                socket.connect(InetSocketAddress(host, port), timeoutMs)
            }
            android.os.SystemClock.elapsedRealtime() - start
        } catch (e: Exception) {
            null
        }
    }
}
