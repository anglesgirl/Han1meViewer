package com.yenaly.han1meviewer.logic.network.ech

import android.util.Log
import com.yenaly.han1meviewer.constant.HanimeConstants.HANIME_HOSTNAME
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 登录页本地转发代理（co3 main 分支 127.0.0.1 架构适配，Kotlin 实现）。
 *
 * 模型（照 co3 EchWebViewManager + LocalEchProxy/EchProxyCore）：
 * - 入口改写：WebView 只访问 http://127.0.0.1:<port>/login，本服务把请求
 *   还原 Host/SNI/Origin/Referer 后经现有 ECH 引擎转发到真实镜像 host。
 * - 不做表单劫持、不代发：表单由浏览器原生 POST 到本地（body 完整），
 *   验证码与提交同出口。
 * - 静态 HTML 里各镜像 host 的绝对地址由本服务改写回本地地址；运行时
 *   fetch/XHR/location 由 LoginActivity 注入 JS 改写（injectLocalRewrite）。
 * - Cookie：WebView 收 127 域 cookie（Set-Cookie 剥 Domain/Secure、
 *   SameSite→Lax），登录成功后 App 从 127 域取 cookie 存为登录态。
 * - 服务起不来 fail-closed：LoginActivity 不加载真实 URL，绝不明文直连。
 *
 * 生命周期跟 LoginActivity：进页面 start()，onDestroy stop()。
 */
class LocalLoginProxy(private val targetHost: String) {

    companion object {
        private const val TAG = "LocalLoginProxy"
        private const val MAX_HEADER_BYTES = 64 * 1024
        private const val MAX_BODY_BYTES = 32 * 1024 * 1024

        /**
         * 登录页图片 CDN（logo/默认头像等 7 处）：不在镜像 host 列表里，
         * 不改写则 WebView 直连，中国移动按 SNI 封锁该 host 必裂图。
         * 改写到本地 [HEMBED_PREFIX] 前缀路径，由本代理转发到真实 host，
         * 转发链上的 CdnHostRewriter 会再换备用域名绕开 SNI 封锁。
         */
        const val HEMBED_HOST = "vdownload.hembed.com"
        const val HEMBED_PREFIX = "/__hembed__"

        /**
         * hCaptcha 全链路域名 -> 本地前缀路径。脚本、iframe 资源、挑战图片、
         * API、报告与 PST issuer 都经本代理走 ECH 转发，不再让 WebView
         * 系统 DNS + 明文 SNI 直连（用户 4G 上加载很慢）。
         *
         * 安全边界（已读 2026-12-12 线上 api.js 与 iframe 内联脚本核实）：
         * - 父页面与 iframe 两侧 postMessage 的 targetOrigin 都被强制为 "*"， 
         *   接收侧 origin 校验也接受 "*"，iframe origin 变成本地地址不会被拒收。
         * - api.js 官方支持 assethost/imghost/endpoint/reportapi/pstissuer
         *   自定义 host 参数（从 currentScript.src 的 query 解析），改写脚本
         *   URL 时注入本地前缀，iframe 内部资源/API 自然走本地转发，
         *   不需要改写 api.js/iframe 正文。iframe HTML 带 CSP inline-script
         *   hash，代理绝不能改它的正文，否则内联脚本被 CSP 拦截。
         * - hCaptcha 使用独立 loopback 地址 127.0.0.2（与站点 127.0.0.1
         *   不同 origin/cookie 域），避免 __cf_bm 等 cookie 与站点互串覆盖。
         */
        val HCAPTCHA_ROUTES: List<Pair<String, String>> = listOf(
            "js.hcaptcha.com" to "/__hcaptcha_js__",
            "newassets.hcaptcha.com" to "/__hcaptcha_assets__",
            "imgs.hcaptcha.com" to "/__hcaptcha_imgs__",
            "api.hcaptcha.com" to "/__hcaptcha_api__",
            "api2.hcaptcha.com" to "/__hcaptcha_api2__",
            "accounts.hcaptcha.com" to "/__hcaptcha_report__",
            "pst-issuer.hcaptcha.com" to "/__hcaptcha_pst__",
        )

        /**
         * Google 登录域 -> 本地前缀路径 `/__google__/<真实host>/...`
         * （强制解析到国内出口候选 IP）。按后缀族编路而非枚举具体域名：
         * 登录后续步骤的子域（clients6、ogads-pa、googleusercontent 等）
         * 无需逐个登记即可进转发；还原时取路径中的真实 host。
         * accounts.google.com 直连在大陆被重置，必须经本地转发：WebView 只
         * 访问 127.0.0.1，代理还原真实 host 后经 EchDns 强制解析到
         * [GoogleEgressPool] 候选 IP（SNI/证书仍按原域名）。与 hCaptcha 同走
         * 站点 loopback origin 即可：Google 域 cookie 由代理透传头处理，
         * 不与站点 cookie 混（不同路径前缀下浏览器按 127 域统一存取，
         * 登录成功判定只读站点 cookie，不受影响）。
         */
        const val GOOGLE_PREFIX = GoogleEgressPool.GOOGLE_ROUTE_PREFIX

        /**
         * 服务器 flash 错误消息中文化：站点 Laravel 缺中文翻译时直接把
         * 语言键（如 auth.failed）原样打在页面横幅上，用户看不懂。
         * 只替换 `>消息<` 这种整段文本节点，不动正文里偶然出现的相同串。
         */
        private val AUTH_MESSAGE_MAP = linkedMapOf(
            "auth.failed" to "账号或密码不正确",
            "auth.password" to "密码不正确",
            "auth.throttle" to "尝试次数过多，请稍后再试",
            "passwords.reset" to "密码已重置，请重新登录",
            "passwords.sent" to "密码重置链接已发送到您的邮箱",
            "passwords.throttled" to "请求太频繁，请稍后再试",
            "passwords.token" to "密码重置链接无效或已过期",
            "passwords.user" to "该邮箱未注册",
            "These credentials do not match our records." to "账号或密码不正确",
            "The h-captcha-response field is required." to "请先完成人机验证",
        )
    }

    private var serverSocket: ServerSocket? = null
    private var hcaptchaServerSocket: ServerSocket? = null
    private val running = AtomicBoolean(false)

    @Volatile
    var port: Int = 0
        private set

    /** hCaptcha 独立 loopback 地址；绑不上 127.0.0.2 时回落站点地址保登录可用。 */
    @Volatile
    private var hcaptchaLoopbackHost: String = "127.0.0.1"

    val baseUrl: String get() = "http://127.0.0.1:$port"
    val hcaptchaBaseUrl: String get() = "http://$hcaptchaLoopbackHost:$port"

    /**
     * Google 绝对 URL -> 本地转发 URL（供 LoginActivity 拦截导航/子资源时用）。
     * path/query 原样保留，host 编进 `/__google__/<host>` 前缀；非 Google 域
     * 或非 https 原样返回。已是本地转发 URL 时原样返回（幂等）。
     */
    fun googleLocalUrl(absoluteUrl: String): String {
        if (absoluteUrl.startsWith(baseUrl)) return absoluteUrl
        val uri = runCatching { java.net.URI(absoluteUrl) }.getOrNull() ?: return absoluteUrl
        val host = uri.host?.lowercase() ?: return absoluteUrl
        if (!GoogleEgressPool.isGoogleHost(host)) return absoluteUrl
        val path = (uri.rawPath?.ifEmpty { "/" } ?: "/") +
            (uri.rawQuery?.let { "?$it" } ?: "")
        return "$baseUrl$GOOGLE_PREFIX/$host$path"
    }

    /**
     * 是否见过 POST /login 或 /register（登录成功判定的 armed 标志）：
     * 没提交过认证表单就跳到首页（匿名 cookie 也在）不算登录成功。
     */
    @Volatile
    var authPostSeen: Boolean = false
        private set

    /**
     * 透明代理模式开关（LoginActivity 设置）：true 时不再把 Google URL
     * 改写到本地前缀路径，真实域名经本机 CONNECT 小代理出网；
     * 站点镜像与 hCaptcha 的本地改写不变。
     */
    @Volatile
    var googleTransparent: Boolean = false

    /**
     * 认证成功重定向回调（代理侧捕获）：POST /login 或 /register 的响应是
     * 3xx 且 Location 离开认证页时触发，参数为该响应 Set-Cookie 的
     * name=value 对。仅作判定触发信号 + cookie 落盘的比对标记，最终保存的
     * cookie 仍以 CookieManager 读到的为准（避免代理拼 cookie 出错）。
     * 在代理连接线程调用，接收方需自行切回主线程。
     */
    @Volatile
    var onAuthSuccessRedirect: ((List<String>) -> Unit)? = null

    /**
     * Google Cookie 本地改名映射：本地名 -> 上游原名。
     * 上游 `__Host-`/`__Secure-` 前缀 cookie 要求 HTTPS 源（__Host- 还要求
     * 无 Domain + Path=/），在 http://127.0.0.1 源下被 Chromium 拒收；
     * 下行时去掉前缀以普通 cookie 名存入 127 域 jar（Path 强制 /），
     * 上行转发给真实 Google host 前按此表还原原名。只记名不记值。
     */
    private val googleCookieRenames = ConcurrentHashMap<String, String>()

    /** 镜像 host（含 www 变体），长名在前保证改写顺序正确。 */
    private val mirrorHosts: List<String> =
        HANIME_HOSTNAME.flatMap { listOf("www.$it", it) }.sortedByDescending { it.length }

    /** 同步绑定 127.0.0.1 随机端口并起 accept 线程；成功返回 true。 */
    fun start(): Boolean {
        if (running.get()) return true
        return try {
            val socket = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
            serverSocket = socket
            port = socket.localPort
            running.set(true)
            // hCaptcha 独立 origin：同端口再绑 127.0.0.2（整个 127/8 都是
            // loopback）。绑不上不 fail-closed，回落 127.0.0.1 同源转发，
            // 只是 cookie 与站点同域（旧行为），登录仍可用。
            hcaptchaLoopbackHost = try {
                val captchaSocket =
                    ServerSocket(port, 50, InetAddress.getByName("127.0.0.2"))
                hcaptchaServerSocket = captchaSocket
                Thread({ acceptLoop(captchaSocket) }, "LocalLoginProxy-accept-captcha")
                    .apply {
                        isDaemon = true
                        start()
                    }
                "127.0.0.2"
            } catch (e: Exception) {
                Log.w(TAG, "bind 127.0.0.2 failed, hcaptcha shares site origin: ${e.message}")
                "127.0.0.1"
            }
            Thread({ acceptLoop(socket) }, "LocalLoginProxy-accept").apply {
                isDaemon = true
                start()
            }
            Log.i(TAG, "listening on $baseUrl -> https://$targetHost, hcaptcha on $hcaptchaBaseUrl")
            true
        } catch (e: Exception) {
            Log.e(TAG, "start failed: ${e.javaClass.simpleName}: ${e.message}")
            running.set(false)
            false
        }
    }

    fun stop() {
        running.set(false)
        runCatching { serverSocket?.close() }
        runCatching { hcaptchaServerSocket?.close() }
        serverSocket = null
        hcaptchaServerSocket = null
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
            Thread({ handleConnection(client) }, "LocalLoginProxy-conn").apply {
                isDaemon = true
                start()
            }
        }
    }

    private fun handleConnection(socket: Socket) {
        try {
            socket.soTimeout = 60_000
            val input = BufferedInputStream(socket.getInputStream())
            val output = BufferedOutputStream(socket.getOutputStream())
            // keep-alive：一连接多请求，直到浏览器要求关闭或出错
            while (running.get()) {
                val request = readRequest(input, output) ?: break
                val keepAlive = handleRequest(request, output)
                output.flush()
                if (!keepAlive) break
            }
        } catch (e: Exception) {
            Log.w(TAG, "connection error: ${e.javaClass.simpleName}: ${e.message}")
        } finally {
            runCatching { socket.close() }
        }
    }

    private class HttpRequest(
        val method: String,
        val path: String,
        val headers: List<Pair<String, String>>,
        val body: ByteArray?,
        val keepAlive: Boolean,
    ) {
        fun header(name: String): String? =
            headers.firstOrNull { it.first.equals(name, ignoreCase = true) }?.second
    }

    /** 读一个 HTTP 请求；连接已关闭/无数据返回 null。 */
    private fun readRequest(input: InputStream, output: OutputStream): HttpRequest? {
        val requestLine = readLine(input) ?: return null
        if (requestLine.isBlank()) return null
        val parts = requestLine.split(' ')
        if (parts.size < 2) return null
        val method = parts[0].uppercase()
        var path = parts[1]
        val version = parts.getOrNull(2) ?: "HTTP/1.1"
        // absolute-form 兜底：http://127.0.0.1:<port>/path -> /path
        if (path.startsWith("http://") || path.startsWith("https://")) {
            val uri = runCatching { java.net.URI(path) }.getOrNull()
            if (uri != null) {
                path = (uri.rawPath?.ifEmpty { "/" } ?: "/") +
                    (uri.rawQuery?.let { "?$it" } ?: "")
            }
        }
        if (!path.startsWith("/")) path = "/$path"

        val headers = mutableListOf<Pair<String, String>>()
        var headerBytes = requestLine.length
        while (true) {
            val line = readLine(input) ?: return null
            if (line.isEmpty()) break
            headerBytes += line.length
            if (headerBytes > MAX_HEADER_BYTES) return null
            val idx = line.indexOf(':')
            if (idx > 0) {
                headers.add(line.substring(0, idx).trim() to line.substring(idx + 1).trim())
            }
        }
        fun header(name: String): String? =
            headers.firstOrNull { it.first.equals(name, ignoreCase = true) }?.second

        if (header("Expect")?.contains("100-continue", ignoreCase = true) == true) {
            output.write("HTTP/1.1 100 Continue\r\n\r\n".toByteArray(Charsets.US_ASCII))
            output.flush()
        }

        val body: ByteArray? = when {
            header("Transfer-Encoding")?.contains("chunked", ignoreCase = true) == true ->
                readChunkedBody(input)
            else -> {
                val length = header("Content-Length")?.toIntOrNull() ?: 0
                when {
                    length <= 0 -> null
                    length > MAX_BODY_BYTES -> return null
                    else -> readFully(input, length)
                }
            }
        }

        val connection = header("Connection")?.lowercase() ?: ""
        val keepAlive = when {
            connection.contains("close") -> false
            version.equals("HTTP/1.0", ignoreCase = true) -> connection.contains("keep-alive")
            else -> true
        }
        return HttpRequest(method, path, headers, body, keepAlive)
    }

    /** 处理一个请求并写响应；返回是否保持连接。 */
    private fun handleRequest(request: HttpRequest, output: OutputStream): Boolean {
        val pathOnly = request.path.substringBefore('?')
        if (request.method == "POST" && (pathOnly == "/login" || pathOnly == "/register")) {
            authPostSeen = true
        }

        // Upgrade（WebSocket 等长连接）不转发：本代理按完整响应缓冲转发，
        // 长连接 body 永不结束会把连接线程和浏览器 load 一起挂住。直接 501
        // 让浏览器快速失败，登录流程用不到它。
        if (request.header("Upgrade") != null) {
            Log.w(TAG, "upgrade refused: ${request.method} $pathOnly")
            val body = "Upgrade not supported".toByteArray(Charsets.US_ASCII)
            val head = "HTTP/1.1 501 Not Implemented\r\n" +
                "Content-Type: text/plain\r\n" +
                "Content-Length: ${body.size}\r\n" +
                "Connection: close\r\n\r\n"
            runCatching {
                output.write(head.toByteArray(Charsets.US_ASCII))
                output.write(body)
                output.flush()
            }
            return false
        }

        // 前缀路由：图片 CDN -> hembed，hCaptcha 前缀 -> 对应真实 host，
        // Google 登录域 -> 对应真实 host（强制解析到国内出口候选 IP，
        // 见 GoogleEgressPool / EchDoh.resolve），其余到镜像 host。
        // Host/SNI 由转发 URL 的真实域名决定。
        val hcaptchaRoute = HCAPTCHA_ROUTES.firstOrNull { (_, prefix) ->
            pathOnly == prefix || pathOnly.startsWith("$prefix/")
        }
        // Google 前缀按 host 编路：/__google__/<真实host>/<path>，整族后缀匹配，
        // 后续步骤的新子域无需枚举登记。
        val googleHost = GoogleEgressPool.googleHostFromLocalPath(pathOnly)
        val googleRoute = googleHost?.let { host ->
            host to "$GOOGLE_PREFIX/$host"
        }
        val url = when {
            hcaptchaRoute != null -> {
                val (host, prefix) = hcaptchaRoute
                "https://$host" + request.path.removePrefix(prefix).ifEmpty { "/" }
            }
            googleRoute != null -> {
                val (host, prefix) = googleRoute
                "https://$host" + request.path.removePrefix(prefix).ifEmpty { "/" }
            }
            pathOnly == HEMBED_PREFIX || pathOnly.startsWith("$HEMBED_PREFIX/") ->
                "https://$HEMBED_HOST" + request.path.removePrefix(HEMBED_PREFIX)
                    .ifEmpty { "/" }
            else -> "https://$targetHost${request.path}"
        }

        // 转发头：剥逐跳头与条件请求头（避免 304 无 body 的 keep-alive 麻烦）、
        // Accept-Encoding（让 OkHttp 自行 gzip 并透明解压，HTML 才改写得动）；
        // Origin/Referer 里的本地地址按来源还原回真实 https origin
        // （站点页 -> 镜像 host，hCaptcha iframe -> newassets，见
        // restoreOriginReferer）；Cookie 原样透传（hCaptcha 独立 loopback
        // origin，浏览器不会把站点 cookie 发到这里，反之亦然）。
        val dropHeaders = setOf(
            "host", "content-length", "content-type", "transfer-encoding",
            "connection", "proxy-connection", "accept-encoding", "expect",
            "if-none-match", "if-modified-since", "if-match",
            "if-unmodified-since", "if-range",
        )
        val forwardHeaders = request.headers
            .filter { it.first.lowercase() !in dropHeaders }
            .map { (name, value) ->
                when {
                    name.equals("Origin", true) || name.equals("Referer", true) ->
                        name to restoreOriginReferer(value, googleHost)
                    // Google 路由上行：本地改名 cookie 还原为上游原名
                    // （__Host-/__Secure- 前缀）再发给真实 host。
                    name.equals("Cookie", true) && googleRoute != null ->
                        name to restoreGoogleCookieHeader(value)
                    else -> name to value
                }
            }
        val resp = try {
            HyWebViewHelper.forward(
                method = request.method,
                url = url,
                headers = forwardHeaders,
                body = request.body,
                contentType = request.header("Content-Type"),
            )
        } catch (e: Exception) {
            Log.e(TAG, "forward failed: ${request.method} $pathOnly (${e.javaClass.simpleName}: ${e.message})")
            writeErrorPage(output, "连接失败，请稍后重试。")
            return false
        }

        var authRedirectCookiePairs: List<String>? = null
        resp.use {
            val code = it.code
            // 代理侧捕获：认证 POST 成功重定向（3xx 且 Location 离开认证页）
            if (request.method == "POST" &&
                (pathOnly == "/login" || pathOnly == "/register") &&
                code in 300..399
            ) {
                val location = it.header("Location").orEmpty()
                val locationPath = runCatching { java.net.URI(location).path }
                    .getOrNull()?.ifEmpty { "/" } ?: location
                val leavesAuthPage = !locationPath.contains("/login", true) &&
                    !locationPath.contains("/register", true) &&
                    !locationPath.contains("/password", true)
                if (location.isNotEmpty() && leavesAuthPage) {
                    authRedirectCookiePairs = it.headers.values("Set-Cookie")
                        .map { raw -> raw.substringBefore(';').trim() }
                        .filter { pair -> pair.contains('=') }
                    Log.i(
                        TAG,
                        "auth redirect captured: POST $pathOnly -> $code $locationPath " +
                            "setCookies=${authRedirectCookiePairs?.size ?: 0}",
                    )
                }
            }
            val contentType = it.header("Content-Type") ?: ""
            var bodyBytes = if (request.method == "HEAD") {
                ByteArray(0)
            } else {
                runCatching { it.body?.bytes() }.getOrNull() ?: ByteArray(0)
            }
            // 204/304 按定义无 body：即使上游异常带了字节也丢弃，
            // 否则 keep-alive 连接上下一个响应会被这些字节污染。
            if (code == 204 || code == 304) bodyBytes = ByteArray(0)
            // 静态 HTML 绝对地址改写回本地（co3 同款）；OkHttp 已透明解压 gzip。
            // hCaptcha 响应正文绝不改写：iframe HTML 带 CSP inline-script
            // hash，改一个字节内联脚本就被拦；其内部地址靠 api.js 的
            // assethost 等官方参数走本地前缀，不需要改正文。
            // Google 登录页正文同样不改写：accounts.google.com 页面带严格 CSP
            // 与完整性校验，改一个字节即被拦；其内部链接/资源靠站点页改写 +
            // LoginActivity 的 shouldOverrideUrlLoading 拦截进本地转发。
            if (hcaptchaRoute == null && googleRoute == null && bodyBytes.isNotEmpty() &&
                contentType.contains("text/html", ignoreCase = true)
            ) {
                val html = String(bodyBytes, Charsets.UTF_8)
                bodyBytes = localizeAuthMessages(rewriteAbsoluteUrls(html))
                    .toByteArray(Charsets.UTF_8)
            }

            val upstreamContentLength = it.header("Content-Length")
            val head = StringBuilder()
            // reason phrase 只保留可打印 ASCII，避免上游异常字节污染状态行
            val reason = it.message.filter { c -> c.code in 32..126 }.ifBlank { "OK" }
            head.append("HTTP/1.1 ").append(code).append(' ')
                .append(reason).append("\r\n")
            for ((name, value) in it.headers) {
                when {
                    name.equals("Set-Cookie", true) ->
                        head.append("Set-Cookie: ").append(
                            if (googleRoute != null) fixGoogleSetCookie(value)
                            else fixSetCookie(value),
                        ).append("\r\n")
                    name.equals("Location", true) ->
                        head.append("Location: ").append(rewriteAbsoluteUrls(value)).append("\r\n")
                    name.lowercase() in setOf(
                        "content-length", "transfer-encoding", "connection",
                        "keep-alive", "strict-transport-security",
                        "content-encoding", "alt-svc",
                    ) -> Unit // 逐跳/HSTS/已解压的编码头不回浏览器
                    else -> head.append(name).append(": ").append(value).append("\r\n")
                }
            }
            // 响应终止必须与状态码匹配，否则浏览器一直等 body、load 不触发：
            // 204/304 无 body，不写 Content-Length（304 写 0 还会毒化缓存）；
            // HEAD 无 body 但保留上游 Content-Length 语义；其余写实际字节数
            // （body 已完整缓冲，长度必然准确）。
            when {
                code == 204 || code == 304 -> Unit
                request.method == "HEAD" ->
                    head.append("Content-Length: ")
                        .append(upstreamContentLength ?: "0").append("\r\n")
                else ->
                    head.append("Content-Length: ").append(bodyBytes.size).append("\r\n")
            }
            if (!request.keepAlive) head.append("Connection: close\r\n")
            head.append("\r\n")
            output.write(head.toString().toByteArray(Charsets.US_ASCII))
            if (bodyBytes.isNotEmpty()) output.write(bodyBytes)
            Log.i(TAG, "${request.method} $pathOnly -> $code (${bodyBytes.size}b)")
            // Google 链路脱敏诊断（只记名不记值，query 一律去掉）：
            // 真实 host + 脱敏路径 + 状态码 + 3xx 目标 + Set-Cookie 名单 +
            // 上行实际转发 Cookie 名单（还原后原名）+ POST 转发标志。
            if (googleRoute != null) {
                val realPath = runCatching {
                    java.net.URI(url).rawPath?.ifEmpty { "/" } ?: "/"
                }.getOrDefault("/")
                val redirectTarget = if (code in 300..399) {
                    it.header("Location")?.let { loc ->
                        runCatching {
                            val u = java.net.URI(loc)
                            val h = u.host ?: googleHost
                            "$h${u.rawPath?.ifEmpty { "/" } ?: "/"}"
                        }.getOrDefault("(relative)")
                    } ?: "-"
                } else "-"
                val setCookieNames = it.headers.values("Set-Cookie")
                    .map { raw -> raw.substringBefore('=').substringBefore(';').trim() }
                    .filter { c -> c.isNotEmpty() }
                    .joinToString(",")
                val upCookieNames = forwardHeaders
                    .firstOrNull { (n, _) -> n.equals("Cookie", true) }
                    ?.second
                    ?.split(';')
                    ?.map { pair -> pair.substringBefore('=').trim() }
                    ?.filter { c -> c.isNotEmpty() }
                    ?.joinToString(",") ?: "-"
                DiagLog.log(
                    "glogin",
                    "${request.method} $googleHost$realPath -> $code " +
                        "redir=$redirectTarget setCookie=[$setCookieNames] " +
                        "upCookie=[$upCookieNames] post=${request.method == "POST"}",
                )
            }
        }
        // 响应已写出后再回调，浏览器随即处理 Set-Cookie，Activity 侧轮询等落盘
        authRedirectCookiePairs?.let { pairs ->
            runCatching { onAuthSuccessRedirect?.invoke(pairs) }
        }
        return request.keepAlive
    }

    /** 各镜像 host 的绝对地址 -> 本地转发地址（https/http/协议相对都改）。 */
    private fun rewriteAbsoluteUrls(text: String): String {
        var result = text
        for (host in mirrorHosts) {
            result = result
                .replace("https://$host", baseUrl)
                .replace("http://$host", baseUrl)
                .replace("//$host", "//127.0.0.1:$port")
        }
        // 图片 CDN 同理改到本地前缀路径（见 HEMBED_HOST 说明）
        result = result
            .replace("https://$HEMBED_HOST", "$baseUrl$HEMBED_PREFIX")
            .replace("http://$HEMBED_HOST", "$baseUrl$HEMBED_PREFIX")
            .replace("//$HEMBED_HOST", "//127.0.0.1:$port$HEMBED_PREFIX")
        // hCaptcha 各域名改到独立 loopback origin 的本地前缀路径
        for ((host, prefix) in HCAPTCHA_ROUTES) {
            result = result
                .replace("https://$host", "$hcaptchaBaseUrl$prefix")
                .replace("http://$host", "$hcaptchaBaseUrl$prefix")
                .replace("//$host", "//$hcaptchaLoopbackHost:$port$prefix")
        }
        // Google 登录域整族改到本地前缀路径（经本代理强制解析到国内出口
        // 候选 IP）：按后缀匹配而非枚举具体域名，后续步骤的新子域自动覆盖。
        if (!googleTransparent) result = rewriteGoogleUrls(result)
        // 给 api.js 注入官方自定义 host 参数：iframe 资源/图片/API/报告/
        // PST 全部指向本地前缀，iframe 内部不再直连任何 hCaptcha 域名。
        // 已带 assethost 的 URL 不重复注入。
        val apiJsRegex = Regex(
            "(${Regex.escape(hcaptchaBaseUrl)}/__hcaptcha_js__/1/(?:secure-)?api\\.js)" +
                "(\\?[^\"'<>\\s]*)?",
        )
        result = apiJsRegex.replace(result) { match ->
            val query = match.groupValues[2]
            if (query.contains("assethost=")) {
                match.value
            } else {
                val separator = if (query.isEmpty()) "?" else "&"
                match.value + separator +
                    "assethost=$hcaptchaBaseUrl/__hcaptcha_assets__" +
                    "&imghost=$hcaptchaBaseUrl/__hcaptcha_imgs__" +
                    "&endpoint=$hcaptchaBaseUrl/__hcaptcha_api__" +
                    "&reportapi=$hcaptchaBaseUrl/__hcaptcha_report__" +
                    "&pstissuer=$hcaptchaBaseUrl/__hcaptcha_pst__"
            }
        }
        return result
    }

    /**
     * Origin/Referer 还原：本地地址按来源换回真实 https origin。
     * - hCaptcha 前缀路径 -> 对应真实 host（iframe 内资源/API 的 Referer）；
     * - hCaptcha origin 本身（iframe 发出的 fetch Origin）-> newassets
     *   （iframe 的真实 origin）；
     * - Google 前缀路径 -> 对应真实 Google host（登录页请求的 Referer）；
     * - 站点本地地址 -> 镜像 host（登录表单/页面请求，与既有行为一致）。
     */
    private fun restoreOriginReferer(value: String, googleHost: String? = null): String {
        var result = value
        for ((host, prefix) in HCAPTCHA_ROUTES) {
            result = result.replace("$hcaptchaBaseUrl$prefix", "https://$host")
        }
        // Google 前缀按 host 编路：$baseUrl/__google__/<host>/... 还原为
        // https://<host>/...（含协议相对 //127.0.0.1:$port 变体）。
        val googleRestore = Regex(
            "${Regex.escape(baseUrl)}/__google__/([a-z0-9.-]+)",
        )
        result = googleRestore.replace(result) { match ->
            val host = match.groupValues[1].trimEnd('.').lowercase()
            if (GoogleEgressPool.isGoogleHost(host)) "https://$host" else match.value
        }
        val googleRestoreRel = Regex(
            "//127\\.0\\.0\\.1:$port/__google__/([a-z0-9.-]+)",
        )
        result = googleRestoreRel.replace(result) { match ->
            val host = match.groupValues[1].trimEnd('.').lowercase()
            if (GoogleEgressPool.isGoogleHost(host)) "https://$host" else match.value
        }
        // 裸 Origin（无路径的 http://127.0.0.1:<port>）：当前请求本身就是
        // Google 路由时，按路由真实 host 还原，避免回落到站点镜像 host。
        if (googleHost != null &&
            (result == baseUrl || result == "$baseUrl/")
        ) {
            return "https://$googleHost"
        }
        // 独立 origin 时 iframe 的裸 Origin 才可辨识；回落同源时与站点
        // Origin 无法区分，保持旧行为按站点还原。
        if (hcaptchaBaseUrl != baseUrl) {
            result = result.replace(hcaptchaBaseUrl, "https://newassets.hcaptcha.com")
        }
        result = result.replace("$baseUrl$HEMBED_PREFIX", "https://$HEMBED_HOST")
        result = result.replace(baseUrl, "https://$targetHost")
        return result
    }

    /**
     * Google Set-Cookie 下行翻译（仅 Google 路由响应）：`__Host-`/`__Secure-`
     * 前缀 cookie 在 http://127.0.0.1 源下必被拒收（要求 HTTPS 等前提），
     * 这是会话丢失、POST 后被跳回空邮箱页的主因。处理：去掉前缀以普通名
     * 保存（映射记入 [googleCookieRenames] 供上行还原原名），剥
     * Domain/Secure/Partitioned，Path 强制 `/`（保证任意路径回送），
     * SameSite=Lax。只改名与属性，不动值。
     */
    private fun fixGoogleSetCookie(raw: String): String {
        val firstSemi = raw.indexOf(';')
        val pair = if (firstSemi >= 0) raw.substring(0, firstSemi) else raw
        val eq = pair.indexOf('=')
        val originalName = if (eq >= 0) pair.substring(0, eq).trim() else pair.trim()
        val originalValue = if (eq >= 0) pair.substring(eq + 1) else ""
        val lowerName = originalName.lowercase()
        val localName = when {
            lowerName.startsWith("__host-") -> originalName.substring(7)
            lowerName.startsWith("__secure-") -> originalName.substring(9)
            else -> originalName
        }
        if (localName != originalName) {
            googleCookieRenames[localName] = originalName
        }
        var result = "$localName=$originalValue"
        result += "; Path=/"
        result += "; SameSite=Lax"
        return result
    }

    /**
     * Google 上行 Cookie 头还原：按 [googleCookieRenames] 把本地改名
     * 换回上游原名（`__Host-xxx` 等）再发给真实 host。未命中的名原样保留。
     * 只改名不动值；值绝不进日志（调用方日志只记名）。
     */
    private fun restoreGoogleCookieHeader(value: String): String {
        if (googleCookieRenames.isEmpty()) return value
        return value.split(';').joinToString("; ") { part ->
            val trimmed = part.trim()
            val eq = trimmed.indexOf('=')
            if (eq < 0) {
                trimmed
            } else {
                val name = trimmed.substring(0, eq).trim()
                val original = googleCookieRenames[name]
                if (original != null) "$original=${trimmed.substring(eq + 1)}" else trimmed
            }
        }
    }

    /**
     * Google 整族 URL 改写：`(https?:)?//host` 中 host 命中
     * [GoogleEgressPool.isGoogleHost] 后缀族时，改为本地转发地址
     * `//127.0.0.1:<port>/__google__/<host>`（相对原绝对 URL 的协议部分
     * 统一去掉，本地 origin 为 http，页面协议无关）。
     * 已是本地转发地址（含端口/无端口）原样保留，避免重复改写。
     */
    private fun rewriteGoogleUrls(text: String): String {
        val googleUrlRegex = Regex(
            "(https?:)?//([a-z0-9-]+(?:\\.[a-z0-9-]+)+)",
            RegexOption.IGNORE_CASE,
        )
        return googleUrlRegex.replace(text) { match ->
            val host = match.groupValues[2].trimEnd('.').lowercase()
            when {
                // 已是本地转发地址原样保留（幂等保险）
                host == "127.0.0.1" -> match.value
                GoogleEgressPool.isGoogleHost(host) ->
                    "//127.0.0.1:$port$GOOGLE_PREFIX/$host"
                else -> match.value
            }
        }
    }

    /** 服务器英文/语言键错误消息 -> 中文（只换整段文本节点，见 AUTH_MESSAGE_MAP）。 */
    private fun localizeAuthMessages(html: String): String {
        var result = html
        for ((raw, zh) in AUTH_MESSAGE_MAP) {
            result = result.replace(
                Regex(">\\s*${Regex.escape(raw)}\\s*<"),
                ">$zh<",
            )
        }
        // auth.throttle 带秒数时站点可能回完整英文句
        result = result.replace(
            Regex(">\\s*Too many login attempts[^<]*<"),
            ">尝试次数过多，请稍后再试<",
        )
        return result
    }

    /**
     * Set-Cookie 改写保证 WebView 能存进本地域：剥 Domain/Secure，SameSite→Lax。
     * Partitioned 必须一并剥：它要求 Secure，Secure 被剥后留着会被
     * Chromium 整条拒存（hCaptcha 的 __cf_bm 就带 Partitioned）。
     */
    private fun fixSetCookie(raw: String): String = raw
        .replace(Regex("(?i);\\s*Domain=[^;]+"), "")
        .replace(Regex("(?i);\\s*Secure(?=;|$)"), "")
        .replace(Regex("(?i);\\s*Partitioned(?=;|$)"), "")
        .replace(Regex("(?i);\\s*SameSite=[^;]+"), "; SameSite=Lax")

    private fun writeErrorPage(output: OutputStream, message: String) {
        val body = "<!DOCTYPE html><html><body><h3>连接失败</h3><p>$message</p></body></html>"
            .toByteArray(Charsets.UTF_8)
        val head = "HTTP/1.1 502 Bad Gateway\r\n" +
            "Content-Type: text/html; charset=utf-8\r\n" +
            "Cache-Control: no-store\r\n" +
            "Content-Length: ${body.size}\r\n" +
            "Connection: close\r\n\r\n"
        runCatching {
            output.write(head.toByteArray(Charsets.US_ASCII))
            output.write(body)
            output.flush()
        }
    }

    /** 读一行（CRLF 或 LF 结尾）；EOF 且无数据返回 null。 */
    private fun readLine(input: InputStream): String? {
        val buffer = ByteArrayOutputStream()
        while (true) {
            val b = input.read()
            if (b == -1) {
                return if (buffer.size() == 0) null
                else String(buffer.toByteArray(), Charsets.ISO_8859_1).trimEnd('\r')
            }
            if (b == '\n'.code) {
                return String(buffer.toByteArray(), Charsets.ISO_8859_1).trimEnd('\r')
            }
            buffer.write(b)
            if (buffer.size() > MAX_HEADER_BYTES) return null
        }
    }

    private fun readFully(input: InputStream, length: Int): ByteArray? {
        val buffer = ByteArray(length)
        var offset = 0
        while (offset < length) {
            val read = input.read(buffer, offset, length - offset)
            if (read == -1) return null
            offset += read
        }
        return buffer
    }

    private fun readChunkedBody(input: InputStream): ByteArray? {
        val out = ByteArrayOutputStream()
        while (true) {
            val sizeLine = readLine(input) ?: return null
            val size = sizeLine.substringBefore(';').trim().toIntOrNull(16) ?: return null
            if (size == 0) {
                // trailer 头读到空行
                while (true) {
                    val trailer = readLine(input) ?: return null
                    if (trailer.isEmpty()) break
                }
                break
            }
            if (out.size() + size > MAX_BODY_BYTES) return null
            val chunk = readFully(input, size) ?: return null
            out.write(chunk)
            // chunk 后 CRLF
            readLine(input) ?: return null
        }
        return out.toByteArray()
    }
}
