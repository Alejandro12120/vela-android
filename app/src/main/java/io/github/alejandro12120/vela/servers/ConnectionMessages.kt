package io.github.alejandro12120.vela.servers

import io.github.alejandro12120.vela.R
import io.github.alejandro12120.vela.core.ConnectException

/** Only resource IDs cross into the UI; never expose exception text, passwords or signer details. */
fun connectionMessage(error: Exception, usesPassword: Boolean = false): Int = when (error) {
    is ConnectException.AuthFailed -> if (usesPassword) R.string.connection_password_auth_failed else R.string.connection_auth_failed
    is ConnectException.AuthCancelled -> R.string.connection_cancelled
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
    is ConnectException.InvalidMoveDestination -> R.string.remote_move_invalid_destination
    is ConnectException.DirectoryConfirmationRequired -> R.string.remote_item_now_folder
    else -> R.string.connection_failed
}

private val sensitiveDetail = Regex(
    "(?i)(private.?key|BEGIN |ssh-ed25519|ssh-rsa|seed|passphrase|password|token|secret|credential|authorization|bearer|api.?key|cookie)",
)

/**
 * Returns a bounded, redacted single-line SFTP detail for display beside a fallback resource
 * message, or null when the message is generic, empty, or contains sensitive/path-only content.
 */
fun sftpErrorDetail(error: Exception): String? {
    if (error !is ConnectException.Sftp) return null
    val raw = error.detail.trim()
    if (raw.isEmpty() ||
        raw.equals("The SFTP operation failed", ignoreCase = true) ||
        raw.equals("The connection is closed", ignoreCase = true)
    ) return null
    if (sensitiveDetail.containsMatchIn(raw)) return null
    val cleaned = raw.take(4096)
        .replace(Regex("[A-Za-z][A-Za-z0-9+.-]*://\\S+"), "[document]")
        .replace(Regex("[\"'“][^\"'”\\n]*[/\\\\][^\"'”\\n]*[\"'”]"), "[item]")
        .replace(Regex("(?:[A-Za-z]:)?[/\\\\][^\\s,;()]+"), "[item]")
        .replace(Regex("[A-Za-z0-9+/=_-]{40,}"), "[redacted]")
        .replace(Regex("[\\p{Cntrl}\\p{Cf}]"), " ")
        .replace(Regex("\\s+"), " ")
        .trim()
        .split(Regex("[.!?]\\s"), limit = 2).first()
        .trimEnd('.', '!', '?', ' ')
        .take(180)
    if (cleaned.isBlank()) return null
    val meaningful = cleaned
        .replace("[item]", "")
        .replace("[document]", "")
        .replace("[redacted]", "")
        .replace(Regex("[\\s:;,.()\\[\\]-]+"), "")
    return cleaned.takeIf { meaningful.isNotEmpty() }
}
