package com.yenaly.han1meviewer.ui.settings.screen

import android.content.Context
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.yenaly.han1meviewer.R
import com.yenaly.han1meviewer.constant.MediaCdnGroup
import com.yenaly.han1meviewer.constant.mediaCdnGroupsFor
import com.yenaly.han1meviewer.logic.network.ech.BuiltinHembedIp
import com.yenaly.han1meviewer.logic.network.ech.CdnSpeedResult
import com.yenaly.han1meviewer.logic.network.ech.CdnSpeedTester
import com.yenaly.han1meviewer.logic.network.ech.HembedBuiltinPool
import com.yenaly.han1meviewer.logic.prefs.MediaCdnTopResult
import com.yenaly.han1meviewer.logic.prefs.Preferences
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * 启动快速选择（底部弹层）：与设置页弹窗共用 [CdnIpRow] 行组件与纯 TCP 测速口径。
 *
 * 触发判定（[shouldShowQuickPick]）：当前站任一有池组无选择记录，或上次测速
 * 过期（>30 分钟），或网络签名变化；WiFi 与流量都弹，不按传输类型过滤。
 * cdn2020 组无池不触发弹层、只在弹层内显示降级说明。
 * 同进程只弹一次（调用方 rememberSaveable 标记），跳过不改动、确定才写组。
 * 数据来源：组 lastTop 落盘快照。快照新鲜（30 分钟内且网络签名未变）时直接
 * 用它预选，不等测速；过期或签名变化时先跑内置 247 全量纯 TCP 测速（与弹窗
 * 同一 [CdnSpeedTester] 路径），弹层显示进度，全部完成后再以本轮最快做最终
 * 预选（无上次未过期选择时），并刷新 lastTop。测速进行中不因短时间无结果
 * 自动关弹层；安全上限为全量测速本身的超时兜底，失败/无可达/取消时回退到
 * 既有快照（无快照则走自动层），用户可随时跳过关闭，不阻塞首页与播放。
 * javchu 视频组（cdn2020，无池）不参与全量等待，维持降级显示。
 */
object MediaCdnQuickPickPolicy {
    const val STALE_MS = 30 * 60 * 1000L
    /** 全量测速安全上限：仅作兜底，正常全量测速远在该时长内完成。 */
    const val TEST_TIMEOUT_MS = 60_000L

    /** 当前站是否有任一有池组需要弹快速选择。 */
    fun shouldShow(context: Context): Boolean {
        Preferences.ensureMediaCdnGroupsMigrated()
        val signature = currentNetSignature(context)
        return mediaCdnGroupsFor(Preferences.currentSite)
            .filter { it.hasBuiltinPool }
            .any { group ->
                val p = Preferences.mediaGroup(group.groupKey)
                !p.hasSelection ||
                    System.currentTimeMillis() - p.lastTestedAtMs > STALE_MS ||
                    p.lastNetSignature != signature
            }
    }

    /** 快照是否新鲜：30 分钟内测过且网络签名未变。新鲜时直接预选，不重测等待。 */
    fun isSnapshotFresh(p: com.yenaly.han1meviewer.logic.prefs.MediaCdnGroupPrefs, signature: String): Boolean =
        p.lastTop.isNotEmpty() &&
            System.currentTimeMillis() - p.lastTestedAtMs <= STALE_MS &&
            p.lastNetSignature == signature
}

private data class QuickCandidate(
    val ip: String,
    val subtitle: String,
    val latencyMs: Long?,
    val isLast: Boolean,
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MediaCdnQuickPickSheet(
    onDismiss: () -> Unit,
    onOpenFullPicker: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val site = Preferences.currentSite
    val groups = remember(site) { mediaCdnGroupsFor(site) }
    // 每组选中 IP（null=自动）；预选规则在数据就绪时定。
    var selections by remember(site) { mutableStateOf<Map<String, String?>>(emptyMap()) }
    // 用户是否已手动点选过该组：补测完成回调据此不再覆盖用户刚点的选择。
    var userPickedGroups by remember(site) { mutableStateOf<Set<String>>(emptySet()) }
    var testing by remember { mutableStateOf(true) }
    // 全量测速进度（已测数/247），测速中显示；完成/失败后归零隐藏。
    var testDone by remember(site) { mutableIntStateOf(0) }
    // javchu 图片组默认折叠（展开可改）；hanme 只有一组不折叠。
    var imageExpanded by remember { mutableStateOf(false) }

    fun preselect(group: MediaCdnGroup, candidates: List<QuickCandidate>) {
        // 用户已手动点选过该组时不再覆盖（补测回调可能晚于用户点选到达）。
        if (group.groupKey in userPickedGroups) return
        val p = Preferences.mediaGroup(group.groupKey)
        val fresh = p.lastTestedAtMs > 0 &&
            System.currentTimeMillis() - p.lastTestedAtMs <= MediaCdnQuickPickPolicy.STALE_MS
        val lastIp = p.manualIp.ifBlank { if (p.autoPick) p.autoIp else "" }
        val pick = when {
            fresh && lastIp.isNotBlank() && candidates.any { it.ip == lastIp } -> lastIp
            candidates.firstOrNull { it.latencyMs != null } != null ->
                candidates.first { it.latencyMs != null }.ip
            else -> null
        }
        selections = selections + (group.groupKey to pick)
    }

    LaunchedEffect(site) {
        // 有池组数据来源：lastTop 落盘快照。新鲜直接预选；过期/签名变化/无快照时
        // 等内置 247 全量测速完成后再最终预选，不拿阿里云当前 IP 结果冒充全量最快。
        val poolGroups = groups.filter { it.hasBuiltinPool }
        val signature = currentNetSignature(context)
        var needFullTest = false
        for (group in poolGroups) {
            val p = Preferences.mediaGroup(group.groupKey)
            val fresh = MediaCdnQuickPickPolicy.isSnapshotFresh(p, signature)
            if (!fresh) needFullTest = true
            if (p.lastTop.isNotEmpty()) {
                // 先用既有快照预选（过期快照也先给用户看，后续全量完成会再更新，
                // 除非用户已手动点选）；无快照的组等全量完成后再预选。
                val cands = p.lastTop.take(5).map { top ->
                    val info = HembedBuiltinPool.byIp(top.ip)
                    QuickCandidate(
                        ip = top.ip,
                        subtitle = info?.let { regionLabel(it) } ?: top.region,
                        latencyMs = top.latencyMs,
                        isLast = top.ip == p.manualIp || top.ip == p.autoIp,
                    )
                }
                preselect(group, cands)
            }
        }
        if (needFullTest) {
            testDone = 0
            val results = withTimeoutOrNull(MediaCdnQuickPickPolicy.TEST_TIMEOUT_MS) {
                CdnSpeedTester.testPairs(
                    pairs = HembedBuiltinPool.IPS.map { it.regionZh to it.ip },
                    onResult = { testDone += 1 },
                )
            }
            // results==null 为安全上限超时/取消：不自动关弹层，回退既有快照预选。
            if (results != null) {
                val top5 = results.filter { it.latencyMs != null }.take(5)
                for (group in poolGroups) {
                    val cands = top5.map { r ->
                        val info = HembedBuiltinPool.byIp(r.ip)
                        QuickCandidate(
                            ip = r.ip,
                            subtitle = info?.let { regionLabel(it) } ?: r.region,
                            latencyMs = r.latencyMs,
                            isLast = false,
                        )
                    }
                    // 全量完成最终预选：无上次未过期选择时预选本轮最快；
                    // 用户已手动点选的组 preselect 内部直接跳过，不覆盖。
                    preselect(group, cands)
                    // 全量结果落盘刷新快照，供下次启动免测速（只写自动层快照，不覆盖手动）。
                    val now = System.currentTimeMillis()
                    Preferences.updateMediaGroup(group.groupKey) {
                        it.copy(
                            lastTop = top5.map { r ->
                                MediaCdnTopResult(r.ip, HembedBuiltinPool.byIp(r.ip)?.regionZh ?: r.region, r.latencyMs)
                            },
                            lastTestedAtMs = now,
                            lastNetSignature = signature,
                        )
                    }
                }
            }
        }
        testing = false
    }

    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
    ) {
        Column(
            Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
        ) {
            Text(
                stringResource(R.string.media_cdn_quick_title),
                style = MaterialTheme.typography.titleMedium,
            )
            Text(
                stringResource(
                    R.string.media_cdn_quick_subtitle,
                    if (site == com.yenaly.han1meviewer.constant.SiteKey.JAVCHU) "javchu.com" else "hanime1.me",
                ),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(top = 2.dp, bottom = 8.dp),
            )
            if (testing) {
                LinearProgressIndicator(
                    progress = {
                        if (HembedBuiltinPool.IPS.isEmpty()) 0f
                        else testDone.toFloat() / HembedBuiltinPool.IPS.size
                    },
                    modifier = Modifier.fillMaxWidth(),
                )
                Text(
                    stringResource(
                        R.string.media_cdn_quick_testing_progress,
                        testDone,
                        HembedBuiltinPool.IPS.size,
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.padding(top = 6.dp, bottom = 8.dp),
                )
            }
            LazyColumn(
                Modifier.fillMaxWidth().heightIn(max = 380.dp),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                items(groups, key = { it.groupKey }) { group ->
                    val isVideo = group.kind == "cdn2020"
                    val expanded = !isVideo && groups.size == 1 || isVideo || imageExpanded
                    Column {
                        Text(
                            text = when {
                                isVideo -> stringResource(R.string.media_cdn_group_video)
                                groups.size > 1 -> stringResource(R.string.media_cdn_group_image)
                                else -> stringResource(R.string.media_cdn_group_hembed)
                            },
                            style = MaterialTheme.typography.titleSmall,
                            modifier = Modifier.padding(top = 8.dp, bottom = 2.dp),
                        )
                        if (!group.hasBuiltinPool) {
                            // cdn2020 降级：只自动/重新解析 + 说明，不显示空列表/假 Top5。
                            Text(
                                stringResource(R.string.media_cdn_degraded_note),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                RadioButton(
                                    selected = selections[group.groupKey] == null,
                                    onClick = { userPickedGroups = userPickedGroups + group.groupKey; selections = selections + (group.groupKey to null) },
                                )
                                Text(stringResource(R.string.media_cdn_region_auto))
                            }
                            TextButton(onClick = {
                                Preferences.updateMediaGroup(group.groupKey) {
                                    it.copy(autoPick = false, autoIp = "", autoRegion = "")
                                }
                            }) { Text(stringResource(R.string.media_cdn_re_resolve)) }
                        } else if (!expanded) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                RadioButton(
                                    selected = selections[group.groupKey] == null,
                                    onClick = { userPickedGroups = userPickedGroups + group.groupKey; selections = selections + (group.groupKey to null) },
                                )
                                Text(stringResource(R.string.media_cdn_quick_auto_fastest))
                                Spacer(Modifier.weight(1f))
                                TextButton(onClick = { imageExpanded = true }) {
                                    Text(stringResource(R.string.media_cdn_quick_more))
                                }
                            }
                        } else {
                            val p = Preferences.mediaGroup(group.groupKey)
                            val lastIp = p.manualIp.ifBlank { if (p.autoPick) p.autoIp else "" }
                            val cands = quickCandidates(group, p)
                            // 自动（最快）行
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                RadioButton(
                                    selected = selections[group.groupKey] == null,
                                    onClick = { userPickedGroups = userPickedGroups + group.groupKey; selections = selections + (group.groupKey to null) },
                                )
                                Text(stringResource(R.string.media_cdn_quick_auto_fastest))
                            }
                            cands.forEach { c ->
                                CdnIpRow(
                                    ip = c.ip,
                                    subtitle = c.subtitle,
                                    latencyMs = c.latencyMs,
                                    tested = true,
                                    isFastest = cands.firstOrNull { it.latencyMs != null }?.ip == c.ip,
                                    isLast = c.isLast || (lastIp.isNotBlank() && c.ip == lastIp),
                                    selected = selections[group.groupKey] == c.ip,
                                    onClick = { userPickedGroups = userPickedGroups + group.groupKey; selections = selections + (group.groupKey to c.ip) },
                                )
                            }
                            TextButton(onClick = onOpenFullPicker) {
                                Text(stringResource(R.string.media_cdn_quick_more))
                            }
                        }
                    }
                }
            }
            Spacer(Modifier.height(8.dp))
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                TextButton(onClick = onDismiss) {
                    Text(stringResource(R.string.media_cdn_quick_skip))
                }
                TextButton(
                    onClick = {
                        // 点确定才生效：每组写入（null=走自动层清空手动），两组不串选。
                        for (group in groups) {
                            if (!group.hasBuiltinPool) continue
                            val pick = selections[group.groupKey]
                            val now = System.currentTimeMillis()
                            if (pick == null) {
                                val top = Preferences.mediaGroup(group.groupKey).lastTop.firstOrNull { it.latencyMs != null }
                                Preferences.updateMediaGroup(group.groupKey) {
                                    it.copy(
                                        manualIp = "", manualSource = "", manualSelectedAtMs = 0L,
                                        autoPick = top != null,
                                        autoIp = top?.ip.orEmpty(),
                                        autoRegion = top?.region.orEmpty(),
                                        lastNetSignature = currentNetSignature(context),
                                    )
                                }
                            } else {
                                val info = HembedBuiltinPool.byIp(pick)
                                Preferences.updateMediaGroup(group.groupKey) {
                                    it.copy(
                                        manualIp = pick,
                                        manualSource = if (info != null) "builtin" else "manual-fill",
                                        manualSelectedAtMs = now,
                                        lastNetSignature = currentNetSignature(context),
                                    )
                                }
                            }
                        }
                        onDismiss()
                    },
                    // 全量测速未完成且用户未手动点选时禁用确认，避免半程结果冒充
                    // 最终预选被直接写入；用户已点选（或缓存新鲜未测速）时可确认。
                    enabled = !testing || userPickedGroups.isNotEmpty(),
                ) { Text(stringResource(R.string.confirm)) }
            }
            Spacer(Modifier.height(12.dp))
        }
    }
}

private fun regionLabel(info: BuiltinHembedIp): String =
    info.regionZh + (if (info.code.isNotBlank()) " (${info.code})" else "") +
        (if (info.isV6) " · IPv6" else "")

private fun quickCandidates(group: MediaCdnGroup, p: com.yenaly.han1meviewer.logic.prefs.MediaCdnGroupPrefs): List<QuickCandidate> {
    val lastIp = p.manualIp.ifBlank { if (p.autoPick) p.autoIp else "" }
    return p.lastTop.take(5).map { top ->
        val info = HembedBuiltinPool.byIp(top.ip)
        QuickCandidate(
            ip = top.ip,
            subtitle = info?.let { regionLabel(it) } ?: top.region,
            latencyMs = top.latencyMs,
            isLast = lastIp.isNotBlank() && top.ip == lastIp,
        )
    }
}
