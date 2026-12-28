package com.yenaly.han1meviewer.logic.network.ech

import android.util.Log
import com.yenaly.han1meviewer.constant.MediaCdnGroup
import com.yenaly.han1meviewer.constant.mediaCdnGroupsFor
import com.yenaly.han1meviewer.logic.prefs.AppDataStore
import com.yenaly.han1meviewer.logic.prefs.MediaCdnTopResult
import com.yenaly.han1meviewer.logic.prefs.Preferences
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 启动时媒体 CDN 优选（2026-12-08，用户令：每次打开都做一次 IP 优选，
 * 不要等播不了再去设置里看）。
 *
 * 后台跑，不阻塞启动：按当前站分组，只对已有内置池的 hembed 组做——
 * 对内置 247 池做纯 TCP 443 全量测速（并发 14、单 IP 超时 2 秒，与弹窗同一
 * [CdnSpeedTester] 口径），选最快的写进该组自动层，并落盘 Top 快照供启动快速
 * 选择免测速。早期版本只测阿里云解析出的约 5 个 IP，会把阿里云当前最快冒充
 * 全量最快（2026-12-28 用户真机反馈），故改为全量；阿里云实时解析仅在弹窗
 * 「阿里云当前 IP」页签使用，本优选器不再走该路径。
 * 只写自动层：用户手动固定的 IP 优先级更高，不会被覆盖；cdn2020 组无池，
 * 本优选不写任何假结果（走正常解析）。
 *
 * 失败（解析不到、全部节点超时、无网络）时静默保留上次的结果，只记
 * 日志，不弹任何提示。同一进程只跑一次。
 *
 * 另含备用 CDN 默认开的一次性迁移：老用户存量设置里 useBackupMediaCdn
 * 是 false（旧默认值），首次启动翻成 true 并置标记，此后用户自己关
 * 了不再动；新用户直接走 AppSettings 的新默认值 true。
 */
object StartupCdnOptimizer {

    private const val TAG = "StartupCdnOptimizer"

    private val started = AtomicBoolean(false)

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    fun start() {
        if (!started.compareAndSet(false, true)) return
        scope.launch {
            try {
                // 等设置快照读好再读写，避免用默认值误判迁移标记。
                AppDataStore.awaitReady()
                // 一次性分组迁移：旧全局 hembed 选择迁入 hanme-hembed（手动 IP 不丢）。
                Preferences.ensureMediaCdnGroupsMigrated()
                if (!Preferences.backupCdnDefaultMigrated) {
                    Preferences.useBackupMediaCdn = true
                    Preferences.backupCdnDefaultMigrated = true
                    Log.i(TAG, "备用 CDN 已默认开启（一次性迁移）")
                }
                val groups = mediaCdnGroupsFor(Preferences.currentSite)
                    .filter { it.hasBuiltinPool }
                for (group in groups) {
                    optimizeGroup(group)
                }
            } catch (e: Exception) {
                Log.i(TAG, "启动优选失败，保留上次结果：${e.message}")
            }
        }
    }

    /** 对单个 hembed 组：内置 247 全量 TCP 测速，写自动层 + Top 快照（不覆盖手动）。 */
    private suspend fun optimizeGroup(group: MediaCdnGroup) {
        try {
                // 全量测内置 247 池（与弹窗同一 testPairs 路径），不走阿里云解析：
                // 否则 lastTop 只有阿里云当前约 5 个 IP，快速选择会拿它冒充全量最快。
                val results = CdnSpeedTester.testPairs(
                    pairs = HembedBuiltinPool.IPS.map { it.regionZh to it.ip },
                )
                val fastest = CdnSpeedTester.fastest(results)
                if (fastest == null) {
                    Log.i(TAG, "启动优选跳过[${group.groupKey}]：全部节点超时，保留上次结果")
                    return
                }
                val top = results.filter { it.latencyMs != null }
                    .sortedBy { it.latencyMs ?: Long.MAX_VALUE }
                    .take(5)
                    .map { MediaCdnTopResult(ip = it.ip, region = it.region, latencyMs = it.latencyMs) }
                val now = System.currentTimeMillis()
                Preferences.updateMediaGroup(group.groupKey) {
                    it.copy(
                        autoPick = true,
                        autoIp = fastest.ip,
                        autoRegion = fastest.region,
                        lastTop = top,
                        lastTestedAtMs = now,
                    )
                }
                Log.i(TAG, "启动优选完成[${group.groupKey}]：${fastest.ip}（${fastest.region}，${fastest.latencyMs}ms）")
        } catch (e: Exception) {
            Log.i(TAG, "启动优选失败[${group.groupKey}]，保留上次结果：${e.message}")
        }
    }
}
