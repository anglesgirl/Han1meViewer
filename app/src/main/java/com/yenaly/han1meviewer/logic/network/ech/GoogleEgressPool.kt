package com.yenaly.han1meviewer.logic.network.ech

/**
 * Google 国内出口 IP 候选（用户提供的《Google 出口IP清单》筛选，
 * 2026-10-07 实测：对每个 IP:443 发 SNI=www.google.com 的 TLS ClientHello，
 * 证书链有效 + 主机名匹配记可用；出口地区由 youtube.com 响应 gl 字段判定）。
 *
 * 筛选口径（保守）：仅保留状态=可用、出口地区为 HK/SG/JP/KR 的条目
 * （近距离非中国出口，直连延迟低）；US 组（20 个）不入池——距离远、
 * 登录链路无收益；未确认 1 个与不可用 2 个（106.3.147.131 证书异常 /
 * 106.14.119.120 超时）按原表注记排除。
 *
 * 这些 IP 是国内运营商/阿里云地址段上的 Google 镜像出口，SNI/证书仍按
 * 原域名（accounts.google.com 等）校验，与 hembed 固定 IP 同构：强制解析
 * 到候选 IP、失败自动试下一个。池内顺序：HK 在前（大陆直连通常可达），
 * 其次 SG/JP/KR。连通性最终以用户真机为准，Sandbox 透明代理测不准。
 */
object GoogleEgressPool {

    /** 出口地区标注（原表「出口地区」列）：HK/SG/JP/KR。 */
    data class Entry(val ip: String, val region: String)

    val ENTRIES: List<Entry> = listOf(
        Entry("218.12.74.235", "HK"), // 序号40 AS4837 联通骨干
        Entry("125.39.167.183", "HK"), // 序号41 AS4837 联通骨干
        Entry("218.12.74.209", "HK"), // 序号42 AS4837 联通骨干
        Entry("221.204.41.13", "HK"), // 序号43 AS4837 联通骨干
        Entry("39.91.170.233", "HK"), // 序号44 AS4837 联通骨干
        Entry("183.36.41.83", "HK"), // 序号45 AS4134 电信
        Entry("218.12.74.153", "HK"), // 序号46 AS4837 联通骨干
        Entry("111.62.159.233", "HK"), // 序号47 AS24547 移动
        Entry("111.32.216.94", "HK"), // 序号48 AS9808 移动
        Entry("60.28.201.34", "HK"), // 序号49 AS4837 联通骨干
        Entry("111.31.75.172", "HK"), // 序号50 AS9808 移动
        Entry("120.220.199.178", "HK"), // 序号51 AS9808 移动
        Entry("111.62.159.222", "HK"), // 序号52 AS24547 移动
        Entry("125.39.37.252", "HK"), // 序号53 AS4837 联通骨干
        Entry("123.56.17.10", "HK"), // 序号54 AS37963 阿里云
        Entry("111.32.192.206", "HK"), // 序号55 AS9808 移动
        Entry("221.194.179.97", "HK"), // 序号56 AS4837 联通骨干
        Entry("47.97.158.226", "HK"), // 序号57 AS37963 阿里云
        Entry("59.110.231.100", "HK"), // 序号58 AS37963 阿里云
        Entry("221.194.152.177", "HK"), // 序号59 AS4837 联通骨干
        Entry("111.62.159.253", "HK"), // 序号60 AS24547 移动
        Entry("180.213.185.16", "HK"), // 序号61 AS17638 电信
        Entry("182.40.119.17", "HK"), // 序号62 AS58540
        Entry("123.151.101.163", "HK"), // 序号63 AS58542
        Entry("120.240.171.194", "HK"), // 序号64 AS56040 移动
        Entry("180.213.57.136", "HK"), // 序号65 AS58542
        Entry("124.236.107.187", "HK"), // 序号66 AS134760 电信
        Entry("27.185.236.219", "HK"), // 序号67 AS134760 电信
        Entry("116.62.122.165", "HK"), // 序号68 AS37963 阿里云
        Entry("61.241.63.53", "HK"), // 序号69 AS135061
        Entry("111.32.216.104", "SG"), // 序号21 AS9808 移动
        Entry("106.75.28.133", "SG"), // 序号22 AS4808 联通
        Entry("218.12.74.231", "SG"), // 序号23 AS4837 联通骨干
        Entry("106.75.64.70", "SG"), // 序号24 AS4808 联通
        Entry("106.75.49.46", "SG"), // 序号25 AS4808 联通
        Entry("60.28.201.97", "SG"), // 序号26 AS4837 联通骨干
        Entry("114.55.237.22", "SG"), // 序号27 AS37963 阿里云
        Entry("121.43.177.167", "SG"), // 序号28 AS37963 阿里云
        Entry("47.103.34.63", "SG"), // 序号29 AS37963 阿里云
        Entry("121.43.177.34", "SG"), // 序号30 AS37963 阿里云
        Entry("180.213.57.167", "SG"), // 序号31 AS58542
        Entry("116.62.105.27", "SG"), // 序号32 AS37963 阿里云
        Entry("113.31.124.5", "SG"), // 序号33 AS17621 联通
        Entry("8.138.21.175", "SG"), // 序号34 AS37963 阿里云
        Entry("124.236.107.193", "SG"), // 序号35 AS134760 电信
        Entry("120.79.149.13", "SG"), // 序号36 AS37963 阿里云
        Entry("106.75.143.152", "SG"), // 序号37 AS58466 电信
        Entry("106.75.254.54", "SG"), // 序号38 AS4808 联通
        Entry("106.75.176.78", "SG"), // 序号39 AS58466 电信
        Entry("106.75.49.9", "JP"), // 序号70 AS4808 联通
        Entry("106.75.73.203", "JP"), // 序号71 AS4808 联通
        Entry("106.75.33.25", "JP"), // 序号72 AS4808 联通
        Entry("113.31.116.229", "JP"), // 序号73 AS17621 联通
        Entry("39.105.64.63", "JP"), // 序号74 AS37963 阿里云
        Entry("113.31.108.40", "JP"), // 序号75 AS17621 联通
        Entry("113.31.111.112", "JP"), // 序号76 AS17621 联通
        Entry("106.75.169.206", "JP"), // 序号77 AS58466 电信
        Entry("106.75.182.197", "JP"), // 序号78 AS58466 电信
        Entry("106.75.130.130", "JP"), // 序号79 AS58466 电信
        Entry("106.75.30.76", "KR"), // 序号80 AS4808 联通
        Entry("113.31.105.158", "KR"), // 序号81 AS17621 联通
        Entry("106.75.129.146", "KR"), // 序号82 AS58466 电信

    )

    /** 全部候选 IPv4（HK 优先排列），强制解析时按序尝试。 */
    val IPS: List<String> = ENTRIES.map { it.ip }

    /**
     * Google 登录流程域名后缀（统一强制解析）：真机第一版只认 8 个精确域名，
     * 邮箱页能打开、点「下一步」后卡住——后续密码页/校验/重验证码会请求
     * clients6.google.com、ogads-pa.clients6.google.com、www.google.com、
     * *.googleusercontent.com 等未列入集合的子域，WebView 原生直连即被重置。
     * 改为后缀匹配整族覆盖（登录链路内出现的 Google 域名全走国内出口候选 IP，
     * SNI/证书仍按原域名），避免再逐个漏子域。
     *
     * 注意与站点/媒体域隔离：hanme/javchu 主域名与 hembed 媒体域不在这些
     * 后缀内，永不误吞。
     */
    val GOOGLE_HOST_SUFFIXES: List<String> = listOf(
        "google.com",
        "googleapis.com",
        "gstatic.com",
        "googleusercontent.com",
        "googlevideo.com",
        // REC2 冷登录实测必经：选其他账号后 CheckCookie 之后主框架跳
        // accounts.youtube.com/accounts/SetSID 同步会话（youtube.com 后缀
        // 不在上面五族内，录制前漏覆盖、原生直连必被重置）。
        "youtube.com",
    )

    /** 后缀匹配：host 等于后缀或以 `.后缀` 结尾即命中（精确域名集合的超集）。 */
    fun isGoogleHost(host: String): Boolean {
        val normalized = host.trim().trimEnd('.').lowercase(java.util.Locale.ROOT)
        if (normalized.isEmpty()) return false
        return GOOGLE_HOST_SUFFIXES.any { suffix ->
            normalized == suffix || normalized.endsWith(".$suffix")
        }
    }

    /**
     * 本地转发路由前缀：按后缀族而非具体域名编路（`/go/<host>/...`），
     * 新子域无需枚举即可进本地转发；[LocalLoginProxy] 据此前缀还原真实 host。
     */
    const val GOOGLE_ROUTE_PREFIX = "/__google__"

    /** 是否本地转发里的 Google 前缀路径（路径首段为真实 Google host）。 */
    fun googleHostFromLocalPath(pathOnly: String): String? {
        val trimmed = pathOnly.trimStart('/')
        val parts = trimmed.split('/', limit = 3)
        if (parts.size < 2 || parts[0] != GOOGLE_ROUTE_PREFIX.trimStart('/')) return null
        val host = parts[1].trim().lowercase(java.util.Locale.ROOT)
        return host.takeIf { isGoogleHost(it) }
    }
}
