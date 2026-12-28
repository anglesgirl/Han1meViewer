package com.yenaly.han1meviewer.ui.activity

import android.annotation.SuppressLint
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.util.Log
import android.view.KeyEvent
import android.webkit.CookieManager
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.ConsoleMessage
import android.webkit.WebChromeClient
import android.webkit.WebViewClient
import androidx.activity.compose.setContent
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.lifecycleScope
import androidx.core.content.ContextCompat
import androidx.webkit.ProxyConfig
import androidx.webkit.ProxyController
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import com.google.firebase.analytics.FirebaseAnalytics
import com.yenaly.han1meviewer.constant.FirebaseConstants
import com.yenaly.han1meviewer.constant.HANIME_BASE_URL
import com.yenaly.han1meviewer.constant.HANIME_LOGIN_URL
import com.yenaly.han1meviewer.constant.HanimeConstants.HANIME_HOSTNAME
import com.yenaly.han1meviewer.R
import com.yenaly.han1meviewer.constant.USER_AGENT
import com.yenaly.han1meviewer.base.BaseActivity
import com.yenaly.han1meviewer.logic.NetworkRepo
import com.yenaly.han1meviewer.logic.state.PageState
import com.yenaly.han1meviewer.logic.network.ech.LocalLoginProxy
import com.yenaly.han1meviewer.logic.network.ech.HyWebViewHelper
import com.yenaly.han1meviewer.logic.network.ech.GoogleConnectProxy
import com.yenaly.han1meviewer.logic.network.ech.GoogleEgressPool
import com.yenaly.han1meviewer.logic.network.ech.DiagLog
import com.yenaly.han1meviewer.logic.session.login
import com.yenaly.han1meviewer.ui.account.screen.login.LoginDialog
import com.yenaly.han1meviewer.ui.account.screen.login.LoginScreen
import com.yenaly.han1meviewer.ui.component.feedback.GlobalToasts
import com.yenaly.han1meviewer.ui.theme.HanimeTheme
import com.yenaly.han1meviewer.util.analytics.HAnalytics
import com.yenaly.han1meviewer.util.net.CookieString
import com.yenaly.han1meviewer.util.net.toLogString
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.resume

private const val TAG = "LoginActivity"

@AndroidEntryPoint
class LoginActivity : BaseActivity() {
    private lateinit var manualCookieLauncher: ActivityResultLauncher<Intent>
    private var isRefreshing by mutableStateOf(true)
    private var showLoginDialog by mutableStateOf(false)
    private var isLoggingIn by mutableStateOf(false)
    /** 主框架加载失败兜底层（重试 / 在浏览器打开），由 onReceivedError 置位、本地页成功加载后清除。 */
    private var showLoadError by mutableStateOf(false)
    /** 错误层展示文案：失败的真实 host + 步骤（页面只显示 127.0.0.1 时用户看不懂卡在哪）。 */
    private var loadErrorDetail by mutableStateOf<String?>(null)
    /** 最近一次主框架失败的 URL（错误层「在浏览器打开」的目标）。 */
    private var lastFailedUrl: String? = null
    /** 最近一次被拦截的 Google OAuth URL（同上，优先于 lastFailedUrl）。 */
    private var lastGoogleOAuthUrl: String? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        HAnalytics.logScreenView("Login", "LoginActivity")
        manualCookieLauncher = registerForActivityResult(
            ActivityResultContracts.StartActivityForResult()
        ) { result ->
            if (result.resultCode == RESULT_OK) {
                val cookie = result.data?.getStringExtra(ManualInputCookiesActivity.EXTRA_COOKIE)
                Log.i(TAG, "手动录入结果: ${CookieString(cookie.orEmpty()).toLogString()}")
                // 手动录入 Cookie 登录埋点（GA4 标准 login 事件）
                HAnalytics.logEvent(
                    FirebaseAnalytics.Event.LOGIN,
                    FirebaseConstants.PARAM_METHOD to "manual_cookie",
                    FirebaseConstants.PARAM_RESULT to "success",
                )
                login(cookie.toString())
                setResult(RESULT_OK)
                finish()
            }
        }

        setContent {
            HanimeTheme {
                if (showLoginDialog) {
                    LoginDialog(
                        isLoggingIn = isLoggingIn,
                        onDismiss = { showLoginDialog = false },
                        onLogin = { username, password -> handleLogin(username, password) },
                    )
                }
                LoginScreen(
                    isRefreshing = isRefreshing,
                    onBack = { onBackPressedDispatcher.onBackPressed() },
                    onRefresh = { restartProxyAndLoad() },
                    onShowLoginDialog = { showLoginDialog = true },
                    onOpenManualCookieInput = { openManualCookieInput() },
                    showLoadError = showLoadError,
                    loadErrorDetail = loadErrorDetail,
                    onOpenInBrowser = { openCurrentLoginInBrowser() },
                    onDismissLoadError = {
                        showLoadError = false
                        DiagLog.log("glogin", "load error layer dismissed by user")
                    },
                    webViewFactory = { createWebView() },
                )
            }
        }
    }

    private var webView: WebView? = null

    /** 登录页本地转发代理（co3 main 架构）：生命周期跟本 Activity。 */
    private var loginProxy: LocalLoginProxy? = null

    /** 透明代理模式（CONNECT 小代理主路径）：true 时 Google 导航走真实域名经本机代理。 */
    @Volatile
    private var transparentMode: Boolean = false

    /** 本机 CONNECT 小代理（透明模式），生命周期跟本 Activity。 */
    private var connectProxy: GoogleConnectProxy? = null

    /** 透明模式下见过 Google 回调导航（成功判定 armed，替代 authPostSeen）。 */
    @Volatile
    private var googleAuthSeen: Boolean = false

    /** 成功判定只生效一次，防轮询/多触发源重复 login+finish。 */
    private var loginSuccessHandled = false

    /** 成功判定轮询任务（新触发会取消旧的重新轮询）。 */
    private var loginCheckJob: Job? = null

    /** 刷新圈隐藏任务（DOM 就绪轮询 + 超时兜底，新页面取消旧的）。 */
    private var refreshHideJob: Job? = null

    @SuppressLint("SetJavaScriptEnabled")
    private fun createWebView(): WebView {
        return WebView(this).apply {
            webView = this
            CookieManager.getInstance().removeAllCookies(null)
            CookieManager.getInstance().flush()
            CookieManager.getInstance().setAcceptCookie(true)
            CookieManager.getInstance().setAcceptThirdPartyCookies(this, true)
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.userAgentString = USER_AGENT
            // 登录页经本地转发是 http 127.0.0.1，页面内 https 子资源/外链混排时
            // 不因 mixed-content 被拦；站点自身 https 导航不受影响。
            settings.mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW

            // console 探针桥：注入脚本每次 fetch/XHR 调用经 console.log
            // 回传计数与目标类别（仅类别，不含 URL 值），落 DiagLog 供
            // 真机日志定位点击后请求是否发出、发往哪一类路径。
            webChromeClient = object : WebChromeClient() {
                override fun onConsoleMessage(message: ConsoleMessage?): Boolean {
                    val text = message?.message().orEmpty()
                    if (text.startsWith("[hyprobe]")) {
                        DiagLog.log("glogin", "probe $text")
                    }
                    return super.onConsoleMessage(message)
                }
            }
            // co3 main 架构：入口改写，WebView 只访问 http://127.0.0.1:<port>/login，
            // 本地转发服务还原 Host/SNI/Origin/Referer 后经 ECH 转发到真实镜像。
            // 不做表单劫持/代发：表单浏览器原生
            // POST 到本地（body 完整），验证码与提交同出口。hCaptcha 全链路
            // （脚本/iframe/API）也经本地转发走 ECH，独立 127.0.0.2 origin
            // 隔离 cookie（见 LocalLoginProxy.HCAPTCHA_ROUTES）。静态 HTML
            // 绝对地址由转发服务改写，运行时 fetch/XHR/location 由
            // injectLocalRewrite 注入改写。Cookie 落 127 域，成功后取出来存。
            // 例外：Google 登录子资源（正文不改写）的 GET/HEAD 经
            // shouldInterceptRequest 委托 HyWebViewHelper 走候选 IP，
            // 见 WebViewClient.shouldInterceptRequest 说明。

            webViewClient = object : WebViewClient() {
                override fun onPageStarted(view: WebView, url: String?, favicon: android.graphics.Bitmap?) {
                    super.onPageStarted(view, url, favicon)
                    // 刷新圈不等 onPageFinished：子资源挂起（第三方直连被墙、
                    // 代理子资源慢）会拖住 load 事件，表单已可交互圈还一直转
                    // （真机反馈）。DOM 就绪即停转，4 秒超时兜底。
                    if (url != null && !url.startsWith("about:")) {
                        scheduleRefreshHide(view)
                    }
                    // 本地页开始加载即清掉上一次的错误兜底层
                    if (url != null && isLocalPage(url)) {
                        showLoadError = false
                    }
                    // 尽早注入：运行时 JS 请求改写必须在页面脚本运行前装好（幂等）
                    if (url != null && isLocalPage(url)) {
                        injectLocalRewrite(view)
                        // started 也判定：主页子资源多、经代理加载慢，finished
                        // 的 load 事件可能迟迟不来（真机：登录成功跳主页没自动
                        // 识别，点任意内容再导航才识别）。重定向响应在导航请求
                        // 发出前已被浏览器处理，started 时新 cookie 已落盘。
                        checkLoginSuccess(url)
                    }
                }

                override fun onPageFinished(view: WebView, url: String) {
                    refreshHideJob?.cancel()
                    isRefreshing = false
                    if (isLocalPage(url)) {
                        showLoadError = false
                        injectLocalRewrite(view)
                        // 注入存活探针：docstart 未注册的真机上靠此确认改写是否
                        // 在页面脚本跑完后仍存活（hits 为改写命中计数）。脱敏：仅记标志与计数。
                        try {
                            view.evaluateJavascript(
                                "(function(){return (window.__hyLocalRewrite?1:0)+':hits='+(window.__hyRewriteHits||0)+',fetch='+(window.__hyFetchCalls||0)+',xhr='+(window.__hyXhrCalls||0)+',lastFetch='+(window.__hyLastFetchKind||'')+',lastXhr='+(window.__hyLastXhrKind||'');})()",
                            ) { probe ->
                                DiagLog.log("glogin", "rewrite probe finished url=${googleRealHostOf(url) ?: "local"} probe=$probe")
                            }
                        } catch (_: Exception) {
                        }
                        // 登录成功检测：提交过认证表单 + 已离开认证页 + 127 域有 cookie
                        checkLoginSuccess(url)
                    }
                }

                override fun shouldOverrideUrlLoading(
                    view: WebView,
                    request: WebResourceRequest,
                ): Boolean {
                    val target = request.url?.toString().orEmpty()
                    if (target.isBlank()) return false
                    if (transparentMode) {
                        val proxy = loginProxy
                        // 残留本地 Google 前缀 URL（缓存页等）还原真实域名走 CONNECT
                        if (proxy != null && target.startsWith(proxy.baseUrl)) {
                            val real = realGoogleUrlFromLocal(target)
                            if (real != null) {
                                lastGoogleOAuthUrl = real
                                view.loadUrl(real)
                                return true
                            }
                        }
                        if (isGoogleAuthUrl(target)) {
                            // 真实 Google 域名放行：Chromium 经 ProxyController
                            // 把 CONNECT 交给本机小代理按 host 拨池 IP 透传 TLS。
                            lastGoogleOAuthUrl = target
                            DiagLog.log(
                                "glogin",
                                "transparent: google nav host=${googleRealHostOf(target)} " +
                                    "step=${googleStepOf(target)}",
                            )
                            return false
                        }
                        if (isSiteGoogleCallbackUrl(target) && proxy != null && proxy.port != 0) {
                            // Google 回调落真实站点域名：直连该导航可能失败，
                            // 改走本地转发（只搬 path 与 query，日志不记 query）
                            // 让站点 cookie 落 127 域并被成功判定捕获。
                            googleAuthSeen = true
                            val localUrl = localCallbackUrl(target, proxy)
                            DiagLog.log(
                                "glogin",
                                "transparent: google callback mapped to local " +
                                    "path=${runCatching { Uri.parse(target).path }.getOrNull()}",
                            )
                            view.loadUrl(localUrl)
                            return true
                        }
                        return false
                    }
                    // 回退链路（127 改写）：Google OAuth（accounts.google.com）
                    // 大陆直连被重置（net::ERR_CONNECTION_RESET，真机截图）。
                    // 改写到本地转发前缀，经 LocalLoginProxy -> EchDns 强制解析
                    // 到国内出口候选 IP（GoogleEgressPool），登录在 WebView 内
                    // 完成、站点回调 cookie 由既有成功判定捕获，无需回跳。
                    // 仅主框架导航触发本回调；子资源走注入改写/代理正文不改写。
                    if (isGoogleAuthUrl(target)) {
                        lastGoogleOAuthUrl = target
                        val proxy = loginProxy
                        if (proxy != null && proxy.port != 0) {
                            view.loadUrl(proxy.googleLocalUrl(target))
                        } else {
                            // 本地转发不可用时才退到外部浏览器兜底
                            openUrlInExternalBrowser(target)
                        }
                        return true
                    }
                    return false
                }

                override fun onReceivedError(
                    view: WebView?,
                    request: WebResourceRequest?,
                    error: WebResourceError?,
                ) {
                    if (request?.isForMainFrame == true && !isDestroyed && !isFinishing) {
                        refreshHideJob?.cancel()
                        // 登录页加载失败，回退到密码登录弹窗
                        HAnalytics.logEvent(
                            FirebaseAnalytics.Event.LOGIN,
                            FirebaseConstants.PARAM_METHOD to "webview_cookie",
                            FirebaseConstants.PARAM_RESULT to "failure",
                            FirebaseConstants.PARAM_REASON to "webview_load_error",
                        )
                        isRefreshing = false
                        val failedUrl = request.url?.toString().orEmpty()
                        if (failedUrl.isNotBlank()) {
                            lastFailedUrl = failedUrl
                        }
                        if (isGoogleAuthUrl(failedUrl)) {
                            // Google 经本地转发仍失败：不弹密码框（对 OAuth 无
                            // 帮助），显示应用内错误层（重试 / 在浏览器打开）。
                            lastGoogleOAuthUrl = failedUrl
                            showLoadError = true
                            // 错误层显示真实域名与所处步骤（本地路径里的
                            // /__google__/<host> 还原），不暴露 query 参数。
                            val realHost = googleRealHostOf(failedUrl)
                            val step = googleStepOf(failedUrl)
                            loadErrorDetail = buildString {
                                if (realHost != null) append("失败域名：$realHost")
                                if (step != null) {
                                    if (isNotEmpty()) append("，")
                                    append("步骤：$step")
                                }
                            }.ifEmpty { null }
                        } else {
                            showLoginDialog = true
                        }
                    }
                }

                /**
                 * 子资源拦截（本轮扩全）：Google 登录页正文不改写（CSP），其
                 * JS/CSS/图片/XHR/fetch 指向未枚举子域（clients6、
                 * googleusercontent、www.google.com 的 recaptcha 等）时若放行，
                 * WebView 原生直连必被网络层重置，表现为「邮箱页能打开、
                 * 点下一步后卡住」。这里仅对 Google 后缀族的 GET/HEAD 子资源
                 * 委托 [HyWebViewHelper.intercept]：其内部对 Google 域跳过 ECH
                 * 直走 DoH，而 EchDoh 对 Google 域强制候选 IP 在前（SNI/证书
                 * 原域名），失败回退正常 DoH。POST（表单/校验提交）放行 null：
                 * Google 页内表单为相对路径落在本地 URL 上天然走代理，fetch/XHR
                 * 的 POST 经 injectLocalRewrite 改写进本地。非 Google 请求一律
                 * 返回 null，不干扰站点/hCaptcha 本地链路。
                 */
                override fun shouldInterceptRequest(
                    view: WebView,
                    request: WebResourceRequest,
                ): WebResourceResponse? {
                    val method = request.method?.uppercase() ?: return null
                    val host = request.url?.host?.lowercase() ?: return null
                    if (!GoogleEgressPool.isGoogleHost(host)) return null
                    // 透明代理主路径：Google 族请求放行原生发出，经
                    // ProxyController 交给本机 CONNECT 小代理按 host 拨池
                    // IP 透传 TLS（不做 MITM、不改写 URL）。拦截层若代发会
                    // 绕过代理或拿不到 POST body，故直接放行。
                    if (transparentMode) return null
                    // POST 子资源（batchexecute/browserinfo/cspreport/play beacon 等）：
                    // shouldInterceptRequest 拿不到 body，无法在进程内代发；
                    // 若放行 null，WebView 会以真实 https://<google host> 原生直连
                    // （大陆被重置），且 Origin 变成真实 Google 源、与本地
                    // 转发页的会话脱节。改为以本地转发地址 loadUrl 重发：
                    // POST body 无法从 WebResourceRequest 取回，故不重发整请求，
                    // 只记诊断并返回空响应避免原生直连泄漏；这类校验/上报 POST
                    // 失败不阻断主流程（录制证实 batchexecute/browserinfo 为
                    // XHR、cspreport/beacon 为上报）。主框架表单 POST 是相对
                    // 路径落在本地 URL 上，host 为 127.0.0.1，不走此分支。
                    if (method == "POST") {
                        val path = request.url?.path?.ifEmpty { "/" } ?: "/"
                        // 19178088 真机日志：batchexecute 零条到达代理（改写在
                        // 页面层未命中），仅 play beacon 被此分支 204 吞掉，
                        // 页面 JS 解析空响应静默停在邮箱页（输入保留、无错误层）。
                        // body 在此层不可得、无法真转发，故不再静默 204：
                        // 返回 502 并弹错误层（真实 host + 步骤），使失败可见、
                        // 可用「在浏览器打开」兜底；204 只留给非登录上报
                        // （cspreport/play beacon），登录关键 XHR 一律可见失败。
                        // efc6e7df 真机日志更正：docstart 未注册时 batchexecute
                        // 根本不会到此分支（计数 0），502 弹全屏错误层反而把
                        // 邮箱页整体盖住、吞掉全部触摸（「点击什么都没反应」）。
                        // 故关键 POST 拦截只给 Toast 可见提示 + 诊断日志，
                        // 不弹全屏层；页面保持可点，失败可重试。
                        val isCritical = path.contains("batchexecute") ||
                            path.contains("browserinfo") ||
                            path.contains("/v3/signin/")
                        DiagLog.log(
                            "glogin",
                            "POST google intercepted(no-body) critical=$isCritical: $host$path " +
                                "type=${if (request.isForMainFrame) "main_frame" else "subresource"}",
                        )
                        if (isCritical) {
                            view.post {
                                if (!isDestroyed && !isFinishing) {
                                    GlobalToasts.show(
                                        "登录请求被拦截（$host），页面未切换",
                                        level = GlobalToasts.ToastLevel.ERROR,
                                    )
                                }
                            }
                            return WebResourceResponse(
                                "text/plain", "utf-8", 502, "Bad Gateway",
                                mapOf("Cache-Control" to "no-store"),
                                java.io.ByteArrayInputStream(ByteArray(0)),
                            )
                        }
                        return WebResourceResponse(
                            "text/plain", "utf-8", 204, "No Content",
                            mapOf("Cache-Control" to "no-store"),
                            java.io.ByteArrayInputStream(ByteArray(0)),
                        )
                    }
                    if (method != "GET" && method != "HEAD") return null
                    return runCatching { HyWebViewHelper.intercept(request) }
                        .getOrNull()
                }
            }
            startProxyAndLoad(this)
        }
    }

    /**
     * 是否 Google 登录域（任意登录流程子域）：按 [GoogleEgressPool] 后缀族
     * 判定（accounts/clients6/ogads-pa/play/myaccount/consent.google.com、
     * *.googleapis.com、*.gstatic.com、*.googleusercontent.com 等），
     * 不再只认 accounts.google.com 精确主机——点「下一步」后的密码页/
     * 校验请求走其他子域时同样进本地转发。
     */
    private fun isGoogleAuthUrl(url: String): Boolean {
        val host = runCatching { Uri.parse(url).host }.getOrNull()?.lowercase()
        return host != null && GoogleEgressPool.isGoogleHost(host)
    }

    /**
     * 从失败 URL 还原真实 Google host：页面实际 URL 是本地转发地址
     * （`/__google__/<host>/...`）时取路径中的真实 host；直接 Google 绝对
     * URL 时取其 host。只用于错误层展示，不含 query。
     */
    private fun googleRealHostOf(url: String): String? {
        val uri = runCatching { Uri.parse(url) }.getOrNull() ?: return null
        val pathHost = GoogleEgressPool.googleHostFromLocalPath(uri.path.orEmpty())
        if (pathHost != null) return pathHost
        val host = uri.host?.lowercase() ?: return null
        return host.takeIf { GoogleEgressPool.isGoogleHost(it) }
    }

    /** 按路径粗分登录步骤，供错误层提示卡在哪一步（不含任何参数值）。 */
    private fun googleStepOf(url: String): String? {
        val uri = runCatching { Uri.parse(url) }.getOrNull() ?: return null
        val path = uri.path.orEmpty().lowercase()
        return when {
            "/challenge" in path || "recaptcha" in path -> "验证码页"
            "/password" in path || "passwd" in path -> "密码页"
            "/signin" in path || "/identifier" in path -> "账号页"
            "/consent" in path || "oauth" in path -> "授权页"
            path.isNotBlank() -> "登录中"
            else -> null
        }
    }

    /** 透明模式：本地 Google 前缀 URL 还原为真实 https URL（残留页兜底）。 */
    private fun realGoogleUrlFromLocal(url: String): String? {
        val uri = runCatching { Uri.parse(url) }.getOrNull() ?: return null
        val path = uri.path.orEmpty()
        val host = GoogleEgressPool.googleHostFromLocalPath(path) ?: return null
        val prefix = "${GoogleEgressPool.GOOGLE_ROUTE_PREFIX}/$host"
        val rest = path.removePrefix(prefix).ifEmpty { "/" }
        val query = uri.query?.let { "?$it" } ?: ""
        return "https://$host$rest$query"
    }

    /** 是否站点 Google 回调导航（真实站点域名 + 回调路径）。 */
    private fun isSiteGoogleCallbackUrl(url: String): Boolean {
        val uri = runCatching { Uri.parse(url) }.getOrNull() ?: return false
        val host = uri.host?.lowercase() ?: return false
        val bare = host.removePrefix("www.")
        if (bare !in HANIME_HOSTNAME) return false
        return uri.path.orEmpty().contains("/auth/google/callback", ignoreCase = true)
    }

    /** 回调真实 URL -> 本地转发 URL（path 与 query 原样搬运，绝不记日志）。 */
    private fun localCallbackUrl(url: String, proxy: LocalLoginProxy): String {
        val uri = runCatching { Uri.parse(url) }.getOrNull() ?: return "${proxy.baseUrl}/"
        val path = uri.path?.ifEmpty { "/" } ?: "/"
        val query = uri.query?.let { "?$it" } ?: ""
        return "${proxy.baseUrl}$path$query"
    }

    /**
     * 用系统浏览器打开 URL（ACTION_VIEW）。外部浏览器走系统 VPN/代理/
     * Private DNS，是无 VPN 时 App 内直连被重置场景的正道；本 App 清单中
     * 无 accounts.google.com 的 VIEW 过滤器，不会自环。打不开（无浏览器）
     * 时提示并把 URL 交回 WebView 兜底尝试。
     */
    private fun openUrlInExternalBrowser(url: String) {
        val target = url.trim()
        if (target.isBlank() || isDestroyed || isFinishing) return
        try {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(target)))
            if (isGoogleAuthUrl(target)) {
                GlobalToasts.show(
                    getString(R.string.browser_login_hint),
                    level = GlobalToasts.ToastLevel.INFO,
                )
            }
        } catch (e: Exception) {
            Log.w(TAG, "open in browser failed: ${e.javaClass.simpleName}")
            GlobalToasts.show(
                getString(R.string.open_in_browser_failed),
                level = GlobalToasts.ToastLevel.ERROR,
            )
            if (isGoogleAuthUrl(target)) {
                webView?.loadUrl(target)
            }
        }
    }

    /** 错误层「在浏览器打开」：优先最近的 Google OAuth / 失败 URL，其次当前 WebView 地址，最后站点登录页。 */
    private fun openCurrentLoginInBrowser() {
        val url = lastGoogleOAuthUrl
            ?: lastFailedUrl
            ?: webView?.url?.takeIf { it.startsWith("https://", ignoreCase = true) }
            ?: HANIME_LOGIN_URL
        openUrlInExternalBrowser(url)
    }

    /** 页面是否属于本地转发（127 域）。 */
    private fun isLocalPage(url: String): Boolean {
        val proxy = loginProxy ?: return false
        return proxy.port != 0 && url.startsWith(proxy.baseUrl)
    }

    /**
     * 起本地转发代理并加载本地登录页。代理起不来 fail-closed：明确提示、
     * 加载 about:blank，绝不回退明文直连真实 URL（手动录入 cookies 入口保留）。
     */
    private fun startProxyAndLoad(view: WebView) {
        val targetHost = runCatching { java.net.URI(HANIME_BASE_URL).host }
            .getOrNull()?.takeIf { it.isNotBlank() } ?: "hanime1.me"
        val proxy = LocalLoginProxy(targetHost)
        if (!proxy.start()) {
            Log.e(TAG, "local login proxy unavailable, refusing to load real URL")
            isRefreshing = false
            GlobalToasts.show(
                "本地转发启动失败，请用手动录入 cookies 登录",
                level = GlobalToasts.ToastLevel.ERROR,
            )
            view.loadUrl("about:blank")
            return
        }
        // 代理侧捕获：认证 POST 302 离开认证页即触发判定轮询（不等页面
        // finished）。回调在代理线程，scheduleLoginSuccessCheck 内切主线程。
        proxy.onAuthSuccessRedirect = { pairs ->
            Log.i(TAG, "auth redirect signal from proxy, setCookies=${pairs.size}")
            scheduleLoginSuccessCheck(expectedPairs = pairs, reason = "proxy-302")
        }
        loginProxy = proxy
        // 主路径：透明 CONNECT 代理（真实 Google 域名 + 本机小代理拨池 IP）。
        // feature 不支持或小代理起不来才回退 127 改写链路（文档开始注册入口）。
        if (!tryStartTransparentProxy(view, proxy)) {
            registerDocStartAndLoad(view, proxy)
        }
    }

    /**
     * 透明代理主路径：起本机 CONNECT 小代理 + ProxyController 覆盖。
     * 仅 Google 后缀族经反向 bypass 走代理（CONNECT 交小代理按 host 拨
     * 62 池 IP 透传 TLS），其余直连（站点与 hCaptcha 仍走 127 链路）。
     * feature 不支持、小代理起不来或配置非法时返回 false 由 127 链路兜底。
     * setProxyOverride 的 listener 回调后才加载页面（官方要求），并设
     * 3 秒超时兜底防 listener 不回调时白屏。
     */
    private fun tryStartTransparentProxy(view: WebView, proxy: LocalLoginProxy): Boolean {
        val overrideSupported = runCatching {
            WebViewFeature.isFeatureSupported(WebViewFeature.PROXY_OVERRIDE)
        }.getOrDefault(false)
        val reverseSupported = runCatching {
            WebViewFeature.isFeatureSupported(WebViewFeature.PROXY_OVERRIDE_REVERSE_BYPASS)
        }.getOrDefault(false)
        DiagLog.log(
            "glogin",
            "transparent proxy: supported=$overrideSupported reverse=$reverseSupported",
        )
        if (!overrideSupported || !reverseSupported) return false
        val cp = GoogleConnectProxy()
        if (!cp.start()) {
            DiagLog.log("glogin", "transparent proxy: connect proxy start failed, fallback 127")
            return false
        }
        connectProxy = cp
        proxy.googleTransparent = true
        val builder = ProxyConfig.Builder()
            .addProxyRule("127.0.0.1:${cp.port}")
        for (suffix in GoogleEgressPool.GOOGLE_HOST_SUFFIXES) {
            builder.addBypassRule("*$suffix")
            builder.addBypassRule(suffix)
        }
        builder.setReverseBypassEnabled(true)
        val loaded = java.util.concurrent.atomic.AtomicBoolean(false)
        fun loadOnce() {
            if (!loaded.compareAndSet(false, true)) return
            if (isDestroyed || isFinishing) return
            transparentMode = true
            DiagLog.log("glogin", "transparent proxy: override applied, loading local login")
            view.loadUrl("${proxy.baseUrl}/login")
        }
        return try {
            ProxyController.getInstance().setProxyOverride(
                builder.build(),
                ContextCompat.getMainExecutor(this),
            ) { loadOnce() }
            android.os.Handler(android.os.Looper.getMainLooper()).postDelayed(
                { loadOnce() },
                3_000L,
            )
            true
        } catch (e: Exception) {
            DiagLog.log(
                "glogin",
                "transparent proxy: setProxyOverride failed ${e.javaClass.simpleName}, fallback 127",
            )
            proxy.googleTransparent = false
            cp.stop()
            connectProxy = null
            false
        }
    }

    /** 刷新：代理还在就重载本地登录页，不在就重新起代理。 */
    private fun restartProxyAndLoad() {
        val view = webView ?: return
        isRefreshing = true
        showLoadError = false
        val proxy = loginProxy
        if (proxy != null && proxy.port != 0) {
            view.loadUrl("${proxy.baseUrl}/login")
        } else {
            startProxyAndLoad(view)
        }
    }

    /**
     * 刷新圈隐藏：轮询 document.readyState，DOM 就绪（interactive，
     * 即 DOMContentLoaded 后表单可交互）即停转；最长约 4 秒超时兜底，
     * 不等 onPageFinished 的 load 事件——挂起的子资源（第三方直连被墙、
     * 代理转发慢）会把 load 拖住很久，圈不能陪着转。
     * 只认 127 本地页的 readyState，避免旧页/about:blank 的 complete 误停。
     */
    private fun scheduleRefreshHide(view: WebView) {
        refreshHideJob?.cancel()
        refreshHideJob = lifecycleScope.launch {
            repeat(16) {
                delay(250)
                if (isDestroyed || isFinishing) return@launch
                if (!isRefreshing) return@launch
                val state = withTimeoutOrNull(500) {
                    suspendCancellableCoroutine<String?> { cont ->
                        view.evaluateJavascript(
                            "(function(){return document.readyState+'|'+location.href;})()",
                        ) { result -> if (cont.isActive) cont.resume(result) }
                    }
                }
                val proxy = loginProxy
                val domReady = state != null && proxy != null && proxy.port != 0 &&
                    state.contains(proxy.baseUrl) &&
                    (state.contains("interactive|") || state.contains("complete|"))
                if (domReady) {
                    Log.i(TAG, "refresh spinner hide: DOM ready")
                    isRefreshing = false
                    return@launch
                }
            }
            if (!isDestroyed && !isFinishing && isRefreshing) {
                Log.i(TAG, "refresh spinner hide: timeout fallback")
                isRefreshing = false
            }
        }
    }

    /**
     * 文档开始脚本（真机日志证伪 onPageStarted 注入）：页面脚本若在注入前
     * 已缓存原生 fetch/XMLHttpRequest 引用，后注覆写救不了已发出的
     * batchexecute（19178088 版日志：邮箱页 200 后零条 batchexecute 到达
     * 本地代理）。改用 WebViewCompat.addDocumentStartJavaScript 在每个
     * 文档创建时、页面脚本运行前注入（需 androidx.webkit）。不支持时
     * 回退 onPageStarted 注入。脚本幂等。
     *
     * 相对 URL 是本轮关键：Google 登录页脚本发往
     * /v3/signin/_/AccountsSignInUi/data/batchexecute 的相对 XHR，基准是
     * 127.0.0.1 本地页，只改绝对 https:// URL 会漏掉它、请求落到本地
     * 根路径（站点镜像）而非 /__google__/<真实host>/。故 rewrite 对
     * accounts.google.com 页面上的相对 /v3/signin/ 请求补真实 host 前缀。
     * fetch 覆写兼容 Request 对象入参；XHR 覆写 open。
     */
    private fun buildRewriteScript(proxy: LocalLoginProxy): String {
        val replacements = HANIME_HOSTNAME
            .flatMap { listOf("www.$it", it) }
            .sortedByDescending { it.length }
            .joinToString("\n") { host ->
                "                      .replace('https://$host', base)"
            }
        val hcaptchaReplacements = LocalLoginProxy.HCAPTCHA_ROUTES
            .joinToString("\n") { (host, prefix) ->
                "                      .replace('https://$host', cbase + '$prefix')"
            }
        return """
                (function(){
                try {
                  if (window.__hyLocalRewrite) return;
                  window.__hyLocalRewrite = 1;
                  window.__hyRewriteHits = 0;
                  window.__hyFetchCalls = 0;
                  window.__hyXhrCalls = 0;
                  window.__hyLastFetchKind = '';
                  window.__hyLastXhrKind = '';
                  function hyKind(u){
                    var s = ('' + u);
                    if (s.indexOf('batchexecute') >= 0) return 'batchexecute';
                    if (s.indexOf('/v3/signin/') >= 0) return 'signin';
                    if (s.indexOf('__google__') >= 0) return 'google-local';
                    if (s.indexOf('google.com') >= 0 || s.indexOf('googleapis.com') >= 0) return 'google-abs';
                    if (s.indexOf('127.0.0.1') >= 0) return 'local-127';
                    return 'other';
                  }
                  function hyProbe(tag){
                    try { console.log('[hyprobe] ' + tag + ' fetch=' + window.__hyFetchCalls + ' xhr=' + window.__hyXhrCalls + ' hits=' + window.__hyRewriteHits + ' lastFetch=' + window.__hyLastFetchKind + ' lastXhr=' + window.__hyLastXhrKind); } catch(e) {}
                  }
                  var base = '${proxy.baseUrl}';
                  var cbase = '${proxy.hcaptchaBaseUrl}';
                  var googleSuffixes = ['.google.com', '.googleapis.com',
                    '.gstatic.com', '.googleusercontent.com', '.googlevideo.com',
                    '.youtube.com'];
                  function isGoogleHost(h){
                    h = ('' + h).toLowerCase();
                    for (var i = 0; i < googleSuffixes.length; i++) {
                      var s = googleSuffixes[i];
                      if (h === s.substring(1) || h.slice(-s.length) === s) return true;
                    }
                    return false;
                  }
                  function pageGoogleHost(){
                    var p = location.pathname || '';
                    var m = p.match(/^\/__google__\/([a-z0-9.\-]+)/i);
                    return m ? m[1].toLowerCase() : null;
                  }
                  function rewriteGoogle(u){
                    if (typeof u !== 'string') return u;
                    // f67 真机日志断点：页面脚本先把相对 /v3/signin/ 解析成
                    // 绝对 127.0.0.1 URL（new URL/Request 的常见做法）再
                    // fetch/XHR 时，含 127.0.0.1 直接放行会漏掉这类请求，
                    // 请求落本地代理根路径（站点镜像）而非 /__google__/ 路由。
                    // 故在 Google 本地页上，把 127 本地的 /v3/signin/ 绝对
                    // URL 也补真实 host 前缀；已带 /__google__/ 的不重复处理。
                    if (u.indexOf('127.0.0.1') >= 0) {
                      var ph0 = pageGoogleHost();
                      if (ph0 && u.indexOf('/__google__/') < 0) {
                        var lm = u.match(/^https?:\/\/127\.0\.0\.1(?::\d+)?(\/v3\/signin\/.*)$/i);
                        if (lm) {
                          window.__hyRewriteHits++;
                          return base + '/__google__/' + ph0 + lm[1];
                        }
                      }
                      return u;
                    }
                    var out = u.replace(/(?:https?:)?\/\/([a-z0-9\-]+(?:\.[a-z0-9\-]+)+)/gi,
                      function(m, host){
                        var h = host.toLowerCase();
                        if (isGoogleHost(h)) { window.__hyRewriteHits++; return base + '/__google__/' + h; }
                        return m;
                      });
                    // 相对路径：当前页是 Google 本地转发页时，相对请求
                    // 本应发往真实 Google host。只认 /v3/signin/ 前缀
                    // （batchexecute/browserinfo/web-reports/idv 等登录 XHR），
                    // 站点相对请求不碰。
                    if (out === u && out.charAt(0) === '/') {
                      var ph = pageGoogleHost();
                      if (ph && (out.indexOf('/v3/signin/') === 0)) {
                        window.__hyRewriteHits++;
                        return base + '/__google__/' + ph + out;
                      }
                    }
                    return out;
                  }
                  function rewrite(u){
                    if (typeof u !== 'string') return u;
                    u = u
$replacements
                      .replace('https://vdownload.hembed.com', base + '/__hembed__')
$hcaptchaReplacements
                      ;
                    return rewriteGoogle(u);
                  }
                  try {
                    var nf = window.fetch;
                    if (nf) window.fetch = function(input, init){
                      try {
                        window.__hyFetchCalls++;
                        var rawUrl = (input && typeof input === 'object' && input.url) ? input.url : ('' + input);
                        window.__hyLastFetchKind = hyKind(rawUrl);
                        hyProbe('fetch');
                        if (input && typeof input === 'object' && input.href && !input.url) {
                          var hu = rewrite('' + input.href);
                          if (hu !== ('' + input.href)) return nf(hu, init);
                        } else if (input && typeof input === 'object' && input.url) {
                          var nu = rewrite(input.url);
                          if (nu !== input.url) {
                            if (init) return nf(nu, init);
                            try { return nf(new Request(nu, input)); }
                            catch(e2) { return nf(nu); }
                          }
                        } else if (typeof input === 'string') {
                          return nf(rewrite(input), init);
                        }
                      } catch(e){}
                      return nf(input, init);
                    };
                  } catch(e){}
                  try {
                    var origOpen = window.XMLHttpRequest.prototype.open;
                    window.XMLHttpRequest.prototype.open = function(m, u, a){
                      try {
                        window.__hyXhrCalls++;
                        window.__hyLastXhrKind = hyKind(u) + ':' + ('' + m).toUpperCase();
                        hyProbe('xhr-open');
                      } catch(e) {}
                      var nu = rewrite(u);
                      if (arguments.length > 3) {
                        return origOpen.call(this, m, nu, a, arguments[3], arguments[4]);
                      }
                      return origOpen.call(this, m, nu, a !== undefined ? a : true);
                    };
                  } catch(e){}
                  try {
                    var na = window.location.assign;
                    if (na) window.location.assign = function(u){
                      return na.call(window.location, rewrite(u));
                    };
                    var nr = window.location.replace;
                    if (nr) window.location.replace = function(u){
                      return nr.call(window.location, rewrite(u));
                    };
                  } catch(e){}
                } catch(eTop) {
                  // 顶层容错：覆写任一步抛错时还原原生实现，绝不阻断页面自身脚本
                  try { window.__hyLocalRewrite = 0; } catch(e2) {}
                }
                })();
                """.trimIndent()
    }

    /** 回退注入（无 DocumentStartScript 时）：onPageStarted/onPageFinished 调用。 */
    private fun injectLocalRewrite(view: WebView) {
        val proxy = loginProxy ?: return
        if (proxy.port == 0) return
        try {
            view.evaluateJavascript(buildRewriteScript(proxy), null)
        } catch (_: Exception) {
        }
    }


    /**
     * 注册文档开始脚本并在代理就绪后加载登录页。文档开始脚本须在导航前
     * 注册；URL pattern 须为通配 scheme 加 host 加路径的格式，旧写法不匹配任何 URL 会永不运行。
     * efc6e7df 真机日志：docstart registered=false（该设备 WebView 不支持
     * DOCUMENT_START_SCRIPT），故以 onPageStarted/onPageFinished 回退注入
     * 为准，并由 onPageFinished 的 rewrite probe 探针在日志中确认存活。
     */
    private fun registerDocStartAndLoad(view: WebView, proxy: LocalLoginProxy) {
        val script = buildRewriteScript(proxy)
        var registered = false
        var failReason = "unsupported"
        try {
            if (WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
                // f67 真机日志：带端口的 127 pattern 被 androidx.webkit 以
                // IllegalArgumentException 拒绝（host 含端口不合法）。改为
                // 逐个尝试候选 pattern，任一成功即停，全部失败记最后一个原因；
                // 兜底通配 pattern 让文档开始注入至少在支持的设备上生效。
                val candidates = listOf(
                    "*://127.0.0.1/*",
                    "*://127.0.0.2/*",
                    "*://*/*",
                )
                var lastError = "none"
                for (pattern in candidates) {
                    try {
                        WebViewCompat.addDocumentStartJavaScript(view, script, setOf(pattern))
                        registered = true
                        failReason = "ok:$pattern"
                        break
                    } catch (e: Exception) {
                        lastError = e.javaClass.simpleName + "@" + pattern
                    }
                }
                if (!registered) failReason = lastError
            }
        } catch (e: Exception) {
            failReason = e.javaClass.simpleName
        }
        DiagLog.log("glogin", "docstart registered=$registered reason=$failReason")
        loginProxy = proxy
        Log.i(TAG, "load " + proxy.baseUrl + "/login -> https://" + targetHostOf(proxy) + "/login")
        view.loadUrl("${proxy.baseUrl}/login")
    }

    private fun targetHostOf(proxy: LocalLoginProxy): String =
        runCatching { java.net.URI(HANIME_BASE_URL).host }.getOrNull()?.takeIf { it.isNotBlank() } ?: "hanime1.me"

    /**
     * 登录成功检测（co3 模型适配）：代理见过 POST /login 或 /register（armed）
     * + 页面已离开认证页 + 127 域 CookieManager 里有 cookie。
     * 没提交过表单就跳到首页不误判（匿名 cookie 也在）；密码错/验证码被拒时
     * 服务器跳回 /login，站内错误提示正常显示，不判定。
     *
     * 真机教训：只挂 onPageFinished 一次性检查会漏——主页子资源多、经代理
     * 加载慢，finished 迟迟不触发，点任意内容再导航才识别。故 started/
     * finished 都触发，并进轮询重试；代理侧 302 捕获是另一触发源。
     */
    private fun checkLoginSuccess(url: String) {
        if (isDestroyed || isFinishing || loginSuccessHandled) return
        val proxy = loginProxy ?: return
        if (!proxy.authPostSeen && !googleAuthSeen) return
        val path = runCatching { android.net.Uri.parse(url).path }.getOrNull().orEmpty()
        if (path.contains("/login", ignoreCase = true)) return
        if (path.contains("/register", ignoreCase = true)) return
        if (path.contains("/password", ignoreCase = true)) return
        scheduleLoginSuccessCheck(expectedPairs = emptyList(), reason = "page:$path")
    }

    /**
     * 判定轮询：每 300ms 读一次 127 域 cookie，共约 3.6 秒，抓到即
     * login(cookie)+finish（只生效一次）。
     *
     * [expectedPairs] 非空（代理 302 捕获）时，要求 CookieManager 里已出现
     * 302 下发的任一新 cookie 对才算数——匿名 cookie 本来就在，只看非空会
     * 在新会话 cookie 落盘前误存匿名 cookie。页面触发（expectedPairs 为空）
     * 时重定向响应已被浏览器处理，cookie 非空即可。
     * 最终保存的 cookie 始终以 CookieManager 读到的为准。
     */
    private fun scheduleLoginSuccessCheck(expectedPairs: List<String>, reason: String) {
        // 代理回调在连接线程，统一切主线程再碰 Activity 状态
        lifecycleScope.launch {
            if (isDestroyed || isFinishing || loginSuccessHandled) return@launch
            val proxy = loginProxy ?: return@launch
            if (!proxy.authPostSeen && !googleAuthSeen) return@launch
            loginCheckJob?.cancel()
            Log.i(TAG, "login check scheduled: reason=$reason expected=${expectedPairs.size}")
            loginCheckJob = launch {
                repeat(12) { attempt ->
                    if (isDestroyed || isFinishing || loginSuccessHandled) return@launch
                    val cookie = runCatching {
                        CookieManager.getInstance().getCookie(proxy.baseUrl + "/")
                    }.getOrNull().orEmpty()
                    val cookieReady = cookie.isNotEmpty() &&
                        (expectedPairs.isEmpty() || expectedPairs.any { cookie.contains(it) })
                    if (cookieReady) {
                        loginSuccessHandled = true
                        Log.i(
                            TAG,
                            "login success: reason=$reason attempt=$attempt " +
                                "cookieLen=${cookie.length}",
                        )
                        // 关页面前先把 CookieManager 落盘，避免会话 cookie 丢失
                        runCatching { CookieManager.getInstance().flush() }
                        // login() 已带清 cookieMap 修法：旧账号服务端 cookie
                        // 不再压过新会话
                        login(cookie)
                        setResult(RESULT_OK)
                        finish()
                        return@launch
                    }
                    Log.d(
                        TAG,
                        "login check retry: reason=$reason attempt=$attempt " +
                            "cookieLen=${cookie.length}",
                    )
                    delay(300)
                }
                Log.w(TAG, "login check gave up after retries: reason=$reason")
            }
        }
    }

    private fun openManualCookieInput() {
        manualCookieLauncher.launch(Intent(this, ManualInputCookiesActivity::class.java))
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (keyCode == KeyEvent.KEYCODE_BACK && webView?.canGoBack() == true) {
            webView?.goBack()
            return true
        }
        return super.onKeyDown(keyCode, event)
    }

    override fun onDestroy() {
        refreshHideJob?.cancel()
        loginCheckJob?.cancel()
        loginProxy?.onAuthSuccessRedirect = null
        // 透明代理是进程级覆盖：不清会继续影响 App 内其他 WebView
        if (transparentMode) {
            runCatching {
                ProxyController.getInstance().clearProxyOverride(
                    ContextCompat.getMainExecutor(this),
                ) {}
            }
            transparentMode = false
        }
        connectProxy?.stop()
        connectProxy = null
        loginProxy?.stop()
        loginProxy = null
        super.onDestroy()
        webView?.removeAllViews()
        webView?.destroy()
    }

    private fun handleLogin(username: String, password: String) {
        isLoggingIn = true
        lifecycleScope.launch {
            NetworkRepo.login(username, password).collect { state ->
                when (state) {
                    PageState.NoMoreData, PageState.Empty -> Unit
                    PageState.Loading -> Unit

                    is PageState.Error -> {
                        isLoggingIn = false
                        state.throwable.printStackTrace()
                        // 密码登录失败埋点
                        HAnalytics.logEvent(
                            FirebaseAnalytics.Event.LOGIN,
                            FirebaseConstants.PARAM_METHOD to "password",
                            FirebaseConstants.PARAM_RESULT to "failure",
                            FirebaseConstants.PARAM_REASON to state.throwable.javaClass.simpleName,
                        )
                        if (state.throwable is IllegalStateException) {
                            GlobalToasts.show(getString(R.string.account_or_password_wrong), level = GlobalToasts.ToastLevel.ERROR)
                        } else {
                            GlobalToasts.show(getString(R.string.login_failed), level = GlobalToasts.ToastLevel.ERROR)
                        }
                    }

                    is PageState.Success -> {
                        // 密码登录成功埋点
                        HAnalytics.logEvent(
                            FirebaseAnalytics.Event.LOGIN,
                            FirebaseConstants.PARAM_METHOD to "password",
                            FirebaseConstants.PARAM_RESULT to "success",
                        )
                        login(state.info)
                        setResult(RESULT_OK)
                        showLoginDialog = false
                        GlobalToasts.show(getString(R.string.login_success), level = GlobalToasts.ToastLevel.SUCCESS)
                        finish()
                    }
                }
            }
        }
    }
}
