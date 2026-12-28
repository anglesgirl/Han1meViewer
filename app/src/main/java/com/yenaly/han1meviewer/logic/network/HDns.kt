package com.yenaly.han1meviewer.logic.network

import android.os.SystemClock
import android.util.Log
import com.yenaly.han1meviewer.constant.HANIME_BACKUP_MEDIA_CDN_HOST
import com.yenaly.han1meviewer.constant.HANIME_MEDIA_CDN_HOST
import com.yenaly.han1meviewer.constant.HanimeConstants.HANIME_HOSTNAME
import com.yenaly.han1meviewer.logic.network.ech.DiagLog
import com.yenaly.han1meviewer.logic.prefs.Preferences
import okhttp3.Dns
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.dnsoverhttps.DnsOverHttps
import java.net.InetAddress
import java.util.concurrent.TimeUnit

/**
 * @project Han1meViewer
 * @author Yenaly Liew
 * @time 2024/03/10 010 17:01
 */
class HDns : Dns {

    private data class DohRuntimeConfig(
        val url: String,
        val bootstrapIps: List<String>,
        val timeoutSeconds: Int,
    )

    @Volatile
    private var cachedDohConfig: DohRuntimeConfig? = null

    @Volatile
    private var cachedDohDns: Dns? = null

    companion object {

        private val cloudFlareIps = listOf(
            "172.64.229.154", "162.159.0.1", "108.162.192.1", "172.64.33.1", "104.19.0.1",
            "2606:4700:3035::ac43:bb8d", "2606:4700:3030::6815:746", "2606:4700:3030::6815:714"
        )

        private val getchuIps = listOf("210.155.150.166", "210.155.150.145")

        private const val GETCHU_HOSTNAME = "www.getchu.com"

        /**
         * 添加DNS
         */
        private operator fun MutableMap<String, List<InetAddress>>.set(
            host: String, ips: List<String>,
        ) {
            this[host] = ips.map {
                InetAddress.getByAddress(host, InetAddress.getByName(it).address)
            }
        }

        /**
         * 解析自定义 IP 列表，逗号分隔
         */
        fun parseCustomIps(raw: String): List<String> {
            return raw.split(",")
                .map { it.trim() }
                .filter { it.isNotEmpty() }
        }

        /**
         * 验证自定义 IP 列表格式是否有效
         * @return 无效 IP 的错误信息列表，为空表示全部有效
         */
        fun validateCustomHosts(raw: String): List<String> {
            val errors = mutableListOf<String>()
            if (raw.isBlank()) return errors
            val ips = parseCustomIps(raw)
            if (ips.isEmpty()) {
                errors.add("No IP addresses entered")
                return errors
            }
            ips.forEach { ip ->
                if (!isValidIpAddress(ip)) {
                    errors.add("Invalid IP address: \"$ip\"")
                }
            }
            return errors
        }

        private fun isValidIpAddress(ip: String): Boolean {
            return runCatching {
                val addr = InetAddress.getByName(ip)
                addr.hostAddress == ip || addr.hostAddress == ip.removePrefix("[")
                    .removeSuffix("]")
            }.getOrDefault(false)
        }
    }

    override fun lookup(hostname: String): List<InetAddress> {
        val start = SystemClock.elapsedRealtime()
        return try {
            val result = lookupInternal(hostname)
            DiagLog.log("dns", "$hostname -> ${result.size} ips ${SystemClock.elapsedRealtime() - start}ms")
            result
        } catch (e: Exception) {
            DiagLog.log("dns", "$hostname FAIL ${e.javaClass.simpleName} ${SystemClock.elapsedRealtime() - start}ms")
            throw e
        }
    }

    private fun lookupInternal(hostname: String): List<InetAddress> {
        if (hostname == GETCHU_HOSTNAME) {
            return getchuIps.map {
                InetAddress.getByAddress(hostname, InetAddress.getByName(it).address)
            }
        }

        // 媒体 CDN 选区节点 IP：用户选了区域（或手动填了 IP）后，
        // vdownload.hembed.com / 1497203185.rsc.cdn77.org 优先解析到指定节点，
        // 后面接正常解析结果兜底（手动 IP 失效时本次连接自动尝试下一个）。
        // 图片和视频都是这个 host，选区对两者都生效；SNI/证书仍按原域名。
        val lowerHost = hostname.lowercase()
        if (lowerHost == HANIME_MEDIA_CDN_HOST.lowercase() ||
            lowerHost == HANIME_BACKUP_MEDIA_CDN_HOST.lowercase()
        ) {
            val nodeIps = Preferences.mediaCdnNodeIps
            if (nodeIps.isNotEmpty()) {
                val pinned = nodeIps.mapNotNull {
                    runCatching { InetAddress.getByName(it) }.getOrNull()
                }
                if (pinned.isNotEmpty()) {
                    val fallback = resolveNormal(hostname)
                    val merged = (pinned + fallback).distinctBy { it.hostAddress }
                    DiagLog.log("dns", "$hostname pinned=${pinned.mapNotNull { it.hostAddress }} fallback=${fallback.size} -> ${merged.mapNotNull { it.hostAddress }}")
                    return merged.map {
                        InetAddress.getByAddress(hostname, it.address)
                    }
                }
            }
        }

        if (Preferences.useBuiltInHosts && HANIME_HOSTNAME.contains(hostname)) {
            val customIps = resolveCustomIps()
            if (!customIps.isNullOrEmpty()) {
                return customIps.map {
                    InetAddress.getByAddress(hostname, InetAddress.getByName(it).address)
                }
            }
            return cloudFlareIps.map {
                InetAddress.getByAddress(hostname, InetAddress.getByName(it).address)
            }
        }

        return resolveNormal(hostname)
    }

    /** 正常解析路径（自定义 DoH 或系统 DNS），供手动 IP 兜底与无指定时共用。 */
    private fun resolveNormal(hostname: String): List<InetAddress> {
        val dohUrl = DohConfig.resolveUrl()
        if (!dohUrl.isNullOrBlank()) {
            return runCatching { lookupByDoH(dohUrl, hostname) }
                .getOrElse {
                    DiagLog.log("dns", "$hostname DoH FAIL ${it.javaClass.simpleName} -> system")
                    Log.w("DOH", "lookup failed for $hostname: ${it.message}")
                    Dns.SYSTEM.lookup(hostname)
                }
        }
        return Dns.SYSTEM.lookup(hostname)
    }

    private fun lookupByDoH(dohUrl: String, hostname: String): List<InetAddress> {
        val config = DohRuntimeConfig(
            url = dohUrl,
            bootstrapIps = DohConfig.bootstrapIps(),
            timeoutSeconds = DohConfig.timeoutSeconds(),
        )
        val dns = getOrCreateDohDns(config)
        return dns.lookup(hostname).also {
            Log.i("DOH", it.toString())
        }
    }

    fun lookupByDoHOnly(hostname: String): List<InetAddress> {
        val dohUrl = DohConfig.resolveUrl() ?: error("DoH is disabled")
        return lookupByDoH(dohUrl, hostname)
    }

    private fun getOrCreateDohDns(config: DohRuntimeConfig): Dns {
        val currentDns = cachedDohDns
        if (currentDns != null && cachedDohConfig == config) return currentDns

        synchronized(this) {
            val dnsAgain = cachedDohDns
            if (dnsAgain != null && cachedDohConfig == config) return dnsAgain

            val client = OkHttpClient.Builder()
                .connectTimeout(config.timeoutSeconds.toLong(), TimeUnit.SECONDS)
                .readTimeout(config.timeoutSeconds.toLong(), TimeUnit.SECONDS)
                .build()
            val bootstrapHosts = config.bootstrapIps.mapNotNull { ip ->
                runCatching { InetAddress.getByName(ip) }.getOrNull()
            }
            val dnsBuilder = DnsOverHttps.Builder()
                .client(client)
                .url(config.url.toHttpUrl())
                .includeIPv6(true)
                .post(false)
                .resolvePrivateAddresses(true)
                .resolvePublicAddresses(true)
            if (bootstrapHosts.isNotEmpty()) {
                dnsBuilder.bootstrapDnsHosts(bootstrapHosts)
            }
            val dns = dnsBuilder.build()

            cachedDohConfig = config
            cachedDohDns = dns
            return dns
        }
    }

    fun getCDNList(host: String): List<String> {
        if (host == GETCHU_HOSTNAME) {
            return getchuIps.distinct()
        }
        // hembed 内置池手动点选 / 媒体 CDN 指定节点：两域名优先返回指定 IP，
        // 后接正常解析兜底（与 lookup 同口径，手动失效时自动试下一个）。
        val lowerHost2 = host.lowercase()
        if (lowerHost2 == HANIME_MEDIA_CDN_HOST.lowercase() ||
            lowerHost2 == HANIME_BACKUP_MEDIA_CDN_HOST.lowercase()
        ) {
            val nodeIps2 = Preferences.mediaCdnNodeIps
            if (nodeIps2.isNotEmpty()) {
                val fallback = runCatching { resolveNormal(host) }
                    .getOrDefault(emptyList())
                    .mapNotNull { it.hostAddress }
                return (nodeIps2 + fallback).distinct()
            }
        }

        if (Preferences.useBuiltInHosts && HANIME_HOSTNAME.contains(host)) {
            val customIps = resolveCustomIps()
            if (!customIps.isNullOrEmpty()) {
                return customIps.distinct()
            }
            return cloudFlareIps.distinct()
        }

        return runCatching {
            Dns.SYSTEM.lookup(host).map { it.hostAddress }.distinct()
        }.getOrElse {
            it.printStackTrace()
            emptyList()
        }
    }

    @Volatile
    private var cachedCustomIps: List<String>? = null

    @Volatile
    private var cachedCustomIpsRaw: String? = null

    private fun resolveCustomIps(): List<String>? {
        val raw = Preferences.customHostsData
        if (raw.isBlank()) return null
        if (raw == cachedCustomIpsRaw && cachedCustomIps != null) {
            return cachedCustomIps
        }
        val result = parseCustomIps(raw)
        cachedCustomIpsRaw = raw
        cachedCustomIps = result
        return result
    }

}
