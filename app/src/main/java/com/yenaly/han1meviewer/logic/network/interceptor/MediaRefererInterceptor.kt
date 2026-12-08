package com.yenaly.han1meviewer.logic.network.interceptor

import com.yenaly.han1meviewer.constant.HANIME_BASE_URL
import com.yenaly.han1meviewer.logic.network.ech.CdnHostRewriter
import okhttp3.Interceptor
import okhttp3.Response

/**
 * 为影片等媒体请求补上 `Referer`（当前站点首页）。
 *
 * 部分镜像站的影片 CDN 校验 Referer 防盗链，缺失时返回占位影片的 HLS 清单而非真正的 MP4
 * （详见 [com.yenaly.han1meviewer.constant.HANIME_MEDIA_HEADERS]）。
 * 每次请求时读取 [HANIME_BASE_URL]，站点切换后立即生效，无需重建客户端。
 *
 * fork 例外：CDN77 备用域名做 Referer 白名单校验，带非白名单来源的 Referer
 * 直接 403，不带则按直接访问放行（实测）。这类 host 不补 Referer，
 * 播放器那路经 MediaRequest.headers 带上的由 [CdnHostRewriter] 剥掉。
 */
object MediaRefererInterceptor : Interceptor {
    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        if (CdnHostRewriter.isImageCdnHost(request.url.host)) {
            return chain.proceed(request)
        }
        val newRequest = request.newBuilder()
            .header("Referer", HANIME_BASE_URL)
            .build()
        return chain.proceed(newRequest)
    }
}
