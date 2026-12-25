package io.github.alejandro12120.vela.servers

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import io.github.alejandro12120.vela.R

@Composable
fun RemoteNameDialog(
    initialName: String?,
    working: Boolean,
    error: Int?,
    onSubmit: (String) -> Unit,
    onDismiss: () -> Unit,
    errorDetail: String? = null,
) {
    val initial = initialName.orEmpty()
    val name = rememberTextFieldState(initialText = initial, initialSelection = TextRange(0, initial.length))
    var attempted by rememberSaveable { mutableStateOf(false) }
    val focus = remember { FocusRequester() }
    val value = name.text.toString()
    val invalid = !validRemoteName(value)
    val showInvalid = invalid && (attempted || value.isNotEmpty())
    val submit = {
        attempted = true
        if (!working && !invalid) onSubmit(value)
    }
    AlertDialog(
        onDismissRequest = { if (!working) onDismiss() },
        title = { Text(stringResource(if (initialName == null) R.string.new_folder else R.string.rename_item)) },
        text = {
            LaunchedEffect(Unit) { if (!working) focus.requestFocus() }
            Column(
                Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                OutlinedTextField(
                    state = name,
                    enabled = !working,
                    modifier = Modifier.focusRequester(focus),
                    label = { Text(stringResource(R.string.remote_name)) },
                    supportingText = {
                        Text(stringResource(if (showInvalid) R.string.remote_name_invalid else R.string.remote_name_hint))
                    },
                    isError = showInvalid,
                    lineLimits = TextFieldLineLimits.SingleLine,
                    keyboardOptions = KeyboardOptions(autoCorrectEnabled = false, imeAction = ImeAction.Done),
                    onKeyboardAction = { submit() },
                )
                RemoteOperationStatus(working, error, errorDetail)
            }
        },
        confirmButton = {
            TextButton(onClick = { submit() }, enabled = !working) {
                Text(stringResource(if (initialName == null) R.string.create else R.string.rename_item))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss, enabled = !working) { Text(stringResource(R.string.cancel)) }
        },
        properties = DialogProperties(dismissOnClickOutside = false, dismissOnBackPress = !working),
    )
}

@Composable
fun RemoteDeleteDialog(
    name: String,
    isDirectory: Boolean,
    working: Boolean,
    error: Int?,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
    errorDetail: String? = null,
) {
    AlertDialog(
        onDismissRequest = { if (!working) onDismiss() },
        title = {
            Text(stringResource(if (isDirectory) R.string.delete_folder_title else R.string.delete_remote_title, name))
        },
        text = {
            Column(
                Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text(stringResource(if (isDirectory) R.string.delete_folder_body else R.string.delete_remote_body, name))
                RemoteOperationStatus(working, error, errorDetail)
            }
        },
        confirmButton = {
            Button(
                onClick = onConfirm,
                enabled = !working,
                colors = ButtonDefaults.buttonColors(
                    containerColor = MaterialTheme.colorScheme.error,
                    contentColor = MaterialTheme.colorScheme.onError,
                ),
            ) { Text(stringResource(if (isDirectory) R.string.delete_folder else R.string.delete)) }
        },
        dismissButton = {
            TextButton(onClick = onDismiss, enabled = !working) {
                Text(stringResource(R.string.cancel))
            }
        },
        properties = DialogProperties(dismissOnClickOutside = false, dismissOnBackPress = !working),
    )
}

@Composable
internal fun RemoteOperationStatus(working: Boolean, error: Int?, errorDetail: String? = null) {
    if (working) {
        CircularProgressIndicator()
        Text(stringResource(R.string.remote_working), Modifier.semantics { liveRegion = LiveRegionMode.Polite })
    }
    error?.let {
        val base = stringResource(it)
        val message = errorDetail?.let { detail ->
            stringResource(R.string.error_with_detail, base, detail)
        } ?: base
        Text(
            message,
            color = MaterialTheme.colorScheme.error,
            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
        )
    }
}
