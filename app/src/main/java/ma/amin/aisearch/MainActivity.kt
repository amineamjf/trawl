package ma.amin.aisearch

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import ma.amin.aisearch.ui.AminRoot
import ma.amin.aisearch.ui.AppViewModel
import ma.amin.aisearch.ui.theme.AminTheme

class MainActivity : ComponentActivity() {
  private val vm: AppViewModel by viewModels()

  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    enableEdgeToEdge()
    setContent { AminTheme { AminRoot(vm) } }
  }
}
