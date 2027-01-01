package io.github.alejandro12120.vela.servers

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import io.github.alejandro12120.vela.core.PasswordPrompt
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

data class PasswordRequest(
    val host: String,
    val port: UShort,
    val user: String,
    val retry: Boolean,
    val answer: CompletableDeferred<String?> = CompletableDeferred(),
) {
    val destination: String get() = "$user@${if (':' in host) "[$host]" else host}:$port"
}

/** Owned by the process session holder so a pending prompt survives Activity recreation; passwords are never persisted. */
class SessionPasswordPrompt : PasswordPrompt {
    var pending by mutableStateOf<PasswordRequest?>(null)
        private set

    fun cancel() {
        pending?.answer?.complete(null)
        pending = null
    }

    override suspend fun requestPassword(
        host: String,
        port: UShort,
        user: String,
        retry: Boolean,
    ): String? = withContext(Dispatchers.Main) {
        val request = PasswordRequest(host, port, user, retry)
        pending = request
        try {
            request.answer.await()
        } finally {
            if (pending === request) pending = null
        }
    }
}
