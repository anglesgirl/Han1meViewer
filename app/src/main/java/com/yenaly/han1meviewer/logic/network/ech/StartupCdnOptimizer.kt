package com.yenaly.han1meviewer.logic.network.ech

import android.util.Log
import com.yenaly.han1meviewer.constant.CdnRegionNode
import com.yenaly.han1meviewer.logic.prefs.AppDataStore
import com.yenaly.han1meviewer.logic.prefs.Preferences
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 启动时媒体 CDN 优选（2026-12-08，用户令：每次打开都做一次 IP 优选，
 * 不要等播不了再去设置里看）。
 *
 * 后台跑，不阻塞启动：阿里云 DoH 实时解析 vdownload.hembed.com，
 * 对解析出的 IP 测纯 TCP 延迟（443 端口连通即算可达），选最快的写进设置
 * ——与设置里媒体 CDN 对话框点确认是同一份写入（mediaCdnAutoPick /
 * mediaCdnAutoIp / mediaCdnAutoIpRegion），两个媒体 CDN host 共用这个 IP。
 * 只管阿里云自动层：用户在内置池页签手动固定的 IP 优先级更高，不会被覆盖。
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
                if (!Preferences.backupCdnDefaultMigrated) {
                    Preferences.useBackupMediaCdn = true
                    Preferences.backupCdnDefaultMigrated = true
                    Log.i(TAG, "备用 CDN 已默认开启（一次性迁移）")
                }
                val ips = withContext(Dispatchers.IO) { AliyunDoh.resolveMediaCdnIps() }
                if (ips.isEmpty()) {
                    Log.i(TAG, "启动优选跳过：解析为空，保留上次结果")
                    return@launch
                }
                val results = CdnSpeedTester.testAll(
                    nodes = listOf(CdnRegionNode(AliyunDoh.RESOLVE_REGION, ips)),
                )
                val fastest = CdnSpeedTester.fastest(results)
                if (fastest == null) {
                    Log.i(TAG, "启动优选跳过：全部节点超时，保留上次结果")
                    return@launch
                }
                Preferences.mediaCdnAutoPick = true
                Preferences.mediaCdnAutoIp = fastest.ip
                Preferences.mediaCdnAutoIpRegion = fastest.region
                Log.i(TAG, "启动优选完成：${fastest.ip}（${fastest.region}，${fastest.latencyMs}ms）")
            } catch (e: Exception) {
                Log.i(TAG, "启动优选失败，保留上次结果：${e.message}")
            }
        }
    }
}
