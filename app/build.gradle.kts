// AURUM TV — app module (greenfield, written fresh 2026-12-01).
// Dependencies exactly as the feature agents' DEPS.md request, latest stable.
// Engines (owner decision 2026-12-02): mpv (default) / VLC / ExoPlayer,
// user-chosen in Settings, NO automatic switching between engines.
// midasvo libmpv requires compileSdk 37 — the app builds on 37,
// targetSdk stays 36, minSdk stays 23 (mpv itself needs API 26+).
import org.jetbrains.kotlin.gradle.dsl.JvmTarget
plugins {
    id("com.android.application")
    // NOTE (AGP 9.0+): kapt is incompatible with built-in Kotlin support —
    // Room uses KSP instead (see root build file).
    id("com.google.devtools.ksp")
}

android {
    namespace = "com.aurumtv.app"
    compileSdk = 37

    defaultConfig {
        applicationId = "com.aurumtv.app"
        minSdk = 23
        targetSdk = 36
        versionCode = 1
        versionName = "1.0.0"
        // TEMPORARY development-only automatic error screenshot.
        // Set false to disable instantly; remove with DevErrorScreenshot.
        buildConfigField("boolean", "DEV_ERROR_SCREENSHOT", "true")
        ndk {
            abiFilters += listOf("arm64-v8a", "armeabi-v7a")
        }
    }

    signingConfigs {
        create("release") {
            val ksPath = project.findProperty("keystorePath") as String?
            val ksPass = project.findProperty("keystorePassword") as String?
            val ksAlias = project.findProperty("keyAlias") as String?
            val ksKeyPass = project.findProperty("keyPassword") as String?
            if (!ksPath.isNullOrBlank()) {
                storeFile = file(ksPath)
                storePassword = ksPass
                keyAlias = ksAlias
                keyPassword = ksKeyPass
            }
        }
    }

    buildTypes {
        release {
            signingConfig = signingConfigs.getByName("release")
            isMinifyEnabled = false
            isShrinkResources = false
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    // NOTE: libVLC and libmpv BOTH ship libc++_shared.so per ABI — the APK
    // merge refuses the duplicate (CI run 46766572682). libc++_shared is the
    // NDK C++ STL, ABI-stable across NDK versions, so picking the first copy
    // is the standard, safe resolution.
    packaging {
        jniLibs {
            pickFirsts += "lib/**/libc++_shared.so"
        }
    }

    buildFeatures {
        viewBinding = true
        buildConfig = true
    }
}

// NOTE (AGP 9.0+): android.kotlinOptions{} no longer exists — the Kotlin JVM
// target moves here (official AGP 9 migration guide).
kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.18.0")
    implementation("androidx.appcompat:appcompat:1.8.0")
    implementation("com.google.android.material:material:1.14.0")
    implementation("androidx.constraintlayout:constraintlayout:2.2.2")
    implementation("androidx.recyclerview:recyclerview:1.4.0")
    implementation("androidx.activity:activity-ktx:1.13.0")
    implementation("androidx.fragment:fragment-ktx:1.9.1")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.9.4")
    implementation("androidx.lifecycle:lifecycle-process:2.8.7")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.11.0")
    implementation("androidx.media3:media3-exoplayer:1.11.1")
    // HLS/DASH media sources: DefaultMediaSourceFactory only creates
    // HlsMediaSource/DashMediaSource when these modules are on the
    // classpath; without them every .m3u8/.mpd URL falls back to the
    // progressive extractor and dies with ERROR_CODE_PARSING_
    // CONTAINER_UNSUPPORTED (3003) — field reports 2026-12-02.
    implementation("androidx.media3:media3-exoplayer-hls:1.11.1")
    implementation("androidx.media3:media3-exoplayer-dash:1.11.1")
    implementation("androidx.media3:media3-datasource:1.11.1")
    // SubtitleView overlay for ExoPlayer text-track cues (player screen).
    implementation("androidx.media3:media3-ui:1.11.1")
    implementation("androidx.media3:media3-datasource-okhttp:1.11.1")
    implementation("org.videolan.android:libvlc-all:3.7.8")
    // mpv engine (default): libmpv + FFmpeg + libplacebo, GPL-3.0-or-later.
    implementation("io.github.midasvo:libmpv:1.4.0")
    implementation("androidx.room:room-runtime:2.8.5")
    implementation("androidx.room:room-ktx:2.8.5")
    ksp("androidx.room:room-compiler:2.8.5")
    implementation("com.squareup.okhttp3:okhttp:5.4.0")
    implementation("androidx.security:security-crypto:1.1.0")
    testImplementation("junit:junit:4.13.2")
}
