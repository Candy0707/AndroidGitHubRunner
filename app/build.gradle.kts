plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.candy.githubrunner"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.candy.githubrunner"
        minSdk = 26 // 支援 Android 8.0+ (需要 Os.symlink 與 NotificationChannel)
        targetSdk = 35 // 相容 Android 15
        // 透過 CI 環境變數自動遞增版本號，確保每次建置都能直接覆蓋更新
        versionCode = System.getenv("VERSION_CODE")?.toIntOrNull() ?: 1
        versionName = "1.0.${System.getenv("VERSION_CODE") ?: "0"}"

        // 官方 actions/runner 與 Termux proot 僅針對 64 位元 ARM 打包
        ndk {
            abiFilters += listOf("arm64-v8a")
        }
    }

    // 固定簽章設定：由 GitHub Actions Secrets 注入，確保每次產出的 APK 簽章一致
    signingConfigs {
        create("release") {
            val ksPath = System.getenv("KEYSTORE_PATH")
            if (!ksPath.isNullOrBlank() && file(ksPath).exists()) {
                storeFile = file(ksPath)
                storePassword = System.getenv("KEYSTORE_PASSWORD")
                keyAlias = System.getenv("KEY_ALIAS")
                keyPassword = System.getenv("KEY_PASSWORD")
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            // 若環境變數有提供 Keystore 則套用固定簽章
            val ksPath = System.getenv("KEYSTORE_PATH")
            if (!ksPath.isNullOrBlank() && file(ksPath).exists()) {
                signingConfig = signingConfigs.getByName("release")
            }
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    buildFeatures {
        viewBinding = true
    }

    packaging {
        jniLibs {
            // 關鍵設定：強制將 jniLibs 內的 libproot.so 等檔案解壓至 nativeLibraryDir
            // 才能在 Android 10+ 繞過 W^X 限制直接透過 ProcessBuilder 執行
            useLegacyPackaging = true
        }
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.google.android.material:material:1.12.0")
    implementation("androidx.constraintlayout:constraintlayout:2.2.0")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")

    // Coroutines 用於非同步下載、解壓與讀取串流日誌
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")

    // 用於解壓 Ubuntu rootfs (.tar.gz) 並保留 POSIX 權限與軟連結
    implementation("org.apache.commons:commons-compress:1.27.1")
}
