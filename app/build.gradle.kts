import org.gradle.api.DefaultTask
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.tasks.InputFile
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.aboutlibraries.android)
    alias(libs.plugins.ksp)
    alias(libs.plugins.room)
}

// Version constants. APP_VERSION is semantic; REVISION_DATE is the ISO date of the
// revision. They are separate on purpose and are shown together in the HUD.
val appVersion = "0.0.11"
val revisionDate = "2026-12-28"

// versionCode derived from APP_VERSION: major * 10000 + minor * 100 + patch.
val appVersionCode = appVersion.split(".").map(String::toInt).let { (ma, mi, pa) -> ma * 10000 + mi * 100 + pa }

// Same NDK as :engine (pinned in engine/ffmpeg/versions.env). The app module needs it too:
// it is the one that strips debug symbols from native libraries when packaging the APK.
val nativeVersions: Map<String, String> = rootProject.file("engine/ffmpeg/versions.env").readLines()
    .map(String::trim).filter { "=" in it && !it.startsWith("#") }
    .associate { it.substringBefore("=") to it.substringAfter("=") }
val ndkVersionPinned: String = nativeVersions.getValue("NDK_VERSION")

// CI's workflow run number and commit, shown on the About screen and used by the in-app updater
// to order dev builds (softfog spec 02-updates.md). 0 and empty for local builds.
val buildRun: Int = System.getenv("GITHUB_RUN_NUMBER")?.toIntOrNull() ?: 0
val buildCommit: String = System.getenv("GITHUB_SHA") ?: ""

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
        buildConfigField("int", "BUILD_RUN", "$buildRun")
        buildConfigField("String", "COMMIT", "\"$buildCommit\"")
        buildConfigField("String", "FFMPEG_VERSION", "\"${nativeVersions.getValue("FFMPEG_VERSION")}\"")
        buildConfigField("String", "DAV1D_VERSION", "\"${nativeVersions.getValue("DAV1D_VERSION")}\"")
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
    testOptions {
        unitTests {
            isIncludeAndroidResources = true
            all {
                // ConvertTabTest: libamvc.so built for this computer, and files opened by number.
                val host = System.getenv("AMVC_HOST_LIB")
                it.inputs.property("hostLib", host ?: "").optional(true)
                if (host != null) {
                    it.inputs.dir("$host/lib")
                    it.systemProperty("java.library.path", "$host/lib")
                }
                it.jvmArgs("--add-opens=java.base/java.io=ALL-UNNAMED")
                it.maxHeapSize = "1500m"
                // Where Robolectric gets its Android images, if Maven Central is out of reach.
                System.getenv("AMVC_ROBOLECTRIC_REPO")?.let { url -> it.systemProperty("robolectric.dependency.repo.url", url) }
                it.testLogging { events("passed", "skipped", "failed"); exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL }
            }
        }
    }
    dependenciesInfo {
        includeInBundle = false
        includeInApk = false
    }
}

// Files from the repository root bundled into the APK's assets: amvc's licence for the licences
// screen, and CHANGELOG.md for About's What's new and full changelog (softfog spec 04-changelog.md).
abstract class DocAssets : DefaultTask() {
    @get:InputFile @get:PathSensitive(PathSensitivity.NONE) abstract val license: RegularFileProperty
    @get:InputFile @get:PathSensitive(PathSensitivity.NONE) abstract val changelog: RegularFileProperty
    @get:OutputDirectory abstract val outputDir: DirectoryProperty

    @TaskAction fun copy() {
        val out = outputDir.get().asFile
        license.get().asFile.copyTo(out.resolve("licenses/amvc-LICENSE.txt").apply { parentFile.mkdirs() }, overwrite = true)
        changelog.get().asFile.copyTo(out.resolve("changelog/CHANGELOG.md").apply { parentFile.mkdirs() }, overwrite = true)
    }
}

val docAssets = tasks.register<DocAssets>("docAssets") {
    license.set(rootProject.layout.projectDirectory.file("LICENSE"))
    changelog.set(rootProject.layout.projectDirectory.file("CHANGELOG.md"))
}

// Room's schema per database version, committed for migrations (spec/05-resume-state.md, Database).
room {
    schemaDirectory("$projectDir/schemas")
}

androidComponents {
    onVariants { variant ->
        variant.sources.assets?.addGeneratedSourceDirectory(docAssets, DocAssets::outputDir)
    }
}

dependencies {
    implementation(project(":engine"))
    implementation(libs.softfog.core)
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
    implementation(libs.androidx.room.runtime)
    ksp(libs.androidx.room.compiler)
    implementation(libs.androidx.work.runtime)
    debugImplementation(libs.androidx.compose.ui.tooling)
    testImplementation(libs.junit)
    testImplementation(libs.robolectric)
    testImplementation(libs.androidx.test.core)
    testImplementation(libs.androidx.work.testing)
}
