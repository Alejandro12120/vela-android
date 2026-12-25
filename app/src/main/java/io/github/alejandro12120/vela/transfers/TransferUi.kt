package io.github.alejandro12120.vela.transfers

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import io.github.alejandro12120.vela.R

@Composable
fun TransferRow(state: TransferState, onCancel: () -> Unit) {
    Card(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp)) {
        ListItem(
            colors = ListItemDefaults.colors(containerColor = Color.Transparent),
            supportingContent = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(stringResource(state.phase.label()))
                    state.currentFile?.let { Text(it) }
                    val fraction = if (state.phase == TransferPhase.DOWNLOADING || state.phase == TransferPhase.SAVING ||
                        state.phase == TransferPhase.UPLOADING) {
                        transferFraction(state.bytes, state.total)
                    } else null
                    if (fraction == null) {
                        LinearProgressIndicator(Modifier.fillMaxWidth())
                    } else {
                        LinearProgressIndicator(progress = { fraction }, modifier = Modifier.fillMaxWidth())
                    }
                    Text(state.total?.let {
                        stringResource(R.string.transfer_bytes, formatBytes(state.bytes), formatBytes(it))
                    } ?: formatBytes(state.bytes))
                }
            },
            trailingContent = {
                IconButton(onClick = onCancel, enabled = state.phase != TransferPhase.CANCELLING) {
                    Icon(painterResource(R.drawable.ic_close), stringResource(
                        if (state.upload) R.string.upload_cancel_name else R.string.transfer_cancel_name, state.name,
                    ))
                }
            },
        ) { Text(state.name) }
    }
}

@Composable
fun FailedTransferRow(
    state: RetryableTransfer,
    retryEnabled: Boolean,
    onRetry: () -> Unit,
    onDismiss: () -> Unit,
) {
    Card(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
            contentColor = MaterialTheme.colorScheme.onSurface,
        ),
    ) {
        Column(
            modifier = Modifier.padding(start = 16.dp, top = 8.dp, end = 4.dp, bottom = 12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Icon(
                    painterResource(if (state.upload) R.drawable.ic_upload else R.drawable.ic_download),
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.error,
                )
                Column(Modifier.weight(1f)) {
                    Text(
                        state.name,
                        style = MaterialTheme.typography.titleSmall,
                    )
                    Text(
                        stringResource(
                            if (state.upload) R.string.transfer_direction_upload
                            else R.string.transfer_direction_download,
                        ),
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
                IconButton(onClick = onDismiss) {
                    Icon(
                        painterResource(R.drawable.ic_close),
                        contentDescription = stringResource(
                            if (state.upload) R.string.upload_dismiss_name else R.string.transfer_dismiss_name,
                            state.name,
                        ),
                    )
                }
            }
            Text(
                state.message,
                style = MaterialTheme.typography.bodyMedium,
                modifier = Modifier.padding(end = 12.dp),
            )
            FlowRow(
                modifier = Modifier.padding(end = 12.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                FilledTonalButton(onClick = onRetry, enabled = retryEnabled) {
                    Text(stringResource(R.string.retry))
                }
            }
        }
    }
}

@Composable
fun LeaveTransfersDialog(onCancelTransfers: () -> Unit, onKeepTransferring: () -> Unit, onDismiss: () -> Unit, terminalOpen: Boolean = false) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.transfer_leave_title)) },
        text = { Text(stringResource(if (terminalOpen) R.string.transfer_leave_terminal_body else R.string.transfer_leave_body), Modifier.verticalScroll(rememberScrollState())) },
        confirmButton = {
            TextButton(onClick = onCancelTransfers) { Text(stringResource(R.string.transfer_cancel_all)) }
        },
        dismissButton = {
            TextButton(onClick = onKeepTransferring) { Text(stringResource(R.string.transfer_keep)) }
        },
    )
}
