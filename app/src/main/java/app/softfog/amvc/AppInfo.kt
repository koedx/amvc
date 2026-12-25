package app.softfog.amvc

import app.softfog.core.AppVersion

/** Version constants, kept separate and shown together in the HUD. Set in app/build.gradle.kts. */
object AppInfo {
    const val APP_VERSION: String = BuildConfig.APP_VERSION
    const val REVISION_DATE: String = BuildConfig.REVISION_DATE
    val VERSION = AppVersion(APP_VERSION, REVISION_DATE, run = BuildConfig.BUILD_RUN, commit = BuildConfig.COMMIT)

    /** SoftFog Core's version line, with the CI run: "v0.0.11 (51) · 2026-12-25". */
    val HUD: String get() = VERSION.hud
}
