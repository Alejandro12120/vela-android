package io.github.alejandro12120.vela

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.lifecycle.ViewModelProvider
import io.github.alejandro12120.vela.keys.KeysViewModel
import io.github.alejandro12120.vela.servers.ServersViewModel
import io.github.alejandro12120.vela.ui.theme.VelaTheme
import io.github.alejandro12120.vela.terminal.TerminalService

class MainActivity : ComponentActivity() {
    private lateinit var servers: ServersViewModel

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val keys = ViewModelProvider(this, ViewModelProvider.AndroidViewModelFactory(application))
            .get(KeysViewModel::class.java)
        servers = ViewModelProvider(this, ViewModelProvider.AndroidViewModelFactory(application))
            .get(ServersViewModel::class.java)
        openNotification(intent)
        setContent {
            VelaTheme {
                VelaApp(servers, keys)
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        openNotification(intent)
    }

    private fun openNotification(intent: Intent?) {
        if (intent?.action == TerminalService.OPEN_TERMINAL && servers.sessionServer != null) {
            servers.session.terminal.selected = true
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
