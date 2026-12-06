package com.yenaly.han1meviewer.ui.settings.screen

import android.content.Context
import android.content.Intent
import android.os.Parcelable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateMapOf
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
import com.yenaly.han1meviewer.constant.CDN_REGION_NODES
import com.yenaly.han1meviewer.R
import com.yenaly.han1meviewer.logic.network.DohConfig
import com.yenaly.han1meviewer.logic.network.HProxySelector
import com.yenaly.han1meviewer.logic.network.ech.CdnSpeedResult
import com.yenaly.han1meviewer.logic.network.ech.CdnSpeedTester
import com.yenaly.han1meviewer.logic.network.ech.DiagLog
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
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.launch
import kotlinx.parcelize.Parcelize
import java.net.InetSocketAddress
import java.net.Socket

data class NetworkSettingsUiState(
    val domainName: String,
    val domainDisplay: String,
    val proxySummary: String,
    val useBuiltInHosts: Boolean,
    val useBackupMediaCdn: Boolean,
    val mediaCdnRegion: String,
    val mediaCdnRegionSummary: String,
    val mediaCdnCustomIp: String,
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
    onMediaCdnCustomIpSave: (String) -> Unit,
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
            selectedRegion = state.mediaCdnRegion,
            customIp = state.mediaCdnCustomIp,
            onDismiss = { dialog = null },
            onSelectRegion = { region ->
                dialog = null
                onMediaCdnRegionChange(region)
            },
            onSaveCustomIp = { ip ->
                dialog = null
                onMediaCdnCustomIpSave(ip)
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
        item {
            SettingNavigationItem(
                title = stringResource(R.string.domain_name),
                valueText = state.domainDisplay,
                iconRes = R.drawable.baseline_domain_24,
                onClick = { dialog = NetworkEditDialog.Domain },
            )
        }

        item {
            SettingNavigationItem(
                title = stringResource(R.string.custom_mirror_site),
                summary = if (useCustomMirrorSite && customMirrorSite.isNotBlank()) customMirrorSite else stringResource(R.string.custom_mirror_site_hint),
                iconRes = R.drawable.baseline_domain_24,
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

        item {
            SettingNavigationItem(
                title = stringResource(R.string.media_cdn_region),
                // 自动测速模式：显示测出的最快节点；其他模式保持原有摘要。
                valueText = if (Preferences.mediaCdnAutoPick && Preferences.mediaCdnAutoIp.isNotBlank()) {
                    stringResource(
                        R.string.media_cdn_auto_pick_summary,
                        Preferences.mediaCdnAutoIpRegion,
                        Preferences.mediaCdnAutoIp,
                    )
                } else {
                    state.mediaCdnRegionSummary
                },
                iconRes = R.drawable.baseline_domain_24,
                onClick = { dialog = NetworkEditDialog.MediaCdnRegion },
            )
        }

        item {
            SettingSwitchItem(
                title = stringResource(R.string.use_backup_media_cdn),
                summary = stringResource(R.string.use_backup_media_cdn_summary),
                checked = useBackupMediaCdn,
                iconRes = R.drawable.baseline_domain_24,
                onCheckedChange = onUseBackupMediaCdnChange,
            )
        }

        item {
            var useH3 by rememberSaveable { mutableStateOf(Preferences.useCronet) }
            SettingSwitchItem(
                title = stringResource(R.string.use_h3),
                summary = stringResource(R.string.use_h3_summary),
                checked = useH3,
                iconRes = R.drawable.baseline_domain_24,
                onCheckedChange = {
                    useH3 = it
                    Preferences.useCronet = it
                },
            )
        }

        item {
            var diagLog by rememberSaveable { mutableStateOf(Preferences.diagLogEnabled) }
            SettingSwitchItem(
                title = stringResource(R.string.diag_log),
                summary = stringResource(R.string.diag_log_summary),
                checked = diagLog,
                iconRes = R.drawable.baseline_domain_24,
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
                iconRes = R.drawable.baseline_domain_24,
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
                summary = stringResource(R.string.use_built_in_hosts_summary),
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

/**
 * 测试到指定 IP 端口的 TCP 连接延迟。
 * @return 延迟毫秒数，超时/失败返回 null
 */
private fun testTcpLatency(host: String, port: Int, timeoutMs: Int): Long? {
    return try {
        val start = android.os.SystemClock.elapsedRealtime()
        Socket().use { socket ->
            socket.connect(InetSocketAddress(host, port), timeoutMs)
        }
        android.os.SystemClock.elapsedRealtime() - start
    } catch (e: Exception) {
        null
    }
}

@Composable
private fun MediaCdnRegionDialog(
    selectedRegion: String,
    customIp: String,
    onDismiss: () -> Unit,
    onSelectRegion: (String) -> Unit,
    onSaveCustomIp: (String) -> Unit,
) {
    var ip by rememberSaveable(customIp) { mutableStateOf(customIp) }
    var tab by rememberSaveable { mutableStateOf(if (customIp.isNotBlank()) 1 else 0) }
    // 自动测速模式的本地选中态；初始值取当前设置
    var autoPick by rememberSaveable { mutableStateOf(Preferences.mediaCdnAutoPick) }
    // 区域 -> 延迟 ms；key 不存在 = 测试中，value 为 null = 超时/失败
    val latencies = remember { mutableStateMapOf<String, Long?>() }
    // 对话框打开时并发测试各区域首个 IP 的 TCP 443 延迟；关闭时自动取消
    LaunchedEffect(Unit) {
        CDN_REGION_NODES.map { node ->
            async(Dispatchers.IO) {
                val latency = node.ips.firstOrNull()?.let { testTcpLatency(it, 443, 3000) }
                latencies[node.region] = latency
            }
        }.awaitAll()
    }
    // 自动测速：全部 26 个 IP 的结果（逐个回调进来）；不在表里 = 还没测完
    val speedResults = remember { mutableStateListOf<CdnSpeedResult>() }
    var speedTesting by remember { mutableStateOf(false) }
    var speedTested by remember { mutableStateOf(false) }
    val speedScope = rememberCoroutineScope()
    fun startSpeedTest() {
        if (speedTesting) return
        speedTesting = true
        speedTested = true
        speedResults.clear()
        speedScope.launch {
            CdnSpeedTester.testAll(onResult = { speedResults.add(it) })
            speedTesting = false
        }
    }
    // 选了自动测速就自动跑一次（打开时已是自动模式、或刚点上该选项时）
    LaunchedEffect(autoPick) {
        if (autoPick && !speedTested) startSpeedTest()
    }
    // 测完里最快的一个（全部超时时为 null）；对话框内自动选中它
    val fastest = CdnSpeedTester.fastest(speedResults)

    // 切回其他模式：先关掉自动测速，再走原来的回调
    fun selectRegion(region: String) {
        Preferences.mediaCdnAutoPick = false
        onSelectRegion(region)
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.media_cdn_region)) },
        text = {
            Column {
                Row {
                    TextButton(onClick = { tab = 0 }) {
                        Text(
                            stringResource(R.string.media_cdn_region_preset),
                            color = if (tab == 0) MaterialTheme.colorScheme.primary else Color.Gray,
                        )
                    }
                    TextButton(onClick = { tab = 1 }) {
                        Text(
                            stringResource(R.string.media_cdn_region_custom),
                            color = if (tab == 1) MaterialTheme.colorScheme.primary else Color.Gray,
                        )
                    }
                }
                if (tab == 0) {
                    Column(Modifier.verticalScroll(rememberScrollState())) {
                        Row(
                            Modifier.fillMaxWidth().selectable(
                                selected = autoPick,
                                onClick = { autoPick = true },
                            ).padding(8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            RadioButton(selected = autoPick, onClick = { autoPick = true })
                            Text(stringResource(R.string.media_cdn_auto_pick), Modifier.padding(start = 8.dp).weight(1f))
                            fastest?.let {
                                Text(
                                    "${it.region} ${it.ip} ${it.latencyMs}ms",
                                    color = Color(0xFF4CAF50),
                                    style = MaterialTheme.typography.bodyMedium,
                                )
                            }
                        }
                        Row(
                            Modifier.fillMaxWidth().selectable(
                                selected = !autoPick && selectedRegion.isBlank(),
                                onClick = { selectRegion("") },
                            ).padding(8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            RadioButton(selected = !autoPick && selectedRegion.isBlank(), onClick = { selectRegion("") })
                            Text(stringResource(R.string.media_cdn_region_auto), Modifier.padding(start = 8.dp))
                        }
                        CDN_REGION_NODES.forEach { node ->
                            Row(
                                Modifier.fillMaxWidth().selectable(
                                    selected = !autoPick && selectedRegion == node.region,
                                    onClick = { selectRegion(node.region) },
                                ).padding(8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                RadioButton(selected = !autoPick && selectedRegion == node.region, onClick = { selectRegion(node.region) })
                                Text(node.region, Modifier.padding(start = 8.dp).weight(1f))
                                val latency = latencies[node.region]
                                Text(
                                    text = when {
                                        !latencies.containsKey(node.region) -> "..."
                                        latency == null -> stringResource(R.string.media_cdn_latency_timeout)
                                        else -> "${latency}ms"
                                    },
                                    color = when {
                                        latency == null -> Color.Gray
                                        latency < 100 -> Color(0xFF4CAF50)
                                        latency <= 300 -> Color(0xFFFFA000)
                                        else -> Color(0xFFF44336)
                                    },
                                    style = MaterialTheme.typography.bodyMedium,
                                )
                            }
                        }
                        if (autoPick) {
                            Button(
                                onClick = { startSpeedTest() },
                                enabled = !speedTesting,
                                modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
                            ) {
                                Text(
                                    stringResource(
                                        when {
                                            speedTesting -> R.string.media_cdn_testing
                                            speedTested -> R.string.media_cdn_retest
                                            else -> R.string.media_cdn_start_speed_test
                                        }
                                    )
                                )
                            }
                            // 按区域分组列出每个 IP 和延迟；最快的标绿并自动选中
                            CDN_REGION_NODES.forEach { node ->
                                Text(
                                    node.region,
                                    style = MaterialTheme.typography.titleSmall,
                                    modifier = Modifier.padding(top = 10.dp, bottom = 2.dp),
                                )
                                node.ips.forEach { nodeIp ->
                                    val result = speedResults.firstOrNull { it.ip == nodeIp }
                                    val isFastest = fastest?.ip == nodeIp
                                    Row(
                                        Modifier.fillMaxWidth().padding(start = 8.dp, top = 2.dp, bottom = 2.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                    ) {
                                        Text(
                                            nodeIp,
                                            Modifier.weight(1f),
                                            color = if (isFastest) Color(0xFF4CAF50) else Color.Unspecified,
                                        )
                                        if (isFastest) {
                                            Text(
                                                stringResource(R.string.media_cdn_fastest),
                                                color = Color(0xFF4CAF50),
                                                style = MaterialTheme.typography.bodySmall,
                                                modifier = Modifier.padding(end = 8.dp),
                                            )
                                        }
                                        Text(
                                            text = when {
                                                result == null -> "..."
                                                result.latencyMs == null -> stringResource(R.string.media_cdn_latency_timeout)
                                                else -> "${result.latencyMs}ms"
                                            },
                                            color = when {
                                                result?.latencyMs == null -> Color.Gray
                                                isFastest -> Color(0xFF4CAF50)
                                                result.latencyMs < 100 -> Color(0xFF4CAF50)
                                                result.latencyMs <= 300 -> Color(0xFFFFA000)
                                                else -> Color(0xFFF44336)
                                            },
                                            style = MaterialTheme.typography.bodyMedium,
                                        )
                                    }
                                }
                            }
                        }
                    }
                } else {
                    OutlinedTextField(
                        value = ip,
                        onValueChange = { ip = it },
                        label = { Text(stringResource(R.string.media_cdn_custom_ip_hint)) },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
        },
        confirmButton = {
            if (tab == 1) {
                TextButton(onClick = {
                    Preferences.mediaCdnAutoPick = false
                    onSaveCustomIp(ip.trim())
                }) {
                    Text(stringResource(R.string.confirm))
                }
            } else if (autoPick && fastest != null) {
                // 自动测速：最快的一个已自动选中，确认后写进设置
                TextButton(onClick = {
                    Preferences.mediaCdnAutoPick = true
                    Preferences.mediaCdnAutoIp = fastest.ip
                    Preferences.mediaCdnAutoIpRegion = fastest.region
                    onDismiss()
                }) {
                    Text(stringResource(R.string.confirm))
                }
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.cancel))
            }
        },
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
                mediaCdnRegion = "",
                mediaCdnRegionSummary = "未指定（走正常 DNS 解析）",
                mediaCdnCustomIp = "",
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
            onMediaCdnCustomIpSave = {},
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

/** 用系统分享把诊断日志文件发出去（FileProvider，cacheDir 已在 file_paths.xml 里）。 */
private fun shareDiagLogFile(context: Context) {
    val file = DiagLog.logFile()
    val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileProvider", file)
    val intent = Intent(Intent.ACTION_SEND).apply {
        type = "text/plain"
        putExtra(Intent.EXTRA_STREAM, uri)
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }
    context.startActivity(Intent.createChooser(intent, context.getString(R.string.share_diag_log)))
}
