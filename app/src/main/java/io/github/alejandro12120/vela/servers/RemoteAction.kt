package io.github.alejandro12120.vela.servers

import io.github.alejandro12120.vela.R
import io.github.alejandro12120.vela.core.ConnectException

sealed interface RemoteAction {
    val parent: String

    data class NewFolder(override val parent: String) : RemoteAction
    data class Rename(override val parent: String, val name: String) : RemoteAction
    data class Delete(
        override val parent: String,
        val name: String,
        val isDirectory: Boolean,
        val displayName: String = name,
    ) : RemoteAction
}

/** Match Rust validation exactly; spaces and backslashes are legal remote names. */
fun validRemoteName(name: String): Boolean =
    name.isNotEmpty() && name != "." && name != ".." && '/' !in name && '\u0000' !in name

fun remoteOperationMessage(error: Exception): Int = when (error) {
    is ConnectException.InvalidName -> R.string.remote_name_invalid
    is ConnectException.AlreadyExists -> R.string.remote_name_exists
    is ConnectException.ProtectedPath -> R.string.remote_delete_protected
    is ConnectException.DirectoryConfirmationRequired -> R.string.remote_item_now_folder
    else -> R.string.remote_operation_failed
}
