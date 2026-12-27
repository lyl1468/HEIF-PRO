plugins {
    id("com.android.application")
}

android {
    namespace = "com.heifviewer"
    compileSdk = 37

    buildFeatures {
        buildConfig = true
    }

    defaultConfig {
        applicationId = "com.heifviewer"
        minSdk = 30
        // 删除走 MediaStore.createTrashRequest（系统"最近删除"），这个 API 要 R(30) 起；
        // 设备最老到 Android 11，targetSdk 必须落在正式版本上：
        // 环境里只有 SDK 37（Android 17 预览）平台，填 37 会让国产 ROM 直接拒装。
        targetSdk = 34
        // 发版脚本 / 本地升级联调可从命令行覆盖版本号，例如 -PappVersionCode=591 -PappVersionName=1.5.304
        versionCode = (project.findProperty("appVersionCode") as? String)?.toInt() ?: 598
        versionName = (project.findProperty("appVersionName") as? String) ?: "1.5.311"

        // 自动更新源：GitHub Releases 最新 release 里的 update.json + 百度网盘备用分享链接。
        // 发版时可从命令行覆盖，不改代码：
        //   ./gradlew assembleRelease -PupdateManifestUrl=https://github.com/<owner>/<repo>/releases/latest/download/update.json \
        //       -PupdateFallbackUrl=https://pan.baidu.com/s/xxxx?pwd=abcd
        val updateManifestUrl = (project.findProperty("updateManifestUrl") as? String)
            ?: "https://github.com/lyl1468/HEIF-PRO/releases/latest/download/update.json"
        val updateFallbackUrl = (project.findProperty("updateFallbackUrl") as? String)
            ?: "https://pan.baidu.com/s/5sjZL9SMw8Drg3YNvYyuKSQ"
        fun q(v: String) = v.replace("\\", "\\\\").replace("\"", "\\\"")
        buildConfigField("String", "UPDATE_MANIFEST_URL", "\"${q(updateManifestUrl)}\"")
        buildConfigField("String", "UPDATE_FALLBACK_URL", "\"${q(updateFallbackUrl)}\"")
        // 正式源必须 HTTPS；只有本地联调填 http://192.168/10.x 时才放开明文
        manifestPlaceholders["usesCleartextTraffic"] =
            if (updateManifestUrl.startsWith("http://")) "true" else "false"

        // 原生部分是预编译好的 libheifviewer.so，放在 src/main/jniLibs/<abi>/ 下，
        // 不走 CMake / externalNativeBuild —— 改 Kotlin 时不需要 NDK。
        // 改 heif_jni.cpp 后用 scripts/build-native.sh 重编。
        ndk {
            abiFilters += listOf("arm64-v8a", "x86_64")
        }
    }

    buildTypes {
        release {
            // 目前只出测试包：release 没配签名，用 debug 签名也能装。
            // 要发布的话在这里加 signingConfigs，别把 keystore 提交进仓库。
            signingConfig = signingConfigs.getByName("debug")
            isMinifyEnabled = false
            isShrinkResources = false
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    packaging {
        // .so 不做压缩，安装后直接 mmap，冷启动少一次解压
        jniLibs.useLegacyPackaging = false
    }
}

dependencies {
    // 这一版 UI 全部用 framework 自绘：网格、翻页、缩放、抽屉各自是一个自定义 View，
    // 不再依赖 RecyclerView / ViewPager2 / PhotoView。
    // 人脸局部曝光：ML Kit 内置模型，端侧离线检测；只取人脸框/角度，不做身份识别。
}
