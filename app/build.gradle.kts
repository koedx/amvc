plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
}

// Version constants. APP_VERSION is semantic; REVISION_DATE is the ISO date of the
// revision. They are separate on purpose and are shown together in the HUD.
val appVersion = "0.0.7"
val revisionDate = "2026-12-03"

// versionCode derived from APP_VERSION: major * 10000 + minor * 100 + patch.
val appVersionCode = appVersion.split(".").map(String::toInt).let { (ma, mi, pa) -> ma * 10000 + mi * 100 + pa }

// Same NDK as :engine (pinned in engine/ffmpeg/versions.env). The app module needs it too:
// it is the one that strips debug symbols from native libraries when packaging the APK.
val ndkVersionPinned: String = rootProject.file("engine/ffmpeg/versions.env").readLines()
    .first { it.startsWith("NDK_VERSION=") }.substringAfter("=").trim()

// Release signing comes from environment variables set by CI (never from files in the repo).
val signingStorePath: String? = System.getenv("AMVC_KEYSTORE_PATH")

android {
    namespace = "app.softfog.amvc"
    ndkVersion = ndkVersionPinned
    compileSdk {
        version = release(37)
    }

    defaultConfig {
        applicationId = "app.softfog.amvc"
        minSdk = 29
        targetSdk = 37
        versionCode = appVersionCode
        versionName = appVersion
        buildConfigField("String", "APP_VERSION", "\"$appVersion\"")
        buildConfigField("String", "REVISION_DATE", "\"$revisionDate\"")
    }

    // Two APKs per build: universal (armeabi-v7a + arm64-v8a, whatever :engine builds) and
    // armeabi-v7a only for the tablet, which never loads the 64-bit library. ABI filters in
    // defaultConfig.ndk would conflict with splits, so the ABI list lives in :engine.
    splits {
        abi {
            isEnable = true
            reset()
            include("armeabi-v7a")
            isUniversalApk = true
        }
    }

    signingConfigs {
        if (signingStorePath != null) {
            create("release") {
                // Store type is left to the JDK default (PKCS12), which also reads JKS files.
                storeFile = file(signingStorePath)
                storePassword = System.getenv("SIGNING_STORE_PASSWORD")
                keyAlias = System.getenv("SIGNING_KEY_ALIAS")
                keyPassword = System.getenv("SIGNING_KEY_PASSWORD")
            }
        }
    }

    buildTypes {
        release {
            // R8 keeps the APK small for the tablet's limited storage.
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"))
            if (signingStorePath != null) {
                signingConfig = signingConfigs.getByName("release")
            }
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    buildFeatures {
        compose = true
        buildConfig = true
    }
    // Without defaultConfig ABI filters, AndroidX's own small native libraries would also bring
    // their x86 and x86_64 copies into the universal APK; amvc ships ARM only.
    packaging {
        jniLibs {
            excludes += listOf("lib/x86/**", "lib/x86_64/**")
        }
    }
    dependenciesInfo {
        includeInBundle = false
        includeInApk = false
    }
}

dependencies {
    implementation(project(":engine"))
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.tooling.preview)
    implementation(libs.androidx.compose.material3)
    implementation(libs.kotlinx.coroutines.android)
    debugImplementation(libs.androidx.compose.ui.tooling)
}
