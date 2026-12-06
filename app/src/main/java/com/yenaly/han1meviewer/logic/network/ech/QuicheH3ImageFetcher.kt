package com.yenaly.han1meviewer.logic.network.ech

import android.content.Context
import android.os.SystemClock
import android.util.Log
import coil3.ImageLoader
import coil3.decode.DataSource
import coil3.decode.ImageSource
import coil3.fetch.FetchResult
import coil3.fetch.Fetcher
import coil3.fetch.SourceFetchResult
import coil3.request.Options
import com.yenaly.han1meviewer.constant.USER_AGENT
import com.yenaly.han1meviewer.logic.network.HDns
import com.yenaly.han1meviewer.logic.prefs.Preferences
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okio.Buffer
import java.io.IOException
import java.net.Inet4Address

/**
 * 图片走 quiche（优先 HTTP/3），失败回落 OkHttp。结构与旧 KatHttp3ImageFetcher 相同，
 * 只是把 kathttp3 换成 quiche；Conscrypt/主站 ECH 不动。
 *
 * 分工（2026-12-06 用户定）：quiche 只做纯 H3，不带 ECH——媒体 CDN 本身不支持
 * ECH，ECH 仍由 Conscrypt 在 H2 路上管。
 *
 * DNS：peer IP 走 HDns（媒体 CDN 用选区节点 IP），QUIC 直连该 IP，SNI/证书用改写后 host。
 *
 * 失败不静默降级到"没图"：quiche 一失败就回落 OkHttp（HDns + CdnHostRewriter），
 * OkHttp 再失败才如实报错。
 */
class QuicheH3ImageFetcher(
    private val url: HttpUrl,
    private val options: Options,
    context: Context,
    private val okHttpClient: OkHttpClient,
) : Fetcher {

    override suspend fun fetch(): FetchResult {
        val start = SystemClock.elapsedRealtime()
        val rewritten = rewriteHost(url)
        val target = rewritten.toString()
        // 与视频一致，尊重 useCronet 开关：关了就直接走 OkHttp/H2，不再先试 quiche。
        if (Preferences.useCronet) {
            try {
                val result = fetchViaQuiche(target)
                DiagLog.log("img", "h3 ${DiagLog.sanitize(target)} ${SystemClock.elapsedRealtime() - start}ms")
                return result
            } catch (e: Exception) {
                DiagLog.log("img", "h3 FAIL ${e.javaClass.simpleName} ${SystemClock.elapsedRealtime() - start}ms ${DiagLog.sanitize(target)} -> okhttp")
                Log.i(TAG, "Quiche image fetch failed, fallback to OkHttp: $target (${e.message})")
            }
        }
        return try {
            val result = fetchViaOkHttp(target)
            DiagLog.log("img", "okhttp ${DiagLog.sanitize(target)} ${SystemClock.elapsedRealtime() - start}ms")
            result
        } catch (e: Exception) {
            DiagLog.log("img", "okhttp FAIL ${e.javaClass.simpleName} ${SystemClock.elapsedRealtime() - start}ms ${DiagLog.sanitize(target)}")
            throw e
        }
    }

    /** vdownload.hembed.com → 1497203185.rsc.cdn77.org（与 CdnHostRewriter 同一张表）。 */
    private fun rewriteHost(url: HttpUrl): HttpUrl {
        val alt = CdnHostRewriter.ALTERNATE_HOSTS[url.host.lowercase()] ?: return url
        return url.newBuilder().host(alt).build()
    }

    private fun fetchViaQuiche(url: String): FetchResult {
        if (!QuicheH3.ensureLoaded()) throw IOException("Quiche unavailable")
        val httpUrl = url.toHttpUrlOrNull()
            ?: throw IOException("bad url: $url")
        val host = httpUrl.host
        // peer IP：HDns.lookup（媒体 CDN 返回选区节点 IP，IPv4 优先）。
        val peerIp = runCatching { HDns().lookup(host) }
            .getOrNull()
            ?.sortedByDescending { it is Inet4Address }
            ?.firstOrNull()
            ?.hostAddress
            ?: throw IOException("HDns lookup failed: $host")
        val path = buildString {
            append(httpUrl.encodedPath.ifEmpty { "/" })
            httpUrl.encodedQuery?.let { append("?").append(it) }
        }
        val handle = QuicheH3.nativeOpen(host, peerIp, path, -1, -1, "", USER_AGENT)
        if (handle <= 0) {
            val detail = QuicheH3.nativeLastError().ifEmpty { QuicheH3.openErrorMessage(handle) }
            throw IOException("Quiche open $detail (code=$handle)")
        }
        try {
            val status = QuicheH3.nativeGetStatus(handle)
            if (status !in 200..299) {
                throw IOException("Quiche HTTP $status for $url")
            }
            val mimeType = QuicheH3.nativeGetContentType(handle).ifEmpty { null }
            val body = Buffer()
            val scratch = ByteArray(READ_CHUNK_SIZE)
            while (true) {
                val n = QuicheH3.nativeRead(handle, scratch)
                if (n == 0) break
                if (n < 0) {
                    val detail = QuicheH3.nativeLastError()
                        .ifEmpty { QuicheH3.readErrorMessage(n) }
                    throw IOException("Quiche read $detail (code=$n)")
                }
                body.write(scratch, 0, n)
            }
            Log.i(TAG, "Quiche image h3 $url status=$status bytes=${body.size}")
            return SourceFetchResult(
                source = ImageSource(source = body, fileSystem = options.fileSystem),
                mimeType = mimeType,
                dataSource = DataSource.NETWORK,
            )
        } finally {
            QuicheH3.nativeClose(handle)
        }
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
            return QuicheH3ImageFetcher(data, options, context, okHttpClient)
        }
    }

    companion object {
        private const val TAG = "QuicheH3Image"
        private const val READ_CHUNK_SIZE = 32 * 1024
    }
}
