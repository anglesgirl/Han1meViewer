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
                    )
                )
            }
            .build()
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        // #676 部分情况下会OOM，设置内存上限
        // UI_HIDDEN 是官方推荐释放 Bitmap 等界面资源的等级，同时也能覆盖后台内存压力。
        if (level >= TRIM_MEMORY_UI_HIDDEN) {
            SingletonImageLoader.get(this).memoryCache?.clear()
        }
    }

    private fun initCrashX() {
        CrashConfig.Builder.create()
            .backgroundMode(CrashConfig.BACKGROUND_MODE_SHOW_CUSTOM)
            .enabled(true)
            .includeDeviceInfo(true)
            .showErrorDetails(true)
            .showRestartButton(true)
            .showCloseButton(true)
            .showReportButton(true)
            .showCopyButtonInDetails(true)
            .logErrorOnRestart(true)
            .trackActivities(true)
            .minTimeBetweenCrashesMs(3000)
            .errorTitle(getString(R.string.crash_title))
            .errorDrawable(R.drawable.h_chan_cry)
            .errorMessage(getString(R.string.crash_message))
            .restartButtonText(getString(R.string.crash_restart))
            .closeButtonText(getString(R.string.crash_close))
            .detailsButtonText(getString(R.string.crash_details))
            .reportButtonText(getString(R.string.crash_report))
            .copyButtonText(getString(R.string.crash_copy))
            .restartActivity(MainActivity::class.java)
            .apply()
    }

    override fun onCreate() {
        super.onCreate()
        if (!isMainProcess()) return
        initCrashX()
        // 启动时媒体 CDN 优选（2026-12-08）：后台解析 + 测速选最快 IP，
        // 每次打开都做一次，不等播不了再去设置里看；含备用 CDN 默认开
        // 的一次性迁移。失败静默保留上次结果。
        StartupCdnOptimizer.start()
        ThemeUtils.applyDarkModeFromPreferences(this)
        ProxySelector.setDefault(HProxySelector(settingsStore))
        HProxySelector.rebuildNetwork()
        initFirebase()
        initNotificationChannel()

        val selected = Preferences.fakeLauncherIcon
        switchLauncher(selected)
    }

    private fun initFirebase() {
        // 用于处理 Firebase Analytics 初始化
        Firebase.analytics.setAnalyticsCollectionEnabled(Preferences.isAnalyticsEnabled)
        // 用于处理 Firebase Crashlytics 初始化
        Firebase.crashlytics.apply {
            isCrashlyticsCollectionEnabled = !BuildConfig.DEBUG
            setCustomKeys {
                key(
                    FirebaseConstants.APP_LANGUAGE,
                    AppLocale.preferredLanguage.toLanguageTag()
                )
                key(
                    FirebaseConstants.VERSION_SOURCE,
                    BuildConfig.VERSION_SOURCE
                )
            }
            // 网络环境上下文键（站点/镜像/代理/DoH 等），崩溃时用于还原用户网络配置
            HAnalytics.updateNetworkContextKeys()
        }
        // 用于处理 Firebase Remote Config 初始化
        Firebase.remoteConfig.apply {
            setConfigSettingsAsync(remoteConfigSettings {
                minimumFetchIntervalInSeconds = if (BuildConfig.DEBUG) 0 else 3 * 60 * 60
                fetchTimeoutInSeconds = 10
            })
            setDefaultsAsync(FirebaseConstants.remoteConfigDefaults)
            fetchAndActivate().addOnCompleteListener {
                appSession.getLatestVersion(delayMillis = 200)
            }
        }
        Firebase.database.setPersistenceEnabled(true)
    }

    private fun initNotificationChannel() {
        val nm = NotificationManagerCompat.from(this)

        val hanimeDownloadChannel = NotificationChannelCompat.Builder(
            DOWNLOAD_NOTIFICATION_CHANNEL,
            NotificationManagerCompat.IMPORTANCE_HIGH
        ).setName("Hanime Download").build()
        nm.createNotificationChannel(hanimeDownloadChannel)

        val appUpdateChannel = NotificationChannelCompat.Builder(
            UPDATE_NOTIFICATION_CHANNEL,
            NotificationManagerCompat.IMPORTANCE_HIGH
        ).setName("App Update").build()
        nm.createNotificationChannel(appUpdateChannel)
    }
    fun switchLauncher(alias: String) {
        val pm = packageManager

        val allAliases = listOf(
            "com.yenaly.han1meviewer.LauncherAliasDefault",
            "com.yenaly.han1meviewer.LauncherFakeCalc",
            "com.yenaly.han1meviewer.LauncherFakeCornhub",
            "com.yenaly.han1meviewer.LauncherFakeXxt"
        )

        allAliases.forEach { a ->
            val state = if (a == alias)
                PackageManager.COMPONENT_ENABLED_STATE_ENABLED
            else
                PackageManager.COMPONENT_ENABLED_STATE_DISABLED

            pm.setComponentEnabledSetting(
                ComponentName(this, a),
                state,
                PackageManager.DONT_KILL_APP
            )
        }
    }
}