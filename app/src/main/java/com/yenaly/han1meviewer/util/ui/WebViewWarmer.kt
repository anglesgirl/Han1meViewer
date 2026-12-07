package com.yenaly.han1meviewer.util.ui

import android.content.Context
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.webkit.WebView
import java.util.concurrent.atomic.AtomicBoolean

/**
 * WebView 预热（2026-12-08，修 Firebase ANR）。
 *
 * 根因：进程里第一次 `new WebView()` 要加载 WebView provider（native 库），
 * 低端机上主线程能卡几秒 → CloudflareActivity 建 WebView 时 ANR
 * （Firebase 2026-12-06 日报：18 起 / 13 人，版本 1.5.5，标快速上升；
 * 登录页那个 WebView 是同样写法）。provider 一个进程只加载一次，
 * 所以 App 启动后在后台线程先建一个 WebView 再销毁，之后主线程建
 * WebView 就快了。
 *
 * 线程：创建与销毁都在同一条后台线程（HandlerThread，自带 Looper），
 * 主线程全程不阻塞。个别设备不允许后台建 WebView 时只记日志、不崩，
 * 退化回原来的行为（第一次建 WebView 时再加载 provider）。
 */
object WebViewWarmer {

    private const val TAG = "WebViewWarmer"

    private val warmed = AtomicBoolean(false)

    /** App 启动时调一次（主进程）；重复调用直接返回。 */
    fun warmUp(context: Context) {
        if (!warmed.compareAndSet(false, true)) return
        try {
            val thread = HandlerThread("webview-warmup").apply { start() }
            Handler(thread.looper).post {
                try {
                    WebView(context.applicationContext).destroy()
                    Log.i(TAG, "WebView provider warmed up")
                } catch (e: Exception) {
                    Log.w(TAG, "WebView warm-up failed: ${e.message}")
                } finally {
                    thread.quitSafely()
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "WebView warm-up failed to start: ${e.message}")
        }
    }
}
