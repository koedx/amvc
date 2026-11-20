package io.github.koedx.amvc

/** Version constants, kept separate and shown together in the HUD. Set in app/build.gradle.kts. */
object AppInfo {
    const val APP_VERSION: String = BuildConfig.APP_VERSION
    const val REVISION_DATE: String = BuildConfig.REVISION_DATE
    const val HUD: String = "v$APP_VERSION · $REVISION_DATE"
}
