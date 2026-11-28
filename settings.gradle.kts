pluginManagement {
    repositories {
        gradlePluginPortal()
        google()
        mavenCentral()
    }
}
dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        mavenCentral()
        maven { url = uri("https://jitpack.io/") }
        // 本地预编译 AAR：kathttp3（ngtcp2 H3 + BoringSSL ECH），与 bangumi-ech 同款
        // dev.kathttp3:kathttp3-release:1.0.0。JitPack 构建 kathttp3-ech 耗时过长
        // 且未完成，测试版先用本地 AAR；待 JitPack 就绪可再切坐标。
        maven { url = uri("libs") }
    }
}
rootProject.name = "Han1meViewer"
include(":app")
