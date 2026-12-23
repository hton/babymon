plugins {
    id("com.android.application")
}

android {
    namespace = "app.babymon.tv"
    compileSdk = 36

    defaultConfig {
        minSdk = 28          // Mi Box 4 — Android 9
        targetSdk = 34
        versionCode = 35
        versionName = "0.8.25"
        ndk { abiFilters += listOf("armeabi-v7a", "arm64-v8a") }  // Mi Box 4 — 32-битный ARM; arm64 — эмулятор на Mac
    }

    buildFeatures { buildConfig = true }

    // Одна кодовая база — две сборки: приставка Android TV (пульт) и телефон/планшет (сенсорный экран)
    flavorDimensions += "device"
    productFlavors {
        create("tv") {
            dimension = "device"
            applicationId = "app.babymon.tv"
            buildConfigField("boolean", "IS_TV", "true")
        }
        create("mobile") {
            dimension = "device"
            applicationId = "app.babymon.mobile"
            buildConfigField("boolean", "IS_TV", "false")
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("debug")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    androidResources { noCompress += "onnx" }
    testOptions {
        unitTests.isReturnDefaultValues = true
        // кадры камеры для теста узнавания комнаты лежат вне проекта (снимки дома в код не кладём)
        unitTests.all { it.environment("BABYMON_FRAMES", System.getenv("BABYMON_FRAMES") ?: "") }
    }
}

dependencies {
    val media3 = "1.11.1"
    implementation("androidx.media3:media3-exoplayer:$media3")
    implementation("androidx.media3:media3-exoplayer-rtsp:$media3")
    implementation("androidx.media3:media3-ui:$media3")
    implementation("androidx.core:core-ktx:1.16.0")
    implementation("com.microsoft.onnxruntime:onnxruntime-android:1.32.0")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("com.google.zxing:core:3.5.3")          // QR-код на экране ТВ
    implementation("org.nanohttpd:nanohttpd:2.3.1")        // одноразовая страница для телефона
    testImplementation("junit:junit:4.13.2")
}
