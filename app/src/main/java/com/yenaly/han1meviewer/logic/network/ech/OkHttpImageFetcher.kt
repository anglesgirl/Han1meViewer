package com.yenaly.han1meviewer.logic.network.ech

import android.content.Context
import android.os.SystemClock
import coil3.ImageLoader
import coil3.decode.DataSource
import coil3.decode.ImageSource
import coil3.fetch.FetchResult
import coil3.fetch.Fetcher
import coil3.fetch.SourceFetchResult
import coil3.request.Options
import com.yenaly.han1meviewer.constant.USER_AGENT
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okio.Buffer
import java.io.IOException

/**
 * 图片走 OkHttp/H2 直取（2026-12-06，用户令移除全部 H3）。
 *
 * 之前优先 kathttp3（H3/QUIC），但 H3 在用户网络上握手成功、传数据
 * 30 秒读超时，同一节点 H2 却正常——QUIC/UDP 那条路扛不住持续传数据。
 * 现在图片与视频一致，全走 OkHttp/H2（HDns + CdnHostRewriter），不再试 H3。
 *
 * DNS：OkHttp 客户端走 HDns（媒体 CDN 用阿里云解析选出的最快 IP，
 * 其他 host 走用户 DoH）；host 改写与视频同一张表。
 */
class OkHttpImageFetcher(
    private val url: HttpUrl,
    private val options: Options,
    private val okHttpClient: OkHttpClient,
) : Fetcher {

    override suspend fun fetch(): FetchResult {
        val rewritten = rewriteHost(url)
        val target = rewritten.toString()
        val t0 = SystemClock.elapsedRealtime()
        try {
            val result = fetchViaOkHttp(target)
            DiagLog.log("image", "okhttp ok ${SystemClock.elapsedRealtime() - t0}ms ${DiagLog.sanitize(target)}")
            return result
        } catch (e: Exception) {
            DiagLog.log("image", "okhttp FAIL ${e.javaClass.simpleName} ${SystemClock.elapsedRealtime() - t0}ms ${DiagLog.sanitize(target)}")
            throw e
        }
    }

    /** vdownload.hembed.com → 1497203185.rsc.cdn77.org（与 CdnHostRewriter 同一张表）。 */
    private fun rewriteHost(url: HttpUrl): HttpUrl {
        val alt = CdnHostRewriter.ALTERNATE_HOSTS[url.host.lowercase()] ?: return url
        return url.newBuilder().host(alt).build()
    }

    private fun fetchViaOkHttp(url: String): FetchResult {
        // 与视频一致，带浏览器 UA（2026-12-06 图片修法：CDN 按 UA 做指纹识别，
        // 图片与视频统一用浏览器 UA，OkHttp 默认 UA 曾被区别对待）。
        val request = Request.Builder().url(url).header("User-Agent", USER_AGENT).build()
        okHttpClient.newCall(request).execute().use { response ->
            if (!response.isSuccessful) throw IOException("OkHttp HTTP ${response.code} for $url")
            val responseBody = response.body ?: throw IOException("Empty body for $url")
            val mimeType = responseBody.contentType()?.toString()?.substringBefore(';')?.trim()
            val body = Buffer()
            body.writeAll(responseBody.source())
            return SourceFetchResult(
                source = ImageSource(source = body, fileSystem = options.fileSystem),
                mimeType = mimeType,
                dataSource = DataSource.NETWORK,
            )
        }
    }

    class Factory(
        private val okHttpClient: OkHttpClient,
    ) : Fetcher.Factory<HttpUrl> {
        override fun create(data: HttpUrl, options: Options, imageLoader: ImageLoader): Fetcher {
            return OkHttpImageFetcher(data, options, okHttpClient)
        }
    }
}
