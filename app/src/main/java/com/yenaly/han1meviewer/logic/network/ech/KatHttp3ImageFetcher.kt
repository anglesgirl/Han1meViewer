package com.yenaly.han1meviewer.logic.network.ech

import android.content.Context
import android.util.Log
import coil3.ImageLoader
import coil3.decode.DataSource
import coil3.decode.ImageSource
import coil3.fetch.FetchResult
import coil3.fetch.Fetcher
import coil3.fetch.SourceFetchResult
import coil3.request.Options
import com.yenaly.han1meviewer.constant.USER_AGENT
import com.yenaly.han1meviewer.logic.prefs.Preferences
import dev.kathttp3.KatHttp3Header
import dev.kathttp3.KatHttp3Request
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okio.Buffer
import java.io.IOException

/**
 * 图片走 kathttp3（优先 HTTP/3），失败回落 OkHttp。结构与旧 CronetImageFetcher 相同，
 * 只是把 Cronet 换成 kathttp3；Conscrypt/主站 ECH 不动。
 *
 * 为什么优先 H3：CDN77 已支持 HTTP/3（2026-11-28 用户实测，移动大部分节点 200 直放），
 * H3（UDP/QUIC）是用户网络下最稳的路。
 *
 * DNS：kathttp3 的 resolver 见 [KatHttp3MediaClient]——媒体 CDN host 走 HDns
 * （选区节点 IP 优先），其他 host 走用户 DoH（取 HTTPS 记录的 ech= 做 ECH）。
 *
 * 失败不静默降级到"没图"：kathttp3 一失败就回落 OkHttp（HDns + CdnHostRewriter），
 * OkHttp 再失败才如实报错。
 */
class KatHttp3ImageFetcher(
    private val url: HttpUrl,
    private val options: Options,
    private val context: Context,
    private val okHttpClient: OkHttpClient,
) : Fetcher {

    override suspend fun fetch(): FetchResult {
        val rewritten = rewriteHost(url)
        val target = rewritten.toString()
        // 与视频一致，尊重 useCronet 开关：关了就直接走 OkHttp/H2，不再先试 kathttp3。
        // 否则用户关掉 H3 后视频走 H2 能播，图片却还先试 H3（UDP/QUIC），
        // 在新加坡节点这类 UDP 不通的网络上 kathttp3 挂起 30 秒才回落，封面一直转圈。
        if (Preferences.useCronet) {
            try {
                return fetchViaKatHttp3(target)
            } catch (e: Exception) {
                Log.i(TAG, "KatHttp3 image fetch failed, fallback to OkHttp: $target (${e.message})")
            }
        }
        return fetchViaOkHttp(target)
    }

    /** vdownload.hembed.com → 1497203185.rsc.cdn77.org（与 CdnHostRewriter 同一张表）。 */
    private fun rewriteHost(url: HttpUrl): HttpUrl {
        val alt = CdnHostRewriter.ALTERNATE_HOSTS[url.host.lowercase()] ?: return url
        return url.newBuilder().host(alt).build()
    }

    private suspend fun fetchViaKatHttp3(url: String): FetchResult {
        val client = KatHttp3MediaClient.getOrNull(context)
            ?: throw IOException("KatHttp3 unavailable")
        val response = client.execute(
            KatHttp3Request(
                "GET",
                url,
                headers = listOf(KatHttp3Header("User-Agent", USER_AGENT))
            )
        )
        if (response.status !in 200..299) {
            throw IOException("KatHttp3 HTTP ${response.status} for $url")
        }
        val mimeType = response.headers
            .firstOrNull { it.name.equals("content-type", ignoreCase = true) }
            ?.value?.substringBefore(';')?.trim()
        Log.i(TAG, "KatHttp3 image ${response.protocol} $url")
        val body = Buffer().write(response.body)
        return SourceFetchResult(
            source = ImageSource(source = body, fileSystem = options.fileSystem),
            mimeType = mimeType,
            dataSource = DataSource.NETWORK,
        )
    }

    private fun fetchViaOkHttp(url: String): FetchResult {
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
        private val context: Context,
        private val okHttpClient: OkHttpClient,
    ) : Fetcher.Factory<HttpUrl> {
        override fun create(data: HttpUrl, options: Options, imageLoader: ImageLoader): Fetcher {
            return KatHttp3ImageFetcher(data, options, context, okHttpClient)
        }
    }

    companion object {
        private const val TAG = "KatHttp3Image"
    }
}
