package app.softfog.amvc

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.material3.Icon
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationRail
import androidx.compose.material3.NavigationRailItem
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.addPathNodes
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.unit.dp
import app.softfog.amvc.bench.BenchScreen
import app.softfog.amvc.convert.ConvertScreen
import app.softfog.amvc.ui.theme.AmvcTheme
import app.softfog.core.SoftFog
import app.softfog.core.about.AboutScreen
import app.softfog.core.about.LicensesScreen

/**
 * Screens: the Convert and Bench tabs (bottom bar on compact screens, navigation rail on wide
 * ones), and ⋮ → About → Open-source licences (D-065; amvc has no Settings yet).
 */
class MainActivity : ComponentActivity() {
    private enum class Screen { Convert, Bench, About, Licenses }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        // A real start, not a rotation: the silent update check, within its schedule and limits.
        if (savedInstanceState == null) SoftFog.updater.checkOnOpen()
        setContent {
            AmvcTheme {
                var screen by rememberSaveable { mutableStateOf(Screen.Convert) }
                var tab by rememberSaveable { mutableStateOf(Screen.Convert) }
                val wide = LocalConfiguration.current.screenWidthDp >= 600
                val tabs = listOf(Screen.Convert to Icons.Convert, Screen.Bench to Icons.Bench)
                val bottomBar: @Composable () -> Unit = {
                    if (!wide) NavigationBar {
                        tabs.forEach { (s, icon) ->
                            NavigationBarItem(selected = tab == s, onClick = { tab = s; screen = s },
                                icon = { Icon(icon, contentDescription = null) }, label = { Text(s.name) })
                        }
                    }
                }
                val openAbout = { screen = Screen.About }
                @Composable
                fun tabContent() = when (tab) {
                    Screen.Bench -> BenchScreen(onAbout = openAbout, bottomBar = bottomBar)
                    else -> ConvertScreen(onAbout = openAbout, bottomBar = bottomBar)
                }
                when (screen) {
                    Screen.About -> AboutScreen(onBack = { screen = tab }, onLicenses = { screen = Screen.Licenses }, showSchedule = true)
                    Screen.Licenses -> LicensesScreen(onBack = { screen = Screen.About })
                    else -> if (wide) {
                        Row {
                            NavigationRail(Modifier.fillMaxHeight()) {
                                tabs.forEach { (s, icon) ->
                                    NavigationRailItem(selected = tab == s, onClick = { tab = s; screen = s },
                                        icon = { Icon(icon, contentDescription = null) }, label = { Text(s.name) })
                                }
                            }
                            tabContent()
                        }
                    } else {
                        tabContent()
                    }
                }
            }
        }
    }
}

/** Tab icons (Material Symbols paths). */
private object Icons {
    private fun icon(name: String, path: String) = ImageVector.Builder(name, 24.dp, 24.dp, 24f, 24f)
        .addPath(addPathNodes(path), fill = SolidColor(Color.Black))
        .build()

    val Convert: ImageVector by lazy {
        icon("Movie", "M18,4l2,4h-3l-2,-4h-2l2,4h-3l-2,-4H8l2,4H7L5,4H4c-1.1,0 -1.99,0.9 -1.99,2L2,18c0,1.1 0.9,2 2,2h16c1.1,0 2,-0.9 2,-2V4h-4z")
    }
    val Bench: ImageVector by lazy {
        icon("Speed", "M20.38,8.57l-1.23,1.85a8,8 0,0 1,-0.22 7.58H5.07A8,8 0,0 1,15.58 6.85l1.85,-1.23A10,10 0,0 0,3.35 19a2,2 0,0 0,1.72 1h13.85a2,2 0,0 0,1.74 -1,10 10,0 0,0 -0.27,-10.44zM10.59,15.41a2,2 0,0 0,2.83 0l5.66,-8.49 -8.49,5.66a2,2 0,0 0,0 2.83z")
    }
}
