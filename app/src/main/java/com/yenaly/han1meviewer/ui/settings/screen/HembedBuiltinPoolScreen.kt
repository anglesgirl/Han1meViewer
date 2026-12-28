package com.yenaly.han1meviewer.ui.settings.screen

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.FileProvider
import com.yenaly.han1meviewer.constant.FILE_PROVIDER_AUTHORITY
import com.yenaly.han1meviewer.logic.network.ech.HembedBuiltinPool
import com.yenaly.han1meviewer.logic.network.ech.HembedBuiltinProbe
import com.yenaly.han1meviewer.logic.prefs.Preferences
import com.yenaly.han1meviewer.ui.component.feedback.GlobalToasts
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * hembed 内置 IP 池：打开即对预收集的 232 个 IP（153 IPv4 + 79 IPv6）逐个测速，
 * 不在 APP 里慢枚举（仅留可选「刷新池」查几轮当前 DoH 补新 IP）。
 * 点任意 IP 设为手动 IP 并持久化（Preferences.hembedManualIp），播放真实生效。
 *
 * 入口：网络设置 → 调试区「hembed 内置 IP 池（点选测速）」。
 * 列表按本机实测排序：完整可用（HTTP 200/206）同组按耗时快→慢，其次 tcp#9 救回，再次不可达。
 * IPv6 只测 TCP 存活单独计数。视频直链若走 vdownload-N 子域（站方 VPS）不在本池范围。
 */
@Composable
fun HembedBuiltinPoolScreen(
    onManualIpChanged: () -> Unit = {},
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val logs = remember { mutableStateListOf<String>() }
    val rows = remember { mutableStateListOf<HembedBuiltinProbe.IpProbeResult>() }
    var isRunning by remember { mutableStateOf(false) }
    var progressText by remember { mutableStateOf("") }
    var summaryText by remember { mutableStateOf<String?>(null) }
    var lastReport by remember { mutableStateOf<HembedBuiltinProbe.BuiltinReport?>(null) }
    var manualIp by remember { mutableStateOf(Preferences.hembedManualIp) }
    var manualFill by remember { mutableStateOf("") }
    var secureQuery by remember { mutableStateOf("") }
    var useSecure by remember { mutableStateOf(false) }
    var includeV6 by remember { mutableStateOf(true) }
    var refreshedExtra by remember { mutableStateOf<List<String>>(emptyList()) }
    val listState = rememberLazyListState()

    fun logLine(s: String) {
        scope.launch(Dispatchers.Main) { logs.add(s) }
    }

    LaunchedEffect(rows.size) {
        if (rows.isNotEmpty()) listState.animateScrollToItem(0)
    }

    fun applyManual(ip: String, source: String) {
        Preferences.hembedManualIp = ip
        Preferences.hembedManualSource = source
        Preferences.hembedManualSelectedAtMs = if (ip.isEmpty()) 0L else System.currentTimeMillis()
        manualIp = ip
        onManualIpChanged()
        if (ip.isEmpty()) {
            GlobalToasts.show("已恢复自动解析", level = GlobalToasts.ToastLevel.SUCCESS)
            logLine("已恢复自动解析（清除手动 IP）")
        } else {
            GlobalToasts.show("已固定手动 IP：$ip", level = GlobalToasts.ToastLevel.SUCCESS)
            logLine("已固定手动 IP：$ip（来源：$source），播放/取数将走该 IP，SNI/证书不变")
        }
    }

    fun runTest(onlyIp: String = "", fillIp: String = "") {
        if (isRunning) return
        isRunning = true
        logs.clear()
        if (onlyIp.isEmpty()) rows.clear()
        summaryText = null
        progressText = if (onlyIp.isNotEmpty()) "正在测试 $onlyIp…"
        else "内置池 ${HembedBuiltinPool.TOTAL} 个 IP 直接测速（不枚举）…"
        val q = if (useSecure) secureQuery.trim() else ""
        val extras = mutableListOf<String>()
        if (fillIp.isNotBlank()) extras.add(fillIp.trim())
        extras.addAll(refreshedExtra)
        scope.launch(Dispatchers.IO) {
            val report = HembedBuiltinProbe.runBuiltin(
                context = context,
                secureQuery = q,
                extraIps = extras,
                onlyIp = onlyIp,
                includeV6 = includeV6,
                onProgress = { done, total, msg ->
                    scope.launch(Dispatchers.Main) {
                        progressText = if (total > 0) "($done/$total) $msg" else msg
                        logLine(msg)
                    }
                },
                onEach = { rec ->
                    scope.launch(Dispatchers.Main) {
                        val idx = rows.indexOfFirst { it.ip == rec.ip && it.method == rec.method }
                        if (idx >= 0) rows[idx] = rec else rows.add(rec)
                        val sorted = rows.sortedWith(HembedBuiltinProbe.poolComparator)
                        rows.clear(); rows.addAll(sorted)
                    }
                },
            )
            withContext(Dispatchers.Main) {
                lastReport = report
                if (onlyIp.isEmpty()) {
                    rows.clear(); rows.addAll(report.results)
                }
                val carrierZh = HembedBuiltinProbe.carrierLabelZh(report.carrierLabel)
                summaryText =
                    "内置池共 ${HembedBuiltinPool.TOTAL} 个，本次测 ${report.results.map { it.ip }.distinct().size} 个" +
                        "（IPv4 ${report.ipv4Count} / IPv6 ${report.ipv6Count}），" +
                        "可用 ${report.countPlain { it.fullOk }}，网络可达 ${report.countPlain { it.reachable }}，" +
                        "运营商：$carrierZh（${report.carrier.networkOperator} ${report.carrier.networkOperatorName}）"
                logLine(summaryText ?: "")
                if (report.hasQuery) logLine("secure 参数已打码：${report.queryMasked}")
                else logLine("未填 secure：full_ok 只代表 TLS+HTTP 基础响应，真实播放请以填 secure 复测为准")
                isRunning = false
                progressText = ""
            }
        }
    }

    fun refreshPool() {
        if (isRunning) return
        isRunning = true
        progressText = "刷新池：用当前自定义 DoH 查几轮（可选，不默认跑）…"
        scope.launch(Dispatchers.IO) {
            val (fresh, note) = HembedBuiltinProbe.refreshFromDoh(rounds = 4)
            withContext(Dispatchers.Main) {
                logLine(note)
                if (fresh.isNotEmpty()) {
                    refreshedExtra = (refreshedExtra + fresh).distinct()
                    logLine("刷新发现 ${fresh.size} 个内置池外新 IP：${fresh.joinToString()}")
                    GlobalToasts.show("刷新发现 ${fresh.size} 个新 IP，点「测速内置池」一并测试", level = GlobalToasts.ToastLevel.SUCCESS)
                } else {
                    GlobalToasts.show("刷新完成：没有内置池外的新 IP", level = GlobalToasts.ToastLevel.INFO)
                }
                isRunning = false
                progressText = ""
            }
        }
    }

    fun buildDiagnosticJson(): String {
        val manual = Preferences.hembedManualIp
        val report = lastReport
        return if (report != null) {
            HembedBuiltinProbe.buildDiagnosticJson(
                report = report,
                manualIp = manual,
                manualSource = Preferences.hembedManualSource,
                manualSelectedAtMs = Preferences.hembedManualSelectedAtMs,
            )
        } else {
            val carrier = HembedBuiltinProbe.detectCarrier(context)
            val fake = HembedBuiltinProbe.BuiltinReport(
                results = rows.toList(),
                carrier = carrier,
                carrierLabel = carrier.carrier,
                totalMs = 0,
                checkedAtMs = System.currentTimeMillis(),
                hasQuery = useSecure && secureQuery.isNotBlank(),
                queryMasked = HembedBuiltinProbe.maskQuery(HembedBuiltinProbe.extractQuery(secureQuery)),
                refreshedIps = refreshedExtra,
                refreshNote = "",
            )
            HembedBuiltinProbe.buildDiagnosticJson(
                fake, manual, Preferences.hembedManualSource, Preferences.hembedManualSelectedAtMs,
            )
        }
    }

    fun copyDiagnostic() {
        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText("hembed 内置 IP 池诊断", buildDiagnosticJson()))
        GlobalToasts.show("诊断 JSON 已复制", level = GlobalToasts.ToastLevel.SUCCESS)
    }

    fun shareDiagnostic() {
        scope.launch(Dispatchers.IO) {
            try {
                val dir = File(context.cacheDir, "diagnostics").apply { mkdirs() }
                val name = "hembed-builtin-pool-" +
                    SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date()) + ".json"
                val out = File(dir, name)
                out.writeText(buildDiagnosticJson(), Charsets.UTF_8)
                val uri = FileProvider.getUriForFile(context, FILE_PROVIDER_AUTHORITY, out)
                val intent = Intent(Intent.ACTION_SEND).apply {
                    type = "application/json"
                    putExtra(Intent.EXTRA_STREAM, uri)
                    putExtra(Intent.EXTRA_SUBJECT, name)
                    putExtra(Intent.EXTRA_TEXT, name)
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                withContext(Dispatchers.Main) {
                    context.startActivity(Intent.createChooser(intent, "分享诊断 JSON"))
                }
            } catch (e: Exception) {
                withContext(Dispatchers.Main) {
                    GlobalToasts.show("分享失败：${e.message}", level = GlobalToasts.ToastLevel.ERROR)
                }
            }
        }
    }

    Column(
        modifier = Modifier.fillMaxSize().statusBarsPadding().padding(16.dp),
    ) {
        Text(
            "hembed 内置 IP 池（vdownload.hembed.com）",
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.Bold,
        )
        Spacer(modifier = Modifier.height(4.dp))
        Text(
            "内置 ${HembedBuiltinPool.TOTAL} 个 IP（收集于 ${HembedBuiltinPool.COLLECTED_AT}，多地查询合并、按 PTR 分地域），" +
                "打开直接测速，不慢枚举。点任意 IP 设为手动 IP 并持久化，播放立即走该 IP（SNI/证书不变）；" +
                "列表按实测可用与耗时排序。",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(modifier = Modifier.height(8.dp))
        Card(
            modifier = Modifier.fillMaxWidth(),
            colors = CardDefaults.cardColors(
                containerColor = if (manualIp.isNotEmpty()) {
                    MaterialTheme.colorScheme.primaryContainer
                } else {
                    MaterialTheme.colorScheme.surfaceVariant
                },
            ),
        ) {
            Column(modifier = Modifier.padding(12.dp)) {
                Text(
                    if (manualIp.isNotEmpty()) "当前手动 IP：$manualIp（来源：${Preferences.hembedManualSource}）"
                    else "当前：自动解析（当次返回约 5 个 IP，可能全不可用）",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.Bold,
                )
                if (manualIp.isNotEmpty()) {
                    val selAt = Preferences.hembedManualSelectedAtMs
                    if (selAt > 0) {
                        Text(
                            "选中时间：${SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault()).format(Date(selAt))}",
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                    Text(
                        "生效路径：EchDoh.resolve / HDns 优先返回该 IP。点下方任意 IP 可更换；失效时点「恢复自动解析」。",
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            }
        }
        Spacer(modifier = Modifier.height(8.dp))
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(
                onClick = { runTest() },
                enabled = !isRunning,
                modifier = Modifier.weight(1f),
            ) {
                if (isRunning) CircularProgressIndicator(modifier = Modifier.padding(end = 8.dp))
                Text(if (isRunning) "测速中…" else "测速内置池")
            }
            OutlinedButton(onClick = { refreshPool() }, enabled = !isRunning) {
                Text("刷新池")
            }
            if (manualIp.isNotEmpty()) {
                OutlinedButton(onClick = { applyManual("", "") }, enabled = !isRunning) {
                    Text("恢复自动解析")
                }
            }
        }
        if (progressText.isNotEmpty()) {
            Spacer(modifier = Modifier.height(4.dp))
            Text(progressText, style = MaterialTheme.typography.bodySmall)
        }
        summaryText?.let {
            Spacer(modifier = Modifier.height(4.dp))
            Text(it, style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.Bold)
        }
        Spacer(modifier = Modifier.height(8.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            Checkbox(checked = includeV6, onCheckedChange = { includeV6 = it })
            Text("测 IPv6（只测 TCP 存活，单独计数）", style = MaterialTheme.typography.bodySmall)
        }
        OutlinedTextField(
            value = manualFill,
            onValueChange = { manualFill = it },
            label = { Text("手动补填 IP（可选）") },
            placeholder = { Text("如 79.127.235.52，测试后可点选") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
        Spacer(modifier = Modifier.height(4.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            Checkbox(checked = useSecure, onCheckedChange = { useSecure = it })
            Text("带 secure 签名测试（仅本机内存使用，诊断打码）", style = MaterialTheme.typography.bodySmall)
        }
        if (useSecure) {
            OutlinedTextField(
                value = secureQuery,
                onValueChange = { secureQuery = it },
                label = { Text("secure 查询串或完整视频 URL") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            Spacer(modifier = Modifier.height(4.dp))
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(
                onClick = {
                    val ip = manualFill.trim().trim('[', ']')
                    if (ip.isEmpty()) {
                        GlobalToasts.show("先填要补测的 IP", level = GlobalToasts.ToastLevel.ERROR)
                        return@OutlinedButton
                    }
                    if (!HembedBuiltinProbe.isValidIpLiteral(ip)) {
                        GlobalToasts.show("不是合法 IP：$ip", level = GlobalToasts.ToastLevel.ERROR)
                        return@OutlinedButton
                    }
                    runTest(fillIp = ip)
                },
                enabled = !isRunning,
            ) { Text("补填并测试") }
            if (manualIp.isNotEmpty()) {
                OutlinedButton(
                    onClick = { runTest(onlyIp = manualIp) },
                    enabled = !isRunning,
                ) { Text("测试选中 IP") }
            }
        }
        Spacer(modifier = Modifier.height(8.dp))
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
            Text("IP 列表（点选即固定）", style = MaterialTheme.typography.titleSmall)
            Spacer(modifier = Modifier.weight(1f))
            OutlinedButton(onClick = { copyDiagnostic() }, enabled = rows.isNotEmpty() || manualIp.isNotEmpty()) {
                Text("复制诊断", fontSize = 12.sp)
            }
            Spacer(modifier = Modifier.width(8.dp))
            OutlinedButton(onClick = { shareDiagnostic() }, enabled = rows.isNotEmpty() || manualIp.isNotEmpty()) {
                Text("分享 JSON", fontSize = 12.sp)
            }
        }
        Spacer(modifier = Modifier.height(4.dp))
        Card(modifier = Modifier.fillMaxWidth().weight(1f)) {
            if (rows.isEmpty() && !isRunning) {
                Text(
                    "点「测速内置池」开始（内置 ${HembedBuiltinPool.TOTAL} 个，不枚举、直接测）。\n" +
                        "流程：逐个测 TCP/TLS/证书/HTTP（失败补 tcp#9）→ 按可用与耗时排序 → 点选固定。\n" +
                        "额外候选 79.127.235.52（新加坡）必含；东京节点连不上时会自动排到最后。" +
                        if (refreshedExtra.isNotEmpty()) "\n刷新已发现 ${refreshedExtra.size} 个池外新 IP，测速时会一并测。" else "",
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.padding(12.dp),
                )
            } else {
                LazyColumn(state = listState, modifier = Modifier.fillMaxSize().padding(8.dp)) {
                    items(rows, key = { "${it.ip}#${it.method}" }) { rec ->
                        BuiltinPoolRow(
                            rec = rec,
                            selected = manualIp.isNotEmpty() && rec.ip == manualIp,
                            onSelect = {
                                val src = rec.source.ifBlank { "builtin" }
                                applyManual(rec.ip, src)
                            },
                        )
                    }
                    if (logs.isNotEmpty()) {
                        item {
                            Spacer(modifier = Modifier.height(8.dp))
                            Text("日志", style = MaterialTheme.typography.titleSmall)
                        }
                        items(logs) { line ->
                            Text(
                                line,
                                fontFamily = FontFamily.Monospace,
                                fontSize = 11.sp,
                                lineHeight = 15.sp,
                                modifier = Modifier.padding(vertical = 1.dp),
                            )
                        }
                    }
                }
            }
        }
        Spacer(modifier = Modifier.height(4.dp))
        Text(
            "说明：79.127.235.52 的 itdog 80 端口结果仅为路由旁证，本页 443/TLS 实测才是排序依据；" +
                "视频若走 vdownload-N 子域（站方 VPS）不在本池范围。",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun BuiltinPoolRow(
    rec: HembedBuiltinProbe.IpProbeResult,
    selected: Boolean,
    onSelect: () -> Unit,
) {
    val statusColor = when {
        rec.fullOk -> MaterialTheme.colorScheme.primary
        rec.reachable -> MaterialTheme.colorScheme.tertiary
        else -> MaterialTheme.colorScheme.error
    }
    Row(
        modifier = Modifier.fillMaxWidth().clickable { onSelect() }.padding(vertical = 6.dp, horizontal = 4.dp),
        verticalAlignment = Alignment.Top,
    ) {
        RadioButton(selected = selected, onClick = onSelect)
        Spacer(modifier = Modifier.width(4.dp))
        Column(modifier = Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    rec.ip,
                    fontFamily = FontFamily.Monospace,
                    fontSize = 13.sp,
                    fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal,
                )
                Spacer(modifier = Modifier.width(6.dp))
                Text(
                    if (rec.regionCode.isNotEmpty()) "${rec.region} (${rec.regionCode})" else rec.region,
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (selected) {
                    Spacer(modifier = Modifier.width(6.dp))
                    Text("● 当前手动 IP", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
                }
            }
            Text(
                "${rec.statusLabel()} · ${rec.ms}ms · ${rec.network.ifEmpty { rec.ip }}" +
                    if (rec.ptr.isNotEmpty()) " · ${rec.ptr}" else "",
                style = MaterialTheme.typography.bodySmall,
                color = statusColor,
            )
            Text(
                "TCP ${if (rec.tcpOk) "✓" else "✗"} / TLS ${if (rec.tlsOk) "✓" else "✗"} / 证书 ${if (rec.certOk) "✓" else "✗"}" +
                    " / HTTP ${rec.httpCode}" +
                    if (rec.sightings > 0) " · 预收集×${rec.sightings}" else "" +
                    if (rec.ecsHint.isNotEmpty()) " · 查询地提示:${rec.ecsHint}" else "" +
                    if (rec.tcp9CutBytes > 0) " · tcp#9 切 ${rec.tcp9CutBytes}B" else "",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (rec.failedStage.isNotEmpty() || rec.error.isNotEmpty()) {
                Text(
                    "失败阶段：${rec.failedStage.ifEmpty { "-" }}" +
                        if (rec.error.isNotEmpty()) " · ${rec.error}" else "",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }
            if (rec.method == 9) {
                Text("tcp#9 对照", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            if (rec.isIpv6) {
                Text("IPv6（只测 TCP）", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}
