package app.softfog.amvc

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import app.softfog.amvc.bench.BenchScreen
import app.softfog.amvc.ui.theme.AmvcTheme
import app.softfog.core.SoftFog
import app.softfog.core.about.AboutScreen
import app.softfog.core.about.LicensesScreen

/** Screens: the bench, and ⋮ → About → Open-source licences (D-065; amvc has no Settings yet). */
class MainActivity : ComponentActivity() {
    private enum class Screen { Bench, About, Licenses }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        // A real start, not a rotation: the silent update check, within its schedule and limits.
        if (savedInstanceState == null) SoftFog.updater.checkOnOpen()
        setContent {
            AmvcTheme {
                var screen by rememberSaveable { mutableStateOf(Screen.Bench) }
                when (screen) {
                    Screen.Bench -> BenchScreen(onAbout = { screen = Screen.About })
                    Screen.About -> AboutScreen(onBack = { screen = Screen.Bench }, onLicenses = { screen = Screen.Licenses }, showSchedule = true)
                    Screen.Licenses -> LicensesScreen(onBack = { screen = Screen.About })
                }
            }
        }
    }
}
