package io.github.alejandro12120.vela

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.lifecycle.ViewModelProvider
import io.github.alejandro12120.vela.keys.KeysScreen
import io.github.alejandro12120.vela.keys.KeysViewModel
import io.github.alejandro12120.vela.ui.theme.VelaTheme

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val keys = ViewModelProvider(this, ViewModelProvider.AndroidViewModelFactory(application))
            .get(KeysViewModel::class.java)
        setContent {
            VelaTheme {
                KeysScreen(keys)
            }
        }
    }
}
