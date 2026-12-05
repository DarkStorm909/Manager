plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

val youtubedlAndroid = "0.18.1"

android {
    namespace = "io.kestrel.downloader"
    compileSdk = 35

    buildFeatures {
        buildConfig = true
    }

        defaultConfig {
        applicationId = "io.kestrel.downloader"
        minSdk = 24
        targetSdk = 35
        versionCode = 21
        versionName = "5.1.0"

        ndk {
            abiFilters.add("arm64-v8a")
            abiFilters.add("armeabi-v7a")
            abiFilters.add("x86_64")
        }
    }

    // Persistent signing certificate so every future Kestrel APK updates cleanly in-place
    // WITHOUT ever needing to uninstall the previous version!
    signingConfigs {
        create("kestrelRelease") {
            storeFile = file("kestrel-release-key.p12")
            storePassword = System.getenv("KESTREL_KEYSTORE_PASSWORD") ?: "kestrel_sovereign_key_2026"
            keyAlias = System.getenv("KESTREL_KEY_ALIAS") ?: "kestrel"
            keyPassword = System.getenv("KESTREL_KEY_PASSWORD") ?: "kestrel_sovereign_key_2026"
            enableV1Signing = true
            enableV2Signing = true
            enableV3Signing = true
        }
    }

    buildTypes {
        debug {
            signingConfig = signingConfigs.getByName("kestrelRelease")
        }
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("kestrelRelease")
        }
    }

    splits {
        abi {
            isEnable = true
            reset()
            include("arm64-v8a", "armeabi-v7a", "x86_64")
            isUniversalApk = false
        }
    }

    packaging {
        jniLibs {
            useLegacyPackaging = true
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }
}

dependencies {
    testImplementation("junit:junit:4.13.2")
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("androidx.drawerlayout:drawerlayout:1.2.0")
    implementation("androidx.swiperefreshlayout:swiperefreshlayout:1.1.0")
    implementation("androidx.webkit:webkit:1.11.0")
    implementation("com.google.android.material:material:1.12.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")

    // Embedded standalone yt-dlp + Python + FFmpeg + Aria2c engine (no Termux needed!)
    implementation("io.github.junkfood02.youtubedl-android:library:$youtubedlAndroid")
    implementation("io.github.junkfood02.youtubedl-android:ffmpeg:$youtubedlAndroid")
    implementation("io.github.junkfood02.youtubedl-android:aria2c:$youtubedlAndroid")
}
