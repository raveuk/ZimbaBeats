import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.google.services)
    alias(libs.plugins.firebase.crashlytics)
}


// Load keystore properties
val keystorePropertiesFile = rootProject.file("keystore.properties")
val keystoreProperties = Properties()
if (keystorePropertiesFile.exists()) {
    keystoreProperties.load(keystorePropertiesFile.inputStream())
}

android {
    namespace = "com.zimbabeats"
    compileSdk = 37

    val hasReleaseKeystore = keystorePropertiesFile.exists() && 
        file(keystoreProperties.getProperty("storeFile", "")).exists()

    // Signing configuration - use same key for debug and release if available
    signingConfigs {
        if (hasReleaseKeystore) {
            create("release") {
                storeFile = file(keystoreProperties["storeFile"] as String)
                storePassword = keystoreProperties["storePassword"] as String
                keyAlias = keystoreProperties["keyAlias"] as String
                keyPassword = keystoreProperties["keyPassword"] as String
            }
        }
    }

    defaultConfig {
        applicationId = "com.zimbabeats"
        minSdk = 24
        targetSdk = 37
        versionCode = 100
        versionName = "1.0.100"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"

        // BuildConfig fields for About section
        buildConfigField("String", "GITHUB_REPO", "\"raveuk/ZimbaBeats\"")
        buildConfigField("String", "AUTHOR", "\"ZimbaBeats\"")
        buildConfigField("String", "BUY_COFFEE_URL", "\"https://buymeacoffee.com/zimbabeats\"")
        manifestPlaceholders["crashlyticsCollectionEnabled"] = "true"
    }

    buildTypes {
        debug {
            // Disable Crashlytics in debug builds to prevent synchronous initialization timeout and startup ANR
            manifestPlaceholders["crashlyticsCollectionEnabled"] = "false"
            // Use release signing for debug too if available - ensures consistent signature for updates
            if (hasReleaseKeystore) {
                signingConfig = signingConfigs.getByName("release")
            }
        }
        release {
            manifestPlaceholders["crashlyticsCollectionEnabled"] = "true"
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            if (hasReleaseKeystore) {
                signingConfig = signingConfigs.getByName("release")
            }
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
        // Enable Java 8+ API desugaring to support newer APIs (like URLDecoder.decode(String, Charset))
        // on older Android devices (API < 33). This fixes NewPipe Extractor crashes on older devices.
        isCoreLibraryDesugaringEnabled = true
    }
    kotlin {
        compilerOptions {
            jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_11)
        }
    }
    buildFeatures {
        compose = true
        aidl = true
        buildConfig = true
    }
    lint {
        abortOnError = false
    }
    testOptions {
        unitTests.isReturnDefaultValues = true
    }

    // youtubedl-android ships its yt-dlp Python runtime as `libpython.zip.so` inside
    // its native libs folder. yt-dlp reads that file from `nativeLibraryDir` at runtime,
    // which only works when the libs are physically extracted on install. Modern AGP
    // defaults to keeping native libs inside the APK; force legacy packaging here so
    // the libs land on disk and yt-dlp can find them.
    packaging {
        jniLibs {
            useLegacyPackaging = true
            keepDebugSymbols += "**/*.zip.so"
        }
    }

    // ABI splits - generate separate APKs for each architecture
    splits {
        abi {
            isEnable = true
            reset()
            include("arm64-v8a", "armeabi-v7a", "x86_64")
            isUniversalApk = true // Also generate a universal APK with all ABIs
        }
    }

    // Rename APK outputs with architecture suffix
    applicationVariants.all {
        val variant = this
        variant.outputs.all {
            val output = this as com.android.build.gradle.internal.api.BaseVariantOutputImpl
            val abi = output.getFilter(com.android.build.api.variant.FilterConfiguration.FilterType.ABI.name)
            output.outputFileName = if (abi != null) {
                "ZimbaBeats-$abi.apk"
            } else {
                "ZimbaBeats.apk"
            }
        }
    }
}

dependencies {
    // Core Library Desugaring with NIO - enables Java 8+ APIs including Charset-based URLDecoder on older Android
    coreLibraryDesugaring("com.android.tools:desugar_jdk_libs_nio:2.1.5")

    // Module dependencies
    implementation(project(":core:domain"))
    implementation(project(":core:data"))
    implementation(project(":core:common"))
    implementation(project(":media"))
    implementation(project(":service"))

    // Media3 muxer + transformer — used by DownloadWorker to mux video-only + audio-only
    // streams into a single .mp4. Transformer additionally transcodes VP9/AV1 → H.264
    // when the source codec is not MP4-compatible. media3-effect is a Transformer
    // runtime dependency.
    implementation("androidx.media3:media3-muxer:${libs.versions.media3.get()}")
    implementation("androidx.media3:media3-transformer:${libs.versions.media3.get()}")
    implementation("androidx.media3:media3-effect:${libs.versions.media3.get()}")

    // Core Android
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.lifecycle.viewmodel.ktx)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.activity.compose)

    // Compose
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.graphics)
    implementation(libs.androidx.compose.ui.tooling.preview)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.compose.material.icons.extended)
    implementation(libs.androidx.compose.material3.windowsizeclass)

    // Navigation
    implementation(libs.androidx.navigation.compose)

    // Serialization (for Navigation)
    implementation(libs.kotlinx.serialization.json)

    // Koin
    implementation(libs.koin.android)
    implementation(libs.koin.androidx.compose)

    // Coil
    implementation(libs.coil.compose)
    implementation(libs.coil.network.okhttp)

    // Coroutines
    implementation(libs.kotlinx.coroutines.core)
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.kotlinx.coroutines.play.services)

    // Firebase
    implementation(platform(libs.firebase.bom))
    implementation(libs.firebase.auth)
    implementation(libs.firebase.firestore)
    implementation(libs.firebase.messaging)
    implementation(libs.firebase.config)
    implementation("com.google.firebase:firebase-analytics")
    implementation("com.google.firebase:firebase-crashlytics")
    implementation(libs.play.services.auth)

    // Google Sign-In with Credential Manager
    implementation(libs.credentials)
    implementation(libs.credentials.play.services.auth)
    implementation(libs.googleid)

    // WorkManager
    implementation(libs.androidx.work.runtime.ktx)

    // DataStore
    implementation(libs.androidx.datastore.preferences)

    // Palette for color extraction from album art
    implementation("androidx.palette:palette-ktx:1.0.0")

    // Testing
    testImplementation(libs.junit)
    testImplementation(libs.mockk)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.turbine)
    androidTestImplementation(libs.androidx.junit)
    androidTestImplementation(libs.androidx.espresso.core)
    androidTestImplementation(platform(libs.androidx.compose.bom))
    androidTestImplementation(libs.androidx.compose.ui.test.junit4)

    // Debug
    debugImplementation(libs.androidx.compose.ui.tooling)
    debugImplementation(libs.androidx.compose.ui.test.manifest)
}
