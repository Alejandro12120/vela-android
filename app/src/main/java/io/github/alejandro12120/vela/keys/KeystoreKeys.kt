package io.github.alejandro12120.vela.keys

import android.content.Context
import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.security.keystore.KeyProtection
import java.io.IOException
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.PrivateKey
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

data class SshKey(val id: String, val name: String, val createdAtMillis: Long, val requiresBiometric: Boolean)

class DuplicateKeyNameException : IllegalArgumentException("A key with this name already exists")
class BiometricAuthenticationRequiredException : IllegalStateException("This key requires biometric authentication for each signature")

/** All Keystore and metadata operations, including initialization, run on the IO dispatcher. */
class KeystoreKeys(context: Context) {
    private val appContext = context.applicationContext
    private val metadata get() = appContext.getSharedPreferences("ssh-key-metadata", Context.MODE_PRIVATE)

    suspend fun generate(name: String, requireBiometric: Boolean): SshKey = withContext(Dispatchers.IO) {
        mutex.withLock {
            val normalizedName = name.trim()
            require(normalizedName.isNotEmpty()) { "A key name is required" }
            val store = openStore()
            if (listFrom(store).any { it.name.equals(normalizedName, ignoreCase = true) }) {
                throw DuplicateKeyNameException()
            }
            val id = ALIAS_PREFIX + UUID.randomUUID()
            val builder = KeyGenParameterSpec.Builder(
                id, KeyProperties.PURPOSE_SIGN or KeyProperties.PURPOSE_VERIFY,
            )
                .setAlgorithmParameterSpec(ECGenParameterSpec("ed25519"))
                // AOSP AndroidKeyStoreECDSASignatureSpi.Ed25519 uses KM_DIGEST_NONE.
                .setDigests(KeyProperties.DIGEST_NONE)
            if (requireBiometric) {
                builder.setUserAuthenticationRequired(true)
                    .setUserAuthenticationParameters(0, KeyProperties.AUTH_BIOMETRIC_STRONG)
            }
            try {
                // Save metadata first: a process death after generation must not leave an unnamed key.
                // Metadata without a Keystore alias is ignored by listFrom.
                if (!metadata.edit().putString("$id.name", normalizedName)
                        .putBoolean("$id.biometric", requireBiometric).commit()) {
                    throw IOException("Could not save key metadata")
                }
                KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, PROVIDER).apply {
                    initialize(builder.build())
                    generateKeyPair()
                }
                val createdAt = checkNotNull(store.getCreationDate(id)) { "Key creation date is missing" }.time
                SshKey(id, normalizedName, createdAt, requireBiometric)
            } catch (failure: Exception) {
                // Roll back both stores when generation fails.
                try {
                    store.deleteEntry(id)
                    metadata.edit().remove("$id.name").remove("$id.biometric").commit()
                } catch (cleanupFailure: Exception) {
                    failure.addSuppressed(cleanupFailure)
                }
                throw failure
            }
        }
    }

    suspend fun list(): List<SshKey> = withContext(Dispatchers.IO) {
        mutex.withLock { listFrom(openStore()) }
    }

    /**
     * Consumes and wipes [seed], including on failure or cancellation. No software key is retained.
     * Android 13 imports the key but cannot sign with it: its Keystore signature SPI needs
     * KM_TAG_KEY_SIZE, which KeyMint does not attach to imported Ed25519 keys. Android 14 falls
     * back to KM_TAG_EC_CURVE, so import is offered from API 34.
     */
    suspend fun importEd25519(
        name: String,
        seed: ByteArray,
        publicKey: ByteArray,
        requireBiometric: Boolean,
    ): SshKey = try {
        withContext(Dispatchers.IO) {
            mutex.withLock {
                if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                    throw IllegalStateException("Importing Ed25519 keys needs Android 14 or later")
                }
                require(seed.size == 32) { "Expected a 32-byte Ed25519 seed" }
                require(publicKey.size == 32) { "Expected a 32-byte Ed25519 public key" }
                val normalizedName = name.trim()
                require(normalizedName.isNotEmpty()) { "A key name is required" }
                val store = openStore()
                if (listFrom(store).any { it.name.equals(normalizedName, ignoreCase = true) }) {
                    throw DuplicateKeyNameException()
                }
                val id = ALIAS_PREFIX + UUID.randomUUID()
                val builder = KeyProtection.Builder(
                    KeyProperties.PURPOSE_SIGN or KeyProperties.PURPOSE_VERIFY,
                ).setDigests(KeyProperties.DIGEST_NONE)
                if (requireBiometric) {
                    builder.setUserAuthenticationRequired(true)
                        .setUserAuthenticationParameters(0, KeyProperties.AUTH_BIOMETRIC_STRONG)
                }
                val pkcs8 = Ed25519Import.pkcs8(seed)
                try {
                    // Same ordering as generation: aliases always have metadata after process death.
                    if (!metadata.edit().putString("$id.name", normalizedName)
                            .putBoolean("$id.biometric", requireBiometric).commit()) {
                        throw IOException("Could not save key metadata")
                    }
                    store.setEntry(id, Ed25519Import.entry(pkcs8, publicKey), builder.build())
                    val createdAt = checkNotNull(store.getCreationDate(id)) { "Key creation date is missing" }.time
                    SshKey(id, normalizedName, createdAt, requireBiometric)
                } catch (failure: Exception) {
                    try {
                        store.deleteEntry(id)
                    } catch (cleanupFailure: Exception) {
                        failure.addSuppressed(cleanupFailure)
                    }
                    try {
                        if (!metadata.edit().remove("$id.name").remove("$id.biometric").commit()) {
                            throw IOException("Could not remove key metadata")
                        }
                    } catch (cleanupFailure: Exception) {
                        failure.addSuppressed(cleanupFailure)
                    }
                    throw failure
                } finally {
                    pkcs8.fill(0)
                }
            }
        }
    } finally {
        seed.fill(0)
    }

    suspend fun delete(id: String): Unit = withContext(Dispatchers.IO) {
        mutex.withLock {
            requireAppAlias(id)
            openStore().deleteEntry(id)
            if (!metadata.edit().remove("$id.name").remove("$id.biometric").commit()) {
                throw IOException("Could not remove key metadata")
            }
        }
    }

    suspend fun publicKeyOpenSsh(id: String): String = withContext(Dispatchers.IO) {
        mutex.withLock {
            requireAppAlias(id)
            val name = checkNotNull(metadata.getString("$id.name", null)) { "Key metadata is missing" }
            val certificate = checkNotNull(openStore().getCertificate(id)) { "Key no longer exists" }
            OpenSshEd25519.encode(OpenSshEd25519.rawFromSpki(certificate.publicKey.encoded), name)
        }
    }

    suspend fun sign(id: String, data: ByteArray): ByteArray = signInternal(id, data, null)

    /** The initialized Signature stays in Kotlin and is authorized for this operation only. */
    internal suspend fun signWithBiometric(
        id: String,
        data: ByteArray,
        authenticate: suspend (Signature) -> Unit,
    ): ByteArray = signInternal(id, data, authenticate)

    private suspend fun signInternal(
        id: String,
        data: ByteArray,
        authenticate: (suspend (Signature) -> Unit)?,
    ): ByteArray = withContext(Dispatchers.IO) {
        mutex.withLock {
            requireAppAlias(id)
            check(metadata.contains("$id.name")) { "Key metadata is missing" }
            val biometric = metadata.getBoolean("$id.biometric", false)
            if (biometric && authenticate == null) {
                throw BiometricAuthenticationRequiredException()
            }
            val privateKey = openStore().getKey(id, null) as? PrivateKey
                ?: error("Private key no longer exists")
            val signature = Signature.getInstance("Ed25519").apply { initSign(privateKey) }
            if (biometric) checkNotNull(authenticate).invoke(signature)
            signature.update(data)
            signature.sign()
        }
    }

    private fun listFrom(store: KeyStore): List<SshKey> = store.aliases().toList()
        .filter { it.startsWith(ALIAS_PREFIX) }
        .map { id ->
            SshKey(
                id,
                checkNotNull(metadata.getString("$id.name", null)) { "Key metadata is missing for $id" },
                checkNotNull(store.getCreationDate(id)) { "Key creation date is missing" }.time,
                metadata.getBoolean("$id.biometric", false),
            )
        }
        .sortedByDescending { it.createdAtMillis }

    private fun openStore(): KeyStore = KeyStore.getInstance(PROVIDER).apply { load(null) }

    private fun requireAppAlias(id: String) {
        require(id.startsWith(ALIAS_PREFIX)) { "Not a Vela key alias" }
    }

    companion object {
        /** See [importEd25519]. */
        val canImportEd25519: Boolean get() = Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE
        private const val PROVIDER = "AndroidKeyStore"
        private const val ALIAS_PREFIX = "vela-key-"
        // Also serialize separate wrapper instances (e.g. recreated activities and tests).
        private val mutex = Mutex()
    }
}
