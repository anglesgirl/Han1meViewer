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
import com.yenaly.han1meviewer.constant.HANIME_BASE_URL
import com.yenaly.han1meviewer.constant.HanimeConstants.HANIME_HOSTNAME
import com.yenaly.han1meviewer.R
import com.yenaly.han1meviewer.constant.USER_AGENT
import com.yenaly.han1meviewer.base.BaseActivity
import com.yenaly.han1meviewer.logic.NetworkRepo
import com.yenaly.han1meviewer.logic.state.PageState
import com.yenaly.han1meviewer.logic.network.ech.LocalLoginProxy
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
class LoginActivity : BaseActivity() {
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
                    onRefresh = { restartProxyAndLoad() },
                    onShowLoginDialog = { showLoginDialog = true },
                    onOpenManualCookieInput = { openManualCookieInput() },
                    webViewFactory = { createWebView() },
                )
            }
        }
    }

    private var webView: WebView? = null

    /** 登录页本地转发代理（co3 main 架构）：生命周期跟本 Activity。 */
    private var loginProxy: LocalLoginProxy? = null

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

            // co3 main 架构：入口改写，WebView 只访问 http://127.0.0.1:<port>/login，
            // 本地转发服务还原 Host/SNI/Origin/Referer 后经 ECH 转发到真实镜像。
            // 不做 shouldInterceptRequest 拦截、不做表单劫持/代发：表单浏览器原生
            // POST 到本地（body 完整），验证码与提交同出口；第三方（如 hCaptcha）
            // 直连。静态 HTML 绝对地址由转发服务改写，运行时 fetch/XHR/location
            // 由 injectLocalRewrite 注入改写。Cookie 落 127 域，成功后取出来存。

            webViewClient = object : WebViewClient() {
                override fun onPageStarted(view: WebView, url: String?, favicon: android.graphics.Bitmap?) {
                    super.onPageStarted(view, url, favicon)
                    // 尽早注入：运行时 JS 请求改写必须在页面脚本运行前装好（幂等）
                    if (url != null && isLocalPage(url)) {
                        injectLocalRewrite(view)
                    }
                }

                override fun onPageFinished(view: WebView, url: String) {
                    isRefreshing = false
                    if (isLocalPage(url)) {
                        injectLocalRewrite(view)
                        // 登录成功检测：提交过认证表单 + 已离开认证页 + 127 域有 cookie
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
            startProxyAndLoad(this)
        }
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
        loginProxy = proxy
        Log.i(TAG, "load ${proxy.baseUrl}/login -> https://$targetHost/login")
        view.loadUrl("${proxy.baseUrl}/login")
    }

    /** 刷新：代理还在就重载本地登录页，不在就重新起代理。 */
    private fun restartProxyAndLoad() {
        val view = webView ?: return
        val proxy = loginProxy
        if (proxy != null && proxy.port != 0) {
            view.loadUrl("${proxy.baseUrl}/login")
        } else {
            startProxyAndLoad(view)
        }
    }

    /**
     * 运行时 JS 请求改写（照 co3 injectLocalRewrite）：静态 HTML 里的镜像绝对
     * 地址已由转发服务改写成本地地址；这里兜底 fetch/XHR/location.assign/replace
     * 动态生成的请求——它们若仍以镜像 https 地址发出，会被 WebView 原生栈明文
     * 直连（SNI 暴露）。注入后一律改写回本地转发。幂等，不做表单劫持。
     */
    private fun injectLocalRewrite(view: WebView) {
        val proxy = loginProxy ?: return
        if (proxy.port == 0) return
        val replacements = HANIME_HOSTNAME
            .flatMap { listOf("www.$it", it) }
            .sortedByDescending { it.length }
            .joinToString("\n") { host ->
                "                      .replace('https://$host', base)"
            }
        try {
            view.evaluateJavascript(
                """
                (function(){
                  if (window.__hyLocalRewrite) return;
                  window.__hyLocalRewrite = 1;
                  var base = '${proxy.baseUrl}';
                  function rewrite(u){
                    if (typeof u !== 'string') return u;
                    return u
$replacements;
                  }
                  try {
                    var nf = window.fetch;
                    if (nf) window.fetch = function(input, init){
                      return nf(rewrite(input), init);
                    };
                  } catch(e){}
                  try {
                    var origOpen = window.XMLHttpRequest.prototype.open;
                    window.XMLHttpRequest.prototype.open = function(m, u, a){
                      return origOpen.call(this, m, rewrite(u), a !== undefined ? a : true);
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
                })();
                """.trimIndent(), null,
            )
        } catch (_: Exception) {
        }
    }

    /**
     * 登录成功检测（co3 模型适配）：代理见过 POST /login 或 /register（armed）
     * + 页面已离开认证页 + 127 域 CookieManager 里有 cookie。
     * 没提交过表单就跳到首页不误判（匿名 cookie 也在）；密码错/验证码被拒时
     * 服务器跳回 /login，站内错误提示正常显示，不判定。
     */
    private fun checkLoginSuccess(url: String) {
        if (isDestroyed || isFinishing) return
        val proxy = loginProxy ?: return
        if (!proxy.authPostSeen) return
        val path = runCatching { android.net.Uri.parse(url).path }.getOrNull().orEmpty()
        if (path.contains("/login", ignoreCase = true)) return
        if (path.contains("/register", ignoreCase = true)) return
        if (path.contains("/password", ignoreCase = true)) return
        val cookie = runCatching {
            CookieManager.getInstance().getCookie(proxy.baseUrl)
        }.getOrNull().orEmpty()
        if (cookie.isNotEmpty()) {
            Log.d("login_cookie", "login success suspected: $path cookieLen=${cookie.length}")
            // 关页面前先把 CookieManager 落盘，避免会话 cookie 丢失
            runCatching { CookieManager.getInstance().flush() }
            // login() 已带清 cookieMap 修法：旧账号服务端 cookie 不再压过新会话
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
