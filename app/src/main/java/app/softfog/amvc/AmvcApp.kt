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
import app.softfog.amvc.convert.ConvertController
import app.softfog.amvc.data.AmvcDatabase
import app.softfog.amvc.data.ItemState
import app.softfog.amvc.engine.job.StopReason
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull

/** Sets up softfog core: in-app updater, About and licences (D-065, `09-build-signing.md`). */
class AmvcApp : Application() {
    companion object {
        @Volatile var instance: AmvcApp? = null
            private set
    }

    override fun onCreate() {
        super.onCreate()
        instance = this
        ConvertController.ensureChannel(this)
        // An item paused for an update continues once the app runs again (D-068).
        Thread {
            val dao = AmvcDatabase.get(this).dao()
            dao.latestItem()?.takeIf { it.itemState == ItemState.PAUSED && it.reason == AmvcBusyHook.PAUSED_FOR_UPDATE }
                ?.let { ConvertController.start(this, it.id) }
        }.start()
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
 * amvc's busy rule (D-065, D-066, D-068): no install during a bench run; a running conversion is
 * paused at its next checkpoint first, and started again if the update is abandoned (after a
 * successful update, when the app next starts).
 */
object AmvcBusyHook : BusyHook {
    const val PAUSED_FOR_UPDATE = "paused for an update"
    @Volatile private var pausedItem: Long? = null

    override suspend fun prepareForInstall(): Readiness {
        if (AmvcWork.benchRunning.value) return Readiness.Busy("a benchmark is running")
        val id = ConvertController.running.value ?: return Readiness.Ready
        ConvertController.requestStop(id, StopReason.UPDATE)
        // A checkpoint comes within one picture; allow for a slow decoder start.
        withTimeoutOrNull(60_000) { ConvertController.running.first { it == null } }
            ?: return Readiness.Busy("a conversion did not pause")
        pausedItem = id
        return Readiness.Ready
    }

    override fun installAbandoned() {
        val id = pausedItem ?: return
        pausedItem = null
        AmvcApp.instance?.let { ConvertController.start(it, id) }
    }
}
