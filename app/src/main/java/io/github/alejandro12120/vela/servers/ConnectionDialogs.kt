package io.github.alejandro12120.vela.servers

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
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
private fun Fingerprint(value: String) {
    SelectionContainer {
        Text(value, style = MaterialTheme.typography.bodyMedium.copy(fontFamily = FontFamily.Monospace))
    }
}
