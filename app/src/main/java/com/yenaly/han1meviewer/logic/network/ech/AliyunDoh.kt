package com.yenaly.han1meviewer.logic.network.ech

import com.yenaly.han1meviewer.constant.HANIME_MEDIA_CDN_HOST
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
     * 按指定媒体域名实时解析（IPv4，去重）。javchu 视频组当前按 t33.cdn2020.com
     * 降级（PTR 全空、无合格池，见 cdn2020-t33-pool-report.md）：调用方只能用本结果
     * 做「重新解析」类自动更新，不得据此编造手动选择、地域或 Top 结果；播放仍走
     * 正常解析兜底。
     */
    @Throws(Exception::class)
    fun resolveHostIps(host: String): List<String> {
        return dns.lookup(host)
            .map { it.hostAddress }
            .filter { it.contains('.') }
            .distinct()
    }
}
