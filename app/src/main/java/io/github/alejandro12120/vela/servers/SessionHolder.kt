package io.github.alejandro12120.vela.servers

import android.app.Activity
import android.app.Application
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import io.github.alejandro12120.vela.R
import io.github.alejandro12120.vela.core.ConnectException
import io.github.alejandro12120.vela.core.ConnectTarget
import io.github.alejandro12120.vela.core.Connection
import io.github.alejandro12120.vela.core.KexSecurity
import io.github.alejandro12120.vela.core.RemoteEntry
import io.github.alejandro12120.vela.core.connect
import io.github.alejandro12120.vela.keys.KeystoreKeys
import io.github.alejandro12120.vela.keys.KeystoreSigner
import io.github.alejandro12120.vela.transfers.DownloadRequest
import io.github.alejandro12120.vela.transfers.TransferQueue
import io.github.alejandro12120.vela.transfers.UploadRequest
import java.io.File
import java.lang.ref.WeakReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** Process owner; the Activity and ViewModel only attach to it. */
class SessionHolder(application: Application) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var uiAttached = false
    private val keys = KeystoreKeys(application)
    private val knownHostsPath = File(application.filesDir, "known_hosts").absolutePath
    private var foregroundActivity = WeakReference<Activity>(null)
    private var sessionJob: Job? = null
    private var listingJob: Job? = null
    private var remoteJob: Job? = null
    private var connection: Connection? = null
    private var sessionGeneration = 0L
    val trustPrompt = HostTrustPrompt()

    val transfers = TransferQueue(application, scope, { connection }, ::releaseIfDetached) { destination ->
        if (uiAttached && path == destination && !disconnected) loadDirectory(destination)
    }
    var pendingUpload by mutableStateOf<UploadRequest?>(null)
        private set

    fun prepareUpload(directory: Boolean): Boolean {
        if (connection == null || connecting || disconnected || pendingUpload != null || pendingDownload != null) return false
        pendingUpload = UploadRequest(path, directory)
        return true
    }

    fun takeUpload(): UploadRequest? = pendingUpload.also { pendingUpload = null }
    var pendingDownload by mutableStateOf<DownloadRequest?>(null)
        private set

    fun prepareDownload(entry: RemoteEntry): Boolean {
        if (connection == null || connecting || disconnected || pendingDownload != null || pendingUpload != null) return false
        pendingDownload = DownloadRequest(childPath(path, entry.name), entry.name, entry.isDir)
        return true
    }

    fun takeDownload(): DownloadRequest? = pendingDownload.also { pendingDownload = null }

    var sessionServer by mutableStateOf<Server?>(null)
        private set
    var connecting by mutableStateOf(false)
        private set
    var security by mutableStateOf<KexSecurity?>(null)
        private set
    var path by mutableStateOf("/")
        private set
    var entries by mutableStateOf<List<RemoteEntry>>(emptyList())
        private set
    var listing by mutableStateOf(false)
        private set
    var sessionError by mutableStateOf<Int?>(null)
        private set
    var disconnected by mutableStateOf(false)
        private set
    var changedFingerprint by mutableStateOf<String?>(null)
        private set
    var remoteAction by mutableStateOf<RemoteAction?>(null)
        private set
    var remoteWorking by mutableStateOf(false)
        private set
    var remoteError by mutableStateOf<Int?>(null)
        private set

    fun connectTo(server: Server) {
        if (transfers.active) return
        leaveSession()
        uiAttached = true
        sessionServer = server
        connecting = true
        listing = false
        disconnected = false
        sessionError = null
        changedFingerprint = null
        security = null
        entries = emptyList()
        path = "/"
        val generation = sessionGeneration
        sessionJob = scope.launch {
            // Assign inside IO so cancellation on dispatcher return cannot lose an opened handle.
            var opened: Connection? = null
            var adopted = false
            try {
                withContext(Dispatchers.IO) {
                    val signer = KeystoreSigner.create(keys, server.keyId) { foregroundActivity.get() }
                    opened = connect(
                        ConnectTarget(server.host, server.port.toUShort(), server.user, knownHostsPath),
                        signer,
                        trustPrompt,
                    )
                }
                ensureActive()
                val active = checkNotNull(opened)
                connection = active
                adopted = true
                security = withContext(Dispatchers.IO) { active.security() }
                path = withContext(Dispatchers.IO) { active.homeDir() }
                connecting = false
                loadDirectory(path)
                // Refresh the negotiated algorithm after rekeys and notice idle server closures.
                while (isActive) {
                    delay(5_000)
                    if (!withContext(Dispatchers.IO) { active.isConnected() }) {
                        disconnected = true
                        sessionError = R.string.session_disconnected
                        listingJob?.cancel()
                        listing = false
                        remoteJob?.cancel()
                        remoteAction = null
                        remoteWorking = false
                        break
                    }
                    security = withContext(Dispatchers.IO) { active.security() }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                if (generation == sessionGeneration) {
                    sessionError = connectionMessage(failure)
                    disconnected = true
                    if (failure is ConnectException.HostKeyChanged) changedFingerprint = failure.fingerprint
                }
            } finally {
                if (generation == sessionGeneration) connecting = false
                val active = opened
                if (active != null && !adopted) closeConnection(active)
                if (generation == sessionGeneration && disconnected && !transfers.active) disconnectOwned()
            }
        }
    }

    fun loadDirectory(targetPath: String) {
        val active = connection ?: return
        if (disconnected || remoteWorking) return
        listingJob?.cancel()
        path = targetPath
        listing = true
        sessionError = null
        listingJob = scope.launch {
            try {
                entries = withContext(Dispatchers.IO) { active.listDir(targetPath) }
                    .filter { it.name != "." && it.name != ".." }
                security = withContext(Dispatchers.IO) { active.security() }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                val alive = try {
                    withContext(Dispatchers.IO) { active.isConnected() }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    false
                }
                disconnected = !alive
                sessionError = if (alive) R.string.folder_load_failed else R.string.session_disconnected
            } finally {
                // A cancelled older listing must not hide a newer listing's progress.
                if (isActive) listing = false
            }
        }
    }

    fun newFolder() = showRemoteAction(RemoteAction.NewFolder(path))

    fun renameEntry(entry: RemoteEntry) = showRemoteAction(
        RemoteAction.Rename(path, entry.name),
    )

    fun deleteEntry(entry: RemoteEntry) = showRemoteAction(
        RemoteAction.Delete(path, entry.name, entry.isDir && !entry.isSymlink),
    )

    private fun showRemoteAction(action: RemoteAction) {
        if (connection == null || connecting || disconnected || listing || remoteWorking) return
        remoteError = null
        remoteAction = action
    }

    fun dismissRemoteAction() {
        if (remoteWorking) return
        remoteAction = null
        remoteError = null
    }

    fun submitRemoteAction(name: String = "") {
        val active = connection ?: return
        val action = remoteAction ?: return
        if (remoteWorking || disconnected) return
        if (action !is RemoteAction.Delete && !validRemoteName(name)) {
            remoteError = R.string.remote_name_invalid
            return
        }
        val generation = sessionGeneration
        remoteWorking = true
        remoteError = null
        remoteJob = scope.launch {
            try {
                withContext(Dispatchers.IO) {
                    when (action) {
                        is RemoteAction.NewFolder -> active.createDir(action.parent, name)
                        is RemoteAction.Rename -> active.rename(childPath(action.parent, action.name), name)
                        is RemoteAction.Delete -> active.delete(childPath(action.parent, action.name), action.isDirectory)
                    }
                }
                remoteAction = null
                remoteWorking = false
                loadDirectory(path)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                remoteError = remoteOperationMessage(failure)
                val alive = try {
                    withContext(Dispatchers.IO) { active.isConnected() }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    false
                }
                if (!alive) {
                    disconnected = true
                    sessionError = R.string.session_disconnected
                    remoteAction = null
                }
            } finally {
                if (generation == sessionGeneration) remoteWorking = false
            }
        }
    }

    fun reconnect() { sessionServer?.let(::connectTo) }

    fun leaveSession(keepTransfers: Boolean = false) {
        pendingDownload = null
        pendingUpload = null
        uiAttached = false
        if (!keepTransfers) transfers.cancelAll()
        sessionGeneration++
        trustPrompt.cancel()
        listingJob?.cancel()
        remoteJob?.cancel()
        sessionJob?.cancel()
        remoteAction = null
        remoteWorking = false
        remoteError = null
        if (!transfers.active) disconnectOwned()
        sessionServer = null
        connecting = false
        changedFingerprint = null
    }

    fun onResume(activity: Activity) {
        foregroundActivity = WeakReference(activity)
        transfers.setVisible(true)
    }
    fun onPause(activity: Activity) {
        if (foregroundActivity.get() === activity) {
            foregroundActivity.clear()
            transfers.setVisible(false)
        }
    }

    fun attachUi() {
        if (sessionServer != null && connection != null) uiAttached = true
    }

    fun detachUi() {
        foregroundActivity.clear()
        uiAttached = false
        if (!transfers.active) leaveSession()
    }

    private fun releaseIfDetached() {
        if (!uiAttached && !transfers.active) leaveSession()
    }

    private fun disconnectOwned() {
        val active = connection ?: return
        connection = null
        scope.launch { closeConnection(active) }
    }

    private suspend fun closeConnection(active: Connection) {
        withContext(NonCancellable + Dispatchers.IO) {
            try {
                withTimeoutOrNull(5_000) { active.disconnect() }
            } catch (_: Exception) {
                // Best effort, but always release the owned UniFFI handle.
            } finally {
                active.destroy()
            }
        }
    }
}
