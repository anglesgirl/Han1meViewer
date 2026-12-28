package com.yenaly.han1meviewer.logic.network.ech

import android.content.Context
import android.telephony.SubscriptionManager
import android.telephony.TelephonyManager
import android.util.Log
import com.yenaly.han1meviewer.HANIME_BACKUP_MEDIA_CDN_HOST
import com.yenaly.han1meviewer.HANIME_MEDIA_CDN_HOST
import com.yenaly.han1meviewer.logic.network.DohConfig
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URI
import java.security.cert.X509Certificate
import java.util.Locale
import java.util.concurrent.TimeUnit
import javax.net.ssl.SNIHostName
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager

/**
 * hembed（vdownload.hembed.com → CDN77）完整 IP 池枚举 + 自动逐 IP 探测 + 手动点选。
 *
 * 背景（用户实测）：自动解析当次只返回约 5 个 IP，移动/广电网络下这 5 个可能全不可用；
 * 而完整池里其实有可用节点（如新加坡 79.127.235.52 移动放行、广电手机普通 TLS 直接 206，
 * 东京节点在移动下无法连接）。所以本对象做三件事（枚举/三层判定/运营商识别移植自
 * PH-Explorer v1.8.12 已验证逻辑；tcp#9 因 Android JSSE 无 MemoryBIO，
 * 改用本地转发代理在 TCP 层真切分 ClientHello，效果等价且如实记录切分字节数）：
 * 1. 枚举：多来源反复查询去重整合——自定义 DoH（优先，≥30 次）+ 公共 DoH 兜底
 *    （Cloudflare/Google/Quad9，短超时、失败静默跳过）+ 系统解析器补充；
 *    IPv4/IPv6 分开，含额外候选 79.127.235.52，允许手动补填；
 *    每个 IP 记录被哪些来源看到、各来源 sightings，诊断 JSON 可见整合过程。
 * 2. 自动测：逐 IP 测 TCP 443 → TLS（真实 SNI=vdownload.hembed.com，cert_ok）→
 *    HTTP Range 只读；普通 TLS 在 TLS/HTTP 层失败时补测 tcp#9 对照
 *    （首段切到 SNI 中间、间隔 300ms）。测完按可用性排序：full_ok 优先且按耗时，
 *    其次需 tcp#9 的，再次不可达。地域只作标签，不写死封禁名单。
 * 3. 点选生效：选中 IP 经 Preferences.hembedManualIp 持久化，由 EchDoh.resolve / HDns
 *    在解析 hembed 域名时最高优先级返回，SNI 与证书校验仍为 vdownload.hembed.com。
 *
 * 证据等级：排序以本机 443/TLS 实测为准（最高）；79.127.235.52 的 itdog 80 端口
 * TCPing 仅为国内路由可达旁证，不等同于手机 443 可用。secure 参数只在内存、诊断打码。
 */
object HembedIpPoolProbe {
    private const val TAG = "HY-HEMBED-POOL"
    const val HOST = HANIME_MEDIA_CDN_HOST
    const val BACKUP_HOST = HANIME_BACKUP_MEDIA_CDN_HOST
    const val TEST_PATH = "/410060-2160p.mp4"
    const val EXTRA_IP = "79.127.235.52"
    const val ENUM_QUERIES = 30
    private const val BUDGET_MS = 170_000L
    private const val ENUM_BUDGET_MS = 75_000L
    private const val TCP_TIMEOUT_MS = 3_000
    private const val TLS_TIMEOUT_MS = 4_000
    private const val HTTP_TIMEOUT_MS = 4_000

    /** 公共 DoH 兜底来源：短超时、失败静默跳过（用户网络下 1.1.1.1/8.8.8.8 曾实测不通）。 */
    private val PUBLIC_DOH = listOf(
        "cloudflare" to "https://cloudflare-dns.com/dns-query",
        "google" to "https://dns.google/resolve",
        "quad9" to "https://dns.quad9.net/dns-query",
    )

    // ---------------- 数据模型 ----------------

    data class IpProbeResult(
        val ip: String,
        val method: Int, // -1 普通 TLS, 9 tcp#9 对照
        val isIpv6: Boolean,
        var source: String, // dns-enumeration / system-dns / extra-candidate / manual-fill
        var dnsSources: List<String> = emptyList(),
        var sightingsBySource: Map<String, Int> = emptyMap(),
        var dnsSightings: Int = 0,
        var ptr: String = "",
        var region: String = "地域未知",
        var regionCode: String = "",
        var tcpOk: Boolean = false,
        var tlsOk: Boolean = false,
        var certOk: Boolean = false,
        var certNames: String = "",
        var httpStatus: String = "",
        var httpCode: Int = 0,
        var bytes: Int = 0,
        var reachable: Boolean = false, // TCP+TLS+cert_ok（网络可达）
        var fullOk: Boolean = false, // HTTP 200/206（完整下载可用）
        var failedStage: String = "tcp", // tcp / tls / http / "" 成功
        var ms: Long = 0,
        var error: String = "",
        var controlFor: String = "",
        var tcp9CutBytes: Int = -1,
        var skippedTls: Boolean = false,
    ) {
        /** 排序档位：0=full_ok，1=需 tcp#9 才行，2=仅可达无 HTTP，3=不可达 */
        fun rank(): Int = when {
            fullOk -> 0
            method == 9 && reachable -> 1
            reachable -> 2
            else -> 3
        }
        fun statusLabel(): String = when {
            fullOk -> "可用 · HTTP $httpCode"
            method == 9 && reachable -> "需 tcp#9 · 可达"
            reachable -> "可达 · HTTP 未通"
            tcpOk -> "TLS 失败"
            else -> "TCP 不通"
        }
        fun toJson(): JSONObject = JSONObject().apply {
            put("ip", ip); put("method", method); put("is_ipv6", isIpv6)
            put("source", source)
            put("dns_sources", JSONArray(dnsSources))
            val sb = JSONObject()
            for ((k, v) in sightingsBySource) sb.put(k, v)
            put("sightings_by_source", sb)
            put("dns_sightings", dnsSightings)
            put("ptr", ptr); put("region", region); put("region_code", regionCode)
            put("tcp_ok", tcpOk); put("tls_ok", tlsOk); put("cert_ok", certOk)
            put("cert", certNames); put("http_status", httpStatus); put("http_code", httpCode)
            put("bytes", bytes); put("reachable", reachable); put("full_ok", fullOk)
            put("failed_stage", failedStage); put("ms", ms); put("error", error)
            if (controlFor.isNotEmpty()) put("control_for", controlFor)
            if (tcp9CutBytes > 0) put("tcp9_cut_bytes", tcp9CutBytes)
        }
    }

    data class CarrierInfo(
        val carrier: String = "unknown",
        val simCarrier: String = "unknown",
        val networkOperatorName: String = "",
        val networkOperator: String = "",
        val simOperatorName: String = "",
        val simOperator: String = "",
        val dataSubscriptionId: Int = -1,
    ) {
        fun toJson(): JSONObject = JSONObject().apply {
            put("carrier", carrier); put("sim_carrier", simCarrier)
            put("network_operator_name", networkOperatorName)
            put("network_operator", networkOperator)
            put("sim_operator_name", simOperatorName)
            put("sim_operator", simOperator)
            put("data_subscription_id", dataSubscriptionId)
        }
    }

    data class SourceStat(
        val key: String,
        val endpoint: String,
        var queries: Int = 0,
        var okQueries: Int = 0,
        var ipsFound: Int = 0,
        var error: String = "",
    ) {
        fun toJson(): JSONObject = JSONObject().apply {
            put("source", key); put("endpoint", endpoint)
            put("queries", queries); put("ok_queries", okQueries)
            put("ips_found", ipsFound); put("error", error)
        }
    }

    data class PoolReport(
        val results: List<IpProbeResult>,
        val carrier: CarrierInfo,
        val carrierLabel: String,
        val dohUrl: String,
        val enumQueries: Int,
        val cnames: List<String>,
        val enumErrors: List<String>,
        val systemIps: List<String>,
        val sourceStats: List<SourceStat>,
        val totalMs: Long,
        val checkedAtMs: Long,
        val hasQuery: Boolean,
        val queryMasked: String,
    ) {
        val ipv4Count: Int get() = results.map { it.ip }.distinct().count { ':' !in it }
        val ipv6Count: Int get() = results.map { it.ip }.distinct().count { ':' in it }
        fun countPlain(pred: (IpProbeResult) -> Boolean): Int =
            results.filter { it.method == -1 && pred(it) }.size
    }

    // ---------------- 运营商识别（移植自 PH：默认数据订阅、广电单列） ----------------

    fun carrierLabelForPlmn(plmn: String, name: String): String {
        val code = plmn.trim()
        val n = name.trim().lowercase(Locale.ROOT)
        return when {
            code.startsWith("46015") || "广电" in n || "broadcast" in n || "cbn" in n -> "broadcast"
            code.startsWith("46011") || code.startsWith("46003") || code.startsWith("46005") -> "telecom"
            code.startsWith("46000") || code.startsWith("46002") || code.startsWith("46004") ||
                code.startsWith("46007") || code.startsWith("46008") || code.startsWith("46013") ||
                code.startsWith("46020") -> "mobile"
            code.startsWith("46001") || code.startsWith("46006") || code.startsWith("46009") ||
                code.startsWith("46010") -> "unicom"
            code.isNotEmpty() -> "other"
            "telecom" in n || "ctcc" in n || "中国电信" in n -> "telecom"
            "mobile" in n || "cmcc" in n || "中国移动" in n -> "mobile"
            "unicom" in n || "cucc" in n || "中国联通" in n -> "unicom"
            n.isNotEmpty() -> "other"
            else -> "unknown"
        }
    }

    fun carrierLabelZh(label: String): String = when (label) {
        "telecom" -> "电信"
        "mobile" -> "移动"
        "unicom" -> "联通"
        "broadcast" -> "广电"
        "other" -> "其他运营商"
        else -> "未知运营商"
    }

    /** 识别默认数据订阅的运营商（双卡以流量卡为准）。只读运营商字段，无需 READ_PHONE_STATE。 */
    fun detectCarrier(context: Context): CarrierInfo {
        return try {
            val baseTm = context.getSystemService(Context.TELEPHONY_SERVICE) as? TelephonyManager
            var dataTm: TelephonyManager? = null
            var dataSubId = -1
            try {
                val defData = SubscriptionManager.getDefaultDataSubscriptionId()
                dataSubId = defData
                if (defData >= 0 && baseTm != null) dataTm = baseTm.createForSubscriptionId(defData)
            } catch (_: Exception) { }
            val tm = dataTm ?: baseTm
            val netName = tm?.networkOperatorName?.trim().orEmpty()
            val netCode = tm?.networkOperator?.trim().orEmpty()
            val simName = tm?.simOperatorName?.trim().orEmpty()
            val simCode = tm?.simOperator?.trim().orEmpty()
            CarrierInfo(
                carrier = carrierLabelForPlmn(netCode, netName),
                simCarrier = carrierLabelForPlmn(simCode, simName),
                networkOperatorName = netName,
                networkOperator = netCode,
                simOperatorName = simName,
                simOperator = simCode,
                dataSubscriptionId = dataSubId,
            )
        } catch (e: Exception) {
            Log.w(TAG, "detectCarrier failed: ${e.message}")
            CarrierInfo()
        }
    }

    // ---------------- 地域标签（PTR + 网段，不编造城市） ----------------

    private val REGION_BY_CODE = mapOf(
        "tyo" to "东京", "nrt" to "东京", "hnd" to "东京",
        "lax" to "洛杉矶", "sjc" to "圣何塞", "sea" to "西雅图", "ord" to "芝加哥",
        "iad" to "华盛顿", "dfw" to "达拉斯", "mia" to "迈阿密", "nyc" to "纽约", "ewr" to "纽瓦克",
        "sgp" to "新加坡", "sin" to "新加坡", "hkg" to "香港", "tpe" to "台北",
        "sel" to "首尔", "icn" to "首尔", "bom" to "孟买", "del" to "德里", "maa" to "金奈",
        "fra" to "法兰克福", "ams" to "阿姆斯特丹", "lhr" to "伦敦", "cdg" to "巴黎",
        "waw" to "华沙", "vie" to "维也纳", "mad" to "马德里", "bcn" to "巴塞罗那",
        "sto" to "斯德哥尔摩", "arn" to "斯德哥尔摩", "osl" to "奥斯陆", "hel" to "赫尔辛基",
        "jnb" to "约翰内斯堡", "syd" to "悉尼", "mel" to "墨尔本", "gru" to "圣保罗",
        "sao" to "圣保罗", "dub" to "都柏林", "zrh" to "苏黎世", "muc" to "慕尼黑",
    )

    fun regionOf(ptr: String): Pair<String, String> {
        val p = ptr.lowercase(Locale.ROOT)
        if (p.isBlank()) return "地域未知" to ""
        val m = Regex("""\.([a-z]{3})\.cdn77\.com""").find(p) ?: Regex("""\.([a-z]{3})\.""").find(p)
        val code = m?.groupValues?.getOrNull(1).orEmpty()
        val city = REGION_BY_CODE[code]
        return if (city != null) city to code else "地域未知" to code
    }

    fun networkOf(ip: String): String {
        return if (":" in ip) {
            ip.split(":").take(4).joinToString(":") + "::/64"
        } else {
            val parts = ip.split(".")
            if (parts.size == 4) parts.take(3).joinToString(".") + ".0/24" else ip
        }
    }

    fun ptrOf(ip: String): String = try {
        InetAddress.getByName(ip).canonicalHostName?.takeIf { it != ip }?.take(120).orEmpty()
    } catch (_: Exception) {
        ""
    }

    // ---------------- secure 参数（仅内存、打码） ----------------

    fun extractQuery(raw: String): String {
        var q = raw.trim()
        if ("://" in q) {
            q = try { URI(q).rawQuery.orEmpty() } catch (_: Exception) { "" }
        }
        if (q.startsWith("?")) q = q.substring(1)
        return q
    }

    fun maskQuery(q: String): String {
        if (q.isEmpty()) return ""
        return q.split("&").joinToString("&") { seg ->
            val idx = seg.indexOf('=')
            if (idx >= 0) {
                val k = seg.substring(0, idx); val v = seg.substring(idx + 1)
                if (v.isEmpty()) "$k=" else "$k=${v.take(4)}...(len=${v.length})"
            } else seg.take(12) + "..."
        }
    }

    // ---------------- 多来源 DoH 枚举 ----------------

    private fun dohClient(timeoutSec: Int, bootstrapPins: Boolean): OkHttpClient {
        val b = OkHttpClient.Builder()
            .connectTimeout(timeoutSec.toLong(), TimeUnit.SECONDS)
            .readTimeout(timeoutSec.toLong(), TimeUnit.SECONDS)
        if (bootstrapPins) {
            val pins = DohConfig.bootstrapIps()
                .mapNotNull { runCatching { InetAddress.getByName(it) }.getOrNull() }
            if (pins.isNotEmpty()) {
                b.dns(object : okhttp3.Dns {
                    override fun lookup(hostname: String): List<InetAddress> = pins
                })
            }
        }
        return b.build()
    }

    private fun dohQueryJson(
        client: OkHttpClient, dohUrl: String, name: String, type: String,
    ): List<Pair<Int, String>> {
        val sep = if (dohUrl.contains("?")) "&" else "?"
        val enc = { s: String -> java.net.URLEncoder.encode(s, "UTF-8") }
        val url = "$dohUrl${sep}name=${enc(name)}&type=${enc(type)}"
        val req = Request.Builder().url(url)
            .header("Accept", "application/dns-json")
            .header("User-Agent", "Han1meViewer/hembed-pool-probe")
            .build()
        client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) error("DoH HTTP ${resp.code}")
            val body = resp.body?.string().orEmpty()
            val answers = JSONObject(body).optJSONArray("Answer") ?: return emptyList()
            val out = mutableListOf<Pair<Int, String>>()
            for (i in 0 until answers.length()) {
                val a = answers.optJSONObject(i) ?: continue
                out.add(a.optInt("type", -1) to a.optString("data", "").trim().trimEnd('.'))
            }
            return out
        }
    }

    // ---------------- TLS 证书判定 ----------------

    private fun certOkOf(sock: SSLSocket, host: String): Pair<Boolean, String> {
        return try {
            val certs = sock.session.peerCertificates
            val names = mutableListOf<String>()
            for (c in certs.filterIsInstance<X509Certificate>()) {
                try {
                    c.subjectAlternativeNames?.forEach { san ->
                        if (san.size >= 2 && "dns".equals(san[0].toString(), true) && san[1] != null) {
                            names.add(san[1].toString())
                        }
                    }
                } catch (_: Exception) { }
                try {
                    val dn = c.subjectX500Principal.name
                    Regex("""CN=([^,]*)""").find(dn)?.groupValues?.getOrNull(1)?.let { names.add(it) }
                } catch (_: Exception) { }
            }
            val h = host.lowercase(Locale.ROOT)
            val ok = names.any { raw ->
                val n = raw.lowercase(Locale.ROOT).trim().trimStart('.')
                n == h || n == "hembed.com" || n.endsWith(".hembed.com") ||
                    n.endsWith(".cdn77.org") || n == "cdn77.org"
            }
            ok to names.distinct().take(4).joinToString(",").take(160)
        } catch (_: Exception) {
            false to ""
        }
    }

    // ---------------- tcp#9：本地转发代理在 TCP 层真切分 ----------------

    private fun indexOf(hay: ByteArray, needle: ByteArray): Int {
        if (needle.isEmpty() || hay.size < needle.size) return -1
        outer@ for (i in 0..hay.size - needle.size) {
            for (j in needle.indices) if (hay[i + j] != needle[j]) continue@outer
            return i
        }
        return -1
    }

    private fun readFully(ins: InputStream, buf: ByteArray, off: Int, len: Int): Boolean {
        var got = 0
        while (got < len) {
            val n = ins.read(buf, off + got, len - got)
            if (n < 0) return false
            got += n
        }
        return true
    }

    /**
     * 真 tcp#9：SSLSocket 连到本地代理端口，代理把首条 TLS 记录（ClientHello）
     * 在 TCP 层切两段发送给目标 IP——首段切到 SNI 中间、间隔 300ms 再发其余。
     * 真实 SNI 不变，服务端拼成完整记录。与 PH 的 BIO 段切分效果等价，
     * 切分字节数写入记录（tcp9CutBytes）供核对。Android JSSE 直接对目标 IP
     * 无法拦截内部 ClientHello 发送，故用本地代理转发实现。
     */
    private class Tcp9Proxy(private val targetIp: String, private val host: String) {
        private var server: ServerSocket? = null
        private var clientSide: Socket? = null
        private var targetSide: Socket? = null
        @Volatile var cutBytes: Int = -1
        @Volatile var proxyError: String = ""
        val localPort: Int get() = server?.localPort ?: -1

        fun start() {
            val srv = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
            server = srv
            srv.soTimeout = 6_000
            Thread {
                try {
                    val client = srv.accept()
                    clientSide = client
                    val target = Socket()
                    target.tcpNoDelay = true
                    target.connect(InetSocketAddress(targetIp, 443), TCP_TIMEOUT_MS)
                    targetSide = target
                    // 目标 → 客户端：原样转发
                    Thread {
                        try {
                            val buf = ByteArray(16 * 1024)
                            val ins = target.getInputStream(); val outs = client.getOutputStream()
                            while (true) {
                                val n = ins.read(buf)
                                if (n < 0) break
                                outs.write(buf, 0, n); outs.flush()
                            }
                        } catch (_: Exception) { } finally {
                            runCatching { client.shutdownOutput() }
                        }
                    }.apply { isDaemon = true }.start()
                    // 客户端 → 目标：首条记录切分，其余原样
                    val ins = client.getInputStream(); val outs = target.getOutputStream()
                    val header = ByteArray(5)
                    if (!readFully(ins, header, 0, 5)) { proxyError = "tcp9 proxy: short record header"; return@Thread }
                    val recLen = ((header[3].toInt() and 0xff) shl 8) or (header[4].toInt() and 0xff)
                    val payload = ByteArray(recLen)
                    if (recLen > 0 && !readFully(ins, payload, 0, recLen)) {
                        proxyError = "tcp9 proxy: short record payload"; return@Thread
                    }
                    val record = header + payload
                    val sni = host.encodeToByteArray()
                    val sniPos = indexOf(record, sni)
                    var cut = if (sniPos > 2) 5 + sniPos + maxOf(1, sni.size / 2)
                    else minOf(maxOf(6, record.size / 2), 64)
                    cut = cut.coerceIn(2, record.size - 1)
                    cutBytes = cut
                    outs.write(record, 0, cut); outs.flush()
                    Thread.sleep(300)
                    outs.write(record, cut, record.size - cut); outs.flush()
                    val buf = ByteArray(16 * 1024)
                    while (true) {
                        val n = ins.read(buf)
                        if (n < 0) break
                        outs.write(buf, 0, n); outs.flush()
                    }
                } catch (e: Exception) {
                    if (proxyError.isEmpty()) proxyError = "tcp9 proxy: ${e.message ?: e.javaClass.simpleName}"
                }
            }.apply { isDaemon = true }.start()
        }

        fun close() {
            runCatching { clientSide?.close() }
            runCatching { targetSide?.close() }
            runCatching { server?.close() }
        }
    }

    // ---------------- 逐 IP 探测 ----------------

    private val plainFactory: SSLSocketFactory by lazy {
        val tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
        tmf.init(null as java.security.KeyStore?)
        val tm = tmf.trustManagers.filterIsInstance<X509TrustManager>().first()
        SSLContext.getInstance("TLS").apply { init(null, arrayOf(tm), null) }.socketFactory
    }

    fun probeIp(ip: String, method: Int, pathQ: String, host: String = HOST): IpProbeResult {
        val t0 = System.currentTimeMillis()
        val rec = IpProbeResult(ip = ip, method = method, isIpv6 = ":" in ip, source = "")
        if (method == 9) {
            probeIpTcp9(ip, rec, pathQ, host)
        } else {
            var raw: Socket? = null
            var tls: SSLSocket? = null
            try {
                raw = Socket()
                raw.tcpNoDelay = true
                raw.connect(InetSocketAddress(ip, 443), TCP_TIMEOUT_MS)
                rec.tcpOk = true
                rec.failedStage = "tls"
                tls = (plainFactory.createSocket(raw, host, 443, false) as SSLSocket)
                tls.soTimeout = TLS_TIMEOUT_MS
                try {
                    val p = tls.sslParameters
                    p.serverNames = listOf(SNIHostName(host))
                    tls.sslParameters = p
                } catch (_: Exception) { }
                tls.startHandshake()
                rec.tlsOk = true
                finishTls(tls, rec, pathQ, host)
            } catch (e: Exception) {
                rec.error = errText(e)
                if (!rec.tcpOk) rec.failedStage = "tcp"
                else if (!rec.tlsOk) rec.failedStage = "tls"
            } finally {
                runCatching { tls?.close() }
                runCatching { raw?.close() }
            }
        }
        rec.ms = System.currentTimeMillis() - t0
        return rec
    }

    private fun probeIpTcp9(ip: String, rec: IpProbeResult, pathQ: String, host: String) {
        rec.controlFor = "plain TLS failed at tls/http; tcp#9 via local proxy TCP-segment split (first segment to mid-SNI, 300ms gap)"
        val proxy = Tcp9Proxy(ip, host)
        var tls: SSLSocket? = null
        try {
            // 先确认目标 TCP 可达（与普通探测同一口径，失败阶段仍记 tcp）
            Socket().use { s ->
                s.tcpNoDelay = true
                s.connect(InetSocketAddress(ip, 443), TCP_TIMEOUT_MS)
            }
            rec.tcpOk = true
            rec.failedStage = "tls"
            proxy.start()
            val port = proxy.localPort
            if (port <= 0) { rec.error = proxy.proxyError.ifEmpty { "tcp9 proxy start failed" }; return }
            tls = (plainFactory.createSocket("127.0.0.1", port) as SSLSocket)
            tls.soTimeout = TLS_TIMEOUT_MS
            try {
                val p = tls.sslParameters
                p.serverNames = listOf(SNIHostName(host))
                tls.sslParameters = p
            } catch (_: Exception) { }
            tls.startHandshake()
            rec.tlsOk = true
            rec.tcp9CutBytes = proxy.cutBytes
            finishTls(tls, rec, pathQ, host)
            if (proxy.cutBytes <= 0 && rec.error.isEmpty()) {
                rec.error = "tcp9 proxy did not split (cut=${proxy.cutBytes}) ${proxy.proxyError}".trim()
            }
        } catch (e: Exception) {
            rec.error = errText(e)
            if (!rec.tcpOk) rec.failedStage = "tcp"
            else if (!rec.tlsOk) rec.failedStage = "tls"
        } finally {
            runCatching { tls?.close() }
            proxy.close()
        }
    }

    private fun finishTls(tls: SSLSocket, rec: IpProbeResult, pathQ: String, host: String) {
        val (ok, names) = certOkOf(tls, host)
        rec.certOk = ok; rec.certNames = names
        if (ok) rec.reachable = true
        rec.failedStage = "http"
        tls.soTimeout = HTTP_TIMEOUT_MS
        doHttpRange(tls, rec, pathQ, host)
    }

    private fun doHttpRange(tls: SSLSocket, rec: IpProbeResult, pathQ: String, host: String) {
        val req = "GET $pathQ HTTP/1.1\r\nHost: $host\r\nConnection: close\r\n" +
            "Range: bytes=0-1023\r\nUser-Agent: Mozilla/5.0 (Linux; Android 10) AppleWebKit/537.36 Chrome/149 Mobile Safari/537.36\r\n\r\n"
        tls.outputStream.write(req.encodeToByteArray())
        tls.outputStream.flush()
        val buf = ByteArray(1024)
        val n = try { tls.inputStream.read(buf) } catch (e: Exception) { rec.error = errText(e); -1 }
        if (n > 0) {
            rec.bytes = n
            val head = buf.decodeToString(0, minOf(n, 200), Charsets.ISO_8859_1)
            rec.httpStatus = head.lineSequence().firstOrNull().orEmpty().take(80)
            rec.httpCode = rec.httpStatus.split(" ").getOrNull(1)?.toIntOrNull() ?: 0
            if (!rec.certOk) {
                rec.failedStage = "tls"
                if (rec.error.isEmpty()) rec.error = "cert mismatch: ${rec.certNames.ifEmpty { "no SAN/CN for hembed.com" }}"
            } else if (rec.httpCode in listOf(200, 206) || (rec.httpCode == 0 && rec.bytes >= 64)) {
                rec.fullOk = true; rec.failedStage = ""
            } else if (rec.error.isEmpty()) {
                rec.error = "unexpected HTTP status: ${rec.httpStatus.ifEmpty { "no status line" }}"
            }
        } else {
            if (rec.error.isEmpty()) rec.error = "empty response"
        }
        if (!rec.certOk && rec.error.isEmpty()) {
            rec.error = "cert mismatch: ${rec.certNames.ifEmpty { "no SAN/CN for hembed.com" }}"
        }
    }

    private fun errText(e: Throwable): String {
        val m = (e.message ?: e.javaClass.simpleName).replace(Regex("""\s+"""), " ").trim()
        return m.take(160)
    }

    // ---------------- 全池流程 ----------------

    /**
     * 多来源枚举完整 IP 池并自动逐个探测。
     * @param secureQuery 运行时签名查询串（或完整 URL），仅内存使用、诊断打码。
     * @param manualFillIp 用户手动补填的 IP（可空），来源 manual-fill。
     * @param onlyIp 非空时只测这一个 IP（“测试选中 IP”）。
     */
    fun runPool(
        context: Context,
        secureQuery: String = "",
        manualFillIp: String = "",
        onlyIp: String = "",
        onProgress: (done: Int, total: Int, msg: String) -> Unit = { _, _, _ -> },
        onEach: (IpProbeResult) -> Unit = {},
    ): PoolReport {
        val start = System.currentTimeMillis()
        val deadline = start + BUDGET_MS
        val enumDeadline = minOf(deadline - 60_000L, start + ENUM_BUDGET_MS)
        val carrier = detectCarrier(context)
        val dohUrl = DohConfig.probeUrl()
        val query = extractQuery(secureQuery)
        val pathQ = TEST_PATH + if (query.isNotEmpty()) "?$query" else ""

        // ---- 1) 多来源枚举整合 ----
        val sightings = linkedMapOf<String, MutableMap<String, Int>>() // ip -> source -> count
        val categories = mutableMapOf<String, String>() // ip -> 主类别
        val cnames = mutableListOf<String>()
        val enumErrors = mutableListOf<String>()
        val stats = mutableListOf<SourceStat>()
        var totalQueries = 0

        fun record(ip: String, sourceKey: String, category: String) {
            val m = sightings.getOrPut(ip) { linkedMapOf() }
            m[sourceKey] = (m[sourceKey] ?: 0) + 1
            if (ip !in categories) categories[ip] = category
        }

        fun runSource(
            key: String, endpoint: String, client: OkHttpClient,
            names: List<String>, rounds: Int, category: String,
        ) {
            val st = SourceStat(key, endpoint)
            var round = 0
            while (round < rounds && System.currentTimeMillis() < enumDeadline) {
                round++
                for (name in names) {
                    for (type in listOf("A", "AAAA")) {
                        if (System.currentTimeMillis() >= enumDeadline) break
                        st.queries++
                        try {
                            val ans = dohQueryJson(client, endpoint, name, type)
                            st.okQueries++
                            for ((t, v) in ans) {
                                when {
                                    t == 5 && v.isNotEmpty() && v !in cnames -> cnames.add(v)
                                    (t == 1 || t == 28) && v.isNotEmpty() -> record(v, key, category)
                                }
                            }
                        } catch (e: Exception) {
                            if (st.error.isEmpty()) st.error = errText(e).take(120)
                            if (enumErrors.size < 5) enumErrors.add("$key: ${errText(e).take(100)}")
                        }
                    }
                }
            }
            st.ipsFound = sightings.values.count { key in it }
            totalQueries += st.queries
            stats.add(st)
        }

        if (onlyIp.isBlank()) {
            // 来源① 自定义 DoH（优先）：反复 ≥30 次（A 记录 TTL ~15s、每次轮换约 5 个）
            runSource(
                "custom-doh", dohUrl, dohClient(4, bootstrapPins = true),
                names = listOf(HOST, BACKUP_HOST), rounds = 8, category = "dns-enumeration",
            )
            // 来源② 公共 DoH 兜底：每个来源 3 轮只查主域名，短超时、失败静默跳过
            for ((key, url) in PUBLIC_DOH) {
                if (System.currentTimeMillis() >= enumDeadline) break
                runSource(
                    key, url, dohClient(3, bootstrapPins = false),
                    names = listOf(HOST), rounds = 3, category = "dns-enumeration",
                )
            }
            // 来源③ 系统解析器补充（单次）
            val sysStat = SourceStat("system", "InetAddress.getAllByName", queries = 1)
            val systemIps = try {
                val ips = InetAddress.getAllByName(HOST).mapNotNull { it.hostAddress }.distinct()
                sysStat.okQueries = 1
                ips
            } catch (e: Exception) {
                sysStat.error = errText(e).take(120)
                emptyList()
            }
            for (ip in systemIps) record(ip, "system", "system-dns")
            sysStat.ipsFound = sightings.values.count { "system" in it }
            stats.add(sysStat)
        } else {
            stats.add(SourceStat("single-ip-test", onlyIp))
        }

        val systemIpsFinal = sightings.filter { "system" in it.value }.keys.toList()
        // 额外候选（必含）：用户确认移动放行的新加坡节点
        record(EXTRA_IP, "extra-candidate", "extra-candidate")
        categories[EXTRA_IP] = categories[EXTRA_IP] ?: "extra-candidate"
        if (EXTRA_IP !in sightings.getValue(EXTRA_IP)) {
            // 仅作为额外候选时保留来源标记（record 已写入）
        }
        // 手动补填
        val fill = manualFillIp.trim().trim('[', ']')
        if (fill.isNotEmpty()) {
            record(fill, "manual-fill", "manual-fill")
            categories[fill] = "manual-fill"
        }
        val allIps = if (onlyIp.isNotBlank()) listOf(onlyIp.trim().trim('[', ']'))
        else sightings.keys.sortedWith(compareBy({ if (":" in it) 1 else 0 }, { it }))

        // ---- 2) 逐 IP 自动测 ----
        val results = mutableListOf<IpProbeResult>()
        var done = 0
        onProgress(0, allIps.size, "多来源枚举完成：共 ${allIps.size} 个 IP，开始逐个测试…")
        for (ip in allIps) {
            val ptr = ptrOf(ip)
            val (region, code) = regionOf(ptr)
            val bySource = sightings[ip]?.toMap().orEmpty()
            fun base(rec: IpProbeResult) {
                rec.source = categories[ip] ?: "manual-fill"
                rec.dnsSources = bySource.keys.toList()
                rec.sightingsBySource = bySource
                rec.dnsSightings = bySource.values.sum()
                rec.ptr = ptr; rec.region = region; rec.regionCode = code
            }
            fun finish(rec: IpProbeResult) {
                base(rec)
                results.add(rec); onEach(rec)
                done++
                onProgress(done, allIps.size, "已测 $done/${allIps.size}：$ip ${rec.statusLabel()}")
            }
            if (System.currentTimeMillis() > deadline) {
                finish(IpProbeResult(ip, -1, ":" in ip, "").apply {
                    failedStage = "tcp"; error = "skipped: time budget exhausted"
                })
                continue
            }
            if (":" in ip) {
                val t0 = System.currentTimeMillis()
                val rec = IpProbeResult(ip, -1, true, "").apply { skippedTls = true }
                try {
                    Socket().use { s ->
                        s.tcpNoDelay = true
                        s.connect(InetSocketAddress(ip, 443), 2_500)
                    }
                    rec.tcpOk = true; rec.failedStage = "tls"
                    rec.error = "IPv6 TCP ok; TLS not attempted (IPv6 counted separately)"
                } catch (e: Exception) {
                    rec.error = errText(e)
                }
                rec.ms = System.currentTimeMillis() - t0
                finish(rec)
            } else {
                val rec = probeIp(ip, -1, pathQ)
                finish(rec)
                // tcp#9 对照：仅普通 TLS 走到 TLS 层又失败时补测（TCP 拒连切分救不了）
                if (!rec.reachable && rec.tcpOk && System.currentTimeMillis() < deadline) {
                    val rec9 = probeIp(ip, 9, pathQ)
                    base(rec9)
                    if (rec9.controlFor.isEmpty()) {
                        rec9.controlFor = "plain TLS failed at tls/http; tcp#9 via local proxy TCP-segment split"
                    }
                    results.add(rec9); onEach(rec9)
                    done++
                    onProgress(done, allIps.size, "已测 $done/${allIps.size}：$ip tcp#9 ${rec9.statusLabel()}")
                }
            }
            Thread.sleep(250)
        }

        val sorted = results.sortedWith(poolComparator)
        return PoolReport(
            results = sorted,
            carrier = carrier,
            carrierLabel = carrier.carrier,
            dohUrl = dohUrl,
            enumQueries = totalQueries,
            cnames = cnames,
            enumErrors = enumErrors,
            systemIps = systemIpsFinal,
            sourceStats = stats,
            totalMs = System.currentTimeMillis() - start,
            checkedAtMs = start,
            hasQuery = query.isNotEmpty(),
            queryMasked = maskQuery(query),
        )
    }

    /** 排序：full_ok 同组按耗时快→慢，其次 tcp#9 可达，再次仅可达，最后不可达。 */
    val poolComparator: Comparator<IpProbeResult> =
        compareBy<IpProbeResult> { it.rank() }
            .thenBy { if (it.fullOk || it.reachable) it.ms else Long.MAX_VALUE }
            .thenBy { it.ip }

    fun sortedIps(results: List<IpProbeResult>): List<String> =
        results.sortedWith(poolComparator).map { it.ip }.distinct()

    fun buildDiagnosticJson(
        report: PoolReport,
        manualIp: String,
        manualSource: String,
        manualSelectedAtMs: Long,
    ): String {
        val root = JSONObject()
        root.put("kind", "hembed-ip-pool-diagnostic")
        root.put("app", "com.yenaly.han1meviewer.ech")
        root.put("host", HOST)
        root.put("path", TEST_PATH)
        root.put("has_query", report.hasQuery)
        root.put("query_masked", report.queryMasked)
        root.put("carrier", report.carrierLabel)
        root.put("carrier_zh", carrierLabelZh(report.carrierLabel))
        root.put("carrier_info", report.carrier.toJson())
        root.put("doh_url", report.dohUrl)
        root.put("checked_at_ms", report.checkedAtMs)
        root.put("total_ms", report.totalMs)
        val man = JSONObject()
        man.put("manual_ip", manualIp)
        man.put("source", if (manualIp.isEmpty()) "" else manualSource)
        man.put("selected_at_ms", manualSelectedAtMs)
        man.put("effective", manualIp.isNotEmpty())
        man.put("note", "选中后经 EchDoh.resolve + Preferences.mediaCdnNodeIps 钩子生效，SNI/证书仍为 $HOST")
        root.put("manual_selection", man)
        root.put("effective_node_ips", JSONArray(com.yenaly.han1meviewer.Preferences.mediaCdnNodeIps))
        val dns = JSONObject()
        dns.put("endpoint", report.dohUrl)
        dns.put("queries", report.enumQueries)
        dns.put("cnames", JSONArray(report.cnames))
        dns.put("system_ips", JSONArray(report.systemIps))
        dns.put("errors_sample", JSONArray(report.enumErrors))
        val srcArr = JSONArray()
        for (s in report.sourceStats) srcArr.put(s.toJson())
        dns.put("sources", srcArr)
        root.put("dns", dns)
        val summary = JSONObject()
        summary.put("total_enumerated", report.results.map { it.ip }.distinct().size)
        summary.put("ipv4", report.ipv4Count)
        summary.put("ipv6", report.ipv6Count)
        summary.put("tcp_ok", report.countPlain { it.tcpOk })
        summary.put("tls_cert_ok_reachable", report.countPlain { it.reachable })
        summary.put("full_http_ok", report.countPlain { it.fullOk })
        summary.put("extra_ip_present", report.results.any { it.ip == EXTRA_IP })
        summary.put("enum_queries", report.enumQueries)
        summary.put("cnames", JSONArray(report.cnames))
        summary.put("sorting", "full_ok first (by ms asc), then tcp9-reachable, then reachable, then unreachable; region label only, no hardcoded ban list")
        summary.put("evidence", "排序以本机 443/TLS 实测为准；79.127.235.52 的 itdog 80 端口 TCPing 仅为路由可达旁证")
        root.put("summary", summary)
        val arr = JSONArray()
        for (r in report.results) {
            val j = r.toJson()
            j.put("network", networkOf(r.ip))
            j.put("manual_selected", r.ip == manualIp && manualIp.isNotEmpty())
            arr.put(j)
        }
        root.put("results", arr)
        return root.toString(2)
    }

    /** 校验手动补填 IP 格式（与 HDns 同法：主机地址回比，防 DNS 名混入）。 */
    fun isValidIpLiteral(s: String): Boolean {
        val v = s.trim().trim('[', ']')
        if (v.isEmpty()) return false
        return try {
            val a = InetAddress.getByName(v)
            val h = a.hostAddress ?: return false
            h == v || h.equals(v, true)
        } catch (_: Exception) {
            false
        }
    }

    /** 仅供界面：把 dohUrl 转 HttpUrl（保留扩展点，与 EchProbe 同口径）。 */
    fun dohHttpUrl(url: String) = url.toHttpUrl()
}
