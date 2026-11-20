package app.softfog.amvc

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import app.softfog.amvc.bench.BenchScreen
import app.softfog.amvc.ui.theme.AmvcTheme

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
