plugins {
    id("com.android.application")
}

android {
    namespace = "com.heifviewer"
    compileSdk = 37

    defaultConfig {
        applicationId = "com.heifviewer"
        minSdk = 30
        // 删除走 MediaStore.createTrashRequest（系统"最近删除"），这个 API 要 R(30) 起；
        // 设备最老到 Android 11，targetSdk 必须落在正式版本上：
        // 环境里只有 SDK 37（Android 17 预览）平台，填 37 会让国产 ROM 直接拒装。
        targetSdk = 34
        versionCode = 579
        versionName = "1.5.292"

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
