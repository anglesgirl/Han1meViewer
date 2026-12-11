package com.yenaly.han1meviewer.logic.network.ech

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Log
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.math.BigInteger
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.Principal
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.util.Date
import java.util.concurrent.Executors
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.X509KeyManager
import javax.security.auth.x500.X500Principal

/**
 * 登录 B 方案的进程内本地代理（127.0.0.1 随机端口）。
 *
 * 背景：登录表单不能由 App 代发（JS 桥劫持 POST）——hCaptcha 在 WebView 里过、
 * POST 却由原生侧发，出口不一致时服务器直接拒绝（302 跳回 /login）。
 * B 方案让浏览器自己提交，同时全部流量经 ProxyController 指到本代理：
 *
 * ```
 * WebView ──CONNECT──▶ 本代理（127.0.0.1，TLS 终止，自签证书）
 *                        │ 解密后逐个 HTTP 请求转发
 *                        ▼
 *                   OkHttp + Conscrypt ECH ──▶ 真站
 * ```
 *
 * - 页面域名/origin/cookie 全是真实的，hCaptcha 认域名、与提交同一出口；
 * - 表单绝对地址也走代理，没有绕过问题（区别于改写 URL 到 127 的 A 方案）；
 * - 转发复用 [HyWebViewHelper.echClient]/[HyWebViewHelper.directClient]，
 *   ECH 策略与拦截路径一致：ECH-required host 失败 fail-closed（回 502），
 *   非 required host 才回落 DoH 直连 TLS；
 * - 转发不跟随重定向（302 原样回浏览器，浏览器自己跟随）、不管 Cookie
 *   （Cookie/Set-Cookie 只透传头，浏览器 CookieManager 自己管）。
 *
 * TLS 终止用 AndroidKeyStore 自签证书（任意 host 同一张）；登录 WebView 在
 * onReceivedSslError 里放行——证书错误必然来自这张自签证书，且仅限登录页。
 *
 * 生命周期跟 LoginActivity 走：进页面 [start]、出页面 [stop]。
 */
class LoginProxyServer {

    private val executor = Executors.newCachedThreadPool { r ->
        Thread(r, "login-proxy").apply { isDaemon = true }
    }

    @Volatile
    private var serverSocket: ServerSocket? = null

    @Volatile
    private var running = false

    /** 监听端口；未启动为 -1。 */
    val port: Int get() = serverSocket?.localPort ?: -1

    /**
     * 启动代理并返回端口。绑定 127.0.0.1 随机端口，只接受本机连接。
     * 失败抛异常，调用方必须给用户可见提示并回落旧路径，不许静默。
     */
    fun start(): Int {
        check(serverSocket == null) { "LoginProxyServer already started" }
        // 先把自签证书/SSLContext 备好，失败在启动阶段就暴露，别等第一个 CONNECT
        serverSslContext()
        val socket = ServerSocket(0, BACKLOG, InetAddress.getByName("127.0.0.1"))
        serverSocket = socket
        running = true
        executor.execute {
            while (running) {
                val client = try {
                    socket.accept()
                } catch (e: Exception) {
                    if (running) Log.w(TAG, "accept failed: ${e.javaClass.simpleName} ${e.message}")
                    break
                }
                executor.execute { handleConnection(client) }
            }
        }
        Log.i(TAG, "login proxy listening on 127.0.0.1:${socket.localPort}")
        return socket.localPort
    }

    fun stop() {
        running = false
        runCatching { serverSocket?.close() }
        serverSocket = null
        executor.shutdownNow()
        Log.i(TAG, "login proxy stopped")
    }

    // ------------------------------------------------------------------ 连接处理

    private fun handleConnection(client: Socket) {
        try {
            client.soTimeout = IDLE_TIMEOUT_MS
            val input = BufferedInputStream(client.getInputStream())
            val output = BufferedOutputStream(client.getOutputStream())
            val first = readRequestHead(input) ?: return
            if (first.method.equals("CONNECT", ignoreCase = true)) {
                handleConnect(client, input, output, first)
            } else {
                // 明文 HTTP：代理式绝对 URI 请求，keep-alive 循环
                var head: RequestHead? = first
                while (head != null) {
                    val keepAlive = servePlainRequest(input, output, head)
                    if (!keepAlive) break
                    head = readRequestHead(input)
                }
            }
        } catch (e: Exception) {
            Log.d(TAG, "connection closed: ${e.javaClass.simpleName} ${e.message}")
        } finally {
            runCatching { client.close() }
        }
    }

    private fun handleConnect(
        client: Socket,
        input: BufferedInputStream,
        output: BufferedOutputStream,
        head: RequestHead,
    ) {
        val authority = head.target
        val host = parseHost(authority)
        val port = parsePort(authority, 443)
        if (host.isNullOrBlank()) {
            writeSimpleResponse(output, 400, "Bad Request", "bad CONNECT target")
            return
        }
        // CONNECT 不带 body；若浏览器带了 Content-Length 也直接忽略（协议上不该有）
        output.write("HTTP/1.1 200 Connection Established\r\n\r\n".toByteArray(Charsets.US_ASCII))
        output.flush()

        val sslSocket = serverSslContext().socketFactory
            .createSocket(client, host, port, true) as SSLSocket
        sslSocket.useClientMode = false
        sslSocket.soTimeout = HANDSHAKE_TIMEOUT_MS
        try {
            sslSocket.startHandshake()
        } catch (e: Exception) {
            Log.w(TAG, "TLS handshake failed host=$host: ${e.javaClass.simpleName} ${e.message}")
            runCatching { sslSocket.close() }
            return
        }
        sslSocket.soTimeout = IDLE_TIMEOUT_MS
        Log.d(TAG, "CONNECT established host=$host")

        val tlsInput = BufferedInputStream(sslSocket.inputStream)
        val tlsOutput = BufferedOutputStream(sslSocket.outputStream)
        val base = if (port == 443) "https://${bracketHost(host)}" else "https://${bracketHost(host)}:$port"
        try {
            while (true) {
                val reqHead = readRequestHead(tlsInput) ?: break
                val keepAlive = serveRequest(tlsInput, tlsOutput, reqHead, base, host)
                if (!keepAlive) break
            }
        } finally {
            runCatching { sslSocket.close() }
        }
    }

    /** 明文 HTTP 绝对 URI 请求。返回是否 keep-alive。 */
    private fun servePlainRequest(
        input: BufferedInputStream,
        output: BufferedOutputStream,
        head: RequestHead,
    ): Boolean {
        val url = head.target
        if (!url.startsWith("http://", ignoreCase = true)) {
            writeSimpleResponse(output, 400, "Bad Request", "only absolute http URI or CONNECT")
            return false
        }
        val host = runCatching { java.net.URI(url).host }.getOrNull()
        return serveRequest(input, output, head, base = null, hostHint = host)
    }

    /**
     * 转发一个请求并写回响应。base 非空时 target 是 origin-form（CONNECT 解密后），
     * 拼成绝对 URL；base 为空时 target 本身就是绝对 URL。
     * 返回是否 keep-alive。
     */
    private fun serveRequest(
        input: BufferedInputStream,
        output: BufferedOutputStream,
        head: RequestHead,
        base: String?,
        hostHint: String?,
    ): Boolean {
        val url = when {
            base == null -> head.target
            head.target.startsWith("http://", true) || head.target.startsWith("https://", true) -> head.target
            else -> base + if (head.target.startsWith("/")) head.target else "/${head.target}"
        }
        val host = hostHint ?: runCatching { java.net.URI(url).host }.getOrNull() ?: "unknown"
        val keepAlive = wantsKeepAlive(head)

        // Expect: 100-continue 先回 100 再读 body
        if (head.header("Expect")?.contains("100-continue", ignoreCase = true) == true) {
            output.write("HTTP/1.1 100 Continue\r\n\r\n".toByteArray(Charsets.US_ASCII))
            output.flush()
        }
        val body = try {
            readBody(input, head)
        } catch (e: Exception) {
            Log.w(TAG, "read body failed host=$host method=${head.method}: ${e.javaClass.simpleName}")
            return false
        }

        val response = try {
            forward(head.method, url, head.headers, body)
        } catch (e: Exception) {
            Log.e(TAG, "forward failed host=$host method=${head.method}: ${e.javaClass.simpleName} ${e.message}")
            runCatching {
                writeSimpleResponse(output, 502, "Bad Gateway", "proxy forward failed: ${e.javaClass.simpleName}")
            }
            return false
        }

        response.use { resp ->
            Log.d(TAG, "${head.method} host=$host -> ${resp.code}")
            try {
                writeResponse(output, head.method, resp, keepAlive)
            } catch (e: Exception) {
                Log.w(TAG, "write response failed host=$host: ${e.javaClass.simpleName} ${e.message}")
                return false
            }
        }
        return keepAlive
    }

    // ------------------------------------------------------------------ 转发

    /**
     * 经 ECH 引擎转发。策略与 HyWebViewHelper.intercept 一致：
     * 先 ECH（幂等方法失败后 700ms 重试一次，覆盖 ECH 配置首次未就绪）；
     * ECH-required host 失败 fail-closed 抛异常；非 required 才回落 DoH 直连。
     */
    private fun forward(
        method: String,
        url: String,
        headers: List<Pair<String, String>>,
        body: ByteArray?,
    ): Response {
        val host = runCatching { java.net.URI(url).host }.getOrNull() ?: ""
        val idempotent = method.equals("GET", true) || method.equals("HEAD", true)
        var lastError: Exception? = null
        val attempts = if (idempotent) 2 else 1
        for (attempt in 0 until attempts) {
            try {
                return HyWebViewHelper.echClient.newCall(buildRequest(method, url, headers, body)).execute()
            } catch (e: Exception) {
                lastError = e
                Log.w(TAG, "ECH forward attempt ${attempt + 1}/$attempts failed host=$host method=$method: ${e.javaClass.simpleName}")
                if (attempt == 0 && attempts > 1) {
                    try { Thread.sleep(700) } catch (_: InterruptedException) {}
                }
            }
        }
        if (ConscryptEch.isEchRequired(host)) {
            throw IOException("ECH required for host=$host, forward failed", lastError)
        }
        Log.w(TAG, "ECH forward failed, fallback direct TLS host=$host method=$method")
        return HyWebViewHelper.directClient.newCall(buildRequest(method, url, headers, body)).execute()
    }

    private fun buildRequest(
        method: String,
        url: String,
        headers: List<Pair<String, String>>,
        body: ByteArray?,
    ): Request {
        val builder = Request.Builder().url(url)
        var contentType: String? = null
        for ((name, value) in headers) {
            when {
                name.equals("Content-Type", true) -> contentType = value
                name.lowercase() in HOP_BY_HOP_REQUEST_HEADERS -> Unit
                // Host 交给 OkHttp 按最终 URL 生成（CdnHostRewriter 改写域名后才对得上）
                name.equals("Host", true) -> Unit
                // Content-Length 交给 OkHttp 按 body 生成
                name.equals("Content-Length", true) -> Unit
                else -> builder.addHeader(name, value)
            }
        }
        val requestBody = when {
            body != null -> body.toRequestBody(contentType?.toMediaTypeOrNull())
            // 无 body 的 POST/PUT 等：OkHttp 要求非空 RequestBody，给空 body
            method.equals("POST", true) || method.equals("PUT", true) ||
                method.equals("PATCH", true) -> ByteArray(0).toRequestBody(contentType?.toMediaTypeOrNull())
            else -> null
        }
        return builder.method(method, requestBody).build()
    }

    // ------------------------------------------------------------------ HTTP 解析/写回

    private class RequestHead(
        val method: String,
        val target: String,
        val version: String,
        val headers: List<Pair<String, String>>,
    ) {
        fun header(name: String): String? =
            headers.firstOrNull { it.first.equals(name, ignoreCase = true) }?.second
    }

    /** 读请求行 + 头。EOF 返回 null。 */
    private fun readRequestHead(input: BufferedInputStream): RequestHead? {
        var line = readLine(input) ?: return null
        // 容忍前导空行（keep-alive 连接上偶发）
        while (line.isEmpty()) {
            line = readLine(input) ?: return null
        }
        val parts = line.split(' ', limit = 3)
        if (parts.size < 2) throw IOException("bad request line")
        val method = parts[0]
        val target = parts[1]
        val version = parts.getOrNull(2) ?: "HTTP/1.1"
        val headers = mutableListOf<Pair<String, String>>()
        var total = 0
        while (true) {
            val h = readLine(input) ?: throw IOException("EOF in headers")
            if (h.isEmpty()) break
            total += h.length
            if (total > MAX_HEADER_BYTES || headers.size > MAX_HEADERS) {
                throw IOException("headers too large")
            }
            val idx = h.indexOf(':')
            if (idx <= 0) continue
            headers += h.substring(0, idx).trim() to h.substring(idx + 1).trim()
        }
        return RequestHead(method, target, version, headers)
    }

    private fun readBody(input: BufferedInputStream, head: RequestHead): ByteArray? {
        val te = head.header("Transfer-Encoding")
        if (te?.contains("chunked", ignoreCase = true) == true) {
            val out = ByteArrayOutputStream()
            while (true) {
                val sizeLine = readLine(input) ?: throw IOException("EOF in chunked body")
                val size = sizeLine.substringBefore(';').trim().toIntOrNull(16)
                    ?: throw IOException("bad chunk size")
                if (size == 0) {
                    // trailer 头读到空行
                    while (true) {
                        val t = readLine(input) ?: break
                        if (t.isEmpty()) break
                    }
                    break
                }
                if (out.size() + size > MAX_BODY_BYTES) throw IOException("body too large")
                copyExactly(input, out, size)
                // chunk 后 CRLF
                val crlf = readLine(input)
                if (crlf == null) throw IOException("EOF after chunk")
            }
            return out.toByteArray()
        }
        val length = head.header("Content-Length")?.trim()?.toLongOrNull() ?: return null
        if (length < 0 || length > MAX_BODY_BYTES) throw IOException("bad content-length")
        if (length == 0L) return ByteArray(0)
        val out = ByteArrayOutputStream(length.toInt())
        copyExactly(input, out, length.toInt())
        return out.toByteArray()
    }

    private fun copyExactly(input: InputStream, out: OutputStream, count: Int) {
        val buf = ByteArray(minOf(16 * 1024, count))
        var remaining = count
        while (remaining > 0) {
            val n = input.read(buf, 0, minOf(buf.size, remaining))
            if (n < 0) throw IOException("EOF in body")
            out.write(buf, 0, n)
            remaining -= n
        }
    }

    /** 读一行（去 CRLF）。EOF 且无数据返回 null。 */
    private fun readLine(input: BufferedInputStream): String? {
        val out = ByteArrayOutputStream(128)
        while (true) {
            val b = input.read()
            if (b < 0) {
                return if (out.size() == 0) null else out.toString(Charsets.ISO_8859_1.name())
            }
            if (b == '\n'.code) {
                val bytes = out.toByteArray()
                val end = if (bytes.isNotEmpty() && bytes[bytes.size - 1] == '\r'.code.toByte()) {
                    bytes.size - 1
                } else {
                    bytes.size
                }
                return String(bytes, 0, end, Charsets.ISO_8859_1)
            }
            out.write(b)
            if (out.size() > MAX_LINE_BYTES) throw IOException("line too long")
        }
    }

    private fun wantsKeepAlive(head: RequestHead): Boolean {
        val conn = head.header("Connection")?.lowercase()
        return when {
            conn?.contains("close") == true -> false
            head.version.equals("HTTP/1.0", ignoreCase = true) ->
                conn?.contains("keep-alive") == true
            else -> true
        }
    }

    private fun writeResponse(
        output: BufferedOutputStream,
        method: String,
        resp: Response,
        keepAlive: Boolean,
    ) {
        val noBody = method.equals("HEAD", true) || resp.code in 100..199 ||
            resp.code == 204 || resp.code == 304
        val head = StringBuilder()
        val reason = resp.message.ifBlank { reasonPhrase(resp.code) }
        head.append("HTTP/1.1 ").append(resp.code).append(' ').append(reason).append("\r\n")
        for ((name, value) in resp.headers) {
            when {
                name.lowercase() in HOP_BY_HOP_RESPONSE_HEADERS -> Unit
                // Alt-Svc 会让浏览器尝试 QUIC 直连绕过代理，剥掉
                name.equals("Alt-Svc", true) -> Unit
                // Content-Length 重新分帧；无 body 响应保留原值（HEAD 语义）
                name.equals("Content-Length", true) -> if (noBody) {
                    head.append(name).append(": ").append(value).append("\r\n")
                }
                else -> head.append(name).append(": ").append(value).append("\r\n")
            }
        }
        if (!noBody) head.append("Transfer-Encoding: chunked\r\n")
        head.append("Connection: ").append(if (keepAlive) "keep-alive" else "close").append("\r\n")
        head.append("\r\n")
        output.write(head.toString().toByteArray(Charsets.ISO_8859_1))

        if (!noBody) {
            val bodyStream = resp.body?.byteStream()
            if (bodyStream != null) {
                val buf = ByteArray(16 * 1024)
                while (true) {
                    val n = bodyStream.read(buf)
                    if (n < 0) break
                    if (n == 0) continue
                    output.write(n.toString(16).toByteArray(Charsets.US_ASCII))
                    output.write(CRLF)
                    output.write(buf, 0, n)
                    output.write(CRLF)
                }
            }
            output.write("0\r\n\r\n".toByteArray(Charsets.US_ASCII))
        }
        output.flush()
    }

    private fun writeSimpleResponse(
        output: BufferedOutputStream,
        code: Int,
        reason: String,
        message: String,
    ) {
        val body = message.toByteArray(Charsets.UTF_8)
        val head = "HTTP/1.1 $code $reason\r\n" +
            "Content-Type: text/plain; charset=utf-8\r\n" +
            "Content-Length: ${body.size}\r\n" +
            "Connection: close\r\n\r\n"
        output.write(head.toByteArray(Charsets.US_ASCII))
        output.write(body)
        output.flush()
    }

    private fun reasonPhrase(code: Int): String = when (code) {
        200 -> "OK"; 201 -> "Created"; 204 -> "No Content"
        301 -> "Moved Permanently"; 302 -> "Found"; 303 -> "See Other"
        304 -> "Not Modified"; 307 -> "Temporary Redirect"; 308 -> "Permanent Redirect"
        400 -> "Bad Request"; 401 -> "Unauthorized"; 403 -> "Forbidden"
        404 -> "Not Found"; 500 -> "Internal Server Error"; 502 -> "Bad Gateway"
        503 -> "Service Unavailable"
        else -> "Status"
    }

    private fun parseHost(authority: String): String? {
        val a = authority.trim()
        return when {
            a.startsWith("[") -> a.substringAfter('[').substringBefore(']').ifBlank { null }
            else -> a.substringBefore(':').ifBlank { null }
        }
    }

    private fun parsePort(authority: String, default: Int): Int {
        val a = authority.trim()
        val portPart = when {
            a.startsWith("[") -> a.substringAfter(']', "").removePrefix(":")
            else -> a.substringAfter(':', "")
        }
        return portPart.toIntOrNull() ?: default
    }

    private fun bracketHost(host: String): String =
        if (host.contains(':')) "[$host]" else host

    // ------------------------------------------------------------------ 自签证书

    @Volatile
    private var sslContext: SSLContext? = null

    /**
     * TLS 终止用的 SSLContext：AndroidKeyStore 生成/复用自签证书（CN=localhost，
     * 任意 host 同一张）。私钥不可导出，直接用 AndroidKeyStore 初始化
     * KeyManagerFactory，并包装 KeyManager 固定 alias，避免选到别的密钥。
     */
    private fun serverSslContext(): SSLContext {
        sslContext?.let { return it }
        synchronized(this) {
            sslContext?.let { return it }
            val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
            if (!ks.containsAlias(CERT_ALIAS)) {
                val now = System.currentTimeMillis()
                val spec = KeyGenParameterSpec.Builder(
                    CERT_ALIAS,
                    KeyProperties.PURPOSE_SIGN,
                )
                    .setDigests(KeyProperties.DIGEST_SHA256)
                    .setSignaturePaddings(KeyProperties.SIGNATURE_PADDING_RSA_PKCS1)
                    .setKeySize(2048)
                    .setCertificateSubject(X500Principal("CN=localhost"))
                    .setCertificateSerialNumber(BigInteger.ONE)
                    .setCertificateNotBefore(Date(now - DAY_MS))
                    .setCertificateNotAfter(Date(now + 3650 * DAY_MS))
                    .build()
                KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_RSA, "AndroidKeyStore")
                    .apply { initialize(spec) }
                    .generateKeyPair()
                Log.i(TAG, "generated self-signed cert for login proxy")
            }
            val kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm())
            kmf.init(ks, null)
            val delegate = kmf.keyManagers.filterIsInstance<X509KeyManager>().firstOrNull()
                ?: throw IllegalStateException("no X509KeyManager for login proxy")
            val keyManager = object : X509KeyManager {
                override fun getClientAliases(keyType: String?, issuers: Array<out Principal>?) =
                    delegate.getClientAliases(keyType, issuers)

                override fun chooseClientAlias(
                    keyType: Array<out String>?,
                    issuers: Array<out Principal>?,
                    socket: Socket?,
                ) = delegate.chooseClientAlias(keyType, issuers, socket)

                override fun getServerAliases(keyType: String?, issuers: Array<out Principal>?) =
                    arrayOf(CERT_ALIAS)

                override fun chooseServerAlias(
                    keyType: String?,
                    issuers: Array<out Principal>?,
                    socket: Socket?,
                ) = CERT_ALIAS

                override fun getCertificateChain(alias: String?): Array<X509Certificate> =
                    delegate.getCertificateChain(alias) ?: emptyArray()

                override fun getPrivateKey(alias: String?): PrivateKey? =
                    delegate.getPrivateKey(alias)
            }
            val ctx = SSLContext.getInstance("TLS").apply {
                init(arrayOf(keyManager), null, SecureRandom())
            }
            sslContext = ctx
            return ctx
        }
    }

    private companion object {
        const val TAG = "LoginProxy"
        const val CERT_ALIAS = "hanime-login-proxy"
        const val BACKLOG = 64
        const val IDLE_TIMEOUT_MS = 60_000
        const val HANDSHAKE_TIMEOUT_MS = 15_000
        const val MAX_LINE_BYTES = 16 * 1024
        const val MAX_HEADER_BYTES = 64 * 1024
        const val MAX_HEADERS = 200
        const val MAX_BODY_BYTES = 32 * 1024 * 1024
        const val DAY_MS = 24L * 60 * 60 * 1000
        val CRLF = "\r\n".toByteArray(Charsets.US_ASCII)

        /** 请求侧逐跳头：不透传给真站。 */
        val HOP_BY_HOP_REQUEST_HEADERS = setOf(
            "connection", "proxy-connection", "keep-alive", "te", "trailer",
            "transfer-encoding", "upgrade", "proxy-authorization", "expect",
        )

        /** 响应侧逐跳头：不透传给浏览器（分帧由本代理重做）。 */
        val HOP_BY_HOP_RESPONSE_HEADERS = setOf(
            "connection", "proxy-connection", "keep-alive", "transfer-encoding",
            "trailer", "upgrade",
        )
    }
}
