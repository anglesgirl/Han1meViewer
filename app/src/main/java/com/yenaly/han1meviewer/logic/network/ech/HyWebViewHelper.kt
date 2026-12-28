package com.yenaly.han1meviewer.logic.network.ech

import android.util.Log
import android.webkit.CookieManager
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import com.yenaly.han1meviewer.constant.HanimeConstants.HANIME_URL
import okhttp3.CookieJar
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.ByteArrayInputStream
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * WebView ECH 拦截器（co3 架构：引擎版）。
 *
 * 正确架构（参考 co3 的 CoWebViewHelper）：
 * 1. WebView 直接加载真实 URL（https://hanime1.me/login），不经过本地代理服务器
 * 2. `shouldInterceptRequest` 拦截请求，在进程内直接调用 ECH 引擎
 *    （Conscrypt+OkHttp），返回 WebResourceResponse
 * 3. POST 不拦截（返回 null）：shouldInterceptRequest 拿不到 POST body，
 *    表单由 WebView 原生提交，验证码与提交同出口
 * 4. Cookie 全部由 WebView 的 CookieManager 管理，域名是真实的，无需改写
 *
 * ECH 策略：仅使用目标 hostname 自身的 ECHConfig；ECH-required host 失败时不做普通 TLS
 * 回退。其他 host 可在 ECH 不可用时使用经 DoH 的普通 TLS，但永不交回 WebView 系统 DNS。
 */
object HyWebViewHelper {

    private const val TAG = "HyWebViewHelper"

    private fun hostOf(url: String): String =
        runCatching { java.net.URI(url).host }.getOrNull() ?: "unknown"

    private fun safeErrorSummary(error: Throwable?): String {
        val raw = generateSequence(error) { it.cause }
            .mapNotNull { it.message?.takeIf { message -> message.isNotBlank() } }
            .firstOrNull() ?: error?.javaClass?.simpleName ?: "unknown"
        val redacted = raw
            .replace(Regex("""https?://[^\s"'<>]+"""), "<URL redacted>")
            .replace(Regex("""[?&][^\s"'<>]+"""), "?<query redacted>")
            .take(180)
        return redacted.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
    }

    private fun echRequiredFailureResponse(error: Throwable?): WebResourceResponse {
        val details = safeErrorSummary(error)
        val page = "<!DOCTYPE html><html><body><h3>连接失败</h3>" +
            "<p>该主机要求 ECH；ECH 请求失败（$details）。请稍后重试。</p></body></html>"
        return WebResourceResponse(
            "text/html", "utf-8", 502, "Bad Gateway",
            mapOf("Cache-Control" to "no-store"),
            ByteArrayInputStream(page.toByteArray()),
        )
    }

    private fun networkFailureResponse(error: Throwable?): WebResourceResponse {
        val details = safeErrorSummary(error)
        val page = "<!DOCTYPE html><html><body><h3>连接失败</h3>" +
            "<p>请求失败（$details）。请稍后重试。</p></body></html>"
        return WebResourceResponse(
            "text/html", "utf-8", 502, "Bad Gateway",
            mapOf("Cache-Control" to "no-store"),
            ByteArrayInputStream(page.toByteArray()),
        )
    }

    /** 经 Conscrypt ECH 的客户端：不跟随重定向（手动处理），不管 Cookie（CookieManager 管） */
    private val echClient: OkHttpClient by lazy {
        ConscryptEch.install()
        OkHttpClient.Builder()
            .sslSocketFactory(ConscryptEch.socketFactory, ConscryptEch.trustManager)
            .dns(EchDns())
            .cookieJar(CookieJar.NO_COOKIES)
            // ⓪ vdownload.hembed.com 被移动按 SNI 封锁（登录页 3 张图全在这上面）：
            //    改写到同一 CDN 的备用域名再握手，ECH 藏不住它（CDN77 不发 ECHConfig）。
            //    必须排在 ECH 之前，后续链路用改写后的 URL（与 echTransport 同序）。
            .addInterceptor(CdnHostRewriter())
            .addInterceptor(EchRetryInterceptor())
            .followRedirects(false)
            .followSslRedirects(false)
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .writeTimeout(30, TimeUnit.SECONDS)
            .build()
    }

    /**
     * 本地转发代理专用幂等请求客户端：整 call 15 秒封顶。子资源上游挂起时
     * （慢 CDN/长轮询），无总超时会按 connect15+read30 再重试一轮拖近
     * 90 秒，浏览器 load 事件一直不触发、刷新圈陪转。newBuilder 与原
     * client 共享连接池/dispatcher，只改超时。
     */
    private val echForwardClient: OkHttpClient by lazy {
        echClient.newBuilder().callTimeout(15, TimeUnit.SECONDS).build()
    }
    private val directForwardClient: OkHttpClient by lazy {
        directClient.newBuilder().callTimeout(15, TimeUnit.SECONDS).build()
    }

    /** 普通 TLS 客户端：走 DoH 解析并保留证书校验，仅用于非 ECH-required host。 */
    private val directClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .dns(EchDns())
            .cookieJar(CookieJar.NO_COOKIES)
            // 同 echClient：直连回退也得先改写，否则一样撞上被封的 SNI。
            .addInterceptor(CdnHostRewriter())
            .followRedirects(false)
            .followSslRedirects(false)
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .writeTimeout(30, TimeUnit.SECONDS)
            .build()
    }

    /** 是否目标站域名（主站，用于日志区分） */
    fun isTargetHost(host: String?): Boolean {
        if (host.isNullOrBlank()) return false
        val h = host.lowercase()
        return HANIME_URL.any { base ->
            val domain = base.removePrefix("https://").removePrefix("http://").trimEnd('/')
            h == domain || h.endsWith(".$domain")
        }
    }

    /**
     * shouldInterceptRequest 唯一入口。
     * 只拦截 GET（POST 返回 null，WebView 原生提交）。
     * HTTPS 请求经 OkHttp+DoH 处理；ECH-required host 失败时 fail-closed，其他 host
     * 仅在 ECH 不可用时使用证书校验仍开启的普通 TLS。网络失败始终返回错误页，不回退系统 DNS。
     */
    fun intercept(request: WebResourceRequest): WebResourceResponse? {
        val url = request.url?.toString() ?: return null
        val host = request.url.host ?: return null
        val method = request.method ?: "GET"

        // POST 不拦截：shouldInterceptRequest 拿不到 POST body，WebView 原生提交
        if (method == "POST") {
            Log.d(TAG, "POST passthrough to WebView: host=$host")
            return null
        }

        // 只处理 HTTPS（HTTP 无需 ECH，也不走 DoH，直接放行）
        if (!url.startsWith("https://", ignoreCase = true)) return null

        // Google 登录域：不走 ECH，直接走 DoH 直连客户端——EchDns 对这些域名
        // 返回 GoogleEgressPool 候选 IP 在前、正常解析兜底在后（见 forward
        // 与 EchDoh.resolve），SNI/证书按原域名。供登录页子资源拦截复用，
        // 避免登录后续子域（clients6/googleusercontent 等）走 ECH 失败路径。
        if (GoogleEgressPool.isGoogleHost(host)) {
            Log.d(TAG, "intercept google host via domestic egress pool: $method host=$host")
            return try {
                doGetDirect(url, request)?.let { toWebResourceResponse(url, it) }
            } catch (e: Exception) {
                Log.e(TAG, "intercept google direct failed for host=$host (${e.javaClass.simpleName})")
                networkFailureResponse(e)
            }
        }

        // 非 GET 方法（HEAD/PUT/DELETE 等）：仅非 required host 走 verified directClient（DoH）。
        if (method != "GET") {
            if (ConscryptEch.isEchRequired(host)) {
                Log.w(TAG, "non-GET blocked from direct TLS for ECH-required host=$host")
                return echRequiredFailureResponse(null)
            }
            Log.d(TAG, "non-GET $method via directClient (DoH): host=$host")
            return try {
                doGetDirect(url, request)?.let { toWebResourceResponse(url, it) }
            } catch (e: Exception) {
                Log.e(TAG, "direct $method failed for host=$host (${e.javaClass.simpleName})")
                networkFailureResponse(e)
            }
        }

        // 按 EchDoh 为目标 host 选择的 source 尝试 ECH；核心 Hanime 使用官方共享活值，TLS SNI 仍为原 host。
        // ECH_REJECTED 会在 ConscryptEch 中升级为 required，并刷新相应 source 后重试。
        var lastError: Exception? = null
        var echRequired = ConscryptEch.isEchRequired(host)
        repeat(2) { attempt ->
            var fetchUrl = url
            var redirects = 0
            try {
                while (true) {
                    val resp = doGet(fetchUrl, request, useEch = true) ?: break
                    if (resp.code in 300..399 && redirects < 5) {
                        val loc = resp.header("Location")?.trim()?.ifEmpty { null }
                        if (loc == null) {
                            resp.close()
                            break
                        }
                        val next = resolveUrl(fetchUrl, loc)
                        val nextHost = runCatching { java.net.URI(next).host }.getOrNull()
                        if (nextHost == null || !isSameOrSubdomain(nextHost, host)) {
                            Log.d(TAG, "cross-site redirect, stop ECH fetch: host=${hostOf(next)}")
                            resp.close()
                            break
                        }
                        echRequired = echRequired || ConscryptEch.isEchRequired(nextHost)
                        resp.close()
                        fetchUrl = next
                        redirects++
                        continue
                    }
                    return toWebResourceResponse(fetchUrl, resp)
                }
            } catch (e: Exception) {
                lastError = e
                val failedHost = hostOf(fetchUrl)
                echRequired = echRequired || ConscryptEch.isEchRequired(failedHost)
                Log.w(TAG, "ECH GET attempt ${attempt + 1}/2 failed: host=$failedHost (${e.javaClass.simpleName})")
                EchTrace.event("ECH failure host=$failedHost: ${e.javaClass.simpleName}")
                if (attempt == 0) {
                    try { Thread.sleep(700) } catch (_: Exception) {}
                }
            }
        }
        if (echRequired || ConscryptEch.isEchRequired(host)) {
            Log.e(TAG, "ECH required for host=$host; refusing direct-TLS fallback (${lastError?.javaClass?.simpleName ?: "unknown"})")
            return echRequiredFailureResponse(lastError)
        }
        Log.w(TAG, "ECH failed, will try verified direct TLS via DoH: host=$host (${lastError?.javaClass?.simpleName ?: "unknown"})")

        // 非 required host 的 ECH 失败：普通 TLS 仍经 DoH 解析并保留默认证书校验。
        return try {
            doGetDirect(url, request)?.let { toWebResourceResponse(url, it) } ?: networkFailureResponse(lastError)
        } catch (e: Exception) {
            Log.e(TAG, "Direct GET failed for host=$host (${e.javaClass.simpleName})")
            EchTrace.event("verified TLS failed host=$host: ${e.javaClass.simpleName}")
            // 直连也失败：返回错误页（不交回 WebView，避免系统 DNS 污染）
            networkFailureResponse(e)
        }
    }

    /** 判断是否为相同域名或子域名 */
    private fun isSameOrSubdomain(host: String, base: String): Boolean {
        val h = host.lowercase()
        val b = base.lowercase()
        return h == b || h.endsWith(".$b")
    }

    /** 在进程内经 ECH 发送 GET，返回 OkHttp Response（调用方负责 close） */
    private fun doGet(url: String, request: WebResourceRequest, useEch: Boolean = true): okhttp3.Response? {
        val method = request.method ?: "GET"
        val builder = Request.Builder().url(url)

        // 透传 WebView 的请求头（Cookie/Host 单独处理）
        request.requestHeaders.forEach { (k, v) ->
            if (k.equals("Cookie", ignoreCase = true)) return@forEach
            if (k.equals("Host", ignoreCase = true)) return@forEach
            if (k.contains('\n') || k.contains('\r')) return@forEach
            // 图片 CDN（CDN77）有 Referer 白名单：页面在非白名单域名（如 javchu.com
            // 镜像）时透传的 Referer 会直接 403；不带 Referer 则按直接访问放行。
            if (k.equals("Referer", ignoreCase = true) && CdnHostRewriter.isImageCdnHost(hostOf(url))) return@forEach
            builder.header(k, v)
        }

        // Cookie 全部走 CookieManager（真实域名，无需改写）
        val cookie = runCatching { CookieManager.getInstance().getCookie(url) }.getOrNull()
        if (!cookie.isNullOrEmpty()) {
            builder.header("Cookie", cookie)
            Log.d(TAG, "cookie send: ${cookie.length} chars to host=${hostOf(url)}")
        }

        val client = if (useEch) echClient else directClient
        val req = if (method == "GET") builder.get().build() else builder.method(method, null).build()
        val resp = client.newCall(req).execute()

        // Set-Cookie 写回 CookieManager（真实域名，属性改写保证 WebView 能存下）
        resp.headers("Set-Cookie").forEach { raw ->
            if (GoogleEgressPool.isGoogleHost(hostOf(url))) {
                // Google 拦截路径（真实 https 域名）：保留 Secure 与
                // __Host-/__Secure- 前缀（域名本身满足前缀前提）；只剥
                // Domain（保证 host-only 语义与上游一致、避免父域串扰）、
                // Partitioned（要求 Secure，与剥 Domain 无关但 Chromium
                // 在非顶层上下文会拒存），SameSite 不动（录制显示上游为
                // Lax/None 等，强行改 Lax 会改变跨站发送语义）。
                var fixed = raw
                fixed = fixed.replace(Regex("(?i);\\s*Domain=[^;]+"), "")
                fixed = fixed.replace(Regex("(?i);\\s*Partitioned(?=;|$)"), "")
                runCatching { CookieManager.getInstance().setCookie(url, fixed) }
            } else {
                var fixed = raw
                fixed = fixed.replace(Regex("(?i);\\s*Domain=[^;]+"), "")
                fixed = fixed.replace(Regex("(?i);\\s*Secure(?=;|$)"), "")
                fixed = fixed.replace(Regex("(?i);\\s*SameSite=[^;]+"), "; SameSite=Lax")
                runCatching { CookieManager.getInstance().setCookie(url, fixed) }
            }
            Log.d(TAG, "set-cookie recv: ${raw.substringBefore('=').take(40)}")
        }
        runCatching { CookieManager.getInstance().flush() }

        // 5xx 视为可重试失败
        if (resp.code in 500..599) {
            resp.close()
            throw java.io.IOException("upstream ${resp.code}")
        }
        return resp
    }

    /** 直连 GET（走 DoH 拿 IP，不做 ECH）：用于 ECH 失败时的回退 */
    private fun doGetDirect(url: String, request: WebResourceRequest): okhttp3.Response? {
        return doGet(url, request, useEch = false)
    }

    /**
     * 本地转发代理（LocalLoginProxy）的转发入口：与 [intercept] 同一套 ECH 策略——
     * ECH 先行（幂等方法失败后等 700ms 重试一次），ECH-required host 失败直接抛
     * （调用方回 502，fail-closed，绝不明文直连），非 required 才回落 DoH 直连。
     * 不跟随重定向（302 + Set-Cookie 原样回浏览器）、NO_COOKIES（Cookie 头由
     * 调用方原样透传，CookieManager 管）。调用方负责 close 返回的 Response。
     * [headers] 不得含 Host/Content-Length/Content-Type（Content-Type 单独传）。
     */
    fun forward(
        method: String,
        url: String,
        headers: List<Pair<String, String>>,
        body: ByteArray?,
        contentType: String?,
    ): okhttp3.Response {
        val host = hostOf(url)
        fun buildRequest(): Request {
            val builder = Request.Builder().url(url)
            headers.forEach { (k, v) -> builder.addHeader(k, v) }
            val mediaType = contentType?.toMediaTypeOrNull()
            val requestBody = when {
                method == "GET" || method == "HEAD" -> null
                body != null -> body.toRequestBody(mediaType)
                method == "POST" || method == "PUT" || method == "PATCH" ->
                    ByteArray(0).toRequestBody(mediaType)
                else -> null
            }
            return builder.method(method, requestBody).build()
        }
        // Google 登录域：不走 ECH（登录链路要的是国内出口 IP 直达），直接走
        // DoH 直连客户端——EchDns 对这些域名返回 GoogleEgressPool 候选 IP
        // 在前、正常解析兜底在后（见 EchDoh.resolve），SNI/证书按原域名。
        if (GoogleEgressPool.isGoogleHost(host)) {
            val googleDirect =
                if (method == "GET" || method == "HEAD") directForwardClient else directClient
            Log.d(TAG, "forward google host via domestic egress pool: $method host=$host")
            return googleDirect.newCall(buildRequest()).execute()
        }
        val idempotent = method == "GET" || method == "HEAD"
        val attempts = if (idempotent) 2 else 1
        // 幂等请求整 call 15 秒封顶（见 echForwardClient）；认证 POST 不封
        // 总超时，验证码校验慢时不能误杀，仍受 connect/read/write 超时约束。
        val ech = if (idempotent) echForwardClient else echClient
        var lastError: Exception? = null
        repeat(attempts) { attempt ->
            try {
                return ech.newCall(buildRequest()).execute()
            } catch (e: Exception) {
                lastError = e
                Log.w(TAG, "forward ECH attempt ${attempt + 1}/$attempts failed: $method host=$host (${e.javaClass.simpleName})")
                if (attempt == 0 && attempts > 1) {
                    try { Thread.sleep(700) } catch (_: Exception) {}
                }
            }
        }
        if (ConscryptEch.isEchRequired(host)) {
            Log.e(TAG, "forward ECH required for host=$host; refusing direct fallback")
            throw lastError ?: IOException("ECH forward failed for $host")
        }
        Log.w(TAG, "forward ECH failed, direct fallback: $method host=$host")
        val direct = if (idempotent) directForwardClient else directClient
        return direct.newCall(buildRequest()).execute()
    }

    /** OkHttp Response → WebResourceResponse（流式，不进内存，防 OOM） */
    private fun toWebResourceResponse(url: String, resp: okhttp3.Response): WebResourceResponse {
        val isGoogle = GoogleEgressPool.isGoogleHost(hostOf(url))
        val headers = LinkedHashMap<String, String>()
        for ((name, value) in resp.headers) {
            when {
                name.equals("Set-Cookie", ignoreCase = true) -> Unit // 已写回 CookieManager
                name.equals("Content-Length", ignoreCase = true) -> Unit
                name.equals("Transfer-Encoding", ignoreCase = true) -> Unit
                // Google 3xx：Location 原样透传给 WebView，由
                // shouldOverrideUrlLoading 接回本地转发（录制证实登录链
                // 全是主框架 GET 跳转，吞掉重定向会卡死在原页面）。
                // 非 Google 维持旧行为（跟随/包装在 intercept 内处理）。
                name.equals("Location", ignoreCase = true) && isGoogle ->
                    headers[name] = value
                name.isNotEmpty() -> headers[name] = value
            }
        }
        val contentType = headers.entries
            .firstOrNull { e -> e.key.equals("Content-Type", ignoreCase = true) }
            ?.value ?: "text/html"
        var mimeType = "text/html"
        var encoding = "utf-8"
        contentType.split(";").forEachIndexed { idx, part ->
            if (idx == 0) mimeType = part.trim().ifEmpty { "text/html" }
            else if (part.trim().startsWith("charset=", ignoreCase = true)) {
                encoding = part.trim().substringAfter("=").trim()
            }
        }
        // 3xx：Google 域原样透传状态码+Location（见上）；其余维持兜底
        // 包装成 200 避免 WebView 抛异常（旧行为）。
        val code = if (!isGoogle && resp.code in 300..399) 200 else resp.code
        val contentLength = resp.body?.contentLength() ?: -1
        Log.d(TAG, "ECH GET ok: $code ${contentLength}b host=${hostOf(url)}")
        // 流式：body.byteStream() 直接给 WebView，不经过内存缓冲
        // 包装一层，流关闭时顺带关闭 OkHttp Response 释放连接
        val bodyStream = resp.body?.byteStream()?.let { raw ->
            object : java.io.FilterInputStream(raw) {
                override fun close() {
                    try { super.close() } catch (_: Exception) {}
                    try { resp.close() } catch (_: Exception) {}
                }
            }
        } ?: java.io.ByteArrayInputStream(ByteArray(0))
        return WebResourceResponse(
            mimeType, encoding, code, "OK",
            headers, bodyStream,
        )
    }

    private fun resolveUrl(base: String, location: String): String =
        runCatching { java.net.URI(base).resolve(location).toString() }.getOrNull() ?: location
}
