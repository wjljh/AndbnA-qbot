plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
    id("com.chaquo.python")
}

android {
    namespace = "com.wjljh.andbna"
    compileSdk = 37
    // miuix 0.9.5-rc02（及其带来的 Compose 1.13.0-rc01）的 AAR 元数据要求 compileSdk 37.2
    compileSdkMinor = 2
    buildToolsVersion = "37.0.0"

    defaultConfig {
        // 与旧版 com.wjljh.andbna.panel.debug 并存：用独立包名，签名不同也不冲突
        applicationId = "com.wjljh.andbna.qbot"
        minSdk = 26
        targetSdk = 37
        // 6 位 versionCode 方案（与 local/Updater.kt 的 versionCodeOf 同步）：
        // 正式版 = major*100000 + minor*10000 + patch*1000（如 2.8.0 → 280000）
        // 预发布 = 该正式版基值 - (10 - n)（如 2.8.0-pre1 → 279991）
        versionCode = 300000
        versionName = "3.0.0"

        // Chaquopy 版本：插件版本就是运行时依赖（com.chaquo.python.runtime:chaquopy_java）的版本，
        // 从根构建脚本的插件声明里读，避免在源码里再抄一份常量。
        val chaquopyVersion: String = runCatching {
            Regex("id\\(\\s*\"com\\.chaquo\\.python\"\\s*\\)\\s*version\\s*\"([^\"]+)\"")
                .find(rootProject.file("build.gradle.kts").readText())
                ?.groupValues?.get(1)
        }.getOrNull().orEmpty()
        buildConfigField("String", "CHAQUOPY_VERSION", "\"" + chaquopyVersion + "\"")

        // 只出 arm64-v8a（设备为 arm64 Android 17）
        ndk {
            abiFilters += listOf("arm64-v8a")
        }
    }

    signingConfigs {
        create("andbna") {
            // 用户提供的新签名（PKCS12，CN=AndbnA，有效期到 2126-10-29）。旧 andbna-qbot.jks 已不再使用。
            storeFile = rootProject.file("../signing/wjljh-andbna_sign.jks")
            storeType = "PKCS12"
            // 口令不入库：写在 ~/.gradle/gradle.properties 或环境变量里
            storePassword = (providers.gradleProperty("andbnaStorePassword")
                .orElse(providers.environmentVariable("ANDBN_STORE_PASSWORD")).orNull
                ?: error("缺少签名口令：请在 ~/.gradle/gradle.properties 里设置 andbnaStorePassword"))
            keyAlias = "andbna"
            keyPassword = (providers.gradleProperty("andbnaKeyPassword")
                .orElse(providers.environmentVariable("ANDBN_KEY_PASSWORD")).orNull
                ?: error("缺少签名口令：请在 ~/.gradle/gradle.properties 里设置 andbnaKeyPassword"))
        }
    }

    buildTypes {
        debug {
            // Debug 包改用 Android 默认调试签名，避免可调试构建复用正式版签名证书
            isMinifyEnabled = false
        }
        release {
            signingConfig = signingConfigs.getByName("andbna")
            // 开启 R8 裁剪（尤其裁掉 material-icons-extended 未引用图标）与资源压缩；
            // Chaquopy / Shizuku UserService / AIDL / ripple / miuix 反射保留规则见 proguard-rules.pro
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }

    androidResources {
        // 排除未被引用的 assets/personas/originals/（6 个参考原稿约 106KB），不打进 APK
        ignoreAssetsPattern = "!.svn:!.git:!.ds_store:!*.scc:.*:!CVS:!thumbs.db:!picasa.ini:!*~:!<dir>originals"
    }

    packaging {
        jniLibs {
            // 让 libproot.so / libproot-loader.so 等解压到 nativeLibraryDir（apk_data_file，允许 execve）
            useLegacyPackaging = true
            keepDebugSymbols += setOf(
                "**/libproot.so",
                "**/libproot-loader.so",
                "**/libtalloc.so",
                "**/libandroid-shmem.so",
            )
        }
    }

    buildFeatures {
        compose = true
        aidl = true
        // 关于页要读真实依赖版本（下面 CHAQUOPY_VERSION 靠它进 BuildConfig）
        buildConfig = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_21
        targetCompatibility = JavaVersion.VERSION_21
    }

    kotlin {
        // miuix-nav 的 NavDisplay/entry 是 JVM 21 编的内联函数，本模块必须同 target 才能内联
        compilerOptions {
            jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_21)
        }
    }
}

/**
 * debug 变体的独立包名：com.wjljh.andbna.debug.qbot（与 release 的 com.wjljh.andbna.qbot 并存，
 * 两者数据互不影响）。注意是 ...debug.qbot，不是 ...qbot.debug。
 *
 * AGP 9 把 buildType 级的 applicationId（和 applicationIdSuffix）整个删掉了，buildTypes.debug 里
 * 写 applicationId 会「Unresolved reference」——只能从 Variant API 改，且任务名与产物路径不变
 * （仍是 :app:assembleDebug → app/build/outputs/apk/debug/app-debug.apk）。
 */
androidComponents {
    onVariants(selector().withBuildType("debug")) { variant ->
        variant.applicationId.set("com.wjljh.andbna.debug.qbot")
    }
}

chaquopy {
    defaultConfig {
        // 设备端是 3.13，Chaquopy 强制 buildPython 必须同版本；支持通过属性/环境变量覆盖以适配不同机器与 CI
        version = "3.13"
        val pyBin = providers.gradleProperty("andbnaBuildPython")
            .orElse(providers.environmentVariable("ANDBN_BUILD_PYTHON"))
            .orNull
            ?: "/home/wjljh/toolchain/python313/python/bin/python3".takeIf { file(it).canExecute() }
            ?: "python3.13"
        buildPython(pyBin)
        pip {
            install("qq-botpy==1.2.1")
        }
    }
}

// 曾经这里 force 到 material-color-utilities 4.1.1，是为了让 material-kolor 4.1.1 能跑；
// 但 miuix 0.9.5-rc02 的莫奈路径（platformDynamicColors → colorsFromSeed）是编译在 6.0.0 上的，
// 要 com.materialkolor.dynamiccolor.DynamicScheme$Platform（4.1.1 里这个类在 scheme 包下），
// 钉死后一开「莫奈取色」就 ClassNotFoundException。
// 现在 material-kolor 升到 5.0.1、不再 force，让依赖按 miuix 的要求解析到 color-utilities 6.0.0。
dependencies {
    implementation("androidx.core:core-ktx:1.19.1")
    implementation("androidx.activity:activity-compose:1.13.0")
    implementation("androidx.compose.material3:material3:1.5.0-beta01")
    implementation("top.yukonga.miuix.kmp:miuix-ui-android:0.9.5-rc02")
    implementation("top.yukonga.miuix.kmp:miuix-icons-android:0.9.5-rc02")
    // 设置行组件（ArrowPreference / SwitchPreference / OverlayDropdownPreference）
    implementation("top.yukonga.miuix.kmp:miuix-preference-android:0.9.5-rc02")
    // kit 的 FloatingBottomBar（液体玻璃胶囊底栏）依赖 miuix 的 blur 模块
    implementation("top.yukonga.miuix.kmp:miuix-blur-android:0.9.5-rc02")
    // 二级页转场：miuix-nav 的 NavDisplay / NavDisplayEffects（与 SukiSU 同一支）
    implementation("top.yukonga.miuix.kmp:miuix-nav-android:0.9.5-rc02")
    // 玻璃材质（GlassTopAppBar / GlassCard / GlassTabRow…）：0.9.5 的视觉主力，
    // 不在 miuix-ui 的传递依赖里，必须单独声明（它会自己带 blur/material/ui）
    implementation("top.yukonga.miuix.kmp:miuix-glass-android:0.9.5-rc02")
    // 常规行图标（SukiSU 也是 Compose + Miuix 图标混用）
    implementation("androidx.compose.material:material-icons-core:1.7.8")
    // hero 状态图标要与 SukiSU 一致（Icons.Rounded.CheckCircleOutline）：圆环+勾，
    // 不是 miuix 的裸勾。版本与上面 core 对齐，R8 会裁掉没引用到的图标
    implementation("androidx.compose.material:material-icons-extended:1.7.8")

    // 主题设置页（kit 的 ColorPaletteScreenMiuix）：PaletteStyle / ColorSpec 两个枚举。
    // 5.0.1 与 miuix 要求的 color-utilities 6.0.0 同代，不再和莫奈路径打架。
    implementation("com.materialkolor:material-kolor:5.0.1")
    // 主题页的 collectAsStateWithLifecycle / dropUnlessResumed / viewModel()
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.10.0")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.10.0")

    // Shizuku：ADB 模式靠它把命令提到 shell 权限去跑（不需要 root）
    implementation("dev.rikka.shizuku:api:13.1.5")
    implementation("dev.rikka.shizuku:provider:13.1.5")

    // B 站扫码登录画二维码：只要纯 Java 的 zxing core（不带 android-embedded / 相机）
    implementation("com.google.zxing:core:3.5.3")
}
