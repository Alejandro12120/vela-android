package io.github.alejandro12120.vela.servers

import io.github.alejandro12120.vela.R
import io.github.alejandro12120.vela.core.ConnectException

/** Only resource IDs cross into the UI; never expose exception text or signer details. */
fun connectionMessage(error: Exception): Int = when (error) {
    is ConnectException.AuthFailed -> R.string.connection_auth_failed
    is ConnectException.HostKeyRejected -> R.string.connection_cancelled
    is ConnectException.HostKeyChanged -> R.string.host_key_changed_body
    is ConnectException.Network -> R.string.connection_network_failed
    is ConnectException.Protocol -> R.string.connection_protocol_failed
    is ConnectException.Signer -> R.string.connection_signer_failed
    is ConnectException.Sftp -> R.string.folder_load_failed
    is ConnectException.RemotePathMissing -> R.string.folder_load_failed
    is ConnectException.InvalidName -> R.string.remote_name_invalid
    is ConnectException.AlreadyExists -> R.string.remote_name_exists
    is ConnectException.ProtectedPath -> R.string.remote_delete_protected
    is ConnectException.DirectoryConfirmationRequired -> R.string.remote_item_now_folder
    else -> R.string.connection_failed
}
