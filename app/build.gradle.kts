plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.merin.a11yguard2"
    compileSdk = 36

    signingConfigs {
        create("release") {
            storeFile = rootProject.file("a11yguard2-release.jks")
            storePassword = "a11yguard2"
            keyAlias = "a11yguard2"
            keyPassword = "a11yguard2"
        }
    }

    defaultConfig {
        // 只保留中文和英文资源，砍掉其他语言（省 0.5-1 MB）
        // 本应用只面向中文用户，其他语言资源纯属浪费。
        resourceConfigurations += listOf("zh", "zh-rCN", "zh-rTW", "en")

        // 只打包 arm64-v8a：省掉 armeabi-v7a / x86 / x86_64 的 native 库
        ndk {
            abiFilters += listOf("arm64-v8a")
        }

        applicationId = "com.merin.a11yguard2"
        minSdk = 26
        targetSdk = 34
        // 3.0.0：新增语音控制（系统辅助应用+自定义关键词）；修重命名不刷新；震动改预定义效果
        versionCode = 83800 + 363
        versionName = "8.20.0"

        // ── 内置更新源（编译期注入）──
        //
        // 二次开发时无需改 Kotlin 代码，三种方式任选：
        //   1. 直接改这一行的默认值
        //   2. 命令行覆盖：./gradlew assembleRelease -PupdateSource=你的名字/a11yguard2
        //   3. 环境变量覆盖：UPDATE_SOURCE=你的名字/a11yguard2 ./gradlew assembleRelease
        //
        // 用户在应用内仍可手动改成别的源（优先级高于这里）。
        // 留空 = 不内置，用户必须自己填。
        val srcDefault = "weis15617-blip/a11yguard2"
        val srcProp = (project.findProperty("updateSource") as String?)
            ?: System.getenv("UPDATE_SOURCE")
            ?: srcDefault
        buildConfigField("String", "DEFAULT_UPDATE_SOURCE", "\"" + srcProp + "\"")
    }

    // AGP 8 默认不生成 BuildConfig，内置更新源要用到
    buildFeatures {
        buildConfig = true
    }

    buildTypes {
        release {
            // ── 代码混淆 + 资源压缩 ──
            //
            // 原来关着，APK 里保留了大量无用的类名和调试信息。
            // DEX 占了 4.47 MB（总 9.57 MB 的 47%），是体积的大头。
            //
            // 打开之后 Kotlin 标准库、AndroidX 里没用到的分支会被裁掉，
            // 类名缩短，通常能省 25-40%。
            // PNG 优化（默认已开，显式声明）
            isCrunchPngs = true

            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            signingConfig = signingConfigs.getByName("release")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlin {
        // 旧的 kotlinOptions.jvmTarget 已弃用，改用 compilerOptions DSL
        compilerOptions {
            jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
        }
    }

    // 离线语音模型的 fst/mdl 是二进制文件，AAPT 默认会压缩它们，
    // 导致运行时按字节流读取失败（模型需要随机访问）。这里排除掉。
    // ── 打包排除 ──
    //
    // adb-kt 依赖 BouncyCastle 做 TLS 1.3 + SPAKE2（bcpkix/bctls/bcutil/bcprov），
    // 这四个 jar 都带 META-INF/LICENSE.md，不排除会报 "4 files found with path"。
    // 这些只是许可证文本，不影响运行。
    packaging {
        // APK 对齐优化（加载更快）
        jniLibs {
            useLegacyPackaging = false
        }

        resources {
            excludes += setOf(
                "META-INF/LICENSE.md",
                "META-INF/LICENSE-notice.md",
                "META-INF/LICENSE",
                "META-INF/NOTICE",
                "META-INF/NOTICE.md",
                "META-INF/DEPENDENCIES",
                "META-INF/versions/9/OSGI-INF/MANIFEST.MF"
            )
        }
    }
}

dependencies {
    implementation("dev.rikka.shizuku:api:13.1.5")
    implementation("dev.rikka.shizuku:provider:13.1.5")

    // adb-kt 和协程库已移除。
    //
    // 它们曾经用于「手机内自研配对」，但那条路实测走不通
    // （配对码失效、mDNS 搜不到、密钥不匹配），相关代码已全部删除。
    //
    // 留着它们代价很大：
    //   adb-kt → BouncyCastle → 后量子密码学（Picnic/LowMC）查表数据，
    //   光 lowmcL5/L3/L1.bin.properties 就 1.19 MB，
    //   加上 classes5.dex 的 3.28 MB，共约 4.5 MB 死重量。
    //
    // 授权改由两条路完成：
    //   ① Shizuku（用户自己激活）
    //   ② 电脑 adb 一条命令

    // ── Google 官方设计体系 ──
    // Material 3 组件：MaterialCardView / MaterialSwitch / MaterialButton /
    //   BottomNavigationView / TopAppBar / MaterialAlertDialog 等
    implementation("com.google.android.material:material:1.12.0")
    // AppCompat：让 Material 主题在 API 26+ 上行为一致
    implementation("androidx.appcompat:appcompat:1.7.0")
    // ConstraintLayout：复杂布局比 LinearLayout 嵌套更高效
    implementation("androidx.constraintlayout:constraintlayout:2.1.4")
    // RecyclerView：长列表（服务列表）替代 ScrollView + 线性堆叠
    implementation("androidx.recyclerview:recyclerview:1.3.2")

    // APK 只带库（~12MB），语言模型首次运行时下载到应用私有目录，

    testImplementation("junit:junit:4.13.2")
}