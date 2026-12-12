plugins {
    id("com.android.application")
}

android {
    namespace = "com.uurustdesk"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.uurustdesk"
        minSdk = 26
        targetSdk = 35
        versionCode = 1
        versionName = "0.1.0"
        ndk { abiFilters += "arm64-v8a" }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    packaging {
        jniLibs {
            // 压缩 APK 内的原生库，安装时由系统解压。
            useLegacyPackaging = true
        }
    }
}

// 证书验证组件由原生核心构建脚本从 Cargo 锁定依赖中导出。
val platformVerifier = file("native-libs/rustls-platform-verifier.aar")
if (platformVerifier.isFile) {
    dependencies {
        implementation(files(platformVerifier))
        // 证书组件用 Kotlin 编译，本地 AAR 不会自动带入标准库。
        implementation("org.jetbrains.kotlin:kotlin-stdlib:1.9.10")
    }
}
