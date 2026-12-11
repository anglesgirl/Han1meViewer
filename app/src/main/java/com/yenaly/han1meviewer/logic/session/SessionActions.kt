package com.yenaly.han1meviewer.logic.session

import android.webkit.CookieManager
import com.yenaly.han1meviewer.logic.network.HCookieJar
import com.yenaly.han1meviewer.logic.prefs.AppDataStore

fun login(cookies: String) {
    // 新登录使旧账号的服务端 cookie 失效：不清的话，loadForRequest 里
    // cookieMap 的同名 session cookie 优先级高于新存的 loginCookie，
    // 没登出直接注册/换账号时请求仍会带旧账号的会话。
    HCookieJar.cookieMap.clear()
    AppDataStore.session.login(cookies)
}

fun login(cookies: List<String>) {
    login(cookies.joinToString(";") {
        it.substringBefore(';')
    })
}

fun logout() {
    AppDataStore.session.logout()
    clearWebCookies()
}

/** 同 [logout]，但等登录态落盘后再返回；用于写完立刻重启进程的路径。 */
suspend fun logoutAndPersist() {
    AppDataStore.session.logoutAndPersist()
    clearWebCookies()
}

private fun clearWebCookies() {
    HCookieJar.cookieMap.clear()
    CookieManager.getInstance().apply {
        removeAllCookies(null)
        flush()
    }
}