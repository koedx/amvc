plugins {
    alias(libs.plugins.android.library)
}

// Native dependencies are pinned in engine/ffmpeg/versions.env; the NDK version is read
// from there so the build script and Gradle always use the same NDK.
val nativeVersions: Map<String, String> = file("ffmpeg/versions.env").readLines()
    .map(String::trim)
    .filter { it.isNotEmpty() && !it.startsWith("#") && "=" in it }
    .associate { it.substringBefore("=") to it.substringAfter("=") }

android {
    namespace = "app.softfog.amvc.engine"
    compileSdk {
        version = release(37)
    }
    ndkVersion = nativeVersions.getValue("NDK_VERSION")

    defaultConfig {
        minSdk = 29
        ndk {
            abiFilters += listOf("armeabi-v7a", "arm64-v8a")
        }
        externalNativeBuild {
            cmake {
                // Static FFmpeg + dav1d from engine/ffmpeg/build.sh, one folder per ABI.
                arguments += "-DAMVC_NATIVE_DIR=${file("ffmpeg/out").absolutePath}"
            }
        }
    }
    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

// AMV reference files from engine/ffmpeg/check-encoders.sh (AMVC_MUX_FIXTURES), compared
// byte for byte by AmvMuxerFfmpegTest; without them that test is skipped.
tasks.withType<Test>().configureEach {
    System.getenv("AMVC_MUX_FIXTURES")?.let {
        systemProperty("amvc.muxFixtures", it)
        inputs.dir(it)
    }
}

dependencies {
    implementation(libs.androidx.core.ktx)
    implementation(libs.kotlinx.coroutines.android)
    testImplementation(libs.junit)
    testImplementation(libs.org.json)
}
