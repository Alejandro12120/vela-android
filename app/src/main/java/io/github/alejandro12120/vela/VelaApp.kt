package io.github.alejandro12120.vela

import androidx.activity.compose.BackHandler
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import io.github.alejandro12120.vela.keys.KeysScreen
import io.github.alejandro12120.vela.keys.KeysViewModel
import io.github.alejandro12120.vela.servers.ChangedHostKeyDialog
import io.github.alejandro12120.vela.servers.HostTrustDialog
import io.github.alejandro12120.vela.servers.ServerForm
import io.github.alejandro12120.vela.servers.ServersScreen
import io.github.alejandro12120.vela.servers.ServersViewModel
import io.github.alejandro12120.vela.servers.SessionScreen
import java.util.UUID

@Composable
fun VelaApp(servers: ServersViewModel, keys: KeysViewModel) {
    var screen by rememberSaveable { mutableStateOf("servers") }
    var keysReturn by rememberSaveable { mutableStateOf("servers") }
    var formId by rememberSaveable { mutableStateOf("") }
    var editing by rememberSaveable { mutableStateOf(false) }
    val stateHolder = rememberSaveableStateHolder()
    val openKeys: (String) -> Unit = { returnScreen ->
        keysReturn = returnScreen
        keys.refresh()
        screen = "keys"
    }
    LaunchedEffect(servers.saveComplete) {
        if (servers.saveComplete) {
            stateHolder.removeState("form:$formId")
            screen = "servers"
            servers.acknowledgeSave()
        }
    }
    val session = servers.sessionServer
    if (session != null) {
        SessionScreen(servers, session)
    } else {
        when (screen) {
            "keys" -> {
                BackHandler { screen = keysReturn }
                KeysScreen(keys, onBack = { screen = keysReturn })
            }
            "form" -> stateHolder.SaveableStateProvider("form:$formId") {
                ServerForm(
                    id = formId,
                    initial = if (editing) servers.servers.find { it.id == formId } else null,
                    model = servers,
                    keys = keys,
                    onCancel = {
                        stateHolder.removeState("form:$formId")
                        servers.dismissStorageError()
                        screen = "servers"
                    },
                    onKeys = { openKeys("form") },
                )
            }
            else -> ServersScreen(
                servers, keys,
                onKeys = { openKeys("servers") },
                onAdd = {
                    formId = UUID.randomUUID().toString()
                    editing = false
                    servers.dismissStorageError()
                    screen = "form"
                },
                onEdit = { server ->
                    formId = server.id
                    editing = true
                    servers.dismissStorageError()
                    screen = "form"
                },
            )
        }
    }
    servers.trustPrompt.pending?.let { HostTrustDialog(it) }
    servers.changedFingerprint?.let { ChangedHostKeyDialog(it, servers::leaveSession) }
}
