package io.github.alejandro12120.vela.servers

import android.app.Activity
import android.app.Application
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import io.github.alejandro12120.vela.R
import io.github.alejandro12120.vela.VelaApplication
import io.github.alejandro12120.vela.core.ChmodScope
import io.github.alejandro12120.vela.core.RemoteEntry
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

class ServersViewModel(application: Application) : AndroidViewModel(application) {
    private val store = ServerStore(application.filesDir)
    val session = (application as VelaApplication).session
    val transfers get() = session.transfers
    val trustPrompt get() = session.trustPrompt
    val passwordPrompt get() = session.passwordPrompt

    var servers by mutableStateOf<List<Server>>(emptyList())
        private set
    var loading by mutableStateOf(true)
        private set
    var working by mutableStateOf(false)
        private set
    var saveComplete by mutableStateOf(false)
        private set
    var storageError by mutableStateOf<Int?>(null)
        private set
    val sessionServer get() = session.sessionServer
    val connecting get() = session.connecting
    val reconnecting get() = session.reconnecting
    val security get() = session.security
    val path get() = session.path
    val entries get() = session.entries
    val listing get() = session.listing
    val sessionError get() = session.sessionError
    val sessionErrorDetail get() = session.sessionErrorDetail
    val disconnected get() = session.disconnected
    val changedFingerprint get() = session.changedFingerprint
    val remoteAction get() = session.remoteAction
    val remoteWorking get() = session.remoteWorking
    val remoteError get() = session.remoteError
    val remoteErrorDetail get() = session.remoteErrorDetail
    val permissionsProcessed get() = session.permissionsProcessed
    val permissionsStopping get() = session.permissionsStopping
    val pendingMove get() = session.pendingMove
    val moveError get() = session.moveError
    val moveErrorDetail get() = session.moveErrorDetail

    init { session.attachUi(); refresh() }

    fun onResume(activity: Activity) = session.onResume(activity)
    fun onPause(activity: Activity) = session.onPause(activity)

    fun refresh() {
        if (working) return
        viewModelScope.launch {
            loading = true
            storageError = null
            try {
                servers = store.load()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                storageError = R.string.servers_load_failed
            } finally {
                loading = false
            }
        }
    }

    fun save(server: Server) {
        if (working || loading) return
        working = true
        storageError = null
        viewModelScope.launch {
            try {
                servers = store.save(server)
                saveComplete = true
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                storageError = R.string.server_save_failed
            } finally {
                working = false
            }
        }
    }

    fun acknowledgeSave() { saveComplete = false }
    fun dismissStorageError() { storageError = null }

    fun delete(id: String) {
        if (working || loading) return
        working = true
        storageError = null
        viewModelScope.launch {
            try {
                servers = store.delete(id)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                storageError = R.string.server_delete_failed
            } finally {
                working = false
            }
        }
    }

    fun connectTo(server: Server) = session.connectTo(server)
    fun loadDirectory(path: String) = session.loadDirectory(path)
    fun newFolder() = session.newFolder()
    fun renameEntry(entry: RemoteEntry) = session.renameEntry(entry)
    fun deleteEntry(entry: RemoteEntry) = session.deleteEntry(entry)
    fun editPermissions(entry: RemoteEntry) = session.editPermissions(entry)
    fun submitPermissions(change: ModeChange, scope: ChmodScope) = session.submitPermissions(change, scope)
    fun stopPermissions() = session.stopPermissions()
    fun dismissRemoteAction() = session.dismissRemoteAction()
    fun submitRemoteAction(name: String = "") = session.submitRemoteAction(name)
    fun openTerminalIn(directory: String) = session.openTerminalIn(directory)
    fun startMove(entry: RemoteEntry) = session.startMove(entry)
    fun cancelMove() = session.cancelMove()
    fun commitMoveHere() = session.commitMoveHere()
    fun reconnect() = session.reconnect()
    fun leaveSession() = session.leaveSession()
    fun keepTransferring() = session.leaveSession(keepTransfers = true)

    override fun onCleared() {
        session.detachUi()
        super.onCleared()
    }
}
