package io.github.alejandro12120.vela.transfers

import io.github.alejandro12120.vela.core.ConnectException

/** Only this bounded, redacted sentence may reach a snackbar or lock-screen notification. */
fun transferFailureReason(
    failure: Exception? = null,
    itemFailure: String? = null,
    disconnected: Boolean = false,
): String {
    if (disconnected) return "Disconnected from the server"
    // Signing failures can contain provider/key diagnostics. Never display their payload.
    if (failure is ConnectException.Signer) return "Could not authorize the SSH key"
    val detail = itemFailure?.takeIf { it.isNotBlank() } ?: when (failure) {
        is ConnectException.Network -> failure.detail
        is ConnectException.Protocol -> failure.detail
        is ConnectException.Sftp -> failure.detail
        else -> failure?.message
    }
    val kind = failure?.javaClass?.simpleName?.takeIf { it.matches(Regex("[A-Za-z][A-Za-z0-9]{0,60}")) }
        ?: "Transfer failed"
    if (detail.isNullOrBlank()) return kind
    if (Regex("(?i)(private.?key|BEGIN |ssh-ed25519|ssh-rsa|seed|passphrase|password|token|secret|credential|authorization|bearer|api.?key|cookie)")
            .containsMatchIn(detail)) return "$kind (details hidden for privacy)"
    val text = detail.take(4096)
        .replace(Regex("[A-Za-z][A-Za-z0-9+.-]*://\\S+"), "[document]")
        // Hide complete quoted paths (including spaces), then any remaining path tokens.
        .replace(Regex("[\"'“][^\"'”\\n]*[/\\\\][^\"'”\\n]*[\"'”]"), "[item]")
        .replace(Regex("(?:[A-Za-z]:)?[/\\\\][^\\s,;()]+"), "[item]")
        .replace(Regex("[A-Za-z0-9+/=_-]{40,}"), "[redacted]")
        .replace(Regex("[\\p{Cntrl}\\p{Cf}]"), " ")
        .replace(Regex("\\s+"), " ")
        .trim()
        .split(Regex("[.!?]\\s"), limit = 2).first()
        .trimEnd('.', '!', '?', ' ')
        .take(180)
    if (text.isBlank()) return kind
    if (text.equals("Disconnected", ignoreCase = true) || text.contains("connection closed", ignoreCase = true) ||
        text.contains("connection is closed", ignoreCase = true)) return "Disconnected from the server"
    return if (itemFailure != null || failure is ConnectException) text else "$kind: $text"
}

fun withTransferReason(message: String, reason: String): String = "$message ${reason.trimEnd('.')}."
