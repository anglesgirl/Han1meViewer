package com.yenaly.han1meviewer.constant

import com.yenaly.han1meviewer.BuildConfig
import com.yenaly.han1meviewer.logic.prefs.Preferences
import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.format.char

/**
 * 我觉得空字符串写出来太逆天了，所以搞了个常量
 */
const val EMPTY_STRING = ""

const val APP_NAME = "Han1meViewer"

// 标准时间格式

/* yyyy-MM-dd */
@JvmField
val LOCAL_DATE_FORMAT = LocalDate.Formats.ISO

/* yyyy-MM-dd HH:mm */
@JvmField
val LOCAL_DATE_TIME_FORMAT = LocalDateTime.Format {
    date(LocalDate.Formats.ISO); char(' ')
    hour(); char(':'); minute()
}

// 网络基本设置

const val USER_AGENT =
    "Mozilla/5.0 (Linux; Android 10; K) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/149.0.0.0 Mobile Safari/537.36"
const val DESKTOP_USER_AGENT =
    "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/149.0.0.0 Safari/537.36"

// 設置發佈日期年份，在搜索的tag裏

/**
 * 發佈日期年份開始於
 */
const val SEARCH_YEAR_RANGE_START = 1990

/**
 * 發佈日期年份結束於
 */
const val SEARCH_YEAR_RANGE_END = BuildConfig.SEARCH_YEAR_RANGE_END

const val VIDEO_COMMENT_PREFIX = "video"

const val PREVIEW_COMMENT_PREFIX = "preview"

/**
 * 新番預告在搜索頁中的類型名稱。
 */
const val NEW_ANIME_PREVIEW_GENRE = "新番預告"

// base url（必须是 getter：Preferences 可变，顶层 val 只会在类加载时取一次）

val HANIME_BASE_URL: String
    get() = Preferences.baseUrl

/**
 * 如果添加备选网址别忘了确认[com.yenaly.han1meviewer.util.toVideoCode]的videoUrlRegex
 */
object HanimeConstants {
    val HANIME_HOSTNAME = arrayOf("hanime1.me","hanime1.com","hanimeone.me","javchu.com")
    val HANIME_URL = arrayOf("https://hanime1.me/","https://hanime1.com/","https://hanimeone.me/","https://javchu.com/")
    val ANIME_URL = arrayOf("https://hanime1.me/","https://hanime1.com/","https://hanimeone.me/")
}

val HANIME_LOGIN_URL: String
    get() = HANIME_BASE_URL + "login"

// 媒体请求头

/**
 * 影片等媒体请求须附带的 HTTP 头。
 *
 * 部分镜像站的 `<source>` 不是 CDN 直链，而是站内 `/jmpres/` 跳转端点，
 * 它 302 到一组轮换的 CDN 主机，CDN 会校验 Referer 防盗链：缺失时不返回真正的 MP4，
 * 而是返回一份只含 10 秒占位影片的 HLS 清单。
 * 浏览器会自动带 Referer 所以网页能播；播放器 / 下载器则必须显式附上，值取当前站点首页即可通过校验。
 *
 * 必须是 getter：[HANIME_BASE_URL] 随设置可变，顶层 val 只会在类加载时取一次。
 */
val HANIME_MEDIA_HEADERS: Map<String, String>
    get() = mapOf(
        "Referer" to HANIME_BASE_URL,
        "User-Agent" to USER_AGENT,
    )

// 媒體 CDN

/**
 * 主站影片與圖片使用的 CDN 主機，部分地區可能無法訪問。
 */
const val HANIME_MEDIA_CDN_HOST = "vdownload.hembed.com"

/**
 * 備用媒體 CDN 主機，用於替換 [HANIME_MEDIA_CDN_HOST]。
 */
const val HANIME_BACKUP_MEDIA_CDN_HOST = "1497203185.rsc.cdn77.org"

/**
 * javchu 视频媒体域名（用户 2026-12-28 提供）：javchu 的视频不用 hembed，
 * 走它自己的视频 CDN；图片仍共用 [HANIME_MEDIA_CDN_HOST]。
 * 实际播放主机是 t33.cdn2020.com：Parser.fixAvCdnHost 仅在 javchu 站把
 * t\d+.cdn2020.com 统一改写为 t33.cdn2020.com 后再解析，本组按改写后的
 * 最终主机匹配。裸域名 cdn2020.com 全球无 A 记录（上一轮实测），勿改回裸域名。
 * 本轮按 t33.cdn2020.com 重新收集（详见仓库根 cdn2020-t33-pool-report.md）：
 * DNS 链 t33 → CNAME 6813f4e2f42.quantum-cdn.com → CNAME 0415bdbb2e.edge-schutt.com
 * → 单个轮换 A（TTL 约 1 秒），无 AAAA；多来源合并仅 4 个 IPv4 且 PTR 全部为空，
 * 无地域证据，按收集规格保持降级（hasBuiltinPool=false，只自动解析），不编造池。
 */
const val JAVCHU_VIDEO_CDN_HOST = "t33.cdn2020.com"

/** 站点标识：按主域名分流媒体优化选择与存储。 */
enum class SiteKey(val storageKey: String) {
    HANME("hanme"),
    JAVCHU("javchu"),
}

/**
 * 一组媒体优化对象：某个站下的某个媒体域名。
 * [groupKey] 是存储分组键（站点+媒体域名），如 hanme-hembed / javchu-cdn2020 / javchu-hembed。
 * [hosts] 是该组覆盖的媒体域名（精确匹配，小写比较）。
 * [hasBuiltinPool] 是否已有内置静态 IP 池（cdn2020 收集完成后置 true 并接入池数据）。
 */
data class MediaCdnGroup(
    val groupKey: String,
    val site: SiteKey,
    val kind: String,
    val primaryHost: String,
    val hosts: Set<String>,
    val hasBuiltinPool: Boolean,
)

val MEDIA_CDN_GROUPS: List<MediaCdnGroup> = listOf(
    MediaCdnGroup(
        groupKey = "hanme-hembed",
        site = SiteKey.HANME,
        kind = "hembed",
        primaryHost = HANIME_MEDIA_CDN_HOST,
        hosts = setOf(HANIME_MEDIA_CDN_HOST, HANIME_BACKUP_MEDIA_CDN_HOST),
        hasBuiltinPool = true,
    ),
    MediaCdnGroup(
        groupKey = "javchu-cdn2020",
        site = SiteKey.JAVCHU,
        kind = "cdn2020",
        primaryHost = JAVCHU_VIDEO_CDN_HOST,
        hosts = setOf(JAVCHU_VIDEO_CDN_HOST),
        hasBuiltinPool = false,
    ),
    MediaCdnGroup(
        groupKey = "javchu-hembed",
        site = SiteKey.JAVCHU,
        kind = "hembed",
        primaryHost = HANIME_MEDIA_CDN_HOST,
        hosts = setOf(HANIME_MEDIA_CDN_HOST, HANIME_BACKUP_MEDIA_CDN_HOST),
        hasBuiltinPool = true,
    ),
)

/** 当前主域名 URL 对应的站点；无法识别时默认 hanme（与旧行为一致）。 */
fun siteKeyOfUrl(url: String): SiteKey {
    val lower = url.lowercase()
    return if (lower.contains("javchu.com")) SiteKey.JAVCHU else SiteKey.HANME
}

/** 某站点下全部媒体优化组（hanme 只有 hembed 一组；javchu 视频组在前、图片组在后）。 */
fun mediaCdnGroupsFor(site: SiteKey): List<MediaCdnGroup> =
    MEDIA_CDN_GROUPS.filter { it.site == site }

/** 按被解析的媒体域名 + 当前站点找分组；解析不了就返回 null（走正常 DNS）。 */
fun mediaCdnGroupForHost(host: String, site: SiteKey): MediaCdnGroup? {
    val lower = host.lowercase()
    return MEDIA_CDN_GROUPS.firstOrNull { it.site == site && lower in it.hosts }
}

/**
 * 啟用備用媒體 CDN 後，將回應內容中的媒體（圖片 / 影片）CDN 主機替換為備用主機。
 */
fun String.replaceBackupMediaCdnHost(): String {
    if (!Preferences.useBackupMediaCdn) return this
    return replace(HANIME_MEDIA_CDN_HOST, HANIME_BACKUP_MEDIA_CDN_HOST, ignoreCase = true)
}

/**
 * CDN 区域节点：预设的 CDN77 边缘节点 IP。
 * 两个媒体 CDN 域名（[HANIME_MEDIA_CDN_HOST] / [HANIME_BACKUP_MEDIA_CDN_HOST]）
 * 内容完全等价，共用同一套节点。
 */
data class CdnRegionNode(val region: String, val ips: List<String>)

val CDN_REGION_NODES = listOf(
    CdnRegionNode("日本", listOf("178.249.213.26")),
    CdnRegionNode("香港", listOf("156.146.44.89", "156.146.44.90")),
    CdnRegionNode("台湾", listOf("203.211.9.12")),
    CdnRegionNode("俄罗斯", listOf("37.19.202.45")),
    CdnRegionNode("美国", listOf("156.146.43.178", "156.146.53.36", "143.244.51.58", "89.187.187.19", "89.187.187.18", "84.17.63.146")),
    CdnRegionNode("欧洲", listOf("95.173.197.105", "95.173.197.104", "79.127.138.30", "79.112.216.203", "79.127.211.90", "212.102.56.179", "195.181.175.40", "195.181.172.3", "89.222.120.8", "84.17.50.8", "84.17.50.9", "109.61.92.54", "212.102.44.18")),
    CdnRegionNode("新加坡", listOf("79.127.235.6", "79.127.235.2")),
)

// github url

const val HA1_GITHUB_URL = "https://github.com/anglesgirl/Han1meViewer"

const val HA1_GITHUB_ISSUE_URL = "$HA1_GITHUB_URL/issues"

const val HA1_GITHUB_FORUM_URL = "$HA1_GITHUB_URL/discussions"

const val HA1_GITHUB_RELEASES_URL = "$HA1_GITHUB_URL/releases"

const val HA1_GITHUB_API_URL = "https://api.github.com/repos/anglesgirl/Han1meViewer/"
const val FIREBASE_REALTIME_DATABASE = "https://han1meviewer-86e5f-default-rtdb.asia-southeast1.firebasedatabase.app/"

// Notification

const val DOWNLOAD_NOTIFICATION_CHANNEL = "download_channel"

const val UPDATE_NOTIFICATION_CHANNEL = "update_channel"

// File

const val FILE_PROVIDER_AUTHORITY = "${BuildConfig.APPLICATION_ID}.fileProvider"
const val GETCHU_BASE_URL = "https://www.getchu.com/"
