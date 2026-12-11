package com.yenaly.han1meviewer.ui.activity

import android.annotation.SuppressLint
import android.content.Intent
import android.os.Bundle
import android.util.Log
import android.view.KeyEvent
import android.webkit.CookieManager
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
import com.google.firebase.analytics.FirebaseAnalytics
import com.yenaly.han1meviewer.constant.FirebaseConstants
import com.yenaly.han1meviewer.constant.HANIME_LOGIN_URL
import com.yenaly.han1meviewer.constant.HanimeConstants.HANIME_URL
import com.yenaly.han1meviewer.R
import com.yenaly.han1meviewer.constant.USER_AGENT
import com.yenaly.han1meviewer.base.BaseActivity
import com.yenaly.han1meviewer.logic.NetworkRepo
import com.yenaly.han1meviewer.logic.state.PageState
import com.yenaly.han1meviewer.logic.network.ech.EchWebBridge
import com.yenaly.han1meviewer.logic.network.ech.HyWebViewHelper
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

private const val TAG = "LoginActivity"

@AndroidEntryPoint
class LoginActivity : BaseActivity(), EchWebBridge.LoginResultCallback {
    private lateinit var manualCookieLauncher: ActivityResultLauncher<Intent>
    private var isRefreshing by mutableStateOf(true)
    private var showLoginDialog by mutableStateOf(false)
    private var isLoggingIn by mutableStateOf(false)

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
                    onRefresh = { webView?.loadUrl(HANIME_LOGIN_URL) },
                    onShowLoginDialog = { showLoginDialog = true },
                    onOpenManualCookieInput = { openManualCookieInput() },
                    webViewFactory = { createWebView() },
                )
            }
        }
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

            // co3 架构：WebView 直接加载真实 URL，GET 由 HyWebViewHelper 在进程内
            // 经 ECH 拦截，POST 由 JS 桥（EchWebBridge）接管代发。Cookie 全在
            // CookieManager（真实域名），无需改写。

            val bridge = EchWebBridge(this, this@LoginActivity)
            addJavascriptInterface(bridge, "HyBridge")

            webViewClient = object : WebViewClient() {
                override fun shouldInterceptRequest(
                    view: WebView,
                    request: WebResourceRequest,
                ): android.webkit.WebResourceResponse? {
                    return HyWebViewHelper.intercept(request)
                        ?: super.shouldInterceptRequest(view, request)
                }

                override fun onPageStarted(view: WebView, url: String?, favicon: android.graphics.Bitmap?) {
                    super.onPageStarted(view, url, favicon)
                    if (url != null && HyWebViewHelper.isTargetHost(android.net.Uri.parse(url).host)) {
                        view.evaluateJavascript(bridge.injectLoginHijackScript(), null)
                    }
                }

                override fun onPageFinished(view: WebView, url: String) {
                    isRefreshing = false
                    if (HyWebViewHelper.isTargetHost(android.net.Uri.parse(url).host)) {
                        // 表单可能被页面脚本重建，再注入一次（脚本内幂等）
                        view.evaluateJavascript(bridge.injectLoginHijackScript(), null)
                        // 登录成功检测：已离开登录页，且 CookieManager 里有登录态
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
            loadUrl(HANIME_LOGIN_URL)
        }
    }

    /**
     * EchWebBridge 登录成功回调（UI 线程，由 webView.post 触发）。
     * POST 成功后直接拿会话 cookie 收工，无需等 WebView 经 ECH 加载跳转页，
     * 省掉几秒等待。checkLoginSuccess 保留作兜底。
     */
    override fun onLoginSuccess(cookie: String) {
        Log.d("login_cookie", "bridge onLoginSuccess: cookieLen=${cookie.length}")
        if (isDestroyed || isFinishing) return
        login(cookie)
        setResult(RESULT_OK)
        finish()
    }

    /**
     * 登录成功检测：URL 已离开登录页，且 CookieManager 里有非匿名会话 cookie。
     * 参考 co3 的 login_page_check：只认真实登录 cookie。
     */
    private fun checkLoginSuccess(url: String) {
        // 与桥回调 onLoginSuccess 两条路谁先到谁生效，避免重复 login/finish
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

    override fun onDestroy() {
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
