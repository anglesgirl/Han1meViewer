package com.yenaly.han1meviewer.logic.network.ech

import android.util.Log
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.WebView
import android.widget.Toast
import com.yenaly.han1meviewer.constant.HanimeConstants.HANIME_URL
import com.yenaly.han1meviewer.constant.USER_AGENT
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

/**
 * 登录 POST 的 JS 桥（参考 co3 的 EchWebViewManager.Bridge）。
 *
 * 为什么必须这么做：Android 的 `shouldInterceptRequest` **拿不到 POST body**，
 * 所以登录 POST 只能由原生侧代发；而只有原生侧代发才能走 ECH 引擎。
 *
 * 流程：
 * 1. 注入的 JS 劫持登录表单 submit，提取字段后调 `postLogin(action, body)`
 * 2. 原生在后台线程经 ECH 发送 POST（不跟随重定向）
 * 3. Set-Cookie 写回 CookieManager（真实域名）
 * 4. 成功时直接回调 LoginResultCallback.onLoginSuccess（免去等 WebView 加载跳转页的几秒）；
 *    失败时 UI 线程 `webView.loadUrl()` 回到登录页
 */
class EchWebBridge(
    private val webView: WebView,
    private val callback: LoginResultCallback? = null,
) {

    /** 登录结果回调：POST 成功时直接回传会话 cookie，无需等页面加载 */
    interface LoginResultCallback {
        fun onLoginSuccess(cookie: String)
    }

    private val TAG = "EchWebBridge"

    /**
     * JS 注入的登录表单劫持脚本（幂等：window.__hyLoginHijack）。
     * 只劫持 action 含 /login 的表单提交。
     */
    fun injectLoginHijackScript(): String = """
        (function(){
          if (window.__hyLoginHijack) return;
          window.__hyLoginHijack = 1;
          document.addEventListener('submit', function(e){
            var f = e.target;
            if (!f || !f.getAttribute) return;
            var action = f.getAttribute('action') || f.action || '';
            if (action.indexOf('/login') < 0) return;
            e.preventDefault();
            e.stopPropagation();
            var parts = [];
            var els = f.elements || [];
            for (var i = 0; i < els.length; i++) {
              var el = els[i];
              if (!el || !el.name || el.disabled) continue;
              if ((el.type === 'checkbox' || el.type === 'radio') && !el.checked) continue;
              parts.push(encodeURIComponent(el.name) + '=' + encodeURIComponent(el.value === undefined || el.value === null ? '' : el.value));
            }
            var body = parts.join('&');
            try {
              HyBridge.postLogin(action, body);
            } catch (err) {}
          }, true);
        })();
    """.trimIndent()

    @JavascriptInterface
    fun postLogin(url: String, body: String) {
        // action 可能是相对路径，转绝对
        val absoluteUrl = if (url.startsWith("http")) url
        else {
            val base = HANIME_URL.firstOrNull { isTargetUrl(it) }
                ?: "https://hanime1.me/"
            base.trimEnd('/') + "/" + url.trimStart('/')
        }
        val requestHost = runCatching { java.net.URI(absoluteUrl).host }.getOrNull() ?: "unknown"
        Log.i(TAG, "postLogin host=$requestHost bodyLen=${body.length} " +
            "hasToken=${body.contains("_token")}")
        Thread {
            try {
                doPostLogin(absoluteUrl, body)
            } catch (e: Exception) {
                val required = requestHost != "unknown" && ConscryptEch.isEchRequired(requestHost)
                Log.e(TAG, "postLogin failed for host=$requestHost (${e.javaClass.simpleName})")
                webView.post {
                    if (required) {
                        Toast.makeText(webView.context, "ECH 连接失败，已阻止普通 TLS 回退。", Toast.LENGTH_LONG).show()
                    } else {
                        runCatching { webView.loadUrl(absoluteUrl) }
                    }
                }
            }
        }.start()
    }

    private fun isTargetUrl(url: String): Boolean =
        HANIME_URL.any { url.startsWith(it) }

    private fun doPostLogin(absoluteUrl: String, body: String) {
        val cm = CookieManager.getInstance()
        val cookie = runCatching { cm.getCookie(absoluteUrl) }.getOrNull().orEmpty()
        val host = runCatching { java.net.URI(absoluteUrl).host }.getOrNull()

        // 照抄浏览器的请求头（参考 co3 的 HAR 1:1 对齐）
        val builder = Request.Builder().url(absoluteUrl)
            .header("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
            .header("Accept-Language", "zh-CN,zh;q=0.9,en;q=0.8")
            .header("Content-Type", "application/x-www-form-urlencoded")
            .header("Origin", absoluteUrl.substringBefore("/", "https:").let {
                // 取 scheme+host，如 https://hanime1.me
                Regex("^(https?://[^/]+)").find(absoluteUrl)?.groupValues?.get(1) ?: it
            })
            .header("Referer", absoluteUrl)
            .header("User-Agent", USER_AGENT)
            .header("Upgrade-Insecure-Requests", "1")
            .header("Sec-Fetch-Dest", "document")
            .header("Sec-Fetch-Mode", "navigate")
            .header("Sec-Fetch-Site", "same-origin")
            .header("Sec-Fetch-User", "?1")
        if (cookie.isNotEmpty()) builder.header("Cookie", cookie)

        val reqBody = body.toRequestBody("application/x-www-form-urlencoded".toMediaTypeOrNull())
        val request = builder.post(reqBody).build()

        // 先尝试 ECH；仅未被判定为 ECH-required 的 host 才能用普通、仍校验证书的 TLS 重试。
        val resp = try {
            Log.d(TAG, "postLogin trying ECH: host=${host ?: "unknown"}")
            EchHttp.loginClient.newCall(request).execute()
        } catch (e: Exception) {
            val mustUseEch = host?.let { ConscryptEch.isEchRequired(it) } ?: false
            if (mustUseEch) {
                Log.w(TAG, "postLogin ECH failed for required host=${host ?: "unknown"}; fail-closed (${e.javaClass.simpleName})")
                throw e
            }
            Log.w(TAG, "postLogin ECH failed for host=${host ?: "unknown"}; retrying verified TLS (${e.javaClass.simpleName})")
            // 回退：普通 OkHttpClient（无 ECH，但走 DoH 且保留系统证书/hostname 校验）
            val fallbackClient = okhttp3.OkHttpClient.Builder()
                .dns(EchDns())
                .cookieJar(okhttp3.CookieJar.NO_COOKIES)
                .followRedirects(false)
                .connectTimeout(15, java.util.concurrent.TimeUnit.SECONDS)
                .readTimeout(30, java.util.concurrent.TimeUnit.SECONDS)
                .build()
            // 仅记录本次请求使用了普通 TLS fallback；不抑制后续按 hostname 的 ECH lookup。
            if (host != null) {
                ConscryptEch.markEchUnavailable(host)
            }
            fallbackClient.newCall(request).execute()
        }

        var code = -1
        var location: String? = null
        var hasLoginCookie = false
        resp.use {
            code = it.code
            Log.i(TAG, "postLogin <- ${it.code} host=${host ?: "unknown"}")
            it.headers("Set-Cookie").forEach { raw ->
                var fixed = raw
                fixed = fixed.replace(Regex("(?i);\\s*Domain=[^;]+"), "")
                fixed = fixed.replace(Regex("(?i);\\s*Secure(?=;|$)"), "")
                fixed = fixed.replace(Regex("(?i);\\s*SameSite=[^;]+"), "; SameSite=Lax")
                runCatching { cm.setCookie(absoluteUrl, fixed) }
                // hanime1 的登录 cookie 名未知，按"非 session 的新 cookie"宽松判定；
                // 具体成功判定交给 onPageFinished 的 URL+cookie 检查
                if (!raw.contains("XSRF", ignoreCase = true)) hasLoginCookie = true
            }
            runCatching { cm.flush() }
            location = it.header("Location")?.trim()?.ifEmpty { null }
        }

        // 双保险：从 CookieManager 复核
        val finalCookie = runCatching { cm.getCookie(absoluteUrl) }.getOrNull().orEmpty()
        val locationHost = location?.let { runCatching { android.net.Uri.parse(it).host }.getOrNull() }
        val safeLocationHost = locationHost ?: host ?: "unknown"
        Log.i(TAG, "postLogin done: locationHost=$safeLocationHost cookieLen=${finalCookie.length}")

        webView.post {
            try {
                val target = when {
                    location != null && location!!.startsWith("http") -> location!!
                    location != null -> {
                        val base = Regex("^(https?://[^/]+)").find(absoluteUrl)?.groupValues?.get(1)
                            ?: "https://hanime1.me"
                        base + location!!
                    }
                    else -> absoluteUrl
                }
                // 登录成功判定：服务器给了跳离登录页的 Location，且 CookieManager 里有会话。
                // 注意：登录失败（密码错）时服务器也会 302 回 /login 并刷新匿名 session，
                // 所以不能单靠 hasLoginCookie 判定，必须以 Location 是否离开登录页为准。
                val loginOk = location != null &&
                    !location!!.contains("/login", ignoreCase = true) &&
                    finalCookie.isNotEmpty()
                if (loginOk && callback != null) {
                    // 成功：直接回调，不 loadUrl，省掉等 ECH 加载跳转页的几秒
                    Log.i(TAG, "login success -> callback (skip loadUrl): locationHost=$safeLocationHost")
                    callback.onLoginSuccess(finalCookie)
                } else {
                    // 失败或无回调：给用户明确提示 + 保留诊断信息（方便反馈截图定位），
                    // 然后加载目标页（跳回登录页时拿到新验证码）。
                    // 注意诊断里的 loginCk 只是"有非 XSRF 的 Set-Cookie"（匿名 session
                    // 刷新也满足）、token 只是请求带了 CSRF _token，都不是登录成功信号；
                    // 服务器 302 跳回 /login 即明确拒绝（密码错、验证码校验失败等，
                    // 挂 VPN 时验证码常因出口 IP 不一致被拒）。
                    val rejected = location != null &&
                        location!!.contains("/login", ignoreCase = true)
                    // 诊断行带上 Location 路径：只打 host 时相对路径 /login 会兜底
                    // 打印请求域名，看着像跳回首页，其实是被拒绝跳回登录页。
                    val locationPath = location?.let {
                        runCatching { android.net.Uri.parse(it).path }.getOrNull()
                    }
                    val diag = "POST $code → $safeLocationHost${locationPath ?: ""} " +
                        "cookie:${finalCookie.length} loginCk:$hasLoginCookie " +
                        "token:${body.contains("_token")}"
                    Log.i(TAG, "login not ok: code=$code rejected=$rejected")
                    val msg = if (rejected) {
                        "登录被服务器拒绝（跳回登录页）。请检查密码与验证码；" +
                            "如挂 VPN，请关掉 VPN 再试。\n$diag"
                    } else {
                        "登录未成功。\n$diag"
                    }
                    Toast.makeText(webView.context, msg, Toast.LENGTH_LONG).show()
                    // 重新 loadUrl 真实页面 → 子请求由 HyWebViewHelper 走 ECH，CookieManager 会话生效
                    webView.loadUrl(target)
                }
            } catch (e: Exception) {
                Log.e(TAG, "postLogin loadUrl failed (${e.javaClass.simpleName})")
            }
        }
    }
}
