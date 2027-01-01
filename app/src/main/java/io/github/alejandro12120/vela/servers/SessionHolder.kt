package io.github.alejandro12120.vela.servers

import android.app.Activity
import android.app.Application
import android.content.res.Resources
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import io.github.alejandro12120.vela.R
import io.github.alejandro12120.vela.core.ChmodJob
import io.github.alejandro12120.vela.core.ChmodScope
import io.github.alejandro12120.vela.core.ConnectException
import io.github.alejandro12120.vela.core.ConnectTarget
import io.github.alejandro12120.vela.core.Connection
import io.github.alejandro12120.vela.core.KexSecurity
import io.github.alejandro12120.vela.core.RemoteEntry
import io.github.alejandro12120.vela.core.connect
import io.github.alejandro12120.vela.core.connectWithPassword
import io.github.alejandro12120.vela.keys.KeystoreKeys
import io.github.alejandro12120.vela.keys.KeystoreSigner
import io.github.alejandro12120.vela.terminal.TerminalHolder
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

/** A string resource with an optional argument or, with [quantity], a plural resource. */
data class NoticeText(val res: Int, val arg: String? = null, val quantity: Int? = null)

data class SessionNotice(val id: Long, val parts: List<NoticeText>) {
    fun text(resources: Resources): String = parts.joinToString(" ") { part ->
        when {
            part.quantity != null -> resources.getQuantityString(part.res, part.quantity, part.quantity)
            part.arg != null -> resources.getString(part.res, part.arg)
            else -> resources.getString(part.res)
        }
    }
}

internal fun openTerminalTabIn(
    terminal: TerminalHolder,
    connection: Connection,
    server: String,
    directory: String,
    onTabLimit: () -> Unit,
): Boolean {
    if (!terminal.openNewTab(connection, server, directory)) {
        onTabLimit()
        return false
    }
    terminal.selected = true
    return true
}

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
    private var chmodJob: ChmodJob? = null
    private var resumeCheck: Job? = null
    private var connection: Connection? = null
    private var defaultTerminalDir: String? = null
    private var sessionGeneration = 0L
    val trustPrompt = HostTrustPrompt()
    val passwordPrompt = SessionPasswordPrompt()
    var terminalExitStatus by mutableStateOf<UInt?>(null)
        private set
    private var nextNoticeId = 0L
    var notice by mutableStateOf<SessionNotice?>(null)
        private set
    val terminal = TerminalHolder(application, scope, ::releaseIfDetached) { status ->
        // A later silent exit must not replace a failure that is still waiting to be shown.
        terminalExitNotice(status)?.let { terminalExitStatus = it }
    }

    fun acknowledgeTerminalExit(status: UInt) {
        if (terminalExitStatus == status) terminalExitStatus = null
    }

    fun acknowledgeNotice(id: Long) {
        if (notice?.id == id) notice = null
    }

    private fun postNotice(messageRes: Int, arg: String? = null) {
        notice = SessionNotice(++nextNoticeId, listOf(NoticeText(messageRes, arg)))
    }

    fun openTerminal() = withTerminalServer { active, server ->
        terminal.open(active, server, defaultTerminalDir)
    }

    fun newTerminalTab() = withTerminalServer { active, server ->
        if (!terminal.openNewTab(active, server, defaultTerminalDir)) postNotice(R.string.terminal_tab_limit)
    }

    fun openTerminalIn(directory: String): Boolean {
        if (connecting || disconnected) return false
        val active = connection ?: return false
        return openTerminalTabIn(terminal, active, sessionServer?.displayName.orEmpty(), directory) {
            postNotice(R.string.terminal_tab_limit)
        }
    }

    fun restartTerminal() = withTerminalServer(terminal::restartTab)

    private fun withTerminalServer(action: (Connection, String) -> Unit) {
        if (!connecting && !disconnected) connection?.let { action(it, sessionServer?.displayName.orEmpty()) }
    }

    val transfers = TransferQueue(
        application = application,
        scope = scope,
        connection = { connection },
        liveConnection = ::connectionForTransfer,
        currentServerId = { sessionServer?.id },
        onIdle = ::releaseIfDetached,
        onUploaded = { destination ->
            if (uiAttached && path == destination && !disconnected) loadDirectory(destination)
        },
    )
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
    private var pendingDownloadRetryId: String? = null

    data class PendingDownloadSelection(val request: DownloadRequest, val retryId: String?)

    fun prepareDownload(entry: RemoteEntry): Boolean {
        if (connection == null || connecting || disconnected || pendingDownload != null || pendingUpload != null) return false
        pendingDownload = DownloadRequest(childPath(path, entry.name), entry.name, entry.isDir)
        pendingDownloadRetryId = null
        return true
    }

    fun prepareRetryDownload(retryId: String, request: DownloadRequest): Boolean {
        if (connection == null || connecting || disconnected || pendingDownload != null || pendingUpload != null) return false
        pendingDownload = request
        pendingDownloadRetryId = retryId
        return true
    }

    fun takeDownload(): DownloadRequest? {
        pendingDownloadRetryId = null
        return pendingDownload.also { pendingDownload = null }
    }

    fun takeDownloadSelection(): PendingDownloadSelection? {
        val request = pendingDownload ?: return null
        val retryId = pendingDownloadRetryId
        pendingDownload = null
        pendingDownloadRetryId = null
        return PendingDownloadSelection(request, retryId)
    }

    var sessionServer by mutableStateOf<Server?>(null)
        private set
    var connecting by mutableStateOf(false)
        private set
    var reconnecting by mutableStateOf(false)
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
    var sessionErrorDetail by mutableStateOf<String?>(null)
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
    var remoteErrorDetail by mutableStateOf<String?>(null)
        private set
    var permissionsProcessed by mutableStateOf(0uL)
        private set
    var permissionsStopping by mutableStateOf(false)
        private set
    var pendingMove by mutableStateOf<PendingMove?>(null)
        private set
    var moveError by mutableStateOf<Int?>(null)
        private set
    var moveErrorDetail by mutableStateOf<String?>(null)
        private set

    /** [forTransfer] keeps the queued transfers that are waiting for this connection. */
    fun connectTo(server: Server, restorePath: String? = null, forTransfer: Boolean = false) {
        if (transfers.active && !forTransfer) return
        val reopenTerminal = restorePath != null && terminal.tabs.isNotEmpty()
        val terminalSelected = terminal.selected
        val sameServer = sessionServer?.id == server.id
        closeSessionState(keepTransfers = forTransfer, preserveRetryable = sameServer)
        // Queued transfers normally keep the connection open, but this one is already dead.
        if (forTransfer) disconnectOwned()
        if (sameServer) transfers.clearRetryableForOtherServers(server.id)
        terminal.selected = terminalSelected
        uiAttached = true
        sessionServer = server
        connecting = true
        reconnecting = restorePath != null
        listing = false
        disconnected = false
        sessionError = null
        sessionErrorDetail = null
        changedFingerprint = null
        security = null
        entries = emptyList()
        path = restorePath ?: "/"
        val generation = sessionGeneration
        sessionJob = scope.launch {
            // Assign inside IO so cancellation on dispatcher return cannot lose an opened handle.
            var opened: Connection? = null
            var adopted = false
            try {
                withContext(Dispatchers.IO) {
                    val target = ConnectTarget(server.host, server.port.toUShort(), server.user, knownHostsPath)
                    opened = if (server.usesPassword) {
                        connectWithPassword(target, passwordPrompt, trustPrompt)
                    } else {
                        val signer = KeystoreSigner.create(keys, server.keyId) { foregroundActivity.get() }
                        connect(target, signer, trustPrompt)
                    }
                }
                ensureActive()
                val active = checkNotNull(opened)
                connection = active
                adopted = true
                security = withContext(Dispatchers.IO) { active.security() }
                val home = withContext(Dispatchers.IO) { active.homeDir() }
                val configuredStart = resolveInitialRemotePath(home, server.initialRemotePath)
                defaultTerminalDir = configuredStart.takeIf { server.initialRemotePath.isNotBlank() }
                path = restorePath ?: configuredStart
                connecting = false
                reconnecting = false
                if (terminal.selected || reopenTerminal) openTerminal()
                loadDirectory(path, fallbackHome = home.takeIf { path != home })
                // Refresh the negotiated algorithm after rekeys and notice idle server closures.
                while (isActive) {
                    delay(5_000)
                    if (!withContext(Dispatchers.IO) { active.isConnected() }) {
                        disconnected = true
                        sessionError = R.string.session_disconnected
                        sessionErrorDetail = null
                        listingJob?.cancel()
                        listing = false
                        remoteJob?.cancel()
                        remoteAction = null
                        remoteWorking = false
                        remoteError = null
                        remoteErrorDetail = null
                        clearMove()
                        break
                    }
                    security = withContext(Dispatchers.IO) { active.security() }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                if (generation == sessionGeneration) {
                    sessionError = connectionMessage(failure, usesPassword = server.usesPassword)
                    sessionErrorDetail = sftpErrorDetail(failure)
                    disconnected = true
                    if (failure is ConnectException.HostKeyChanged) changedFingerprint = failure.fingerprint
                }
            } finally {
                if (generation == sessionGeneration) {
                    connecting = false
                    reconnecting = false
                }
                val active = opened
                if (active != null && !adopted) closeConnection(active)
                if (generation == sessionGeneration && disconnected && !transfers.active) disconnectOwned()
            }
        }
    }

    fun loadDirectory(targetPath: String, fallbackHome: String? = null) {
        val active = connection ?: return
        if (disconnected || remoteWorking) return
        listingJob?.cancel()
        path = targetPath
        listing = true
        sessionError = null
        sessionErrorDetail = null
        moveError = null
        moveErrorDetail = null
        listingJob = scope.launch {
            try {
                entries = withContext(Dispatchers.IO) { active.listDir(targetPath) }
                    .filter { it.name != "." && it.name != ".." }
                security = withContext(Dispatchers.IO) { active.security() }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                if (failure is ConnectException.RemotePathMissing && fallbackHome != null) {
                    loadDirectory(fallbackHome)
                    return@launch
                }
                val alive = try {
                    withContext(Dispatchers.IO) { active.isConnected() }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    false
                }
                disconnected = !alive
                if (!alive) clearMove()
                sessionError = if (alive) R.string.folder_load_failed else R.string.session_disconnected
                sessionErrorDetail = if (alive) sftpErrorDetail(failure) else null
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
        RemoteAction.Delete(path, entry.name, entry.isDir && !entry.isSymlink, entry.displayName),
    )

    fun editPermissions(entry: RemoteEntry) {
        if (entry.isSymlink) return
        showRemoteAction(
            RemoteAction.Permissions(
                path, entry.name, entry.displayName, entry.isDir, entry.mode?.toInt(), entry.owner, entry.group,
            ),
        )
    }

    private fun showRemoteAction(action: RemoteAction) {
        if (connection == null || connecting || disconnected || listing || remoteWorking) return
        remoteError = null
        remoteErrorDetail = null
        remoteAction = action
    }

    fun dismissRemoteAction() {
        if (remoteWorking) return
        remoteAction = null
        remoteError = null
        remoteErrorDetail = null
    }

    fun submitRemoteAction(name: String = "") {
        val active = connection ?: return
        val action = remoteAction ?: return
        if (remoteWorking || disconnected || action is RemoteAction.Permissions) return
        if (action !is RemoteAction.Delete && !validRemoteName(name)) {
            remoteError = R.string.remote_name_invalid
            remoteErrorDetail = null
            return
        }
        runRemoteAction(active) {
            withContext(Dispatchers.IO) {
                when (action) {
                    is RemoteAction.NewFolder -> active.createDir(action.parent, name)
                    is RemoteAction.Rename -> active.rename(childPath(action.parent, action.name), name)
                    is RemoteAction.Delete -> active.delete(childPath(action.parent, action.name), action.isDirectory)
                    is RemoteAction.Permissions -> Unit
                }
            }
            val affected = when (action) {
                is RemoteAction.Rename -> childPath(action.parent, action.name)
                is RemoteAction.Delete -> childPath(action.parent, action.name)
                is RemoteAction.NewFolder, is RemoteAction.Permissions -> null
            }
            if (affected != null && pendingMoveAffectedBy(pendingMove, affected)) clearMove()
        }
    }

    fun submitPermissions(change: ModeChange, scope: ChmodScope) {
        val active = connection ?: return
        val action = remoteAction as? RemoteAction.Permissions ?: return
        if (remoteWorking || disconnected || change.mask == 0) return
        val reach = if (action.isDirectory) scope else ChmodScope.SELECTED
        permissionsProcessed = 0uL
        permissionsStopping = false
        runRemoteAction(active) {
            var started: ChmodJob? = null
            val outcome = try {
                changePermissions(
                    active, childPath(action.parent, action.name), change, reach,
                    onStarted = { job ->
                        started = job
                        chmodJob = job
                        if (permissionsStopping) job.cancel()
                    },
                    onProcessed = { permissionsProcessed = it },
                )
            } finally {
                // A cancelled older change must not detach a newer session's job.
                if (chmodJob === started) chmodJob = null
            }
            notice = SessionNotice(++nextNoticeId, permissionsNotice(outcome, reach))
        }
    }

    /** Stops between items; the dialog closes when the walk reports what it did. */
    fun stopPermissions() {
        if (!remoteWorking || remoteAction !is RemoteAction.Permissions) return
        permissionsStopping = true
        chmodJob?.cancel()
    }

    /** Runs the action behind the open dialog: closes it on success, keeps it with the error on failure. */
    private fun runRemoteAction(active: Connection, operation: suspend () -> Unit) {
        val generation = sessionGeneration
        remoteWorking = true
        remoteError = null
        remoteErrorDetail = null
        remoteJob = scope.launch {
            try {
                operation()
                remoteAction = null
                remoteWorking = false
                loadDirectory(path)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                remoteError = remoteOperationMessage(failure)
                remoteErrorDetail = sftpErrorDetail(failure)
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
                    sessionErrorDetail = null
                    remoteAction = null
                    remoteError = null
                    remoteErrorDetail = null
                    clearMove()
                }
            } finally {
                if (generation == sessionGeneration) remoteWorking = false
            }
        }
    }

    fun startMove(entry: RemoteEntry) {
        if (connection == null || connecting || disconnected || listing || remoteWorking) return
        pendingMove = PendingMove(
            sourcePath = childPath(path, entry.name),
            sourceParent = path,
            name = entry.name,
            displayName = entry.displayName,
            isDirectory = entry.isDir,
        )
        moveError = null
        moveErrorDetail = null
    }

    fun cancelMove() {
        if (remoteWorking) return
        clearMove()
    }

    private fun clearMove() {
        pendingMove = null
        moveError = null
        moveErrorDetail = null
    }

    fun commitMoveHere() {
        val active = connection ?: return
        val move = pendingMove ?: return
        if (connecting || disconnected || listing || remoteWorking) return
        if (!canMoveHere(move, path)) return
        val destination = path
        val generation = sessionGeneration
        remoteWorking = true
        moveError = null
        moveErrorDetail = null
        remoteJob = scope.launch {
            try {
                withContext(Dispatchers.IO) {
                    active.moveEntry(move.sourcePath, destination)
                }
                clearMove()
                remoteWorking = false
                postNotice(R.string.remote_moved, move.displayName)
                loadDirectory(path)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                moveError = remoteOperationMessage(failure)
                moveErrorDetail = sftpErrorDetail(failure)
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
                    sessionErrorDetail = null
                    clearMove()
                }
            } finally {
                if (generation == sessionGeneration) remoteWorking = false
            }
        }
    }

    fun reconnect(forTransfer: Boolean = false) {
        val server = sessionServer ?: return
        if (connecting || transfers.active && !forTransfer) return
        val upload = pendingUpload
        val download = pendingDownload
        val retryId = pendingDownloadRetryId
        connectTo(server, restorePath = path, forTransfer = forTransfer)
        pendingUpload = upload
        pendingDownload = download
        pendingDownloadRetryId = retryId
    }

    /** Transfers run one at a time, so a dead connection can be replaced before the next one starts. */
    private suspend fun connectionForTransfer(): Connection? {
        while (connecting) delay(50)
        val alive = try {
            connection?.let { active -> withContext(Dispatchers.IO) { active.isConnected() } } == true
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            false
        }
        if (shouldReconnectForTransfer(sessionServer != null, uiAttached, changedFingerprint != null, alive)) {
            // A picker returns its result just before the Activity resumes; biometric keys need the Activity.
            withTimeoutOrNull(3_000) { while (foregroundActivity.get() == null) delay(50) }
            reconnect(forTransfer = true)
            while (connecting) delay(50)
        }
        return connection
    }

    fun leaveSession(keepTransfers: Boolean = false) {
        closeSessionState(keepTransfers = keepTransfers, preserveRetryable = false)
    }

    private fun closeSessionState(keepTransfers: Boolean, preserveRetryable: Boolean) {
        terminal.reset()
        terminalExitStatus = null
        notice = null
        pendingDownload = null
        pendingDownloadRetryId = null
        pendingUpload = null
        clearMove()
        uiAttached = false
        if (!keepTransfers) {
            transfers.cancelAll(discardRetry = !preserveRetryable)
        } else if (!preserveRetryable) {
            transfers.discardPendingRetries()
        }
        if (!preserveRetryable) transfers.clearRetryable()
        sessionGeneration++
        trustPrompt.cancel()
        passwordPrompt.cancel()
        listingJob?.cancel()
        remoteJob?.cancel()
        sessionJob?.cancel()
        remoteAction = null
        remoteWorking = false
        remoteError = null
        remoteErrorDetail = null
        sessionErrorDetail = null
        resumeCheck?.cancel()
        if (!transfers.active) disconnectOwned()
        sessionServer = null
        defaultTerminalDir = null
        connecting = false
        reconnecting = false
        changedFingerprint = null
    }

    fun onResume(activity: Activity) {
        foregroundActivity = WeakReference(activity)
        transfers.setVisible(true)
        resumeCheck?.cancel()
        if (!shouldAutoReconnect(sessionServer != null, connecting, transfers.active, changedFingerprint != null,
                disconnected, transportConnected = false)) return
        val generation = sessionGeneration
        val current = connection
        resumeCheck = scope.launch {
            val alive = try {
                current?.isConnected() == true
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                false
            }
            if (generation == sessionGeneration && foregroundActivity.get() === activity &&
                shouldAutoReconnect(sessionServer != null, connecting, transfers.active, changedFingerprint != null,
                    disconnected, alive)) reconnect()
        }
    }
    fun onPause(activity: Activity) {
        if (foregroundActivity.get() === activity) {
            foregroundActivity.clear()
            resumeCheck?.cancel()
            transfers.setVisible(false)
        }
    }

    fun attachUi() {
        if (sessionServer != null) uiAttached = true
    }

    fun detachUi() {
        foregroundActivity.clear()
        uiAttached = false
        // A system picker can destroy the Activity before it returns any transfer to enqueue.
        if (!terminal.active && !transfers.active && pendingUpload == null && pendingDownload == null) {
            // System Activity destruction is not an explicit exit from the session screen.
            // Release idle network resources but keep the resume target and security failure.
            val server = sessionServer
            val fingerprint = changedFingerprint
            val error = sessionError
            val errorDetail = sessionErrorDetail
            closeSessionState(keepTransfers = false, preserveRetryable = server != null)
            sessionServer = server
            changedFingerprint = fingerprint
            disconnected = server != null
            sessionError = error ?: R.string.session_disconnected
            sessionErrorDetail = if (error != null) errorDetail else null
        }
    }

    private fun releaseIfDetached() {
        if (!uiAttached && !transfers.active) detachUi()
    }

    private fun disconnectOwned() {
        terminal.close()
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
