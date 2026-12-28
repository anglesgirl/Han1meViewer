package com.yenaly.han1meviewer.logic.network.ech

import com.yenaly.han1meviewer.constant.CDN_REGION_NODES
import com.yenaly.han1meviewer.constant.CdnRegionNode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket

/**
 * 单个 CDN 节点的 TCP 测速结果。
 * @param latencyMs TCP connect 到 443 端口的毫秒数，null = 连不上/超时
 */
data class CdnSpeedResult(
    val region: String,
    val ip: String,
    val latencyMs: Long?,
)

/**
 * 媒体 CDN 节点测速器：纯 TCP ping 口径（2026-12-28，用户定调「直接测 TCP ping，
 * 有反应就行」）。只对 IP 发起 TCP connect 到 443（与播放端口一致）：连上即算
 * 可达并记录延迟，超时/拒绝即算不可达。不做 TLS 握手、证书校验、HTTP 请求、
 * secure 签名测试，也没有 tcp#9 对照——403 误判与「探测通、播放不通」的问题
 * 随之消失。代价是 TCP 通不保证 TLS 不被 SNI 阻断，播不了时换一个 IP 即可。
 *
 * 有限并发（默认 14）+ 单 IP 超时约 2 秒，247 个 IP 全测完通常几秒到十几秒；
 * [onResult] 每测完一个回调一次供界面刷新进度。注意：TCP 探测在 IO 线程池跑，
 * 但进度回调统一切回调用方协程上下文（弹窗侧为 Main）再执行，禁止在 IO 线程
 * 直接改 Compose 状态/正被组合迭代的集合，否则主线程组合迭代时会抛
 * ConcurrentModificationException。协程取消即停（正在 connect 的 socket
 * 最多再等一个超时时间）。
 */
object CdnSpeedTester {

    const val TCP_PORT = 443
    const val DEFAULT_TIMEOUT_MS = 2000
    const val DEFAULT_CONCURRENCY = 14

    /**
     * 并发测全部预设节点，返回按延迟升序的结果（可达在前、不可达在后）。
     */
    suspend fun testAll(
        nodes: List<CdnRegionNode> = CDN_REGION_NODES,
        timeoutMs: Int = DEFAULT_TIMEOUT_MS,
        concurrency: Int = DEFAULT_CONCURRENCY,
        onResult: ((CdnSpeedResult) -> Unit)? = null,
    ): List<CdnSpeedResult> = testPairs(
        pairs = nodes.flatMap { node -> node.ips.map { ip -> node.region to ip } },
        timeoutMs = timeoutMs,
        concurrency = concurrency,
        onResult = onResult,
    )

    /**
     * 并发测任意 (区域标签, IP) 列表，阿里云页签与内置池页签共用同一套逻辑。
     * 排序：可达按 TCP 延迟快→慢在前，不可达在后（同组按 IP）。
     */
    suspend fun testPairs(
        pairs: List<Pair<String, String>>,
        timeoutMs: Int = DEFAULT_TIMEOUT_MS,
        concurrency: Int = DEFAULT_CONCURRENCY,
        onResult: ((CdnSpeedResult) -> Unit)? = null,
    ): List<CdnSpeedResult> = coroutineScope {
        if (pairs.isEmpty()) return@coroutineScope emptyList()
        val callerContext = currentCoroutineContext()
        val semaphore = Semaphore(concurrency.coerceAtLeast(1))
        val deferred = pairs.map { (region, ip) ->
            async(Dispatchers.IO) {
                semaphore.withPermit {
                    val result = CdnSpeedResult(region, ip, testTcpPing(ip, timeoutMs))
                    // 进度回调切回调用方上下文串行执行：IO 线程只算结果，
                    // 不碰 UI 状态，避免与主线程组合迭代并发修改。
                    if (onResult != null) {
                        withContext(callerContext) { onResult(result) }
                    }
                    result
                }
            }
        }
        deferred.awaitAll().sortedWith(
            compareBy<CdnSpeedResult> { it.latencyMs == null }
                .thenBy { it.latencyMs ?: Long.MAX_VALUE }
                .thenBy { it.ip }
        )
    }

    /** 测单个 IP 的 TCP 延迟，连不上返回 null。 */
    suspend fun testSingle(ip: String, timeoutMs: Int = DEFAULT_TIMEOUT_MS): Long? =
        withContext(Dispatchers.IO) { testTcpPing(ip, timeoutMs) }

    /** 最快（延迟最小）的一个，全部不可达时返回 null。 */
    fun fastest(results: List<CdnSpeedResult>): CdnSpeedResult? =
        results.firstOrNull { it.latencyMs != null }

    /**
     * 对单个 IP 做纯 TCP connect（端口 443）：连上返回耗时毫秒，超时/拒绝/地址
     * 不合法返回 null。IPv4、IPv6 同测；不解析域名、不发任何应用层数据。
     */
    fun testTcpPing(ip: String, timeoutMs: Int = DEFAULT_TIMEOUT_MS): Long? {
        val addr = runCatching { InetAddress.getByName(ip) }.getOrNull() ?: return null
        return try {
            Socket().use { socket ->
                val start = android.os.SystemClock.elapsedRealtime()
                socket.connect(InetSocketAddress(addr, TCP_PORT), timeoutMs)
                android.os.SystemClock.elapsedRealtime() - start
            }
        } catch (e: Exception) {
            null
        }
    }
}
