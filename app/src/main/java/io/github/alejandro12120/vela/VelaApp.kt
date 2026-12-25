package io.github.alejandro12120.vela

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalResources
import io.github.alejandro12120.vela.keys.KeysScreen
import io.github.alejandro12120.vela.keys.KeysViewModel
import io.github.alejandro12120.vela.servers.ChangedHostKeyDialog
import io.github.alejandro12120.vela.servers.HostTrustDialog
import io.github.alejandro12120.vela.servers.PasswordPromptDialog
import io.github.alejandro12120.vela.servers.ServerForm
import io.github.alejandro12120.vela.servers.ServersScreen
import io.github.alejandro12120.vela.servers.ServersViewModel
import io.github.alejandro12120.vela.servers.SessionScreen
import io.github.alejandro12120.vela.transfers.TransferConflictDialog
import io.github.alejandro12120.vela.transfers.rememberDownloadPicker
import io.github.alejandro12120.vela.transfers.rememberUploadPicker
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
    val download = rememberDownloadPicker(servers)
    val upload = rememberUploadPicker(servers)
    val snackbar = remember { SnackbarHostState() }
    val message = servers.transfers.messages.firstOrNull()
    LaunchedEffect(message?.id) {
        if (message != null) {
            snackbar.showSnackbar(message.message)
            servers.transfers.acknowledge(message.id)
        }
    }
    val terminalStatus = servers.session.terminalExitStatus
    val resources = LocalResources.current
    LaunchedEffect(terminalStatus) {
        if (terminalStatus != null) {
            snackbar.showSnackbar(resources.getString(R.string.terminal_exit_status, terminalStatus.toString()))
            servers.session.acknowledgeTerminalExit(terminalStatus)
        }
    }
    val sessionNotice = servers.session.notice
    LaunchedEffect(sessionNotice?.id) {
        if (sessionNotice != null) {
            snackbar.showSnackbar(sessionNotice.text(resources))
            servers.session.acknowledgeNotice(sessionNotice.id)
        }
    }
    // Screens with a FAB or bottom bar place the snackbar themselves, so it does not cover them.
    val snackbarHost: @Composable () -> Unit = { SnackbarHost(snackbar) }
    Box(Modifier.fillMaxSize()) {
        val session = servers.sessionServer
        if (session != null) {
            SessionScreen(
                servers,
                session,
                onDownload = download.pick,
                onRetryDownload = download.retry,
                onUpload = upload,
                snackbarHost = snackbarHost,
            )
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
                    servers, keys, snackbarHost,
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
        if (session == null && screen != "servers") {
            Box(Modifier.align(Alignment.BottomCenter).navigationBarsPadding()) { snackbarHost() }
        }
    }
    servers.transfers.conflict?.let { prompt ->
        key(prompt.id) {
            TransferConflictDialog(
                prompt.event, prompt.applyToAll,
                { servers.transfers.setApplyToAll(prompt.id, it) },
            ) { choice, _ -> servers.transfers.answerConflict(prompt.id, choice) }
        }
    }
    servers.trustPrompt.pending?.let { HostTrustDialog(it) }
    servers.passwordPrompt.pending?.let { PasswordPromptDialog(it) }
    servers.changedFingerprint?.let { ChangedHostKeyDialog(it, servers::leaveSession) }
}
