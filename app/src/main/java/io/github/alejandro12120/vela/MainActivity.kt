package io.github.alejandro12120.vela

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.lifecycle.ViewModelProvider
import io.github.alejandro12120.vela.keys.KeysViewModel
import io.github.alejandro12120.vela.servers.ServersViewModel
import io.github.alejandro12120.vela.ui.theme.VelaTheme

class MainActivity : ComponentActivity() {
    private lateinit var servers: ServersViewModel

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val keys = ViewModelProvider(this, ViewModelProvider.AndroidViewModelFactory(application))
            .get(KeysViewModel::class.java)
        servers = ViewModelProvider(this, ViewModelProvider.AndroidViewModelFactory(application))
            .get(ServersViewModel::class.java)
        setContent {
            VelaTheme {
                VelaApp(servers, keys)
            }
        }
    }

    override fun onResume() {
        super.onResume()
        servers.onResume(this)
    }

    override fun onPause() {
        servers.onPause(this)
        super.onPause()
    }

    override fun onDestroy() {
        servers.onPause(this)
        super.onDestroy()
    }
}
