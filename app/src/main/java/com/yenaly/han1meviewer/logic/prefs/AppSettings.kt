package com.yenaly.han1meviewer.logic.prefs

import androidx.core.net.toUri
import com.yenaly.han1meviewer.constant.HanimeConstants
import com.yenaly.han1meviewer.base.AppDisplayDensity
import com.yenaly.han1meviewer.base.AppFontScale
import com.yenaly.han1meviewer.logic.network.HProxySelector
import com.yenaly.han1meviewer.logic.network.interceptor.SpeedLimitInterceptor
import com.yenaly.han1meviewer.ui.player.PlayerDefaults
import com.yenaly.han1meviewer.ui.player.kernel.KernelType
import com.yenaly.han1meviewer.worker.HanimeDownloadManager
import kotlinx.serialization.Serializable

/**
 * 应用设置快照（Serialization DataStore，文件 app_settings.json）。
 * 按设置页分组；新增字段必须给默认值，改名用 @SerialName 保留旧名。
 */
@Serializable
data class AppSettings(
    val network: NetworkSettings = NetworkSettings(),
    val player: PlayerSettings = PlayerSettings(),
    val mpv: MpvSettings = MpvSettings(),
    val download: DownloadSettings = DownloadSettings(),
    val appearance: AppearanceSettings = AppearanceSettings(),
    val hKeyframe: HKeyframeSettings = HKeyframeSettings(),
    val home: HomeSettings = HomeSettings(),
    val subscription: SubscriptionSettings = SubscriptionSettings(),
    val contentFilter: ContentFilterSettings = ContentFilterSettings(),
    val update: UpdateSettings = UpdateSettings(),
    val misc: MiscSettings = MiscSettings(),
)

@Serializable
data class NetworkSettings(
    val domainName: String = HanimeConstants.HANIME_URL[0],
    val selectedBaseUrl: String = HanimeConstants.HANIME_URL[0],
    val useCustomMirrorSite: Boolean = false,
    val customMirrorSite: String = "",
    val appendCustomMirrorPath: Boolean = true,
    val useBuiltInHosts: Boolean = false,
    // 备用媒体 CDN 默认开（2026-12-08，用户令）：回应用里的媒体 host
    // 改写到 CDN77 备用域名，绕移动按 SNI 封锁；老用户由启动时一次性
    // 迁移翻开（见 backupCdnDefaultMigrated），此后自己关了不再动。
    val useBackupMediaCdn: Boolean = true,
    // 备用 CDN 默认开的一次性迁移标记：已执行过置 true。
    val backupCdnDefaultMigrated: Boolean = false,
    val customHostsData: String = "",
    // fork 默认 DoH 开（Cloudflare Gateway DoH 是 ECH/DoH 架构地基），
    // 预设 cf-gateway；上游默认是关/alidns。
    val useDoH: Boolean = true,
    val dohPreset: String = "cf-gateway",
    val dohCustomUrl: String = "",
    val dohBootstrapIps: String = "",
    val dohTimeoutSeconds: Int = 10,
    val proxyType: Int = HProxySelector.TYPE_SYSTEM,
    val proxyIp: String = "",
    val proxyPort: Int = -1,
    // fork 专属：媒体 CDN 区域与手动 IP 已废弃（2026-12-06，用户令：
    // 不做自定义 IP，改走阿里云实时解析 + 测速选最快）。
    // mediaCdnRegion 默认改为空（不指定），旧值仍由 mediaCdnNodeIps 兜底读到，
    // 直到用户在媒体 CDN 对话框里重新测速选出最快 IP 或选“不指定”。
    val mediaCdnRegion: String = "",
    val mediaCdnCustomIp: String = "",
    // 媒体 CDN 自动测速选最快（2026-12-05，用户令：手动选 IP 不是好选择，
    // 全部 IP 列出来测速选最快，手动选择保留）：开关 + 测出的最快 IP 及其区域。
    val mediaCdnAutoPick: Boolean = false,
    val mediaCdnAutoIp: String = "",
    val mediaCdnAutoIpRegion: String = "",
    // hembed 内置 IP 池手动点选（2026-12-28）：用户在内置池界面点选的 IP，
    // 最高优先级经 mediaCdnNodeIps 生效（EchDoh/HDns 解析 hembed 两域名时返回），重启仍在。
    val hembedManualIp: String = "",
    val hembedManualSource: String = "",
    val hembedManualSelectedAtMs: Long = 0L,
    // 按「站点+媒体域名」分组的媒体优化选择（2026-12-28）：三组独立存，
    // 键为 hanme-hembed / javchu-cdn2020 / javchu-hembed，互不覆盖。
    // 上面旧全局字段仅作一次性迁移源（迁入 hanme-hembed 后不再作为生效来源）。
    val mediaCdnGroups: Map<String, MediaCdnGroupPrefs> = emptyMap(),
    // 分组迁移是否已执行（旧全局 hembed 选择迁入 hanme-hembed）。
    val mediaCdnGroupsMigrated: Boolean = false,
    // 诊断日志开关（2026-12-06，用户令）：开时把网络与播放流程记到
    // cacheDir/han1meviewer-diag.log，默认关（正式版绝不能默认开）。
    val diagLogEnabled: Boolean = false,
) {
    /** 启用自定义镜像站时以镜像站为基准，否则用当前域名；保证以 `/` 结尾。 */
    val baseUrl: String
        get() {
            if (useCustomMirrorSite && customMirrorSite.isNotBlank()) {
                val url = if (appendCustomMirrorPath) customMirrorSite else customMirrorSite.toRootUrl()
                return url.toRetrofitBaseUrl()
            }
            return domainName
        }

    val homeUrl: String
        get() = if (useCustomMirrorSite && customMirrorSite.isNotBlank()) customMirrorSite else baseUrl

    /**
     * 用户实际配置的站点地址：启用自定义镜像站时为 [customMirrorSite]，否则为 [domainName]。
     * 与 [baseUrl] 的区别是未经派生——[baseUrl] 可能已按 [appendCustomMirrorPath] 去掉路径、补了结尾斜杠，
     */
    val userConfiguredUrl: String
        get() = if (useCustomMirrorSite && customMirrorSite.isNotBlank()) customMirrorSite else domainName

    private fun String.toRetrofitBaseUrl(): String = if (endsWith('/')) this else "$this/"

    private fun String.toRootUrl(): String {
        val uri = toUri()
        return "${uri.scheme}://${uri.encodedAuthority}"
    }

    /** 某媒体分组的偏好（无记录返回空偏好）。 */
    fun groupPrefs(groupKey: String): MediaCdnGroupPrefs =
        mediaCdnGroups[groupKey] ?: MediaCdnGroupPrefs()

    /** 写入某媒体分组偏好，返回新设置（其余分组不变）。 */
    fun withGroupPrefs(groupKey: String, prefs: MediaCdnGroupPrefs): NetworkSettings =
        copy(mediaCdnGroups = mediaCdnGroups + (groupKey to prefs))
}

/** 一条上次测速结果快照（IP + TCP 延迟毫秒，null=不可达）。 */
@Serializable
data class MediaCdnTopResult(
    val ip: String = "",
    val region: String = "",
    val latencyMs: Long? = null,
)

/**
 * 单个媒体分组（站点+媒体域名）的优化选择：
 * 手动固定（manual*）> 自动最快（auto*）。
 * [lastTop] 是上次测速的 Top 结果快照，供启动快速选择免测速直接展示。
 */
@Serializable
data class MediaCdnGroupPrefs(
    val manualIp: String = "",
    val manualSource: String = "",
    val manualSelectedAtMs: Long = 0L,
    val autoPick: Boolean = false,
    val autoIp: String = "",
    val autoRegion: String = "",
    val lastTop: List<MediaCdnTopResult> = emptyList(),
    val lastTestedAtMs: Long = 0L,
    val lastNetSignature: String = "",
) {
    /** 该组当前生效 IP 列表（手动 > 自动）；空表示走正常 DNS 解析。 */
    val effectiveIps: List<String>
        get() {
            val m = manualIp.trim()
            if (m.isNotEmpty()) return listOf(m)
            if (autoPick) {
                val a = autoIp.trim()
                if (a.isNotEmpty()) return listOf(a)
            }
            return emptyList()
        }

    /** 是否已有任何选择记录（手动或自动）。 */
    val hasSelection: Boolean
        get() = manualIp.isNotBlank() || (autoPick && autoIp.isNotBlank())
}

@Serializable
data class PlayerSettings(
    val switchPlayerKernel: String = KernelType.ExoPlayer.name,
    val showBottomProgress: Boolean = true,
    val playerSpeed: Float = PlayerDefaults.DEF_SPEED,
    val slideSensitivity: Int = PlayerDefaults.DEF_PROGRESS_SLIDE_SENSITIVITY,
    val longPressSpeedTimes: Float = PlayerDefaults.DEF_LONG_PRESS_SPEED_TIMES,
    val videoLanguage: String = "zhs",
    val videoQuality: String = "1080P",
    val showPlayedIndicator: Boolean = true,
    val watchedProgressThreshold: Int = 90,
    val autoPlayNext: Boolean = false,
    val reverseSeriesOrder: Boolean = false,
    val relatedVideoAsTab: Boolean = false,
    val allowPipMode: Boolean = true,
    val allowResumePlayback: Boolean = true,
    /** 进入视频详情页后是否自动开始播放（关闭时只预加载，等待用户点播放）。 */
    val autoPlayOnEnter: Boolean = false,
    val disableMobileDataWarning: Boolean = false,
)

@Serializable
data class MpvSettings(
    val profile: String = "fast",
    val gpuNextRenderer: Boolean = false,
    val interpolation: Boolean = false,
    val deband: Boolean = true,
    val framedrop: Boolean = true,
    val hwdec: String = "Auto",
    val cacheSecs: Int = 60,
    val tlsVerify: Boolean = true,
    val networkTimeout: Int = 10,
    val customParams: String = "",
)

@Serializable
data class DownloadSettings(
    val countLimit: Int = HanimeDownloadManager.MAX_CONCURRENT_DOWNLOAD_DEF,
    /** 对应 [SpeedLimitInterceptor.SPEED_BYTES] 下标 */
    val speedLimitIndex: Int = SpeedLimitInterceptor.NO_LIMIT_INDEX,
    val usePrivateStorage: Boolean = true,
    val safTreeUri: String? = null,
    val autoGroup: Boolean = true,
    val groupNameFromSeriesName: Boolean = false,
    /** null 表示跟随视频标题语言 */
    val groupNameTraditional: Boolean? = null,
    val collapseDownloadedGroup: Boolean = false,
)

@Serializable
data class AppearanceSettings(
    val darkMode: String = "always_off",
    val themeColor: String? = null,
    val pureBlack: Boolean = false,
    val language: String = "system",
    val fontScale: String = AppFontScale.DEFAULT.key,
    val ignoreSystemDisplaySize: Boolean = AppDisplayDensity.DEFAULT_ENABLED,
    /** 手机版面下底部导航栏是否随滚动收起；关闭后始终显示。 */
    val autoHideBottomNavBar: Boolean = false,
)

@Serializable
data class HKeyframeSettings(
    val enabled: Boolean = true,
    val sharedEnabled: Boolean = true,
    val sharedUseFirst: Boolean = false,
    val countdownRemindSec: Int = PlayerDefaults.DEF_COUNTDOWN_SEC,
    val showCommentWhenCountdown: Boolean = false,
)

@Serializable
data class HomeSettings(
    val searchGridColumns: SearchGridColumnsConfig = SearchGridColumnsConfig(),
    val horizontalCardCount: HorizontalCardCountConfig = HorizontalCardCountConfig(),
    val categoryOrder: String? = null,
    val categoryHidden: String? = null,
    val searchPagination: Boolean = false,
    val searchArtistIgnoreVideoType: Boolean = false,
    val disableComments: Boolean = false,
    val useLockScreen: Boolean = false,
)

@Serializable
data class SubscriptionSettings(
    /** 标记为「特别关注」的作者名；仅保存在本机，置顶显示在订阅页作者列表最前。 */
    val specialFollowArtists: Set<String> = emptySet(),
)

@Serializable
data class ContentFilterSettings(
    val enabled: Boolean = true,
    /** 一行一个关键词；匹配时按字面包含判断。 */
    val keywords: List<String> = emptyList(),
    val blockTitles: Boolean = true,
    val blockTags: Boolean = true,
    val blockComments: Boolean = true,
    /** false：模糊遮罩；true：直接隐藏。 */
    val hideBlocked: Boolean = false,
)

@Serializable
data class UpdateSettings(
    val useCiUpdateChannel: Boolean = false,
    val popupIntervalDays: Int = 0,
    val lastPopupTime: Long = 0L,
    val nodeId: String = "",
)

@Serializable
data class MiscSettings(
    val usageNoticeAccepted: Boolean = false,
    val lastHandledClipboard: String = "",
    val fakeLauncherIcon: String = "com.yenaly.han1meviewer.LauncherAliasDefault",
    val analyticsEnabled: Boolean = true,
    val exitConfirm: Boolean = true,
    val disablePredictiveBack: Boolean = false,
    val announcementDismissTime: Long = 0L,
    /** 年度总结启动引导最近一次弹出的日期（yyyy-MM-dd），每天最多提示一次。 */
    val yearReviewPromptDate: String = "",
)
