package com.yenaly.han1meviewer.ui.activity

import android.annotation.SuppressLint
import android.content.Intent
import android.net.http.SslError
import android.os.Bundle
import android.util.Log
import android.view.KeyEvent
import android.webkit.CookieManager
import android.webkit.SslErrorHandler
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.compose.setContent
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.lifecycleScope
import androidx.webkit.ProxyConfig
import androidx.webkit.ProxyController
import androidx.webkit.WebViewFeature
import com.google.firebase.analytics.FirebaseAnalytics
import com.yenaly.han1meviewer.constant.FirebaseConstants
import com.yenaly.han1meviewer.constant.HANIME_LOGIN_URL
import com.yenaly.han1meviewer.constant.HanimeConstants.HANIME_URL
import com.yenaly.han1meviewer.R
import com.yenaly.han1meviewer.constant.USER_AGENT
import com.yenaly.han1meviewer.base.BaseActivity
import com.yenaly.han1meviewer.logic.NetworkRepo
import com.yenaly.han1meviewer.logic.state.PageState
import com.yenaly.han1meviewer.logic.network.ech.HyWebViewHelper
import com.yenaly.han1meviewer.logic.network.ech.LoginProxyServer
import com.yenaly.han1meviewer.logic.session.login
import com.yenaly.han1meviewer.ui.account.screen.login.LoginDialog
import com.yenaly.han1meviewer.ui.account.screen.login.LoginScreen
import com.yenaly.han1meviewer.ui.component.feedback.GlobalToasts
import com.yenaly.han1meviewer.ui.theme.HanimeTheme
import com.yenaly.han1meviewer.util.analytics.HAnalytics
import com.yenaly.han1meviewer.util.net.CookieString
import com.yenaly.han1meviewer.util.net.toLogString
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.launch
import java.util.concurrent.Executor

private const val TAG = "LoginActivity"

@AndroidEntryPoint
class LoginActivity : BaseActivity() {
    private lateinit var manualCookieLauncher: ActivityResultLauncher<Intent>
    private var isRefreshing by mutableStateOf(true)
    private var showLoginDialog by mutableStateOf(false)
    private var isLoggingIn by mutableStateOf(false)

    /**
     * 登录 B 方案：本地代理 + ProxyController。
     * proxyMode=true 表示 override 已生效，WebView 全部流量经 127.0.0.1 代理
     * 转发（代理走 ECH 连真站），shouldInterceptRequest 不再拦截；
     * proxyReady=false 期间不 loadUrl，避免首个请求绕过代理直连。
     * 代理不可用时回落旧路径（HyWebViewHelper 拦截 GET + 表单原生提交），
     * 并给用户可见提示，不静默失败。
     */
    private var proxyServer: LoginProxyServer? = null
    private var proxyMode = false
    private var proxyReady = false
    private var pendingLoad = false

    /** 已调用 setProxyOverride（回调未必回来）；onDestroy 据此决定要不要清。 */
    @Volatile
    private var proxyOverrideRequested = false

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
                    onRefresh = { refreshLoginPage() },
                    onShowLoginDialog = { showLoginDialog = true },
                    onOpenManualCookieInput = { openManualCookieInput() },
                    webViewFactory = { createWebView() },
                )
            }
        }
        // setContent 之后再启动代理：回落提示 toast 需要 UI 已存在；
        // WebView 先建好也无妨，pendingLoad 等 override 生效后才加载。
        setupLoginProxy()
    }

    private var webView: WebView? = null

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

            // 登录 B 方案：WebView 加载真实 URL，全部流量经 ProxyController
            // 指到 127.0.0.1 本地代理（LoginProxyServer），代理终止 TLS 后走
            // ECH 连真站；表单由浏览器自己提交，hCaptcha 与提交同一出口，
            // cookie 全在 CookieManager（真实域名）。登录成功靠 onPageFinished
            // 的 checkLoginSuccess 判定。代理不可用时回落 HyWebViewHelper
            // 拦截 GET（见 setupLoginProxy）。

            webViewClient = object : WebViewClient() {
                override fun shouldInterceptRequest(
                    view: WebView,
                    request: WebResourceRequest,
                ): android.webkit.WebResourceResponse? {
                    // 代理模式下全部流量走本地代理，不拦截，出口一致；
                    // 回落模式才用 HyWebViewHelper 拦截 GET。
                    if (proxyMode) return null
                    return HyWebViewHelper.intercept(request)
                        ?: super.shouldInterceptRequest(view, request)
                }

                override fun onReceivedSslError(
                    view: WebView?,
                    handler: SslErrorHandler?,
                    error: SslError?,
                ) {
                    // 仅登录页、仅代理模式放行：TLS 终止在本机代理，证书错误
                    // 必然是代理的自签证书。其他 WebView/回落模式一律不放行。
                    if (proxyMode) {
                        handler?.proceed()
                    } else {
                        handler?.cancel()
                    }
                }

                override fun onPageFinished(view: WebView, url: String) {
                    isRefreshing = false
                    if (HyWebViewHelper.isTargetHost(android.net.Uri.parse(url).host)) {
                        // 登录成功检测：已离开认证页，且 CookieManager 里有登录态
                        checkLoginSuccess(url)
                    }
                }

                override fun shouldOverrideUrlLoading(
                    view: WebView,
                    request: WebResourceRequest,
                ): Boolean {
                    return false
                }

                override fun onReceivedError(
                    view: WebView?,
                    request: WebResourceRequest?,
                    error: WebResourceError?,
                ) {
                    if (request?.isForMainFrame == true && !isDestroyed && !isFinishing) {
                        // 登录页加载失败，回退到密码登录弹窗
                        HAnalytics.logEvent(
                            FirebaseAnalytics.Event.LOGIN,
                            FirebaseConstants.PARAM_METHOD to "webview_cookie",
                            FirebaseConstants.PARAM_RESULT to "failure",
                            FirebaseConstants.PARAM_REASON to "webview_load_error",
                        )
                        isRefreshing = false
                        showLoginDialog = true
                    }
                }
            }
            // 等代理 override 生效（或回落决定）后再加载，避免首个请求绕过代理
            if (proxyReady) {
                loadUrl(HANIME_LOGIN_URL)
            } else {
                pendingLoad = true
            }
        }
    }

    private fun refreshLoginPage() {
        if (proxyReady) {
            isRefreshing = true
            webView?.loadUrl(HANIME_LOGIN_URL)
        } else {
            pendingLoad = true
        }
    }

    private fun maybeLoadLoginPage() {
        if (pendingLoad && proxyReady) {
            pendingLoad = false
            webView?.loadUrl(HANIME_LOGIN_URL)
        }
    }

    /**
     * 启动本地代理并设置 ProxyController override（进程级设置，onDestroy 清除）。
     * 不支持 PROXY_OVERRIDE 或代理启动失败时：明确提示 + 回落旧拦截路径。
     */
    private fun setupLoginProxy() {
        if (!WebViewFeature.isFeatureSupported(WebViewFeature.PROXY_OVERRIDE)) {
            Log.w(TAG, "PROXY_OVERRIDE not supported, fallback to intercept mode")
            fallbackToInterceptMode("当前 WebView 不支持代理，登录改走直连，验证码可能被拒")
            return
        }
        Thread {
            val server = LoginProxyServer()
            val port = runCatching { server.start() }.getOrElse { e ->
                Log.e(TAG, "login proxy start failed: ${e.javaClass.simpleName} ${e.message}")
                runOnUiThread {
                    fallbackToInterceptMode("本地代理启动失败，登录改走直连，验证码可能被拒")
                }
                return@Thread
            }
            if (isDestroyed) {
                // 页面已退出：别再设 override（进程级设置会毒化其他 WebView）
                server.stop()
                return@Thread
            }
            proxyServer = server
            val config = ProxyConfig.Builder()
                .addProxyRule("127.0.0.1:$port")
                // 本机地址不进代理，避免页面引用 localhost 时回环
                .addBypassRule("localhost")
                .addBypassRule("127.0.0.1")
                .build()
            val mainExecutor = Executor { r -> runOnUiThread(r) }
            proxyOverrideRequested = true
            ProxyController.getInstance().setProxyOverride(config, mainExecutor) {
                if (isDestroyed) {
                    // override 已生效但页面没了，立刻清掉
                    clearProxyOverride()
                    return@setProxyOverride
                }
                proxyMode = true
                proxyReady = true
                Log.i(TAG, "proxy override applied, port=$port")
                maybeLoadLoginPage()
            }
        }.apply { name = "login-proxy-setup"; isDaemon = true }.start()
    }

    private fun fallbackToInterceptMode(message: String) {
        proxyMode = false
        proxyReady = true
        GlobalToasts.show(message, level = GlobalToasts.ToastLevel.ERROR)
        maybeLoadLoginPage()
    }

    /**
     * 登录成功检测：URL 已离开认证页，且 CookieManager 里有会话 cookie。
     * 表单由 WebView 原生提交，成功时服务器 302 到站内页，onPageFinished
     * 触发本判定；密码错/验证码被拒时跳回 /login，不判定。
     */
    private fun checkLoginSuccess(url: String) {
        if (isDestroyed || isFinishing) return
        // 注册页/忘记密码页同样不是登录成功：打开时 CookieManager 里已有匿名
        // session cookie，只排除 /login 会把它们误判成登录成功并关页面。
        if (url.contains("/login", ignoreCase = true)) return
        if (url.contains("/register", ignoreCase = true)) return
        if (url.contains("/password", ignoreCase = true)) return
        val cookie = runCatching {
            val base = HANIME_URL.firstOrNull { url.startsWith(it) } ?: return
            CookieManager.getInstance().getCookie(base)
        }.getOrNull().orEmpty()
        // hanime1 登录成功后会有持久会话 cookie；XSRF-TOKEN 匿名也有，不能单凭它判定。
        // 这里用"离开登录页 + 有 cookie"做宽松判定，具体以服务端为准。
        if (cookie.isNotEmpty() && HANIME_URL.any { url.startsWith(it) }) {
            Log.d("login_cookie", "login success suspected: $url cookieLen=${cookie.length}")
            // 关页面前先把 CookieManager 落盘，避免会话 cookie 丢失
            runCatching { CookieManager.getInstance().flush() }
            // 保守起见：只在明确跳到站内非登录页时认登录，避免误触
            login(cookie)
            setResult(RESULT_OK)
            finish()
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

    private fun clearProxyOverride() {
        if (!WebViewFeature.isFeatureSupported(WebViewFeature.PROXY_OVERRIDE)) return
        val mainExecutor = Executor { r -> runOnUiThread(r) }
        runCatching {
            ProxyController.getInstance().clearProxyOverride(mainExecutor) {
                Log.i(TAG, "proxy override cleared")
            }
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        // ProxyController 是进程级设置，离开登录页必须清除，别影响其他 WebView。
        // 只要调用过 setProxyOverride 就清（回调可能还没回来，override 已生效）。
        if (proxyOverrideRequested) clearProxyOverride()
        proxyMode = false
        proxyServer?.stop()
        proxyServer = null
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
