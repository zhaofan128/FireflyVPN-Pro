pluginManagement {
    repositories {
        // 插件解析只走官方仓库：阿里云镜像在部分网络下返回 502，
        // 会让整个构建在解析 KSP 插件时直接失败。
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        mavenCentral()
        maven { url = uri("https://maven.aliyun.com/repository/google") }
        maven { url = uri("https://maven.aliyun.com/repository/public") }
    }
}

rootProject.name = "FireflyVPN"
include(":app")
