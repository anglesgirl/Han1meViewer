package com.yenaly.han1meviewer.app

import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.os.Process
import androidx.core.app.NotificationChannelCompat
import androidx.core.app.NotificationManagerCompat
import androidx.hilt.work.HiltWorkerFactory
import androidx.work.Configuration
import coil3.ImageLoader
import coil3.SingletonImageLoader
import coil3.memory.MemoryCache
import com.developer.crashx.config.CrashConfig
import com.google.firebase.Firebase
import com.google.firebase.analytics.analytics
import com.google.firebase.crashlytics.crashlytics
import com.google.firebase.crashlytics.setCustomKeys
import com.google.firebase.database.database
import com.google.firebase.remoteconfig.remoteConfig
import com.google.firebase.remoteconfig.remoteConfigSettings
import com.yenaly.han1meviewer.BuildConfig
import com.yenaly.han1meviewer.constant.DOWNLOAD_NOTIFICATION_CHANNEL
import com.yenaly.han1meviewer.constant.FirebaseConstants
import com.yenaly.han1meviewer.logic.prefs.Preferences
import com.yenaly.han1meviewer.R
import com.yenaly.han1meviewer.constant.UPDATE_NOTIFICATION_CHANNEL
import com.yenaly.han1meviewer.base.AppLocale
import com.yenaly.han1meviewer.base.BaseApplication
import com.yenaly.han1meviewer.logic.network.HDns
import com.yenaly.han1meviewer.logic.network.HProxySelector
import com.yenaly.han1meviewer.logic.network.ech.CdnHostRewriter
import com.yenaly.han1meviewer.logic.network.ech.OkHttpImageFetcher
import com.yenaly.han1meviewer.logic.network.ech.StartupCdnOptimizer
import com.yenaly.han1meviewer.logic.network.interceptor.UserAgentInterceptor
import com.yenaly.han1meviewer.logic.prefs.AppSettingsStore
import com.yenaly.han1meviewer.logic.prefs.isMainProcess
import com.yenaly.han1meviewer.logic.session.AppSession
import com.yenaly.han1meviewer.ui.activity.MainActivity
import com.yenaly.han1meviewer.util.analytics.HAnalytics
import com.yenaly.han1meviewer.util.ui.ThemeUtils
import dagger.hilt.android.HiltAndroidApp
import okhttp3.OkHttpClient
import java.net.ProxySelector
import java.util.concurrent.TimeUnit
import javax.inject.Inject

/**
 * @project Hanime1
 * @author Yenaly Liew
 * @time 2022/06/08 008 17:32
 */
@HiltAndroidApp
class HanimeApplication : BaseApplication(), SingletonImageLoader.Factory, Configuration.Provider {

    @Inject
    lateinit var appSession: AppSession

    @Inject
    lateinit var settingsStore: AppSettingsStore

    @Inject
    lateinit var hiltWorkerFactory: HiltWorkerFactory

    // WorkManager 改为按需初始化（Manifest 已移除默认初始化器），用 Hilt 的工厂创建 @HiltWorker
    override val workManagerConfiguration: Configuration
        get() = Configuration.Builder().setWorkerFactory(hiltWorkerFactory).build()

    companion object {
        /**
         * 全局图片内存缓存上限。
         *
         * Coil3 默认会使用堆的 20%，在 256 MB 堆的设备上约 51 MB；再叠加播放器缓冲后
         * 很容易触发 OOM。统一限制到 32 MB，并让所有页面共用同一个 ImageLoader。
         */
        private const val IMAGE_MEMORY_CACHE_BYTES = 32L * 1024 * 1024
    }

    override fun newImageLoader(context: Context): ImageLoader {
        return ImageLoader.Builder(context)
            .memoryCache {
                MemoryCache.Builder()
                    .maxSizeBytes(IMAGE_MEMORY_CACHE_BYTES)
                    .build()
            }
            // 下载封面等非 Compose 场景统一走全局 ImageLoader，
            // 在这里挂上 HDns 与超时等网络配置；手动注册的组件排在
            // ServiceLoader 默认组件之前，会优先生效。
            // 图片走 OkHttp/H2 直取（2026-12-06，用户令移除全部 H3）：
            // 之前优先 kathttp3（H3/QUIC），但 H3 在用户网络上握手成功、
            // 传数据 30 秒读超时，同一节点 H2 却正常；图片与视频一致，
            // 全走 OkHttp/H2（HDns + CdnHostRewriter），不再试 H3。
            // 在这里挂上 HDns、超时与应用统一的 UA（代理沿用全局默认的 ProxySelector）；
            // 手动注册的组件排在 ServiceLoader 默认组件之前，会优先生效。
            .components {
                add(
                    OkHttpImageFetcher.Factory(
                        OkHttpClient.Builder()
                            .connectTimeout(5, TimeUnit.SECONDS)
                            .dns(HDns())
                            // 封面/头像全在 vdownload.hembed.com（移动按 SNI 封），与登录页
                            // 图片同一根因：改写到 CDN77 备用域名再握手（与 HyWebViewHelper 同理）。
                            .addInterceptor(CdnHostRewriter())
                            .addInterceptor(UserAgentInterceptor)
                            .build()
}