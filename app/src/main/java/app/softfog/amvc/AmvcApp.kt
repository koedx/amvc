package app.softfog.amvc

import android.app.Application
import app.softfog.core.ApkVariant
import app.softfog.core.AppLicense
import app.softfog.core.AppVersion
import app.softfog.core.NativeLib
import app.softfog.core.SoftFog
import app.softfog.core.SoftFogConfig
import app.softfog.core.update.BusyHook
import app.softfog.core.update.Readiness
import kotlinx.coroutines.flow.MutableStateFlow

/** Sets up softfog core: in-app updater, About and licences (D-065, `09-build-signing.md`). */
class AmvcApp : Application() {
    override fun onCreate() {
        super.onCreate()
        SoftFog.init(
            this,
            SoftFogConfig(
                appName = "amvc",
                icon = R.drawable.ic_launcher_foreground,
                version = AppVersion(AppInfo.APP_VERSION, AppInfo.REVISION_DATE, run = BuildConfig.BUILD_RUN, commit = BuildConfig.COMMIT),
                repo = "koedx/amvc",
                // The tablet runs the armeabi-v7a split; every other device the universal APK.
                apks = listOf(
                    ApkVariant("amvc-*-armeabi-v7a.apk", abis = setOf("armeabi-v7a")),
                    ApkVariant("amvc-*.apk"),
                ),
                license = AppLicense("MIT", "SoftFog Studios", textAsset = "licenses/amvc-LICENSE.txt"),
                nativeLibs = listOf(
                    NativeLib(
                        "FFmpeg", BuildConfig.FFMPEG_VERSION, "LGPL-2.1-or-later",
                        listOf("licenses/ffmpeg-COPYING.LGPLv2.1.txt", "licenses/ffmpeg-LICENSE.md"), "https://ffmpeg.org",
                    ),
                    NativeLib("dav1d", BuildConfig.DAV1D_VERSION, "BSD-2-Clause", listOf("licenses/dav1d-COPYING.txt"), "https://code.videolan.org/videolan/dav1d"),
                ),
                noticeAsset = "licenses/NOTICE.txt",
                aboutLibraries = R.raw.aboutlibraries,
                changelogAsset = "changelog/CHANGELOG.md",
                busy = AmvcBusyHook,
            ),
        )
    }
}

/** Long work in progress that an update must not interrupt. Set by the screens that run it. */
object AmvcWork {
    val benchRunning = MutableStateFlow(false)
}

/**
 * amvc's busy rule (D-065): no install during a bench run. Once jobs exist (v0.1 step 6), a running
 * job is paused at a checkpoint here first and resumed in [installAbandoned].
 */
object AmvcBusyHook : BusyHook {
    override suspend fun prepareForInstall(): Readiness =
        if (AmvcWork.benchRunning.value) Readiness.Busy("a benchmark is running") else Readiness.Ready
}
