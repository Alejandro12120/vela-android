package io.github.alejandro12120.vela.servers

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import io.github.alejandro12120.vela.core.HostKeyPrompt
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

data class HostTrustRequest(
    val host: String,
    val port: UShort,
    val algorithm: String,
    val fingerprint: String,
    val answer: CompletableDeferred<Boolean> = CompletableDeferred(),
) {
    val address: String get() = "${if (':' in host) "[$host]" else host}:$port"
}

/** Owned by the session ViewModel, so the pending answer survives Activity recreation. */
class HostTrustPrompt : HostKeyPrompt {
    var pending by mutableStateOf<HostTrustRequest?>(null)
        private set

    fun cancel() {
        pending?.answer?.complete(false)
        pending = null
    }

    override suspend fun trustNewHost(
        host: String,
        port: UShort,
        algorithm: String,
        fingerprintSha256: String,
    ): Boolean = withContext(Dispatchers.Main) {
        val request = HostTrustRequest(host, port, algorithm, fingerprintSha256)
        pending = request
        try {
            request.answer.await()
        } finally {
            if (pending === request) pending = null
        }
    }
}
