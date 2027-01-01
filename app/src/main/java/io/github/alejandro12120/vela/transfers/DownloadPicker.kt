package io.github.alejandro12120.vela.transfers

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.provider.DocumentsContract
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import io.github.alejandro12120.vela.core.RemoteEntry
import io.github.alejandro12120.vela.servers.ServersViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

class DownloadPicker(
    val pick: (RemoteEntry) -> Unit,
    val retry: (String, DownloadRequest) -> Unit,
)

/** Registered at the app root so permission/picker results survive session-screen changes. */
@Composable
fun rememberDownloadPicker(model: ServersViewModel): DownloadPicker {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var permissionRequested by rememberSaveable { mutableStateOf(false) }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val selection = model.session.takeDownloadSelection()
        val uri = result.data?.data?.takeIf { result.resultCode == Activity.RESULT_OK }
        if (uri != null && selection != null) {
            selection.retryId?.let(model.transfers::dismissRetry)
            model.transfers.enqueue(selection.request, uri, result.data?.flags ?: 0)
        } else if (uri != null && !DocumentsContract.isTreeUri(uri)) {
            // A stale picker result may have created a file after the UI session was detached.
            scope.launch(Dispatchers.IO) { SafDestination(context.contentResolver).delete(uri) }
        }
    }
    val pickDestination: () -> Unit = {
        model.session.pendingDownload?.let { request ->
            val intent = if (request.directory) {
                Intent(Intent.ACTION_OPEN_DOCUMENT_TREE)
            } else {
                Intent(Intent.ACTION_CREATE_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
                    .setType(downloadMime(request.name))
                    .putExtra(Intent.EXTRA_TITLE, downloadName(request.name))
            }
            picker.launch(intent)
        }
    }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        // Denial affects notification visibility, never the download itself.
        pickDestination()
    }
    val requestAndPick: () -> Unit = {
        if (!permissionRequested && context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            permissionRequested = true
            permission.launch(Manifest.permission.POST_NOTIFICATIONS)
        } else {
            pickDestination()
        }
    }
    return DownloadPicker(
        pick = { entry ->
            if (model.session.prepareDownload(entry)) requestAndPick()
        },
        retry = { retryId, request ->
            if (model.session.prepareRetryDownload(retryId, request)) requestAndPick()
        },
    )
}
