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
import com.yenaly.han1meviewer.logic.network.HDns
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okio.Buffer
import org.chromium.net.CronetEngine
import org.chromium.net.CronetException
import org.chromium.net.ExperimentalCronetEngine
import org.chromium.net.UrlRequest
import org.chromium.net.UrlResponseInfo
import org.json.JSONObject
import java.io.IOException
import java.net.Inet4Address
import java.nio.ByteBuffer
import java.util.concurrent.Executors
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * 图片走 Cronet（优先 HTTP/3），失败回落 OkHttp。
 *
 * 为什么优先 H3：CDN77 已支持 HTTP/3（2026-11-28 用户实测，移动大部
 * 分节点 200 直放），H3（UDP/QUIC）是用户网络下最稳的路。
 *
 * Cronet 默认走手机系统 DNS，不认 App 的 DoH（HDns 是 OkHttp 的）。
 * 这里先用 HDns（用户 DoH）把图片域名解析出 IP，再用 Cronet 的
 * host_resolver_rules 把域名钉到该 IP，Cronet 就不自己查 DNS，
 * 等于用的就是用户 DoH 的结果。SNI/证书仍按原域名验，只改 IP。
 *
 * 失败不静默降级到"没图"：Cronet 一失败就回落 OkHttp（HDns +
 * CdnHostRewriter），OkHttp 再失败才如实报错。
 */
class CronetImageFetcher(
    private val url: HttpUrl,
    private val options: Options,
    private val context: Context,
    private val okHttpClient: OkHttpClient,
) : Fetcher {

    override suspend fun fetch(): FetchResult {
        val rewritten = rewriteHost(url)
        val target = rewritten.toString()
        val engine = MediaCdnCronetEngine.getOrNull(context)
        if (engine != null) {
            try {
                return fetchViaCronet(engine, target)
            } catch (e: Exception) {
                Log.i(TAG, "Cronet image fetch failed, fallback to OkHttp: $target (${e.message})")
            }
        }
        return fetchViaOkHttp(target)
    }

    /** vdownload.hembed.com → 1497203185.rsc.cdn77.org（与 CdnHostRewriter 同一张表）。 */
    private fun rewriteHost(url: HttpUrl): HttpUrl {
        val alt = CdnHostRewriter.ALTERNATE_HOSTS[url.host.lowercase()] ?: return url
        return url.newBuilder().host(alt).build()
    }

    private suspend fun fetchViaCronet(engine: CronetEngine, url: String): FetchResult {
        return suspendCancellableCoroutine { cont ->
            val body = Buffer()
            val callback = object : UrlRequest.Callback() {
                override fun onRedirectReceived(
                    request: UrlRequest,
                    info: UrlResponseInfo,
                    newLocationUrl: String,
                ) {
                    request.followRedirect()
                }

                override fun onResponseStarted(request: UrlRequest, info: UrlResponseInfo) {
                    if (info.httpStatusCode !in 200..299) {
                        request.cancel()
                        cont.resumeWithException(IOException("Cronet HTTP ${info.httpStatusCode} for $url"))
                        return
                    }
                    request.read(ByteBuffer.allocateDirect(32 * 1024))
                }

                override fun onReadCompleted(
                    request: UrlRequest,
                    info: UrlResponseInfo,
                    byteBuffer: ByteBuffer,
                ) {
                    byteBuffer.flip()
                    val bytes = ByteArray(byteBuffer.remaining())
                    byteBuffer.get(bytes)
                    body.write(bytes)
                    byteBuffer.clear()
                    request.read(byteBuffer)
                }

                override fun onSucceeded(request: UrlRequest, info: UrlResponseInfo) {
                    val protocol = info.negotiatedProtocol
                    val mimeType = info.allHeaders.entries
                        .firstOrNull { it.key.equals("content-type", ignoreCase = true) }
                        ?.value?.firstOrNull()?.substringBefore(';')?.trim()
                    Log.i(TAG, "Cronet image $protocol $url")
                    cont.resume(
                        SourceFetchResult(
                            source = ImageSource(source = body, fileSystem = options.fileSystem),
                            mimeType = mimeType,
                            dataSource = DataSource.NETWORK,
                        ),
                    )
                }

                override fun onFailed(
                    request: UrlRequest,
                    info: UrlResponseInfo?,
                    error: CronetException,
                ) {
                    cont.resumeWithException(error)
                }

                override fun onCanceled(request: UrlRequest, info: UrlResponseInfo?) {
                    cont.cancel()
                }
            }
            val request = engine.newUrlRequestBuilder(url, callback, CALLBACK_EXECUTOR)
                .setHttpMethod("GET")
                .build()
            cont.invokeOnCancellation { request.cancel() }
            request.start()
        }
    }

    private fun fetchViaOkHttp(url: String): FetchResult {
        val request = Request.Builder().url(url).build()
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
            return CronetImageFetcher(data, options, context, okHttpClient)
        }
    }

    companion object {
        private const val TAG = "CronetImage"
        private val CALLBACK_EXECUTOR = Executors.newSingleThreadExecutor()
    }
}

/** 媒体 CDN（图片 + 视频，vdownload.hembed.com）专用 CronetEngine：开 QUIC（H3），图片/视频 CDN 域名钉到选区节点 IP（或用户 DoH 解析出的 IP）。 */
object MediaCdnCronetEngine {
    private const val TAG = "CronetImage"

    @Volatile
    private var engine: CronetEngine? = null

    @Volatile
    private var buildFailed = false

    fun getOrNull(context: Context): CronetEngine? {
        engine?.let { return it }
        if (buildFailed) return null
        synchronized(this) {
            engine?.let { return it }
            if (buildFailed) return null
            return try {
                build(context).also { engine = it }
            } catch (e: Exception) {
                Log.w(TAG, "CronetEngine build failed", e)
                buildFailed = true
                null
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun build(context: Context): CronetEngine {
        val options = JSONObject()
        // DNS HTTPS SVCB：让 Cronet 从 HTTPS 记录发现 H3（alpn=h3），更易走 H3
        val dnsSvcb = JSONObject()
        dnsSvcb.put("enable", true)
        dnsSvcb.put("enable_insecure", true)
        dnsSvcb.put("use_alpn", true)
        options.put("UseDnsHttpsSvcb", dnsSvcb)
        options.put("AsyncDNS", JSONObject().put("enable", true))
        // 用用户 DoH 把图片 CDN 域名解析出 IP，钉给 Cronet（MAP host ip）
        val rules = buildHostResolverRules()
        if (rules.isNotEmpty()) {
            val host = JSONObject()
            host.put("host_resolver_rules", rules)
            options.put("HostResolverRules", host)
        }

        // 注意：setExperimentalOptions 只在 ExperimentalCronetEngine.Builder 上有，
        // 且 enableHttp2/enableQuic 等父类方法返回的是 CronetEngine.Builder，
        // 链式调用会丢掉子类型导致 setExperimentalOptions 找不到。
        // 所以先调 setExperimentalOptions，再用独立语句配其余项。
        val builder = ExperimentalCronetEngine.Builder(context.applicationContext)
        builder.setExperimentalOptions(options.toString())
        builder.enableHttp2(true)
        builder.enableQuic(true)
        builder.enableBrotli(true)
        // 提示图片 CDN 支持 QUIC，首连就优先试 H3
        for (host in CdnHostRewriter.ALTERNATE_HOSTS.values) {
            builder.addQuicHint(host, 443, 443)
        }
        return builder.build()
    }

    /** 用选区节点 IP（或用户 DoH）解析媒体 CDN 域名，拼 host_resolver_rules（MAP host ip）。 */
    private fun buildHostResolverRules(): String {
        // 优先用选区节点 IP（HDns.lookup 对媒体 CDN host 已返回选区 IP）；
        // 选区未指定时 HDns 走 DoH，同样返回干净 IP。
        val dns = HDns()
        val hosts = (CdnHostRewriter.ALTERNATE_HOSTS.keys + CdnHostRewriter.ALTERNATE_HOSTS.values)
            .map { it.lowercase() }
            .distinct()
        val rules = mutableListOf<String>()
        for (host in hosts) {
            try {
                val addresses = dns.lookup(host)
                // 优先 IPv4（host_resolver_rules 里 IPv6 要加括号，易写错）
                val ip = addresses.firstOrNull { it is Inet4Address }?.hostAddress
                    ?: addresses.firstOrNull()?.hostAddress
                    ?: continue
                rules.add("MAP $host $ip")
            } catch (e: Exception) {
                Log.w(TAG, "DoH lookup failed for $host", e)
            }
        }
        return rules.joinToString(", ")
    }
}
