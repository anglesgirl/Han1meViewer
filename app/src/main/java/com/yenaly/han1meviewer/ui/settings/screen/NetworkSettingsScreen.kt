package com.yenaly.han1meviewer.ui.settings.screen

import android.content.Context
import android.content.Intent
import android.os.Parcelable
import android.util.Log
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.FilterChip
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import com.yenaly.han1meviewer.R
import com.yenaly.han1meviewer.logic.network.DohConfig
import com.yenaly.han1meviewer.logic.network.HProxySelector
import com.yenaly.han1meviewer.logic.network.ech.AliyunDoh
import com.yenaly.han1meviewer.logic.network.ech.BuiltinHembedIp
import com.yenaly.han1meviewer.logic.network.ech.CdnSpeedResult
import com.yenaly.han1meviewer.logic.network.ech.CdnSpeedTester
import com.yenaly.han1meviewer.logic.network.ech.DiagLog
import com.yenaly.han1meviewer.logic.network.ech.HembedBuiltinPool
import com.yenaly.han1meviewer.logic.prefs.Preferences
import com.yenaly.han1meviewer.ui.component.dialog.ChoiceDialog
import com.yenaly.han1meviewer.ui.component.dialog.ConfirmDialog
import com.yenaly.han1meviewer.ui.component.feedback.GlobalToasts
import com.yenaly.han1meviewer.ui.component.settings.SettingNavigationItem
import com.yenaly.han1meviewer.ui.component.settings.SettingSwitchItem
import com.yenaly.han1meviewer.ui.component.settings.SettingsGroupTitle
import com.yenaly.han1meviewer.ui.component.list.lazy.LazyColumn
import com.yenaly.han1meviewer.ui.component.preview.ComponentPreview
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.parcelize.Parcelize
import android.net.ConnectivityManager
import java.net.NetworkInterface

data class NetworkSettingsUiState(
    val domainName: String,
    val domainDisplay: String,
    val proxySummary: String,
    val useBuiltInHosts: Boolean,
    val useBackupMediaCdn: Boolean,
    val mediaCdnRegionSummary: String,
    val useCustomMirrorSite: Boolean,
    val customMirrorSite: String,
    val appendCustomMirrorPath: Boolean,
    val useDoH: Boolean,
    val dohSummary: String,
    val delaySummary: String,
)

data class DelayResultUi(
    val ip: String,
    val delay: Int,
)

data class DohTestResultUi(
    val host: String,
    val ips: List<String>,
    val delay: Int,
    val message: String,
)

enum class ProxyTypeOption(val value: Int) {
    Direct(HProxySelector.TYPE_DIRECT),
    System(HProxySelector.TYPE_SYSTEM),
    Http(HProxySelector.TYPE_HTTP),
    Socks(HProxySelector.TYPE_SOCKS),
}

/** 网络设置页的编辑类对话框；同一时刻只会出现一个，可随配置变更保存。 */
@Parcelize
private sealed interface NetworkEditDialog : Parcelable {
    @Parcelize data object Domain : NetworkEditDialog
    @Parcelize data object Proxy : NetworkEditDialog
    @Parcelize data object Doh : NetworkEditDialog
    @Parcelize data object CustomHosts : NetworkEditDialog
    @Parcelize data object CustomMirrorSite : NetworkEditDialog
    @Parcelize data object Preset : NetworkEditDialog
    @Parcelize data object MediaCdnRegion : NetworkEditDialog
}

@Composable
fun NetworkSettingsScreen(
    state: NetworkSettingsUiState,
    domainOptions: List<Pair<String, String>>,
    currentHost: String,
    delayResults: List<DelayResultUi>,
    isDelayTesting: Boolean,
    proxyType: Int,
    proxyIp: String,
    proxyPort: Int,
    dohEnabled: Boolean,
    dohPreset: String,
    dohCustomUrl: String,
    dohBootstrapIps: String,
    dohTimeoutSeconds: Int,
    dohTestResults: List<DohTestResultUi>,
    isDohTesting: Boolean,
    useCustomMirrorSite: Boolean,
    customMirrorSite: String,
    appendCustomMirrorPath: Boolean,
    customMirrorTestResult: String?,
    isCustomMirrorTesting: Boolean,
    onDomainChange: (String) -> Unit,
    onSaveCustomMirrorSite: (Boolean, String, Boolean) -> Unit,
    onTestCustomMirrorSite: (String, Boolean) -> Unit,
    useBackupMediaCdn: Boolean,
    onUseBackupMediaCdnChange: (Boolean) -> Unit,
    onMediaCdnRegionChange: (String) -> Unit,
    onUseBuiltInHostsChange: (Boolean) -> Unit,
    onSaveCustomHosts: (String) -> Unit,
    onSaveDohSettings: (Boolean, String, String, String, Int) -> Unit,
    onOpenDelayTest: () -> Unit,
    customHostsData: String,
    onOpenDohTest: () -> Unit,
    onDismissDelayTest: () -> Unit,
    onDismissDohTest: () -> Unit,
    onApplyProxy: (Int, String, Int) -> Unit,
    onOpenApplyDeepLinks: () -> Unit,
) {
    // 本页编辑类对话框互斥，用一个可保存的 sealed 状态代替一组布尔
    var dialog by rememberSaveable { mutableStateOf<NetworkEditDialog?>(null) }

    if (dialog == NetworkEditDialog.Domain) {
        NetworkChoiceDialog(
            title = stringResource(R.string.domain_name),
            selectedValue = state.domainName,
            options = domainOptions,
            onDismiss = { dialog = null },
            onSelect = {
                dialog = null
                onDomainChange(it)
            },
        )
    }

    if (dialog == NetworkEditDialog.Proxy) {
        ProxyDialog(
            initialType = proxyType,
            initialIp = proxyIp,
            initialPort = proxyPort,
            onDismiss = { dialog = null },
            onConfirm = { type, ip, port ->
                dialog = null
                onApplyProxy(type, ip, port)
            },
        )
    }

    if (dialog == NetworkEditDialog.Doh) {
        DohDialog(
            enabled = dohEnabled,
            preset = dohPreset,
            customUrl = dohCustomUrl,
            bootstrapIps = dohBootstrapIps,
            timeoutSeconds = dohTimeoutSeconds,
            onDismiss = { dialog = null },
            onConfirm = { enabled, preset, url, bootstrapIps, timeout ->
                dialog = null
                onSaveDohSettings(enabled, preset, url, bootstrapIps, timeout)
            },
        )
    }

    if (dialog == NetworkEditDialog.CustomHosts) {
        CustomHostsDialog(
            currentData = customHostsData,
            onDismiss = { dialog = null },
            onConfirm = { data ->
                dialog = null
                onSaveCustomHosts(data)
            },
        )
    }

    if (dialog == NetworkEditDialog.CustomMirrorSite) {
        CustomMirrorSiteDialog(
            enabled = useCustomMirrorSite,
            currentUrl = customMirrorSite,
            appendPath = appendCustomMirrorPath,
            testResult = customMirrorTestResult,
            isTesting = isCustomMirrorTesting,
            onDismiss = { dialog = null },
            onConfirm = { enabled, url, appendPath ->
                dialog = null
                onSaveCustomMirrorSite(enabled, url, appendPath)
            },
            onTest = onTestCustomMirrorSite,
        )
    }

    if (dialog == NetworkEditDialog.MediaCdnRegion) {
        MediaCdnRegionDialog(
            onDismiss = { dialog = null },
            onSelectRegion = { region ->
                dialog = null
                onMediaCdnRegionChange(region)
            },
        )
    }

    if (isDelayTesting) {
        DelayTestDialog(
            currentHost = currentHost,
            results = delayResults,
            onDismiss = onDismissDelayTest,
        )
    }

    if (isDohTesting) {
        DohTestDialog(
            currentHost = currentHost,
            results = dohTestResults,
            onDismiss = onDismissDohTest,
        )
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        item { SettingsGroupTitle(stringResource(R.string.network_group_site)) }

        item {
            SettingNavigationItem(
                title = stringResource(R.string.domain_name),
                valueText = state.domainDisplay,
                valueBelowTitle = true,
                iconRes = R.drawable.ic_baseline_language_24,
                onClick = { dialog = NetworkEditDialog.Domain },
            )
        }

        item {
            SettingNavigationItem(
                title = stringResource(R.string.custom_mirror_site),
                summary = if (useCustomMirrorSite && customMirrorSite.isNotBlank()) customMirrorSite else stringResource(R.string.custom_mirror_site_short),
                iconRes = R.drawable.baseline_add_link_24,
                onClick = { dialog = NetworkEditDialog.CustomMirrorSite },
            )
        }

        item {
            SettingNavigationItem(
                title = stringResource(R.string.proxy),
                summary = state.proxySummary,
                iconRes = R.drawable.baseline_vpn_24,
                onClick = { dialog = NetworkEditDialog.Proxy },
            )
        }

        item { SettingsGroupTitle(stringResource(R.string.network_group_media)) }

        item {
            SettingNavigationItem(
                title = stringResource(R.string.media_cdn_region),
                // 优先级与实际生效一致：内置池手动固定 IP > 自动测速最快 IP > 其他摘要。
                // 此前这里只看自动字段，手动已写入时仍显示自动 IP，造成“定不住”的误判。
                valueText = if (Preferences.hembedManualIp.isNotBlank()) {
                    state.mediaCdnRegionSummary
                } else if (Preferences.mediaCdnAutoPick && Preferences.mediaCdnAutoIp.isNotBlank()) {
                    stringResource(
                        R.string.media_cdn_auto_pick_summary,
                        Preferences.mediaCdnAutoIpRegion,
                        Preferences.mediaCdnAutoIp,
                    )
                } else {
                    state.mediaCdnRegionSummary
                },
                valueBelowTitle = true,
                iconRes = R.drawable.baseline_speed_24,
                onClick = { dialog = NetworkEditDialog.MediaCdnRegion },
            )
        }

        item {
            SettingSwitchItem(
                title = stringResource(R.string.use_backup_media_cdn),
                summary = stringResource(R.string.use_backup_media_cdn_short),
                checked = useBackupMediaCdn,
                iconRes = R.drawable.ic_ext_link,
                onCheckedChange = onUseBackupMediaCdnChange,
            )
        }

        item { SettingsGroupTitle(stringResource(R.string.network_group_diag)) }

        item {
            var diagLog by rememberSaveable { mutableStateOf(Preferences.diagLogEnabled) }
            SettingSwitchItem(
                title = stringResource(R.string.diag_log),
                summary = stringResource(R.string.diag_log_short),
                checked = diagLog,
                iconRes = R.drawable.ic_baseline_list_24,
                onCheckedChange = {
                    diagLog = it
                    if (it) {
                        // 先开偏好再写行：DiagLog 每次实时读偏好，顺序反了这行就记不上。
                        Preferences.diagLogEnabled = true
                        DiagLog.log("diag", "=== diag log started ===")
                    } else {
                        DiagLog.log("diag", "=== diag log stopped ===")
                        Preferences.diagLogEnabled = false
                    }
                },
            )
        }

        item {
            val context = LocalContext.current
            SettingNavigationItem(
                title = stringResource(R.string.share_diag_log),
                summary = stringResource(R.string.share_diag_log_summary),
                iconRes = R.drawable.baseline_share_24,
                onClick = {
                    if (!DiagLog.hasContent()) {
                        GlobalToasts.show(
                            context.getString(R.string.diag_log_empty),
                            level = GlobalToasts.ToastLevel.WARNING,
                        )
                    } else {
                        shareDiagLogFile(context)
                    }
                },
            )
        }

        item { SettingsGroupTitle(stringResource(R.string.builtin_dns)) }

        item {
            SettingSwitchItem(
                title = stringResource(R.string.use_built_in_hosts),
                summary = stringResource(R.string.use_built_in_hosts_short),
                checked = state.useBuiltInHosts,
                iconRes = R.drawable.baseline_hosts_24,
                onCheckedChange = onUseBuiltInHostsChange,
            )
        }

        item {
            SettingNavigationItem(
                title = stringResource(R.string.custom_hosts),
                summary = if (customHostsData.isBlank()) stringResource(R.string.custom_hosts_empty_summary) else customHostsData.take(60),
                iconRes = R.drawable.baseline_edit_24,
                onClick = { dialog = NetworkEditDialog.CustomHosts },
            )
        }

        item {
            SettingNavigationItem(
                title = stringResource(R.string.use_doh),
                summary = state.dohSummary,
                iconRes = R.drawable.baseline_doh_24,
                onClick = { dialog = NetworkEditDialog.Doh },
            )
        }

        item { SettingsGroupTitle(stringResource(R.string.debug)) }

        item {
            SettingNavigationItem(
                title = stringResource(R.string.view_node_latency),
                summary = state.delaySummary,
                iconRes = R.drawable.baseline_delay_24,
                onClick = onOpenDelayTest,
            )
        }

        item {
            SettingNavigationItem(
                title = stringResource(R.string.test_doh),
                summary = stringResource(R.string.test_doh_summary),
                iconRes = R.drawable.baseline_doh_24,
                onClick = onOpenDohTest,
            )
        }

        item {
            SettingNavigationItem(
                title = stringResource(R.string.apply_deep_links),
                summary = stringResource(R.string.apply_deep_links_summary),
                iconRes = R.drawable.baseline_add_link_24,
                onClick = onOpenApplyDeepLinks,
            )
        }
    }
}

@Composable
private fun NetworkChoiceDialog(
    title: String,
    selectedValue: String,
    options: List<Pair<String, String>>,
    onDismiss: () -> Unit,
    onSelect: (String) -> Unit,
) {
    ChoiceDialog(
        title = title,
        options = options,
        selectedValue = selectedValue,
        onDismiss = onDismiss,
        onSelect = onSelect,
    )
}

private enum class MediaCdnTab { ALIYUN, BUILTIN }

private enum class BuiltinFilter {
    ALL, REACHABLE, IPV4, IPV6
}

/**
 * 单行 IP 选择（弹窗完整版与启动快速版共用）：单选圈 + IP + 地域/状态 + TCP 延迟，
 * 最快与上次标记。延迟颜色口径与弹窗既有实现一致（<300 绿、≤1000 黄、余红）。
 */
@Composable
fun CdnIpRow(
    ip: String,
    subtitle: String? = null,
    latencyMs: Long? = null,
    tested: Boolean = true,
    isFastest: Boolean = false,
    isLast: Boolean = false,
    selected: Boolean,
    onClick: () -> Unit,
) {
    val fastestText = stringResource(R.string.media_cdn_fastest)
    val lastText = stringResource(R.string.media_cdn_quick_last)
    val timeoutText = stringResource(R.string.media_cdn_latency_timeout)
    Row(
        Modifier.fillMaxWidth()
            .selectable(selected = selected, onClick = onClick)
            .padding(horizontal = 8.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RadioButton(selected = selected, onClick = onClick)
        Spacer(Modifier.width(8.dp))
        Column(Modifier.weight(1f)) {
            Text(ip, color = if (isFastest) Color(0xFF4CAF50) else Color.Unspecified, style = MaterialTheme.typography.bodyMedium)
            if (!subtitle.isNullOrBlank()) {
                Text(subtitle, style = MaterialTheme.typography.bodySmall, color = Color.Gray)
            }
        }
        if (isLast) {
            Text(lastText, color = Color.Gray, style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(end = 8.dp))
        }
        if (isFastest) {
            Text(fastestText, color = Color(0xFF4CAF50), style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(end = 8.dp))
        }
        Text(
            text = when {
                !tested -> "..."
                latencyMs == null -> timeoutText
                else -> "${latencyMs}ms"
            },
            color = when {
                !tested || latencyMs == null -> Color.Gray
                isFastest || latencyMs < 300 -> Color(0xFF4CAF50)
                latencyMs <= 1000 -> Color(0xFFFFA000)
                else -> Color(0xFFF44336)
            },
            style = MaterialTheme.typography.bodyMedium,
        )
    }
}

// 内置池测速结果内存缓存：30 分钟内复用；网络签名变化自动失效。
private object BuiltinProbeCache {
    const val TTL_MS = 30 * 60 * 1000L
    @Volatile var results: Map<String, Long?>? = null
    @Volatile var testedAtMs: Long = 0L
    @Volatile var netSignature: String = ""
}

fun currentNetSignature(context: Context): String {
    val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
    val active = cm?.activeNetwork
    val caps = active?.let { cm.getNetworkCapabilities(it) }
    val transports = listOf(
        "wifi" to (caps?.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI) == true),
        "cell" to (caps?.hasTransport(android.net.NetworkCapabilities.TRANSPORT_CELLULAR) == true),
        "eth" to (caps?.hasTransport(android.net.NetworkCapabilities.TRANSPORT_ETHERNET) == true),
    ).filter { it.second }.joinToString(",") { it.first }
    val op = runCatching {
        (context.getSystemService(Context.TELEPHONY_SERVICE) as? android.telephony.TelephonyManager)
            ?.networkOperatorName.orEmpty()
    }.getOrDefault("")
    val v6 = runCatching {
        NetworkInterface.getNetworkInterfaces()?.toList().orEmpty()
            .flatMap { it.interfaceAddresses.orEmpty() }
            .any { it.address?.let { a -> !a.isLoopbackAddress && a.hostAddress?.contains(':') == true } == true }
    }.getOrDefault(false)
    return "$transports|$op|v6=$v6"
}

@Composable
fun MediaCdnRegionDialog(
    onDismiss: () -> Unit,
    onSelectRegion: (String) -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    // 按当前站取组：javchu 编辑 javchu-hembed，hanme 编辑 hanme-hembed。
    val dlgGroupKeyInit = when (Preferences.currentSite) {
        com.yenaly.han1meviewer.constant.SiteKey.JAVCHU -> "javchu-hembed"
        else -> "hanme-hembed"
    }
    val dlgInit = Preferences.mediaGroup(dlgGroupKeyInit)
    val currentManual = dlgInit.manualIp.trim()
    // 默认页签：停在当前生效来源对应的页签，没有生效则停阿里云页签。
    var tab by remember {
        mutableStateOf(
            when {
                currentManual.isNotEmpty() -> MediaCdnTab.BUILTIN
                dlgInit.autoPick && dlgInit.autoIp.isNotBlank() -> MediaCdnTab.ALIYUN
                else -> MediaCdnTab.ALIYUN
            }
        )
    }
    var selectedAliyun by remember { mutableStateOf<String?>(null) }
    var selectedBuiltin by remember { mutableStateOf(currentManual.takeIf { it.isNotEmpty() }) }
    var autoSelected by remember { mutableStateOf(false) }
    // 用户是否已手动点选过（分来源）：测速完成回调据此决定要不要覆盖预选，
    // 避免用户刚点选的项被随后到达的测速结果改掉。每次重新测速开始时清零。
    var aliyunUserPicked by remember { mutableStateOf(false) }
    var builtinUserPicked by remember { mutableStateOf(false) }
    // 内置池列表滚动状态须 hoisted 到组合顶层：原先 LazyColumn 用默认内部状态，
    // 测速完成排序变化后位置停留在旧索引（中间段），预选/最快行被滚出可见区。
    val builtinListState = rememberLazyListState()
    // 测速完成/预选变化后要滚动到的目标 IP（null=滚到顶部）；由 LaunchedEffect 消费。
    var builtinScrollTarget by remember { mutableStateOf<String?>(null) }

    // ---- 阿里云页签状态 ----
    var resolvedIps by remember { mutableStateOf<List<String>>(emptyList()) }
    // 不可变快照整体替换，禁止原地增删改：进度回调在 IO 线程触发，
    // 若直接改 mutableStateListOf 会与组合/筛选迭代并发修改而抛 CME。
    var aliyunResults by remember { mutableStateOf<List<CdnSpeedResult>>(emptyList()) }
    var resolving by remember { mutableStateOf(false) }
    var resolveFailed by remember { mutableStateOf<String?>(null) }
    var aliyunTesting by remember { mutableStateOf(false) }
    var aliyunJob by remember { mutableStateOf<Job?>(null) }

    // ---- 内置池页签状态 ----
    var builtinResults by remember { mutableStateOf<List<CdnSpeedResult>>(emptyList()) }
    var builtinTesting by remember { mutableStateOf(false) }
    var builtinJob by remember { mutableStateOf<Job?>(null) }
    var builtinDone by remember { mutableIntStateOf(0) }
    var builtinFilter by remember { mutableStateOf(BuiltinFilter.ALL) }
    var regionFilter by remember { mutableStateOf<String?>(null) }
    var extraCandidates by remember { mutableStateOf<List<BuiltinHembedIp>>(emptyList()) }
    var manualIpText by remember { mutableStateOf("") }
    var manualIpResult by remember { mutableStateOf<CdnSpeedResult?>(null) }
    var manualTesting by remember { mutableStateOf(false) }
    var showManualFill by remember { mutableStateOf(false) }
    var refreshingPool by remember { mutableStateOf(false) }

    val allBuiltin: List<BuiltinHembedIp> = remember(extraCandidates) {
        (HembedBuiltinPool.IPS + extraCandidates).distinctBy { it.ip }
    }
    // builtinResults 已是不可变快照，组合内直接按快照建索引，不再复制 mutable 列表。
    val resultByIp: Map<String, CdnSpeedResult> = remember(builtinResults) {
        builtinResults.associateBy { it.ip }
    }
    val fastestBuiltin = remember(builtinResults) { CdnSpeedTester.fastest(builtinResults) }
    val fastestAliyun = remember(aliyunResults) { CdnSpeedTester.fastest(aliyunResults) }

    // 用不可变方式并入一条结果：先在当前快照副本上改，再整体替换 state。
    // 回调本身已由 CdnSpeedTester 切回调用方协程（Main），这里只做快照替换。
    fun upsertAliyun(r: CdnSpeedResult) {
        val next = aliyunResults.toMutableList()
        val idx = next.indexOfFirst { it.ip == r.ip }
        if (idx >= 0) next[idx] = r else next.add(r)
        aliyunResults = next
    }

    fun upsertBuiltin(r: CdnSpeedResult) {
        val next = builtinResults.toMutableList()
        val idx = next.indexOfFirst { it.ip == r.ip }
        if (idx >= 0) next[idx] = r else next.add(r)
        builtinResults = next
        builtinDone = next.size
    }

    fun builtinSorted(): List<BuiltinHembedIp> {
        // 在快照副本上排序/筛选，组合迭代的列表不原地改。
        val snapshotResults = builtinResults
        val snapshotMap = snapshotResults.associateBy { it.ip }
        val sorted = allBuiltin.toList().sortedWith(
            compareBy<BuiltinHembedIp> { snapshotMap[it.ip]?.latencyMs == null && snapshotMap.containsKey(it.ip) }
                .thenBy { snapshotMap[it.ip]?.latencyMs ?: Long.MAX_VALUE }
                .thenBy { it.ip }
        )
        return sorted.filter { item ->
            val r = snapshotMap[item.ip]
            val passFilter = when (builtinFilter) {
                BuiltinFilter.ALL -> true
                BuiltinFilter.REACHABLE -> r?.latencyMs != null
                BuiltinFilter.IPV4 -> !item.isV6
                BuiltinFilter.IPV6 -> item.isV6
            }
            val passRegion = regionFilter == null || item.regionZh == regionFilter
            passFilter && passRegion
        }
    }

    fun startAliyunResolveAndTest() {
        if (resolving || aliyunTesting) return
        resolving = true
        resolveFailed = null
        resolvedIps = emptyList()
        aliyunResults = emptyList()
        selectedAliyun = null
        aliyunUserPicked = false
        aliyunJob = scope.launch {
            val ips = runCatching {
                withContext(Dispatchers.IO) { AliyunDoh.resolveMediaCdnIps() }
            }.getOrElse {
                Log.w("HY-CDN", "aliyun resolve failed", it)
                resolving = false
                resolveFailed = it.message ?: it.javaClass.simpleName
                return@launch
            }
            resolving = false
            if (ips.isEmpty()) {
                resolveFailed = ""
                return@launch
            }
            resolvedIps = ips
            aliyunTesting = true
            val sorted = CdnSpeedTester.testPairs(
                pairs = ips.map { AliyunDoh.RESOLVE_REGION to it },
                onResult = { r ->
                    upsertAliyun(r)
                    // 测速中途预选当前最快（边测边收敛），但不覆盖用户已手动点选的项。
                    if (!aliyunUserPicked) {
                        CdnSpeedTester.fastest(aliyunResults)?.let { f -> selectedAliyun = f.ip }
                    }
                },
            )
            aliyunTesting = false
            // 完成回调：预选最终最快，除非用户在本轮测速中已手动点选。
            if (!aliyunUserPicked) {
                CdnSpeedTester.fastest(sorted)?.let { selectedAliyun = it.ip }
            }
        }
    }

    fun startBuiltinTest(force: Boolean = false) {
        if (builtinTesting) return
        val signature = currentNetSignature(context)
        val cached = BuiltinProbeCache.results
        val cacheFresh = cached != null &&
            System.currentTimeMillis() - BuiltinProbeCache.testedAtMs < BuiltinProbeCache.TTL_MS &&
            BuiltinProbeCache.netSignature == signature
        if (!force && cacheFresh && cached != null) {
            val fromCache = cached.map { (ip, ms) ->
                val info = allBuiltin.firstOrNull { it.ip == ip }
                CdnSpeedResult(info?.regionZh ?: "地域未知", ip, ms)
            }
            builtinResults = fromCache
            builtinDone = fromCache.size
            // 缓存命中不重测：有上次手动选择时保留上次（原规则），否则预选缓存最快。
            // 原代码读的是组合期旧 fastestBuiltin（赋值前为空），预选实际从未生效。
            if (!builtinUserPicked && selectedBuiltin == null) {
                CdnSpeedTester.fastest(fromCache)?.let { selectedBuiltin = it.ip }
            }
            builtinScrollTarget = selectedBuiltin
            return
        }
        builtinResults = emptyList()
        builtinDone = 0
        // 新一轮实测开始：清手动标记，本轮完成后预选新的最快（用户期望）。
        builtinUserPicked = false
        builtinTesting = true
        builtinJob = scope.launch {
            val sorted = CdnSpeedTester.testPairs(
                pairs = allBuiltin.map { it.regionZh to it.ip },
                onResult = { r ->
                    upsertBuiltin(r)
                },
            )
            builtinTesting = false
            builtinDone = sorted.size
            BuiltinProbeCache.results = sorted.associate { it.ip to it.latencyMs }
            BuiltinProbeCache.testedAtMs = System.currentTimeMillis()
            BuiltinProbeCache.netSignature = signature
            // 完成回调：预选本轮最快，除非用户在本轮测速中已手动点选；并请求滚到选中项。
            if (!builtinUserPicked) {
                CdnSpeedTester.fastest(sorted)?.let { selectedBuiltin = it.ip }
            }
            builtinScrollTarget = selectedBuiltin
        }
    }

    fun refreshPool() {
        if (refreshingPool || builtinTesting) return
        refreshingPool = true
        scope.launch {
            val found = mutableSetOf<String>()
            repeat(6) {
                runCatching { withContext(Dispatchers.IO) { AliyunDoh.resolveMediaCdnIps() } }
                    .getOrDefault(emptyList()).forEach { found.add(it) }
            }
            val known = allBuiltin.map { it.ip }.toSet()
            val fresh = found.filter { it !in known }.map { ip ->
                val info = HembedBuiltinPool.byIp(ip)
                info ?: BuiltinHembedIp(ip, "", "地域未知", "Unknown", "", "", 0, "", ip.contains(':'))
            }
            if (fresh.isNotEmpty()) {
                extraCandidates = (extraCandidates + fresh).distinctBy { it.ip }
                // 追加的新 IP 立刻 TCP 测并并入结果
                val sortedNew = CdnSpeedTester.testPairs(pairs = fresh.map { it.regionZh to it.ip })
                sortedNew.forEach { r ->
                    upsertBuiltin(r)
                }
            }
            refreshingPool = false
        }
    }

    fun testManualIp() {
        val ip = manualIpText.trim()
        if (ip.isEmpty() || manualTesting) return
        manualTesting = true
        scope.launch {
            val ms = CdnSpeedTester.testSingle(ip)
            manualIpResult = CdnSpeedResult("手动补填", ip, ms)
            if (ms != null) selectedBuiltin = ip
            manualTesting = false
        }
    }

    LaunchedEffect(Unit) {
        startAliyunResolveAndTest()
        startBuiltinTest(force = false)
    }

    // 测速完成/缓存命中后把内置池列表滚到选中项：builtinScrollTarget 非空且在
    // 当前筛选结果中时滚到该索引；被筛选过滤掉或为空时滚到顶部。
    // 用 snapshotFlow 等当前筛选列表就绪后再滚，避免列表尚未按新结果排序时滚错位置。
    LaunchedEffect(builtinScrollTarget, builtinFilter, regionFilter) {
        val target = builtinScrollTarget ?: return@LaunchedEffect
        val idx = builtinSorted().indexOfFirst { it.ip == target }
        if (idx >= 0) {
            runCatching { builtinListState.animateScrollToItem(idx) }
        } else {
            runCatching { builtinListState.animateScrollToItem(0) }
        }
    }

    // 切筛选条件时回滚到顶部（或选中项）：不再停留在旧排序下的中间位置。
    LaunchedEffect(builtinFilter, regionFilter) {
        val target = builtinScrollTarget
        val idx = if (target == null) -1 else builtinSorted().indexOfFirst { it.ip == target }
        runCatching {
            if (idx >= 0) builtinListState.animateScrollToItem(idx)
            else builtinListState.animateScrollToItem(0)
        }
    }

    fun selectNoPin() {
        // 只清当前站 hembed 组的自动/手动层，不动另一站与视频组。
        val key = when (Preferences.currentSite) {
            com.yenaly.han1meviewer.constant.SiteKey.JAVCHU -> "javchu-hembed"
            else -> "hanme-hembed"
        }
        Preferences.updateMediaGroup(key) {
            it.copy(manualIp = "", manualSource = "", manualSelectedAtMs = 0L, autoPick = false, autoIp = "", autoRegion = "")
        }
        onSelectRegion("")
    }

    fun currentSelection(): Pair<MediaCdnTab, String?> = when (tab) {
        MediaCdnTab.ALIYUN -> tab to selectedAliyun
        MediaCdnTab.BUILTIN -> tab to (selectedBuiltin ?: manualIpResult?.ip?.takeIf { manualIpResult?.latencyMs != null })
    }

    val (selTab, selIp) = currentSelection()
    val canConfirm = !autoSelected && selIp != null

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.media_cdn_region)) },
        text = {
            Column {
                // 当前生效摘要
                // 按当前站分组摘要：hanme 看 hanme-hembed，javchu 两组分别显示。
                // 弹窗内编辑当前站 hembed 组（视频 cdn2020 组降级只读，见下方说明）。
                val dlgGroupKey = when (Preferences.currentSite) {
                    com.yenaly.han1meviewer.constant.SiteKey.JAVCHU -> "javchu-hembed"
                    else -> "hanme-hembed"
                }
                val dlgPrefs = Preferences.mediaGroup(dlgGroupKey)
                val summary = when {
                    dlgPrefs.manualIp.isNotBlank() ->
                        stringResource(R.string.media_cdn_current_manual, dlgPrefs.manualIp, dlgPrefs.manualSource)
                    dlgPrefs.autoPick && dlgPrefs.autoIp.isNotBlank() ->
                        stringResource(R.string.media_cdn_current_auto, dlgPrefs.autoRegion, dlgPrefs.autoIp)
                    Preferences.mediaCdnNodeIpsFor(dlgGroupKey).isNotEmpty() ->
                        stringResource(R.string.media_cdn_current_pinned, Preferences.mediaCdnNodeIpsFor(dlgGroupKey).joinToString())
                    else -> stringResource(R.string.media_cdn_current_none)
                }
                Text(summary, style = MaterialTheme.typography.bodySmall, color = Color.Gray)
                Spacer(Modifier.height(8.dp))
                if (Preferences.currentSite == com.yenaly.han1meviewer.constant.SiteKey.JAVCHU) {
                    Text(
                        stringResource(R.string.media_cdn_degraded_note),
                        style = MaterialTheme.typography.bodySmall,
                        color = Color.Gray,
                        modifier = Modifier.padding(bottom = 8.dp),
                    )
                    TextButton(onClick = {
                        Preferences.updateMediaGroup("javchu-cdn2020") { it.copy(autoPick = false, autoIp = "", autoRegion = "") }
                    }) {
                        Text(stringResource(R.string.media_cdn_re_resolve))
                    }
                }
                SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
                    SegmentedButton(
                        selected = tab == MediaCdnTab.ALIYUN,
                        onClick = { tab = MediaCdnTab.ALIYUN },
                        shape = androidx.compose.foundation.shape.RoundedCornerShape(50),
                        label = { Text(stringResource(R.string.media_cdn_tab_aliyun)) },
                    )
                    SegmentedButton(
                        selected = tab == MediaCdnTab.BUILTIN,
                        onClick = { tab = MediaCdnTab.BUILTIN },
                        shape = androidx.compose.foundation.shape.RoundedCornerShape(50),
                        label = { Text(stringResource(R.string.media_cdn_tab_builtin, allBuiltin.size)) },
                    )
                }
                Spacer(Modifier.height(8.dp))

                if (tab == MediaCdnTab.ALIYUN) {
                    if (resolving) {
                        LinearProgressIndicator(Modifier.fillMaxWidth())
                        Text(
                            stringResource(R.string.media_cdn_resolving),
                            modifier = Modifier.padding(top = 8.dp),
                            style = MaterialTheme.typography.bodyMedium,
                        )
                    }
                    val failed = resolveFailed
                    if (failed != null) {
                        Text(
                            text = if (failed.isEmpty()) {
                                stringResource(R.string.media_cdn_resolve_empty)
                            } else {
                                stringResource(R.string.media_cdn_resolve_failed, failed)
                            },
                            color = Color(0xFFF44336),
                            style = MaterialTheme.typography.bodyMedium,
                            modifier = Modifier.padding(top = 8.dp),
                        )
                        Button(
                            onClick = { startAliyunResolveAndTest() },
                            modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
                        ) { Text(stringResource(R.string.media_cdn_retest)) }
                    }
                    if (resolvedIps.isNotEmpty()) {
                        Text(
                            stringResource(R.string.media_cdn_resolved, resolvedIps.size),
                            style = MaterialTheme.typography.titleSmall,
                            modifier = Modifier.padding(top = 10.dp, bottom = 2.dp),
                        )
                        Column(Modifier.heightIn(max = 280.dp).verticalScroll(rememberScrollState())) {
                            resolvedIps.forEach { ip ->
                                val result = aliyunResults.firstOrNull { it.ip == ip }
                                CdnIpRow(
                                    ip = ip,
                                    latencyMs = result?.latencyMs,
                                    tested = result != null,
                                    isFastest = fastestAliyun?.ip == ip,
                                    selected = selectedAliyun == ip,
                                    onClick = { selectedAliyun = ip; aliyunUserPicked = true; autoSelected = false },
                                )
                            }
                        }
                    }
                } else {
                    // 内置池页签
                    if (builtinTesting) {
                        LinearProgressIndicator(
                            progress = { if (allBuiltin.isEmpty()) 0f else builtinDone.toFloat() / allBuiltin.size },
                            modifier = Modifier.fillMaxWidth(),
                        )
                        Text(
                            "$builtinDone/${allBuiltin.size}",
                            style = MaterialTheme.typography.bodySmall,
                            modifier = Modifier.padding(top = 4.dp),
                        )
                    }
                    LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        items(BuiltinFilter.entries.toList()) { f ->
                            FilterChip(
                                selected = builtinFilter == f,
                                onClick = { builtinFilter = f },
                                label = {
                                    Text(
                                        stringResource(
                                            when (f) {
                                                BuiltinFilter.ALL -> R.string.media_cdn_filter_all
                                                BuiltinFilter.REACHABLE -> R.string.media_cdn_filter_reachable
                                                BuiltinFilter.IPV4 -> R.string.media_cdn_filter_ipv4
                                                BuiltinFilter.IPV6 -> R.string.media_cdn_filter_ipv6
                                            }
                                        )
                                    )
                                },
                            )
                        }
                    }
                    val regions = remember(allBuiltin) {
                        allBuiltin.groupingBy { it.regionZh }.eachCount().entries
                            .sortedByDescending { it.value }.map { it.key }
                    }
                    LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        item {
                            FilterChip(
                                selected = regionFilter == null,
                                onClick = { regionFilter = null },
                                label = { Text(stringResource(R.string.media_cdn_filter_all_regions)) },
                            )
                        }
                        items(regions) { region ->
                            FilterChip(
                                selected = regionFilter == region,
                                onClick = { regionFilter = region },
                                label = { Text(region) },
                            )
                        }
                    }
                    val shown = builtinSorted()
                    Text(
                        stringResource(R.string.media_cdn_builtin_shown, shown.size, allBuiltin.size),
                        style = MaterialTheme.typography.bodySmall,
                        color = Color.Gray,
                        modifier = Modifier.padding(top = 4.dp),
                    )
                    LazyColumn(
                        modifier = Modifier.fillMaxWidth().heightIn(max = 320.dp),
                        state = builtinListState,
                        verticalArrangement = Arrangement.spacedBy(2.dp),
                    ) {
                        items(shown, key = { it.ip }) { item ->
                            val r = resultByIp[item.ip]
                            CdnIpRow(
                                ip = item.ip,
                                subtitle = item.regionZh +
                                    (if (item.code.isNotBlank()) " (${item.code})" else "") +
                                    (if (item.isV6) " · IPv6" else ""),
                                latencyMs = r?.latencyMs,
                                tested = r != null,
                                isFastest = fastestBuiltin?.ip == item.ip,
                                isLast = item.ip == dlgPrefs.manualIp,
                                selected = selectedBuiltin == item.ip,
                                onClick = { selectedBuiltin = item.ip; builtinUserPicked = true; autoSelected = false },
                            )
                        }
                    }
                    // 「更多」折叠：刷新池与补填单个 IP 收进去，默认不占版面。
                    var showMore by remember { mutableStateOf(false) }
                    TextButton(onClick = { showMore = !showMore }) {
                        Text(stringResource(R.string.media_cdn_more_actions))
                    }
                    if (showMore) {
                        TextButton(onClick = { refreshPool() }, enabled = !refreshingPool && !builtinTesting) {
                            Text(if (refreshingPool) stringResource(R.string.media_cdn_refreshing_pool) else stringResource(R.string.media_cdn_refresh_pool))
                        }
                        TextButton(onClick = { showManualFill = !showManualFill }) {
                            Text(if (showManualFill) stringResource(R.string.media_cdn_manual_collapse) else stringResource(R.string.media_cdn_manual_fill))
                        }
                    }
                    if (showMore && showManualFill) {
                        OutlinedTextField(
                            value = manualIpText,
                            onValueChange = { manualIpText = it },
                            label = { Text(stringResource(R.string.media_cdn_manual_ip_label)) },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                        )
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Button(onClick = { testManualIp() }, enabled = !manualTesting && manualIpText.isNotBlank()) {
                                Text(if (manualTesting) stringResource(R.string.media_cdn_manual_testing) else stringResource(R.string.media_cdn_manual_test))
                            }
                            Spacer(Modifier.width(8.dp))
                            manualIpResult?.let { mr ->
                                Text(
                                    text = if (mr.latencyMs != null) {
                                        stringResource(R.string.media_cdn_manual_reachable, mr.ip, mr.latencyMs)
                                    } else {
                                        stringResource(R.string.media_cdn_manual_unreachable, mr.ip)
                                    },
                                    color = if (mr.latencyMs != null) Color(0xFF4CAF50) else Color(0xFFF44336),
                                    style = MaterialTheme.typography.bodyMedium,
                                )
                            }
                        }
                    }
                }

                androidx.compose.material3.HorizontalDivider(
                    modifier = Modifier.padding(top = 10.dp),
                )
                Text(
                    stringResource(R.string.media_cdn_scope_note),
                    style = MaterialTheme.typography.bodySmall,
                    color = Color.Gray,
                    modifier = Modifier.padding(top = 8.dp),
                )
            }
        },
        confirmButton = {
            // 底部固定区（不随列表滚动）：两行布局，避免四个按钮挤在一行时
            // 最右侧的「确认」被挤出弹窗宽度。第一行：重新测速/停止 + 自动（系统 DNS）；
            // 第二行：取消 + 确认（右对齐，确认始终在屏内）。语义不变：确认才持久化、取消不改动。
            Column {
                val isTesting = if (tab == MediaCdnTab.ALIYUN) (resolving || aliyunTesting) else builtinTesting
                Row(verticalAlignment = Alignment.CenterVertically) {
                    TextButton(onClick = {
                        if (isTesting) {
                            if (tab == MediaCdnTab.ALIYUN) aliyunJob?.cancel() else builtinJob?.cancel()
                            if (tab == MediaCdnTab.ALIYUN) { aliyunTesting = false; resolving = false } else builtinTesting = false
                        } else {
                            if (tab == MediaCdnTab.ALIYUN) startAliyunResolveAndTest() else startBuiltinTest(force = true)
                        }
                    }) {
                        Text(if (isTesting) stringResource(R.string.media_cdn_stop) else stringResource(R.string.media_cdn_retest))
                    }
                    TextButton(onClick = {
                        autoSelected = true
                        selectNoPin()
                        onDismiss()
                    }) {
                        Text(stringResource(R.string.media_cdn_region_auto))
                    }
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.End,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) }
                    TextButton(
                        onClick = {
                            val ip = selIp ?: return@TextButton
                            val key = when (Preferences.currentSite) {
                                com.yenaly.han1meviewer.constant.SiteKey.JAVCHU -> "javchu-hembed"
                                else -> "hanme-hembed"
                            }
                            if (selTab == MediaCdnTab.ALIYUN) {
                                Preferences.updateMediaGroup(key) {
                                    it.copy(
                                        manualIp = "", manualSource = "", manualSelectedAtMs = 0L,
                                        autoPick = true, autoIp = ip, autoRegion = AliyunDoh.RESOLVE_REGION,
                                    )
                                }
                            } else {
                                val info = allBuiltin.firstOrNull { it.ip == ip }
                                Preferences.updateMediaGroup(key) {
                                    it.copy(
                                        manualIp = ip,
                                        manualSource = if (info != null) "builtin" else "manual-fill",
                                        manualSelectedAtMs = System.currentTimeMillis(),
                                    )
                                }
                            }
                            onDismiss()
                        },
                        enabled = canConfirm,
                    ) { Text(stringResource(R.string.confirm)) }
                }
            }
        },
        dismissButton = {},
    )
}

@Composable
private fun ProxyDialog(
    initialType: Int,
    initialIp: String,
    initialPort: Int,
    onDismiss: () -> Unit,
    onConfirm: (Int, String, Int) -> Unit,
) {
    var selectedType by rememberSaveable(initialType) {
        mutableStateOf(
            ProxyTypeOption.entries.firstOrNull { it.value == initialType }
                ?: ProxyTypeOption.System
        )
    }
    var ip by rememberSaveable(initialIp) { mutableStateOf(initialIp) }
    var portText by rememberSaveable(initialPort) {
        mutableStateOf(initialPort.takeIf { it >= 0 }?.toString().orEmpty())
    }

    ConfirmDialog(
        visible = true,
        title = stringResource(R.string.proxy),
        message = null,
        confirmText = stringResource(R.string.confirm),
        dismissText = stringResource(R.string.cancel),
        onConfirm = {
                    onConfirm(selectedType.value, ip, portText.toIntOrNull() ?: -1)
                },
        onDismiss = { onDismiss() },
        cancelable = true,
        content = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                ProxyTypeOption.entries.forEach { option ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .selectable(
                                selected = selectedType == option,
                                onClick = { selectedType = option },
                            )
                            .padding(vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Checkbox(
                            checked = selectedType == option,
                            onCheckedChange = null,
                        )
                        Text(
                            when (option) {
                                ProxyTypeOption.Direct -> stringResource(R.string.direct)
                                ProxyTypeOption.System -> stringResource(R.string.system_proxy)
                                ProxyTypeOption.Http -> stringResource(R.string.http)
                                ProxyTypeOption.Socks -> stringResource(R.string.socks)
                            }
                        )
                    }
                }
                val editable =
                    selectedType == ProxyTypeOption.Http || selectedType == ProxyTypeOption.Socks
                OutlinedTextField(
                    value = ip,
                    onValueChange = { ip = it },
                    enabled = editable,
                    label = { Text(stringResource(R.string.host_or_ipv4)) },
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = portText,
                    onValueChange = { portText = it.filter(Char::isDigit).take(5) },
                    enabled = editable,
                    label = { Text(stringResource(R.string.port)) },
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        },
    )
}

@Composable
private fun DelayTestDialog(
    currentHost: String,
    results: List<DelayResultUi>,
    onDismiss: () -> Unit,
) {
    ConfirmDialog(
        visible = true,
        title = stringResource(R.string.current_node_latency),
        message = null,
        confirmText = stringResource(R.string.confirm),
        dismissText = null,
        onConfirm = { onDismiss() },
        onDismiss = { onDismiss() },
        cancelable = true,
        content = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    text = currentHost,
                    style = MaterialTheme.typography.titleMedium,
                )
                LazyColumn(
                    modifier = Modifier.heightIn(max = 320.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    items(results, key = { it.ip }) { item ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(vertical = 4.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(item.ip)
                            Text(
                                text = if (item.delay >= 0) "${item.delay} ms" else stringResource(R.string.network_timeout_text),
                                color = when (item.delay) {
                                    in 0 until 100 -> Color(0xFF4CAF50)
                                    in 100..500 -> Color(0xFFFFC107)
                                    else -> Color(0xFFF44336)
                                },
                            )
                        }
                    }
                }
            }
        },
    )
}

@Composable
private fun DohTestDialog(
    currentHost: String,
    results: List<DohTestResultUi>,
    onDismiss: () -> Unit,
) {
    ConfirmDialog(
        visible = true,
        title = stringResource(R.string.doh_test_result),
        message = null,
        confirmText = stringResource(R.string.confirm),
        dismissText = null,
        onConfirm = { onDismiss() },
        onDismiss = { onDismiss() },
        cancelable = true,
        content = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    text = currentHost,
                    style = MaterialTheme.typography.titleMedium,
                )
                LazyColumn(
                    modifier = Modifier.heightIn(max = 320.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    items(results, key = { it.host }) { item ->
                        Column(modifier = Modifier.fillMaxWidth()) {
                            Text(item.host)
                            Text(
                                text = item.message.ifBlank {
                                    if (item.delay >= 0) {
                                        "${item.delay} ms"
                                    } else {
                                        stringResource(R.string.network_timeout_text)
                                    }
                                },
                                color = when (item.delay) {
                                    in 0 until 100 -> Color(0xFF4CAF50)
                                    in 100..500 -> Color(0xFFFFC107)
                                    else -> Color(0xFFF44336)
                                },
                            )
                            if (item.ips.isNotEmpty()) {
                                Text(
                                    text = item.ips.joinToString(),
                                    style = MaterialTheme.typography.bodySmall,
                                )
                            }
                        }
                    }
                }
            }
        },
    )
}

@Composable
private fun DohDialog(
    enabled: Boolean,
    preset: String,
    customUrl: String,
    bootstrapIps: String,
    timeoutSeconds: Int,
    onDismiss: () -> Unit,
    onConfirm: (Boolean, String, String, String, Int) -> Unit,
) {
    var dohEnabled by rememberSaveable(enabled) { mutableStateOf(enabled) }
    // 预设选择框是该对话框内部唯一的子对话框，沿用页面级 sealed 状态
    var presetDialog by rememberSaveable { mutableStateOf<NetworkEditDialog?>(null) }
    var presetValue by rememberSaveable(preset) {
        mutableStateOf(preset.ifBlank { DohConfig.presets.first().key })
    }
    var customValue by rememberSaveable(customUrl) { mutableStateOf(customUrl) }
    var bootstrapValue by rememberSaveable(bootstrapIps) { mutableStateOf(bootstrapIps) }
    var timeoutValue by rememberSaveable(timeoutSeconds) { mutableStateOf(timeoutSeconds.toString()) }

    if (presetDialog == NetworkEditDialog.Preset) {
        NetworkChoiceDialog(
            title = stringResource(R.string.doh_preset),
            selectedValue = presetValue,
            options = DohConfig.presets.map { it.title to it.key } + (stringResource(R.string.custom) to "custom"),
            onDismiss = { presetDialog = null },
            onSelect = {
                presetValue = it
                presetDialog = null
            },
        )
    }

    ConfirmDialog(
        visible = true,
        title = stringResource(R.string.doh_settings),
        message = null,
        confirmText = stringResource(R.string.confirm),
        dismissText = stringResource(R.string.cancel),
        onConfirm = {
                onConfirm(
                    dohEnabled,
                    presetValue,
                    customValue.trim(),
                    bootstrapValue.trim(),
                    timeoutValue.toIntOrNull()?.coerceIn(1, 60) ?: 10,
                )
            },
        onDismiss = { onDismiss() },
        cancelable = true,
        content = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .selectable(selected = dohEnabled, onClick = { dohEnabled = !dohEnabled })
                        .padding(vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Checkbox(checked = dohEnabled, onCheckedChange = null)
                    Text(stringResource(R.string.use_doh))
                }

                SettingNavigationItem(
                    title = stringResource(R.string.doh_preset),
                    valueText = DohConfig.presets.firstOrNull { it.key == presetValue }?.title
                        ?: stringResource(R.string.custom),
                    iconRes = R.drawable.baseline_domain_24,
                    onClick = { presetDialog = NetworkEditDialog.Preset },
                )

                OutlinedTextField(
                    value = customValue,
                    onValueChange = { customValue = it },
                    label = { Text(stringResource(R.string.doh_custom_url)) },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                )

                OutlinedTextField(
                    value = bootstrapValue,
                    onValueChange = { bootstrapValue = it },
                    label = { Text(stringResource(R.string.doh_bootstrap_ips)) },
                    modifier = Modifier.fillMaxWidth(),
                    supportingText = { Text(stringResource(R.string.doh_bootstrap_ips_summary)) },
                )

                OutlinedTextField(
                    value = timeoutValue,
                    onValueChange = { timeoutValue = it.filter(Char::isDigit).take(2) },
                    label = { Text(stringResource(R.string.doh_timeout_seconds)) },
                    modifier = Modifier.fillMaxWidth(),
                    supportingText = { Text(stringResource(R.string.doh_timeout_seconds_summary)) },
                    singleLine = true,
                )
            }
        },
    )
}

@Composable
private fun CustomHostsDialog(
    currentData: String,
    onDismiss: () -> Unit,
    onConfirm: (String) -> Unit,
) {
    var text by rememberSaveable(currentData) { mutableStateOf(currentData) }

    ConfirmDialog(
        visible = true,
        title = stringResource(R.string.custom_hosts),
        message = null,
        confirmText = stringResource(R.string.confirm),
        dismissText = stringResource(R.string.cancel),
        onConfirm = { onConfirm(text.trim()) },
        onDismiss = { onDismiss() },
        cancelable = true,
        content = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                OutlinedTextField(
                    value = text,
                    onValueChange = { text = it },
                    label = { Text(stringResource(R.string.host_or_ipv4)) },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                    supportingText = { Text(stringResource(R.string.custom_hosts_format)) },
                )
            }
        },
    )
}

@Composable
private fun CustomMirrorSiteDialog(
    enabled: Boolean,
    currentUrl: String,
    appendPath: Boolean,
    testResult: String?,
    isTesting: Boolean,
    onDismiss: () -> Unit,
    onConfirm: (Boolean, String, Boolean) -> Unit,
    onTest: (String, Boolean) -> Unit,
) {
    var customEnabled by rememberSaveable(enabled) { mutableStateOf(enabled) }
    var text by rememberSaveable(currentUrl) { mutableStateOf(currentUrl) }
    var appendPathToApi by rememberSaveable(appendPath) { mutableStateOf(appendPath) }

    ConfirmDialog(
        visible = true,
        title = stringResource(R.string.custom_mirror_site),
        message = null,
        confirmText = stringResource(R.string.confirm),
        dismissText = stringResource(R.string.cancel),
        onConfirm = { onConfirm(customEnabled, text.trim(), appendPathToApi) },
        onDismiss = { onDismiss() },
        cancelable = true,
        content = {
            Column(
                modifier = Modifier
                    .heightIn(max = 520.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .selectable(selected = customEnabled, onClick = { customEnabled = !customEnabled })
                        .padding(vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Checkbox(checked = customEnabled, onCheckedChange = null)
                    Text(stringResource(R.string.enable_custom_mirror_site))
                }

                OutlinedTextField(
                    value = text,
                    onValueChange = { text = it },
                    label = { Text(stringResource(R.string.custom_mirror_site)) },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                    supportingText = { Text(stringResource(R.string.custom_mirror_site_hint)) },
                )

                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(
                        text = stringResource(R.string.custom_mirror_api_path_mode),
                        style = MaterialTheme.typography.titleSmall,
                    )
                    CustomMirrorPathModeOption(
                        selected = appendPathToApi,
                        title = stringResource(R.string.custom_mirror_api_path_follow_home),
                        summary = stringResource(R.string.custom_mirror_api_path_follow_home_summary),
                        onClick = { appendPathToApi = true },
                    )
                    CustomMirrorPathModeOption(
                        selected = !appendPathToApi,
                        title = stringResource(R.string.custom_mirror_api_path_root),
                        summary = stringResource(R.string.custom_mirror_api_path_root_summary),
                        onClick = { appendPathToApi = false },
                    )
                }

                Button(
                    enabled = text.isNotBlank() && !isTesting,
                    onClick = { onTest(text.trim(), appendPathToApi) },
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(stringResource(R.string.test_connection))
                }

                if (isTesting) {
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                }

                testResult?.let {
                    Text(
                        text = it,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        },
    )
}

@Composable
private fun CustomMirrorPathModeOption(
    selected: Boolean,
    title: String,
    summary: String,
    onClick: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .selectable(selected = selected, onClick = onClick)
            .padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        RadioButton(
            selected = selected,
            onClick = null
        )
        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(title)
            Text(
                text = summary,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Preview(showBackground = true, widthDp = 420, heightDp = 900)
@Composable
private fun NetworkSettingsScreenPreview() {
    ComponentPreview {
        NetworkSettingsScreen(
            state = NetworkSettingsUiState(
                domainName = "https://hanime1.me/",
                domainDisplay = "hanime1.me (默认)",
                proxySummary = "系统代理",
                useBuiltInHosts = false,
                useBackupMediaCdn = false,
                mediaCdnRegionSummary = "未指定（走正常 DNS 解析）",
                useCustomMirrorSite = false,
                customMirrorSite = "",
                appendCustomMirrorPath = true,
                useDoH = false,
                dohSummary = "关闭",
                delaySummary = "启用内建Hosts后可侦测延迟状况\n不启用为实际解析位址",
            ),
            domainOptions = listOf(
                "hanime1.me (默认)" to "https://hanime1.me/",
                "hanime1.com (备用)" to "https://hanime1.com/",
            ),
            currentHost = "https://hanime1.me/",
            delayResults = listOf(
                DelayResultUi("1.1.1.1", 82),
                DelayResultUi("8.8.8.8", 164),
                DelayResultUi("9.9.9.9", -1),
            ),
            dohTestResults = listOf(
                DohTestResultUi("hanime1.me", listOf("1.1.1.1"), 82, ""),
            ),
            isDelayTesting = false,
            isDohTesting = false,
            useCustomMirrorSite = false,
            customMirrorSite = "",
            appendCustomMirrorPath = true,
            customMirrorTestResult = null,
            isCustomMirrorTesting = false,
            proxyType = HProxySelector.TYPE_SYSTEM,
            proxyIp = "",
            proxyPort = -1,
            dohEnabled = false,
            dohPreset = "Cloudflare",
            dohCustomUrl = "",
            dohBootstrapIps = "1.1.1.1, 8.8.8.8",
            dohTimeoutSeconds = 10,
            onDomainChange = {},
            onSaveCustomMirrorSite = { _, _, _ -> },
            onTestCustomMirrorSite = { _, _ -> },
            useBackupMediaCdn = false,
            onUseBackupMediaCdnChange = {},
            onMediaCdnRegionChange = {},
            onUseBuiltInHostsChange = {},
            onSaveCustomHosts = {},
            customHostsData = "",
            onSaveDohSettings = { _, _, _, _, _ -> },
            onOpenDelayTest = {},
            onOpenDohTest = {},
            onDismissDelayTest = {},
            onDismissDohTest = {},
            onApplyProxy = { _, _, _ -> },
            onOpenApplyDeepLinks = {},
        )
    }
}

@Preview(showBackground = true)
@Composable
fun DelayTestDialogPreview() {
    ComponentPreview {
        DelayTestDialog(
            currentHost = "https://hanime1.me/",
            results = listOf(
                DelayResultUi("1.1.1.1", 82),
                DelayResultUi("8.8.8.8", 164),
                DelayResultUi("9.9.9.9", -1),
            ),
            onDismiss = { }
        )
    }
}

@Preview(showBackground = true)
@Composable
fun ProxyDialogPreview() {
    ComponentPreview {
        ProxyDialog(
            initialType = 1,
            initialIp = "1.1.1.1",
            initialPort = 8080,
            onDismiss = { },
            onConfirm = { _, _, _ -> },
        )
    }
}

/** 用系统分享把诊断日志文件发出去（FileProvider，cacheDir 已在 file_paths.xml 里）。
 * 只发最新一次 session（DiagLog.latestSessionFile），旧 session 不带出去，
 * 导出文件不会越攒越大；过滤后为空时按原来的空日志 toast 提示。 */
private fun shareDiagLogFile(context: Context) {
    val file = DiagLog.latestSessionFile()
    if (file == null || !file.exists() || file.length() == 0L) {
        GlobalToasts.show(
            context.getString(R.string.diag_log_empty),
            level = GlobalToasts.ToastLevel.WARNING,
        )
        return
    }
    val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileProvider", file)
    val intent = Intent(Intent.ACTION_SEND).apply {
        type = "text/plain"
        putExtra(Intent.EXTRA_STREAM, uri)
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }
    context.startActivity(Intent.createChooser(intent, context.getString(R.string.share_diag_log)))
}
