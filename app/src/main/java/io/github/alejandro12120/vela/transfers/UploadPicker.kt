package io.github.alejandro12120.vela.transfers

import android.Manifest
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import io.github.alejandro12120.vela.servers.ServersViewModel

/** Keep the original result flags: the URI-only contracts discard the service's grant flags. */
@Composable
fun rememberUploadPicker(model: ServersViewModel): (Boolean) -> Unit {
    val context = LocalContext.current
    var permissionRequested by rememberSaveable { mutableStateOf(false) }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val request = model.session.takeUpload()
        if (request != null) {
            val uris = if (request.directory) {
                listOfNotNull(ActivityResultContracts.OpenDocumentTree().parseResult(result.resultCode, result.data))
            } else {
                ActivityResultContracts.OpenMultipleDocuments().parseResult(result.resultCode, result.data)
            }
            model.transfers.enqueueUpload(request, uris, result.data?.flags ?: 0)
        }
    }
    val pickSources: () -> Unit = {
        model.session.pendingUpload?.let { request ->
            val intent = if (request.directory) {
                ActivityResultContracts.OpenDocumentTree().createIntent(context, null)
            } else {
                ActivityResultContracts.OpenMultipleDocuments().createIntent(context, arrayOf("*/*"))
            }
            picker.launch(intent)
        }
    }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { pickSources() }
    return { directory ->
        if (model.session.prepareUpload(directory)) {
            if (!permissionRequested && context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) !=
                PackageManager.PERMISSION_GRANTED
            ) {
                permissionRequested = true
                permission.launch(Manifest.permission.POST_NOTIFICATIONS)
            } else pickSources()
        }
    }
}
