package com.yenaly.han1meviewer.logic.network.ech

import android.util.Log
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Google 登录透明 CONNECT 小代理（App 内 Kotlin 实现，不带任何外部程序）。
 *
 * 背景：系统 WebView 没有按 host 固定 IP / 设置 DNS 的 API，现有
 * EchDoh 强制解析只作用在 OkHttp 层。WebView 访问真实
 * https://accounts.google.com 时只能经 ProxyController 的代理覆盖出网。
 * 本类在 127.0.0.1 随机端口监听，只处理 CONNECT <google-host>:443：
 * 按 GoogleEgressPool 的 62 个国内入口 IP 顺序裸 TCP 拨号（不终止 TLS、
 * 不读 SNI、不改 URL、不碰 Cookie），成功回 200 后双向透传字节。
 * SNI 与证书仍由 WebView 按原域名校验。
 *
 * 安全边界：非 CONNECT、非 Google 后缀族、非 443 端口一律拒绝；
 * 诊断日志只记 host、尝试序号与成功/失败类别，绝不记 TLS 内容与任何值。
 */
class GoogleConnectProxy {

    companion object {
        private const val TAG = "GoogleConnectProxy"
        private const val CONNECT_TIMEOUT_MS = 4_000
        private const val HEADER_TIMEOUT_MS = 15_000
        private const val MAX_HEADER_BYTES = 8 * 1024
        private const val COPY_BUFFER_BYTES = 16 * 1024
    }

    private var serverSocket: ServerSocket? = null
    private val running = AtomicBoolean(false)

    @Volatile
    var port: Int = 0
        private set

    fun start(): Boolean {
        if (running.get()) return true
        return try {
            val socket = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
            serverSocket = socket
            port = socket.localPort
            running.set(true)
            Thread({ acceptLoop(socket) }, "GoogleConnectProxy-accept").apply {
                isDaemon = true
                start()
            }
            Log.i(TAG, "listening on 127.0.0.1:$port")
            DiagLog.log("glogin", "connect proxy started port=$port")
            true
        } catch (e: Exception) {
            Log.e(TAG, "start failed: ${e.javaClass.simpleName}")
            running.set(false)
            false
        }
    }

    fun stop() {
        running.set(false)
        runCatching { serverSocket?.close() }
        serverSocket = null
        Log.i(TAG, "stopped")
    }

    private fun acceptLoop(socket: ServerSocket) {
        while (running.get()) {
            val client = try {
                socket.accept()
            } catch (e: Exception) {
                if (running.get()) Log.w(TAG, "accept failed: ${e.javaClass.simpleName}")
                break
            }
            Thread({ handle(client) }, "GoogleConnectProxy-conn").apply {
                isDaemon = true
                start()
            }
        }
    }

    private fun handle(client: Socket) {
        var upstream: Socket? = null
        try {
            client.soTimeout = HEADER_TIMEOUT_MS
            val input = BufferedInputStream(client.getInputStream())
            val requestLine = readAsciiLine(input, MAX_HEADER_BYTES) ?: run {
                DiagLog.log("glogin", "connect proxy: empty request line")
                return
            }
            // 只认 CONNECT host:port；其余（普通 HTTP 请求等）拒绝，避免被
            // 当作通用正向代理滥用，也避免与 127 站点转发链路混线。
            val parts = requestLine.trim().split(Regex("\\s+"))
            if (parts.size < 2 || !parts[0].equals("CONNECT", ignoreCase = true)) {
                DiagLog.log("glogin", "connect proxy: non-CONNECT refused")
                writeStatus(client, 405, "Method Not Allowed")
                return
            }
            val authority = parts[1]
            val colon = authority.lastIndexOf(':')
            if (colon <= 0) {
                DiagLog.log("glogin", "connect proxy: bad authority")
                writeStatus(client, 400, "Bad Request")
                return
            }
            val host = authority.substring(0, colon).trim().trimEnd('.').lowercase()
            val targetPort = authority.substring(colon + 1).toIntOrNull() ?: -1
            if (targetPort != 443 || !GoogleEgressPool.isGoogleHost(host)) {
                DiagLog.log("glogin", "connect proxy: refused host=$host port=$targetPort")
                writeStatus(client, 403, "Forbidden")
                return
            }
            // 读完 CONNECT 头块（到空行），剩余字节就是 TLS 流，透传时
            // 必须从同一输入流继续读，不能换流。
            drainHeaders(input)
            val dialed = dialGoogle(host)
            if (dialed == null) {
                writeStatus(client, 502, "Bad Gateway")
                return
            }
            upstream = dialed.socket
            val out = BufferedOutputStream(client.getOutputStream())
            out.write("HTTP/1.1 200 Connection Established\r\n\r\n".toByteArray(Charsets.US_ASCII))
            out.flush()
            client.soTimeout = 0
            upstream.soTimeout = 0
            DiagLog.log(
                "glogin",
                "connect proxy: tunnel ok host=$host ipIndex=${dialed.index} attempts=${dialed.index + 1}",
            )
            val upIn = BufferedInputStream(upstream.getInputStream())
            val upOut = BufferedOutputStream(upstream.getOutputStream())
            val down = Thread({ copyStream(input, upOut, upstream) }, "GoogleConnectProxy-up").apply {
                isDaemon = true
                start()
            }
            copyStream(upIn, out, client)
            runCatching { down.join(2_000) }
        } catch (e: Exception) {
            Log.w(TAG, "handle failed: ${e.javaClass.simpleName}")
        } finally {
            runCatching { upstream?.close() }
            runCatching { client.close() }
        }
    }

    private data class Dialed(val socket: Socket, val index: Int)

    /**
     * 按 62 IP 池顺序裸 TCP 拨号（连接超时 4 秒逐个试），全败返回 null。
     * 只建 TCP，不发任何 TLS/HTTP 字节；日志只记序号类别。
     */
    private fun dialGoogle(host: String): Dialed? {
        val ips = GoogleEgressPool.IPS
        for ((index, ip) in ips.withIndex()) {
            val socket = Socket()
            try {
                socket.connect(InetSocketAddress(InetAddress.getByName(ip), 443), CONNECT_TIMEOUT_MS)
                return Dialed(socket, index)
            } catch (e: Exception) {
                runCatching { socket.close() }
                Log.d(TAG, "dial $host via pool[$index] failed: ${e.javaClass.simpleName}")
            }
        }
        DiagLog.log("glogin", "connect proxy: all pool dials failed host=$host tried=${ips.size}")
        return null
    }

    private fun copyStream(source: InputStream, dest: OutputStream, closeOnEnd: Socket) {
        try {
            val buffer = ByteArray(COPY_BUFFER_BYTES)
            while (true) {
                val read = source.read(buffer)
                if (read < 0) break
                if (read == 0) continue
                dest.write(buffer, 0, read)
                dest.flush()
            }
        } catch (_: Exception) {
            // 对端关闭即正常结束
        } finally {
            runCatching { dest.flush() }
            runCatching { closeOnEnd.close() }
        }
    }

    private fun readAsciiLine(input: InputStream, maxBytes: Int): String? {
        val sb = StringBuilder()
        var count = 0
        while (true) {
            val b = input.read()
            if (b < 0) return if (sb.isEmpty()) null else sb.toString()
            count++
            if (count > maxBytes) return sb.toString()
            if (b == 10) break
            if (b != 13) sb.append(b.toChar())
        }
        return sb.toString()
    }

    private fun drainHeaders(input: InputStream) {
        var count = 0
        // 最近四字节滑动窗：空行即连续两个换行序列（CRLF CRLF 或 LF LF）。
        var window = ArrayDeque<Int>(4)
        while (count < MAX_HEADER_BYTES) {
            val b = input.read()
            if (b < 0) return
            count++
            window.addLast(b)
            if (window.size > 4) window.removeFirst()
            val w = window.toList()
            if (w.size == 4 && w[0] == 13 && w[1] == 10 && w[2] == 13 && w[3] == 10) return
            if (w.size >= 2 && w[w.size - 2] == 10 && w[w.size - 1] == 10) return
            if (w.size >= 3 && w[w.size - 3] == 13 && w[w.size - 2] == 10 && w[w.size - 1] == 10) {
                // 上一行以 CRLF 结尾、空行本身也以 CRLF 结尾：上一行非空行时
                // 尾三字节同样是 CRLF LF 的错位形态，仅当更早字节已构成
                // 完整空行时才返回，靠四字节窗覆盖标准 CRLF 情形。
            }
        }
    }

    private fun writeStatus(client: Socket, code: Int, reason: String) {
        runCatching {
            val out = client.getOutputStream()
            out.write("HTTP/1.1 $code $reason\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray(Charsets.US_ASCII))
            out.flush()
        }
    }
}
