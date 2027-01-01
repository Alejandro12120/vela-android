package io.github.alejandro12120.vela.servers

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import io.github.alejandro12120.vela.R

@Composable
fun HostTrustDialog(request: HostTrustRequest) {
    AlertDialog(
        onDismissRequest = { request.answer.complete(false) },
        title = { Text(stringResource(R.string.trust_server_title)) },
        text = {
            Column(
                Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text(stringResource(R.string.trust_server_body))
                Text(request.address)
                Text(stringResource(R.string.host_key_algorithm, request.algorithm))
                Fingerprint(request.fingerprint)
            }
        },
        confirmButton = {
            TextButton(onClick = { request.answer.complete(true) }) {
                Text(stringResource(R.string.trust_and_connect))
            }
        },
        dismissButton = {
            TextButton(onClick = { request.answer.complete(false) }) { Text(stringResource(R.string.cancel)) }
        },
        properties = DialogProperties(dismissOnClickOutside = false),
    )
}

@Composable
fun ChangedHostKeyDialog(fingerprint: String, onClose: () -> Unit) {
    AlertDialog(
        onDismissRequest = onClose,
        title = { Text(stringResource(R.string.host_key_changed_title)) },
        text = {
            Column(
                Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text(stringResource(R.string.host_key_changed_body))
                Text(stringResource(R.string.new_fingerprint))
                Fingerprint(fingerprint)
            }
        },
        confirmButton = { TextButton(onClick = onClose) { Text(stringResource(R.string.close)) } },
        properties = DialogProperties(dismissOnClickOutside = false),
    )
}

@Composable
fun PasswordPromptDialog(request: PasswordRequest) {
    // Keep password text in composition memory only (never rememberSaveable) and clear on every exit.
    var password by remember(request) { mutableStateOf("") }
    var reveal by remember(request) { mutableStateOf(false) }
    val focus = remember(request) { FocusRequester() }
    DisposableEffect(request) {
        onDispose { password = "" }
    }
    val submit: () -> Unit = {
        if (password.isNotEmpty()) {
            val value = password
            password = ""
            request.answer.complete(value)
        }
    }
    val cancel: () -> Unit = {
        password = ""
        request.answer.complete(null)
    }
    AlertDialog(
        onDismissRequest = cancel,
        title = { Text(stringResource(R.string.password_prompt_title)) },
        text = {
            LaunchedEffect(request) { focus.requestFocus() }
            Column(
                Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text(request.destination)
                Text(stringResource(R.string.auth_password_note))
                if (request.retry) {
                    Text(
                        stringResource(R.string.password_prompt_retry),
                        color = MaterialTheme.colorScheme.error,
                        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                    )
                }
                OutlinedTextField(
                    value = password,
                    onValueChange = { password = it },
                    modifier = Modifier.fillMaxWidth().focusRequester(focus),
                    label = { Text(stringResource(R.string.server_password)) },
                    singleLine = true,
                    visualTransformation = if (reveal) VisualTransformation.None else PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(
                        autoCorrectEnabled = false,
                        keyboardType = KeyboardType.Password,
                        imeAction = ImeAction.Done,
                    ),
                    keyboardActions = KeyboardActions(onDone = { submit() }),
                    trailingIcon = {
                        TextButton(onClick = { reveal = !reveal }) {
                            Text(stringResource(if (reveal) R.string.hide_password else R.string.show_password))
                        }
                    },
                )
            }
        },
        confirmButton = {
            TextButton(onClick = submit, enabled = password.isNotEmpty()) {
                Text(stringResource(R.string.connect))
            }
        },
        dismissButton = {
            TextButton(onClick = cancel) { Text(stringResource(R.string.cancel)) }
        },
        properties = DialogProperties(dismissOnClickOutside = false),
    )
}

@Composable
private fun Fingerprint(value: String) {
    SelectionContainer {
        Text(value, style = MaterialTheme.typography.bodyMedium.copy(fontFamily = FontFamily.Monospace))
    }
}
