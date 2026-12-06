package com.yenaly.han1meviewer.logic.network.interceptor

import android.os.SystemClock
import android.util.Log
import com.yenaly.han1meviewer.logic.network.ech.DiagLog
import okhttp3.Interceptor
import okhttp3.Response
import java.net.URLDecoder
import java.nio.charset.StandardCharsets

class UrlLoggingInterceptor : Interceptor {
    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        val url = request.url.toString()
        val decodedUrl = URLDecoder.decode(url, StandardCharsets.UTF_8.name())
        Log.i("NetworkRequest",decodedUrl)
        // 诊断日志：方法 + host + path（不带 query，见 DiagLog.sanitize）+ 状态码 + 耗时。
        val start = SystemClock.elapsedRealtime()
        return try {
            val response = chain.proceed(request)
            DiagLog.log("http", "${request.method} ${DiagLog.sanitize(url)} -> ${response.code} ${SystemClock.elapsedRealtime() - start}ms")
            response
        } catch (e: Exception) {
            DiagLog.log("http", "${request.method} ${DiagLog.sanitize(url)} -> FAIL ${e.javaClass.simpleName} ${SystemClock.elapsedRealtime() - start}ms")
            throw e
        }
    }
}
