package io.github.alejandro12120.vela.keys

import android.app.Activity
import android.hardware.biometrics.BiometricManager.Authenticators.BIOMETRIC_STRONG
import android.hardware.biometrics.BiometricPrompt
import android.os.CancellationSignal
import io.github.alejandro12120.vela.R
import io.github.alejandro12120.vela.core.KeySigner
import io.github.alejandro12120.vela.core.SignerException
import java.security.Signature
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext

/**
 * Create from a coroutine through [create]; the public line is loaded on IO, so UniFFI's
 * synchronous publicKey callback returns it without blocking on Keystore IO. The optional provider
 * must return the current foreground Activity on the main dispatcher, not a retained Activity.
 */
class KeystoreSigner private constructor(
    private val keys: KeystoreKeys,
    private val id: String,
    private val publicLine: String,
    private val activityProvider: (() -> Activity?)?,
) : KeySigner {
    override fun publicKey(): String = publicLine

    override suspend fun sign(data: ByteArray): ByteArray = try {
        if (activityProvider == null) {
            keys.sign(id, data)
        } else {
            keys.signWithBiometric(id, data, ::authenticate)
        }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        // Do not export provider errors, key aliases or authentication payloads to Rust.
        throw SignerException.Failed("Keystore signing failed or authentication was cancelled")
    }

    private suspend fun authenticate(signature: Signature): Unit = withContext(Dispatchers.Main) {
        val activity = checkNotNull(activityProvider?.invoke()) { "No foreground Activity" }
        check(!activity.isFinishing && !activity.isDestroyed) { "Activity is unavailable" }
        suspendCancellableCoroutine { continuation ->
            val cancellation = CancellationSignal()
            continuation.invokeOnCancellation { cancellation.cancel() }
            val callback = object : BiometricPrompt.AuthenticationCallback() {
                override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                    if (!continuation.isActive) return
                    if (result.cryptoObject?.signature === signature) {
                        continuation.resume(Unit)
                    } else {
                        continuation.resumeWithException(IllegalStateException("Missing signing authorization"))
                    }
                }

                override fun onAuthenticationError(errorCode: Int, errString: CharSequence) {
                    if (continuation.isActive) {
                        continuation.resumeWithException(IllegalStateException("Biometric authentication failed"))
                    }
                }
                // Failed matches leave the system prompt open for another attempt.
            }
            val prompt = BiometricPrompt.Builder(activity)
                .setTitle(activity.getString(R.string.authorize_ssh_key))
                .setAllowedAuthenticators(BIOMETRIC_STRONG)
                .setNegativeButton(activity.getString(R.string.cancel), activity.mainExecutor) { _, _ ->
                    cancellation.cancel()
                    if (continuation.isActive) {
                        continuation.resumeWithException(IllegalStateException("Biometric authentication cancelled"))
                    }
                }
                .build()
            prompt.authenticate(BiometricPrompt.CryptoObject(signature), cancellation, activity.mainExecutor, callback)
        }
    }

    companion object {
        suspend fun create(
            keys: KeystoreKeys,
            id: String,
            activityProvider: (() -> Activity?)? = null,
        ): KeystoreSigner = KeystoreSigner(keys, id, keys.publicKeyOpenSsh(id), activityProvider)
    }
}
