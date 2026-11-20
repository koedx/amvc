package io.github.koedx.amvc

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import io.github.koedx.amvc.bench.BenchScreen
import io.github.koedx.amvc.ui.theme.AmvcTheme

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            AmvcTheme {
                BenchScreen()
            }
        }
    }
}
