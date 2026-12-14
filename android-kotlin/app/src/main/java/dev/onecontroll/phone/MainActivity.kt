package dev.onecontroll.phone

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import dev.onecontroll.phone.theme.OneColors
import dev.onecontroll.phone.theme.OneControllTheme
import dev.onecontroll.phone.ui.OneControllApp

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        OneColors.loadFromPrefs(this)
        enableEdgeToEdge()
        setContent {
            OneControllTheme {
                OneControllApp()
            }
        }
    }
}
