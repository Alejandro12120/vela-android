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
    data class Permissions(
        override val parent: String,
        val name: String,
        val displayName: String,
        val isDirectory: Boolean,
        /** Null when the server did not report it. */
        val mode: Int?,
        val owner: String?,
        val group: String?,
    ) : RemoteAction
}

data class PendingMove(
    val sourcePath: String,
    val sourceParent: String,
    val name: String,
    val displayName: String,
    val isDirectory: Boolean,
)

enum class MoveTargetState { READY, SAME_FOLDER, INSIDE_SOURCE }

private fun normalizeRemotePath(path: String): String {
    val trimmed = path.trimEnd('/')
    return trimmed.ifEmpty { "/" }
}

fun moveTargetState(move: PendingMove, targetDir: String): MoveTargetState {
    val target = normalizeRemotePath(targetDir)
    val sourceParent = normalizeRemotePath(move.sourceParent)
    if (target == sourceParent) return MoveTargetState.SAME_FOLDER
    val source = normalizeRemotePath(move.sourcePath)
    if (target == source || (move.isDirectory && (source == "/" || target.startsWith("$source/")))) {
        return MoveTargetState.INSIDE_SOURCE
    }
    return MoveTargetState.READY
}

fun canMoveHere(move: PendingMove, targetDir: String): Boolean =
    moveTargetState(move, targetDir) == MoveTargetState.READY

fun pendingMoveAffectedBy(move: PendingMove?, changedPath: String): Boolean {
    if (move == null) return false
    val source = normalizeRemotePath(move.sourcePath)
    val changed = normalizeRemotePath(changedPath)
    return source == changed || source.startsWith("$changed/")
}

/** Match Rust validation exactly; spaces and backslashes are legal remote names. */
fun validRemoteName(name: String): Boolean =
    name.isNotEmpty() && name != "." && name != ".." && '/' !in name && '\u0000' !in name

fun remoteOperationMessage(error: Exception): Int = when (error) {
    is ConnectException.InvalidName -> R.string.remote_name_invalid
    is ConnectException.AlreadyExists -> R.string.remote_name_exists
    is ConnectException.ProtectedPath -> R.string.remote_delete_protected
    is ConnectException.InvalidMoveDestination -> R.string.remote_move_invalid_destination
    is ConnectException.DirectoryConfirmationRequired -> R.string.remote_item_now_folder
    else -> R.string.remote_operation_failed
}
