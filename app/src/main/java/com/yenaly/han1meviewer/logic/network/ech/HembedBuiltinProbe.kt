package com.yenaly.han1meviewer.logic.network.ech

import android.content.Context
import android.telephony.SubscriptionManager
import android.telephony.TelephonyManager
import android.util.Log
import com.yenaly.han1meviewer.constant.HANIME_BACKUP_MEDIA_CDN_HOST
import com.yenaly.han1meviewer.constant.HANIME_MEDIA_CDN_HOST
import com.yenaly.han1meviewer.logic.network.DohConfig
import com.yenaly.han1meviewer.logic.prefs.Preferences
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.InputStream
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
 * 内置 hembed CDN77 IP 池测速（预收集版）。
 *
 * 池数据见 [HembedBuiltinPool]：构建前用多地 ECS + 公共 DoH 反复查询
 * vdownload.hembed.com 合并去重、按 PTR 分地域后写死进 APP（232 个：153 IPv4 + 79 IPv6）。
 * 本对象不再做运行时慢枚举（A 记录 TTL 约 15 秒、每次只返回约 5 个轮换 IP，
 * 在 APP 里反复查 30+ 次又慢又只能看到就近 PoP）；打开界面直接对内置 IP 逐个测速：
 * TCP 443 → TLS（真实 SNI=vdownload.hembed.com、验书）→ HTTP Range 只读，
 * 普通 TLS 失败补 tcp#9 对照（本地代理在 TCP 层真切分 ClientHello、切到 SNI 中间、间隔 300ms）。
 * IPv6 只测 TCP 存活单独计数（与旧版口径一致，界面标注区分）。
 * 排序按本机实测：完整可用（HTTP 200/206）同组按耗时快→慢，其次需 tcp#9 救回，
 * 再次仅可达，最后不可达；地域只作标签，不写死封禁名单（东京节点靠当次实测自然排后）。
 * 仅保留可选的「刷新池」：用当前自定义 DoH 查几轮，把新 IP 追加进本次列表（不默认跑）。
 *
 * 点选生效：选中 IP 写入 Preferences.hembedManualIp 持久化，由 EchDoh.resolve / HDns
 * 在解析 hembed 两域名时最高优先级返回（见 Preferences.mediaCdnNodeIps），
 * 连接用选定 IP，但 SNI 与证书校验仍为 vdownload.hembed.com。
 * 注意：视频直链若为 vdownload-N 子域（站方 VPS）不在本池范围，本池只管 CDN77 域名。
 *
 * 证据等级：排序以本机 443/TLS 实测为准；79.127.235.52 的 itdog 80 端口 TCPing
 * （移动节点基本 0% 丢包、约 210–250ms）仅为路由可达旁证，不等同手机 443 可用。
 * secure 参数只在手机内存使用、诊断打码、不落明文。
 */
object HembedBuiltinProbe {
    private const val TAG = "HY-HEMBED-BUILTIN"
    const val HOST = HANIME_MEDIA_CDN_HOST
    const val BACKUP_HOST = HANIME_BACKUP_MEDIA_CDN_HOST
    const val TEST_PATH = "/410060-2160p.mp4"
    const val EXTRA_IP = "79.127.235.52"
    private const val TCP_TIMEOUT_MS = 3_000
    private const val TLS_TIMEOUT_MS = 4_000
    private const val HTTP_TIMEOUT_MS = 4_000

    data class IpProbeResult(
        val ip: String,
        val method: Int, // -1 普通 TLS，9 tcp#9 对照
        val isIpv6: Boolean,
        var source: String, // builtin / refresh-doh / manual-fill / single-test
        var ptr: String = "",
        var region: String = "地域未知",
        var regionCode: String = "",
        var network: String = "",
        var sightings: Int = 0, // 预收集时的出现次数（内置池）
        var ecsHint: String = "",
        var tcpOk: Boolean = false,
        var tlsOk: Boolean = false,
        var certOk: Boolean = false,
        var certNames: String = "",
        var httpStatus: String = "",
        var httpCode: Int = 0,
        var bytes: Int = 0,
        var reachable: Boolean = false,
        var fullOk: Boolean = false,
        var failedStage: String = "tcp",
        var ms: Long = 0,
        var error: String = "",
        var controlFor: String = "",
        var tcp9CutBytes: Int = -1,
        var skippedTls: Boolean = false,
    ) {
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
            skippedTls && tcpOk -> "IPv6 TCP 通 · 未测TLS"
            tcpOk -> "TLS 失败"
            else -> "TCP 不通"
        }
        fun toJson(): JSONObject = JSONObject().apply {
            put("ip", ip); put("method", method); put("is_ipv6", isIpv6)
            put("source", source)
            put("ptr", ptr); put("region", region); put("region_code", regionCode)
            put("network", network); put("builtin_sightings", sightings); put("ecs_hint", ecsHint)
            put("tcp_ok", tcpOk); put("tls_ok", tlsOk); put("cert_ok", certOk)
            put("cert", certNames); put("http_status", httpStatus); put("http_code", httpCode)
            put("bytes", bytes); put("reachable", reachable); put("full_ok", fullOk)
            put("failed_stage", failedStage); put("ms", ms); put("error", error)
            put("skipped_tls", skippedTls)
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

    data class BuiltinReport(
        val results: List<IpProbeResult>,
        val carrier: CarrierInfo,
        val carrierLabel: String,
        val totalMs: Long,
        val checkedAtMs: Long,
        val hasQuery: Boolean,
        val queryMasked: String,
        val refreshedIps: List<String>,
        val refreshNote: String,
    ) {
        val ipv4Count: Int get() = results.map { it.ip }.distinct().count { ':' !in it }
        val ipv6Count: Int get() = results.map { it.ip }.distinct().count { ':' in it }
        fun countPlain(pred: (IpProbeResult) -> Boolean): Int =
            results.filter { it.method == -1 && pred(it) }.size
    }

    // ---------------- 运营商识别（默认数据订阅，广电 46015 单列） ----------------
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
            val head = String(buf, 0, minOf(n, 200), Charsets.ISO_8859_1)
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

    // ---------------- 可选手动刷新（不默认跑） ----------------
    /**
     * 用当前自定义 DoH（DohConfig.probeUrl()）对两域名各查 A/AAAA 若干轮，
     * 返回本次解析到、且不在内置池中的新 IP。失败返回空列表并在 note 说明，不中断测速。
     */
    fun refreshFromDoh(rounds: Int = 4): Pair<List<String>, String> {
        val dohUrl = DohConfig.probeUrl()
        val pins = DohConfig.bootstrapIps()
            .mapNotNull { runCatching { InetAddress.getByName(it) }.getOrNull() }
        val clientBuilder = OkHttpClient.Builder()
            .connectTimeout(4, TimeUnit.SECONDS)
            .readTimeout(4, TimeUnit.SECONDS)
        if (pins.isNotEmpty()) {
            clientBuilder.dns(object : okhttp3.Dns {
                override fun lookup(hostname: String): List<java.net.InetAddress> = pins
            })
        }
        val client = clientBuilder.build()
        val found = linkedSetOf<String>()
        var okQueries = 0
        var totalQueries = 0
        var lastError = ""
        val enc = { s: String -> java.net.URLEncoder.encode(s, "UTF-8") }
        for (round in 1..rounds) {
            for (name in listOf(HOST, BACKUP_HOST)) {
                for (type in listOf("A", "AAAA")) {
                    totalQueries++
                    try {
                        val sep = if (dohUrl.contains("?")) "&" else "?"
                        val url = "$dohUrl${sep}name=${enc(name)}&type=${enc(type)}"
                        val req = Request.Builder().url(url)
                            .header("Accept", "application/dns-json")
                            .header("User-Agent", "Han1meViewer/hembed-builtin")
                            .build()
                        client.newCall(req).execute().use { resp ->
                            if (!resp.isSuccessful) error("DoH HTTP ${resp.code}")
                            val body = resp.body?.string().orEmpty()
                            val answers = JSONObject(body).optJSONArray("Answer") ?: return@use
                            okQueries++
                            for (i in 0 until answers.length()) {
                                val a = answers.optJSONObject(i) ?: continue
                                val t = a.optInt("type", -1)
                                val v = a.optString("data", "").trim().trimEnd('.')
                                if ((t == 1 || t == 28) && v.isNotEmpty()) found.add(v)
                            }
                        }
                    } catch (e: Exception) {
                        lastError = errText(e).take(120)
                    }
                }
            }
        }
        val builtin = HembedBuiltinPool.IPS.map { it.ip }.toSet()
        val fresh = found.filter { it !in builtin }
        val note = "refresh: $okQueries/$totalQueries queries ok via $dohUrl, found ${found.size} ips, ${fresh.size} not in builtin pool" +
            if (lastError.isNotEmpty() && okQueries == 0) " (last error: $lastError)" else ""
        return fresh to note
    }

    private fun ptrOf(ip: String): String = try {
        InetAddress.getByName(ip).canonicalHostName?.takeIf { it != ip }?.take(120).orEmpty()
    } catch (_: Exception) {
        ""
    }

    private fun networkOf(ip: String): String {
        return if (":" in ip) {
            ip.split(":").take(4).joinToString(":") + "::/64"
        } else {
            val parts = ip.split(".")
            if (parts.size == 4) parts.take(3).joinToString(".") + ".0/24" else ip
        }
    }

    // ---------------- 全池测速（内置池直测） ----------------
    /**
     * 对内置池逐个测速（不枚举）。[extraIps] 为手动补填/刷新得到的新 IP，一并测；
     * [onlyIp] 非空时只测这一个。[includeV6] 为 false 时跳过 IPv6（界面可勾选，默认测 TCP 存活）。
     */
    fun runBuiltin(
        context: Context,
        secureQuery: String = "",
        extraIps: List<String> = emptyList(),
        onlyIp: String = "",
        includeV6: Boolean = true,
        onProgress: (done: Int, total: Int, msg: String) -> Unit = { _, _, _ -> },
        onEach: (IpProbeResult) -> Unit = {},
    ): BuiltinReport {
        val start = System.currentTimeMillis()
        val carrier = detectCarrier(context)
        val query = extractQuery(secureQuery)
        val pathQ = TEST_PATH + if (query.isNotEmpty()) "?$query" else ""

        val targets = mutableListOf<Triple<String, String, BuiltinHembedIp?>>() // ip, source, builtin?
        if (onlyIp.isNotBlank()) {
            val ip = onlyIp.trim().trim('[', ']')
            targets.add(Triple(ip, "single-test", HembedBuiltinPool.byIp(ip)))
        } else {
            for (b in HembedBuiltinPool.IPS) {
                if (b.isV6 && !includeV6) continue
                targets.add(Triple(b.ip, "builtin", b))
            }
            val known = targets.map { it.first }.toSet()
            for (raw in extraIps) {
                val ip = raw.trim().trim('[', ']')
                if (ip.isEmpty() || ip in known) continue
                if (":" in ip && !includeV6) continue
                targets.add(Triple(ip, "manual-fill", HembedBuiltinPool.byIp(ip)))
            }
            if (EXTRA_IP !in known && EXTRA_IP !in extraIps) {
                targets.add(Triple(EXTRA_IP, "extra-candidate", HembedBuiltinPool.byIp(EXTRA_IP)))
            }
        }

        val results = mutableListOf<IpProbeResult>()
        var done = 0
        onProgress(0, targets.size, "内置池 ${targets.size} 个 IP（不枚举），开始逐个测速…")
        for ((ip, source, builtin) in targets) {
            fun base(rec: IpProbeResult) {
                rec.source = source
                if (builtin != null) {
                    rec.ptr = builtin.ptr
                    rec.region = builtin.regionZh
                    rec.regionCode = builtin.code
                    rec.network = builtin.network
                    rec.sightings = builtin.sightings
                    rec.ecsHint = builtin.ecsHint
                } else {
                    val ptr = ptrOf(ip)
                    rec.ptr = ptr
                    // 刷新/补填的新 IP 实时按 PTR 标地域，拿不到标未知
                    val p = ptr.lowercase(Locale.ROOT)
                    val code = Regex("""\.([a-z]{3})\.cdn77\.com""").find(p)?.groupValues?.getOrNull(1)
                        ?: Regex("""unn-([a-z]{3})\.cdn77\.com""").find(p)?.groupValues?.getOrNull(1).orEmpty()
                    rec.regionCode = code
                    rec.region = if (code.isEmpty()) "地域未知" else code.uppercase(Locale.ROOT)
                    rec.network = networkOf(ip)
                }
            }
            fun finish(rec: IpProbeResult) {
                base(rec)
                results.add(rec); onEach(rec)
                done++
                onProgress(done, targets.size, "已测 $done/${targets.size}：$ip ${rec.statusLabel()}")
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
                if (!rec.reachable && rec.tcpOk) {
                    val rec9 = probeIp(ip, 9, pathQ)
                    base(rec9)
                    if (rec9.controlFor.isEmpty()) {
                        rec9.controlFor = "plain TLS failed at tls/http; tcp#9 via local proxy TCP-segment split"
                    }
                    results.add(rec9); onEach(rec9)
                    done++
                    onProgress(done, targets.size, "已测 $done/${targets.size}：$ip tcp#9 ${rec9.statusLabel()}")
                }
            }
            Thread.sleep(120)
        }
        val sorted = results.sortedWith(poolComparator)
        return BuiltinReport(
            results = sorted,
            carrier = carrier,
            carrierLabel = carrier.carrier,
            totalMs = System.currentTimeMillis() - start,
            checkedAtMs = start,
            hasQuery = query.isNotEmpty(),
            queryMasked = maskQuery(query),
            refreshedIps = emptyList(),
            refreshNote = "",
        )
    }

    val poolComparator: Comparator<IpProbeResult> =
        compareBy<IpProbeResult> { it.rank() }
            .thenBy { if (it.fullOk || it.reachable) it.ms else Long.MAX_VALUE }
            .thenBy { it.ip }

    fun sortedIps(results: List<IpProbeResult>): List<String> =
        results.sortedWith(poolComparator).map { it.ip }.distinct()

    fun buildDiagnosticJson(
        report: BuiltinReport,
        manualIp: String,
        manualSource: String,
        manualSelectedAtMs: Long,
    ): String {
        val root = JSONObject()
        root.put("kind", "hembed-builtin-pool-diagnostic")
        root.put("app", "com.yenaly.han1meviewer.ech")
        root.put("host", HOST)
        root.put("path", TEST_PATH)
        root.put("has_query", report.hasQuery)
        root.put("query_masked", report.queryMasked)
        root.put("carrier", report.carrierLabel)
        root.put("carrier_zh", carrierLabelZh(report.carrierLabel))
        root.put("carrier_info", report.carrier.toJson())
        root.put("checked_at_ms", report.checkedAtMs)
        root.put("total_ms", report.totalMs)
        root.put("builtin_collected_at", HembedBuiltinPool.COLLECTED_AT)
        root.put("builtin_total", HembedBuiltinPool.TOTAL)
        val man = JSONObject()
        man.put("manual_ip", manualIp)
        man.put("source", if (manualIp.isEmpty()) "" else manualSource)
        man.put("selected_at_ms", manualSelectedAtMs)
        man.put("effective", manualIp.isNotEmpty())
        man.put("note", "选中后经 EchDoh.resolve + Preferences.mediaCdnNodeIps 钩子生效，SNI/证书仍为 $HOST")
        root.put("manual_selection", man)
        root.put("effective_node_ips", JSONArray(Preferences.mediaCdnNodeIps))
        if (report.refreshNote.isNotEmpty()) root.put("refresh_note", report.refreshNote)
        val summary = JSONObject()
        summary.put("builtin_total", HembedBuiltinPool.TOTAL)
        summary.put("tested_distinct", report.results.map { it.ip }.distinct().size)
        summary.put("ipv4", report.ipv4Count)
        summary.put("ipv6", report.ipv6Count)
        summary.put("tcp_ok", report.countPlain { it.tcpOk })
        summary.put("tls_cert_ok_reachable", report.countPlain { it.reachable })
        summary.put("full_http_ok", report.countPlain { it.fullOk })
        summary.put("extra_ip_present", report.results.any { it.ip == EXTRA_IP })
        summary.put("sorting", "full_ok first (by ms asc), then tcp9-reachable, then reachable, then unreachable; region label only, no hardcoded ban list")
        summary.put("evidence", "排序以本机 443/TLS 实测为准；79.127.235.52 的 itdog 80 端口 TCPing 仅为路由可达旁证，与手机 443 实测分开")
        root.put("summary", summary)
        val arr = JSONArray()
        for (r in report.results) {
            val j = r.toJson()
            j.put("manual_selected", r.ip == manualIp && manualIp.isNotEmpty())
            arr.put(j)
        }
        root.put("results", arr)
        return root.toString(2)
    }
}
