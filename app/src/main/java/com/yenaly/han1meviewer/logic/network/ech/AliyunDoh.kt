package com.yenaly.han1meviewer.logic.network.ech

import com.yenaly.han1meviewer.constant.HANIME_MEDIA_CDN_HOST
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.dnsoverhttps.DnsOverHttps
import java.net.InetAddress
import java.util.concurrent.TimeUnit

/**
 * 阿里云 DoH 解析：实时解析 vdownload.hembed.com 拿媒体 CDN 的当前 IP。
 *
 * 直连 223.5.5.5 这个纯 IP 发 DoH 查询，SNI 用 dns.alidns.com——
 * 不走本地 DNS（本地 DNS 可能被污染，解析 dns.alidns.com 会拿到错的 IP）。
 * 与 App 现有 DoH 设施同一做法：DnsOverHttps + bootstrapDnsHosts（直连 IP + SNI），
 * 不碰用户 Cloudflare Gateway DoH 的配置，也不走系统 DNS。
 *
 * 只查 A 记录（IPv4）：媒体 CDN 钉 IP 只用 IPv4。
 */
object AliyunDoh {

    /** 阿里云 DoH 域名：只做 SNI / Host / 证书校验，连接直连下面的 bootstrap IP。 */
    private const val DOH_URL = "https://dns.alidns.com/dns-query"

    /** 阿里云公共 DNS IP，直连用，不经过本地 DNS 解析。 */
    private const val BOOTSTRAP_IP = "223.5.5.5"

    /** 解析结果的区域标签（测速列表与设置摘要里显示）。 */
    const val RESOLVE_REGION = "阿里雲解析"

    /**
     * 无地域证据时的区域标签（存盘值，显示层再本地化）。javchu 视频组 t33 的
     * IP 段 PTR 全空、无法按地域分类，一律标此值，不得编造地区。
     */
    const val UNKNOWN_REGION = "未知"

    private val client: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(10, TimeUnit.SECONDS)
            .build()
    }

    private val dns: DnsOverHttps by lazy {
        DnsOverHttps.Builder()
            .client(client)
            .url(DOH_URL.toHttpUrl())
            .bootstrapDnsHosts(listOf(InetAddress.getByName(BOOTSTRAP_IP)))
            .includeIPv6(false)
            .post(false)
            .resolvePrivateAddresses(false)
            .resolvePublicAddresses(true)
            .build()
    }

    /**
     * 用阿里云 DoH 实时解析 vdownload.hembed.com，返回去重后的 IPv4 列表
     * （一般 5 个，CDN77 怎么改都是当前可用的 IP）。
     * 失败时抛异常，调用方显示原因 + 重试，不静默吞掉。
     */
    @Throws(Exception::class)
    fun resolveMediaCdnIps(): List<String> {
        return resolveHostIps(HANIME_MEDIA_CDN_HOST)
    }

    /**
     * 按指定媒体域名实时解析（IPv4，去重）。javchu 视频组 t33.cdn2020.com 的
     * DNS 链每轮只返回单个轮换 A 记录（TTL 约 1 秒），单次解析只能拿到当次子集；
     * 冷启动要拿全候选须用 [collectHostIpsMultiRound] 多轮收集。收集到的 IP
     * 只是当次 DNS 返回的运行时候选，不是内置静态池，地域一律未知（[UNKNOWN_REGION]），
     * 不得伪装成内置池来源或编造地域；测速与落盘由调用方按当次实测结果做。
     */
    @Throws(Exception::class)
    fun resolveHostIps(host: String): List<String> {
        return dns.lookup(host)
            .map { it.hostAddress }
            .filter { it.contains('.') }
            .distinct()
    }

    /**
     * 多轮解析收集：反复解析同一主机直到候选不再新增或达上限，合并去重返回。
     * 适用于 t33 这类单轮只返回一个轮换 IP 的域名（多轮后通常能收集到约 5 个）。
     * 单轮失败（抛异常或空结果）不中断整体收集：连续 [emptyRoundsToStop] 轮
     * 空结果就停；已有候选后连续 [idleRoundsToStop] 轮无新增也停。
     * 收集到的 IP 只来自当次 DNS 返回，不扫网段邻居充数。全程失败返回空列表，
     * 调用方据此回退自动解析，不得编造候选。
     */
    suspend fun collectHostIpsMultiRound(
        host: String,
        maxRounds: Int = 10,
        idleRoundsToStop: Int = 3,
        emptyRoundsToStop: Int = 3,
    ): List<String> = withContext(Dispatchers.IO) {
        val collected = LinkedHashSet<String>()
        var idleRounds = 0
        var emptyRounds = 0
        var round = 0
        while (round < maxRounds) {
            round++
            val ips = runCatching { resolveHostIps(host) }.getOrDefault(emptyList())
            if (ips.isEmpty()) {
                emptyRounds++
                if (emptyRounds >= emptyRoundsToStop) break
            } else {
                emptyRounds = 0
                val added = ips.count { collected.add(it) }
                if (added == 0) {
                    idleRounds++
                    if (collected.isNotEmpty() && idleRounds >= idleRoundsToStop) break
                } else {
                    idleRounds = 0
                }
            }
            if (round < maxRounds) delay(200)
        }
        collected.toList()
    }
}
