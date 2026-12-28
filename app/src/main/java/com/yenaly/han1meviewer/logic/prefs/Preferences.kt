package com.yenaly.han1meviewer.logic.prefs

import com.yenaly.han1meviewer.base.AppFontScale
import com.yenaly.han1meviewer.constant.CDN_REGION_NODES
import com.yenaly.han1meviewer.constant.SiteKey
import com.yenaly.han1meviewer.constant.mediaCdnGroupForHost
import com.yenaly.han1meviewer.constant.siteKeyOfUrl
import com.yenaly.han1meviewer.logic.network.interceptor.SpeedLimitInterceptor
import com.yenaly.han1meviewer.ui.player.PlayerDefaults
import com.yenaly.han1meviewer.util.net.CookieString
import kotlin.time.Clock
import kotlin.time.Duration.Companion.days
import kotlin.time.Instant

/**
 * 设置的只读门面：每个 getter 读 [AppDataStore] 的同步快照，供 ~300 处调用点与拦截器 / 启动期同步读取使用。
 * 写入一律走 `AppDataStore.settings.update / set`，不要在这里加可写属性。
 */
object Preferences {
    private val s get() = AppDataStore.settings.snapshot
    private val session: SessionState get() = AppDataStore.session.snapshot

    // app 相關

    val isAlreadyLogin: Boolean
        get() = session.isLoggedIn

    val savedUserId: String
        get() = session.userId

    /** 保存的string格式的登入cookie */
    val loginCookie: CookieString
        get() = CookieString(session.loginCookie)

    val cloudFlareCookie: CookieString
        get() = CookieString(session.cloudFlareCookie)

    val usageNoticeAccepted: Boolean
        get() = s.misc.usageNoticeAccepted

    /** 最近一次读取并处理过的剪贴板内容，避免同一段文本重复弹打开链接提示。 */
    val lastHandledClipboard: String
        get() = s.misc.lastHandledClipboard

    /** 公告上次关闭时间，24 小时内不再自动弹出。 */
    val announcementDismissTime: Long
        get() = s.misc.announcementDismissTime

    // 更新 相關

    val updateNodeId: String
        get() = s.update.nodeId

    val lastUpdatePopupTime: Long
        get() = s.update.lastPopupTime

    val updatePopupIntervalDays: Int
        get() = s.update.popupIntervalDays

    val useCIUpdateChannel: Boolean
        get() = s.update.useCiUpdateChannel

    // Check if show update dialog.
    val isUpdateDialogVisible: Boolean
        get() {
            val now = Clock.System.now()
            val lastCheckTime = Instant.fromEpochSeconds(lastUpdatePopupTime)
            val interval = updatePopupIntervalDays
            return now > lastCheckTime + interval.days
        }

    // 設定 相關

    val allowPipMode: Boolean
        get() = s.player.allowPipMode

    val switchPlayerKernel: String
        get() = s.player.switchPlayerKernel

    val showBottomProgress: Boolean
        get() = s.player.showBottomProgress

    val playerSpeed: Float
        get() = s.player.playerSpeed

    val slideSensitivity: Int
        get() = s.player.slideSensitivity

    val longPressSpeedTime: Float
        get() = s.player.longPressSpeedTimes

    val videoLanguage: String
        get() = s.player.videoLanguage

    val videoQuality: String
        get() = s.player.videoQuality

    val showPlayedIndicator: Boolean
        get() = s.player.showPlayedIndicator

    val watchedProgressThreshold: Int
        get() = s.player.watchedProgressThreshold

    val autoPlayNext: Boolean
        get() = s.player.autoPlayNext

    val reverseSeriesOrder: Boolean
        get() = s.player.reverseSeriesOrder

    /**
     * 播放頁中「相關影片」是否作為跟隨在簡介、評論之後的獨立標籤頁顯示。
     */
    val relatedVideoAsTab: Boolean
        get() = s.player.relatedVideoAsTab

    val allowResumePlayback: Boolean
        get() = s.player.allowResumePlayback

    /** 进入视频详情页后是否自动开始播放。 */
    val autoPlayOnEnter: Boolean
        get() = s.player.autoPlayOnEnter

    val disableMobileDataWarning: Boolean
        get() = s.player.disableMobileDataWarning

    val searchPagination: Boolean
        get() = s.home.searchPagination

    val searchGridColumnsConfig: SearchGridColumnsConfig
        get() = s.home.searchGridColumns

    val horizontalCardCountConfig: HorizontalCardCountConfig
        get() = s.home.horizontalCardCount

    val searchArtistIgnoreVideoType: Boolean
        get() = s.home.searchArtistIgnoreVideoType

    val disableComments: Boolean
        get() = s.home.disableComments

    /** 启动时是否要求系统锁屏认证。 */
    val useLockScreen: Boolean
        get() = s.home.useLockScreen

    val fakeLauncherIcon: String
        get() = s.misc.fakeLauncherIcon

    // 外觀

    val useDarkMode: String
        get() = s.appearance.darkMode

    val themeColor: String?
        get() = s.appearance.themeColor

    val pureBlackDarkMode: Boolean
        get() = s.appearance.pureBlack

    val appLanguage: String
        get() = s.appearance.language

    val appFontScale: AppFontScale
        get() = AppFontScale.fromKey(s.appearance.fontScale)

    /** 「显示大小」兼容模式：保证逻辑宽度不小于 [com.yenaly.han1meviewer.base.AppDisplayDensity.MIN_LOGICAL_WIDTH_DP]。 */
    val ignoreSystemDisplaySize: Boolean
        get() = s.appearance.ignoreSystemDisplaySize

    /** 手机版面下底部导航栏是否随滚动收起。 */
    val autoHideBottomNavBar: Boolean
        get() = s.appearance.autoHideBottomNavBar

    // 網路

    val baseUrl: String
        get() = s.network.baseUrl

    /** 用户实际配置的站点地址（未经 baseUrl 的派生，保留原始路径），用于站点域名轮换时原样换域名。 */
    val userConfiguredSiteUrl: String
        get() = s.network.userConfiguredUrl

    val homeUrl: String
        get() = s.network.homeUrl

    val domainName: String
        get() = s.network.domainName

    val selectedBaseUrl: String
        get() = s.network.selectedBaseUrl

    val useCustomMirrorSite: Boolean
        get() = s.network.useCustomMirrorSite

    val customMirrorSite: String
        get() = s.network.customMirrorSite

    val appendCustomMirrorPath: Boolean
        get() = s.network.appendCustomMirrorPath

    val useBuiltInHosts: Boolean
        get() = s.network.useBuiltInHosts

    var useBackupMediaCdn: Boolean
        get() = s.network.useBackupMediaCdn
        set(value) = AppDataStore.settings.set { it.copy(network = it.network.copy(useBackupMediaCdn = value)) }

    /** 备用 CDN 默认开的一次性迁移标记（2026-12-08）。 */
    var backupCdnDefaultMigrated: Boolean
        get() = s.network.backupCdnDefaultMigrated
        set(value) = AppDataStore.settings.set { it.copy(network = it.network.copy(backupCdnDefaultMigrated = value)) }

    var mediaCdnRegion: String
        get() = s.network.mediaCdnRegion
        set(value) = AppDataStore.settings.set { it.copy(network = it.network.copy(mediaCdnRegion = value)) }

    var mediaCdnCustomIp: String
        get() = s.network.mediaCdnCustomIp
        set(value) = AppDataStore.settings.set { it.copy(network = it.network.copy(mediaCdnCustomIp = value)) }

    /** 媒体 CDN 自动测速选最快开关（2026-12-05）。 */
    var mediaCdnAutoPick: Boolean
        get() = groupPrefs("hanme-hembed").autoPick
        set(value) = updateMediaGroup("hanme-hembed") { it.copy(autoPick = value) }

    /** 自动测速选出的最快节点 IP。 */
    var mediaCdnAutoIp: String
        get() = groupPrefs("hanme-hembed").autoIp
        set(value) = updateMediaGroup("hanme-hembed") { it.copy(autoIp = value) }

    /** 自动测速选出的最快节点所在区域。 */
    var mediaCdnAutoIpRegion: String
        get() = groupPrefs("hanme-hembed").autoRegion
        set(value) = updateMediaGroup("hanme-hembed") { it.copy(autoRegion = value) }
    // ---- 按组媒体偏好（站点+媒体域名分组，2026-12-28）----
    // 旧全局 hembed 字段保留为 hanme-hembed 组的兼容委托：读写都落到分组存储，
    // 迁移后旧字段不再是独立生效来源，保证现有调用点与真机已选 IP 不丢。
    private fun groupPrefs(groupKey: String): MediaCdnGroupPrefs = s.network.groupPrefs(groupKey)
    private fun setGroupPrefs(groupKey: String, prefs: MediaCdnGroupPrefs) {
        AppDataStore.settings.set { it.copy(network = it.network.withGroupPrefs(groupKey, prefs)) }
    }
    fun mediaGroup(groupKey: String): MediaCdnGroupPrefs = groupPrefs(groupKey)
    fun setMediaGroup(groupKey: String, prefs: MediaCdnGroupPrefs) = setGroupPrefs(groupKey, prefs)
    fun updateMediaGroup(groupKey: String, transform: (MediaCdnGroupPrefs) -> MediaCdnGroupPrefs) {
        setGroupPrefs(groupKey, transform(groupPrefs(groupKey)))
    }
    /** 当前站点（由当前主域名派生）。 */
    val currentSite: SiteKey get() = siteKeyOfUrl(baseUrl)
    /** 一次性迁移：旧全局 hembed 选择迁入 hanme-hembed 组（javchu 两组从空开始）。 */
    fun ensureMediaCdnGroupsMigrated() {
        if (s.network.mediaCdnGroupsMigrated) return
        AppDataStore.settings.set { cur ->
            val n = cur.network
            if (n.mediaCdnGroupsMigrated) return@set cur
            val legacy = MediaCdnGroupPrefs(
                manualIp = n.hembedManualIp,
                manualSource = n.hembedManualSource,
                manualSelectedAtMs = n.hembedManualSelectedAtMs,
                autoPick = n.mediaCdnAutoPick,
                autoIp = n.mediaCdnAutoIp,
                autoRegion = n.mediaCdnAutoIpRegion,
            )
            cur.copy(
                network = n.withGroupPrefs("hanme-hembed", legacy)
                    .copy(mediaCdnGroupsMigrated = true)
            )
        }
    }
    /** hembed 内置池手动点选 IP（hanme-hembed 组委托，兼容旧调用点）。 */
    var hembedManualIp: String
        get() = groupPrefs("hanme-hembed").manualIp
        set(value) = updateMediaGroup("hanme-hembed") { it.copy(manualIp = value) }
    /** 手动 IP 来源：builtin（内置池点选）/ manual-fill（手动补填）/ refresh（刷新发现）。 */
    var hembedManualSource: String
        get() = groupPrefs("hanme-hembed").manualSource
        set(value) = updateMediaGroup("hanme-hembed") { it.copy(manualSource = value) }
    /** 手动 IP 选中时间（毫秒），0=未选。 */
    var hembedManualSelectedAtMs: Long
        get() = groupPrefs("hanme-hembed").manualSelectedAtMs
        set(value) = updateMediaGroup("hanme-hembed") { it.copy(manualSelectedAtMs = value) }

    /** 诊断日志开关（2026-12-06）：开时把网络与播放流程记到 cacheDir/han1meviewer-diag.log，默认关。 */
    var diagLogEnabled: Boolean
        get() = s.network.diagLogEnabled
        set(value) = AppDataStore.settings.set { it.copy(network = it.network.copy(diagLogEnabled = value)) }

    /**
     * 某媒体分组当前生效 IP 列表：手动 > 自动。
     * hanme-hembed 组额外兜底全局自定义 IP / 区域预设（旧行为）；其余组为空走正常解析。
     */
    fun mediaCdnNodeIpsFor(groupKey: String): List<String> {
        val eff = groupPrefs(groupKey).effectiveIps
        if (eff.isNotEmpty()) return eff
        if (groupKey == "hanme-hembed") {
            val custom = mediaCdnCustomIp.trim()
            if (custom.isNotEmpty()) {
                return custom.split(',', ' ', '\n').map { it.trim() }.filter { it.isNotEmpty() }
            }
            val region = mediaCdnRegion
            if (region.isNotEmpty()) {
                return CDN_REGION_NODES.find { it.region == region }?.ips.orEmpty()
            }
        }
        return emptyList()
    }

    /**
     * 当前站点下、某媒体域名的生效 IP 列表（EchDoh/HDns 按组匹配用）。
     * 无对应组或组内无选择时返回空列表（走正常 DNS）。
     */
    fun mediaCdnNodeIpsForHost(host: String): List<String> {
        val group = mediaCdnGroupForHost(host, currentSite) ?: return emptyList()
        return mediaCdnNodeIpsFor(group.groupKey)
    }

    /**
     * 兼容旧调用：当前站点 hanme 时的 hembed 生效列表。
     * javchu 下解析 hembed 域名应走 mediaCdnNodeIpsForHost，新代码不要再用此属性。
     */
    val mediaCdnNodeIps: List<String>
        get() = mediaCdnNodeIpsFor("hanme-hembed")

    val customHostsData: String
        get() = s.network.customHostsData

    val useDoH: Boolean
        get() = s.network.useDoH

    val dohPreset: String
        get() = s.network.dohPreset

    val dohCustomUrl: String
        get() = s.network.dohCustomUrl

    val dohBootstrapIps: String
        get() = s.network.dohBootstrapIps

    val dohTimeoutSeconds: Int
        get() = s.network.dohTimeoutSeconds

    val proxyType: Int
        get() = s.network.proxyType

    val proxyIp: String
        get() = s.network.proxyIp

    val proxyPort: Int
        get() = s.network.proxyPort

    // 關鍵H幀 相關

    /** 倒计时提醒提前量，毫秒。 */
    val whenCountdownRemind: Int
        get() = s.hKeyframe.countdownRemindSec * 1_000

    val showCommentWhenCountdown: Boolean
        get() = s.hKeyframe.showCommentWhenCountdown

    val hKeyframesEnable: Boolean
        get() = s.hKeyframe.enabled

    val sharedHKeyframesEnable: Boolean
        get() = s.hKeyframe.sharedEnabled

    val sharedHKeyframesUseFirst: Boolean
        get() = s.hKeyframe.sharedUseFirst

    // MPV

    val mpvProfile: String
        get() = s.mpv.profile

    val enableGPUNextRenderer: Boolean
        get() = s.mpv.gpuNextRenderer

    val mpvInterpolation: Boolean
        get() = s.mpv.interpolation

    val mpvDeband: Boolean
        get() = s.mpv.deband

    val mpvFramedrop: Boolean
        get() = s.mpv.framedrop

    val mpvHwdec: String
        get() = s.mpv.hwdec

    val mpvCacheSecs: Int
        get() = s.mpv.cacheSecs

    val mpvTlsVerify: Boolean
        get() = s.mpv.tlsVerify

    val mpvNetworkTimeout: Int
        get() = s.mpv.networkTimeout

    val customMpvParams: String
        get() = s.mpv.customParams

    // 隐私 相關

    val isAnalyticsEnabled: Boolean
        get() = s.misc.analyticsEnabled

    val disablePredictiveBack: Boolean
        get() = s.misc.disablePredictiveBack

    val showExitConfirm: Boolean
        get() = s.misc.exitConfirm

    // 下载 相關

    val downloadCountLimit: Int
        get() = s.download.countLimit

    /** 限速档位下标，见 [com.yenaly.han1meviewer.logic.network.interceptor.SpeedLimitInterceptor.Companion.SPEED_BYTES] */
    val downloadSpeedLimitIndex: Int
        get() = s.download.speedLimitIndex

    val collapseDownloadedGroup: Boolean
        get() = s.download.collapseDownloadedGroup

    val downloadAutoGroup: Boolean
        get() = s.download.autoGroup

    val downloadGroupNameFromSeriesName: Boolean
        get() = s.download.groupNameFromSeriesName

    /** 未选择过时跟随[視頻標題語言][videoLanguage]。 */
    val downloadGroupNameTraditional: Boolean
        get() = s.download.groupNameTraditional ?: (videoLanguage == "zht")

    val isUsePrivateStorage: Boolean
        get() = s.download.usePrivateStorage

    val safDownloadPath: String?
        get() = s.download.safTreeUri

    /** 对应关系详见 [com.yenaly.han1meviewer.logic.network.interceptor.SpeedLimitInterceptor.Companion.SPEED_BYTES] */
    val downloadSpeedLimit: Long
        get() = SpeedLimitInterceptor.SPEED_BYTES[s.download.speedLimitIndex]
}
