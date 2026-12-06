package io.github.alejandro12120.vela

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.alejandro12120.vela.keys.DuplicateKeyNameException
import io.github.alejandro12120.vela.keys.KeystoreKeys
import io.github.alejandro12120.vela.keys.KeystoreSigner
import io.github.alejandro12120.vela.core.selfTestSigner
import io.github.alejandro12120.vela.keys.OpenSshEd25519
import java.security.KeyFactory
import java.security.KeyStore
import java.security.Signature
import java.security.spec.X509EncodedKeySpec
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.bouncycastle.jce.provider.BouncyCastleProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class KeystoreKeysTest {
    @Test
    fun nonExportableKeystoreKeySignsAndExportedSshKeyVerifies() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val repository = KeystoreKeys(context)
        val name = "Instrumented ${UUID.randomUUID()}"
        val key = repository.generate(name, requireBiometric = false)
        try {
            assertTrue(key.createdAtMillis > 0)
            assertFalse(key.requiresBiometric)
            // A new wrapper must recover the persisted name and flag as well as the key.
            val reopened = KeystoreKeys(context)
            assertEquals(key, reopened.list().single { it.id == key.id })
            // Rust receives the public key and signature only, and verifies a random challenge.
            selfTestSigner(KeystoreSigner.create(reopened, key.id))
            try {
                reopened.generate(name.uppercase(), requireBiometric = false)
                fail("Duplicate names must be rejected")
            } catch (_: DuplicateKeyNameException) {
                // Expected, including when a second wrapper is used.
            }
            val message = "Vela Keystore SSH signing test".toByteArray()
            val signature = reopened.sign(key.id, message)
            assertEquals(64, signature.size)
            val exportedLine = reopened.publicKeyOpenSsh(key.id)
            assertTrue(exportedLine.endsWith(name.replace(' ', '_')))
            // Verify using only the exported line. Do not use the Keystore certificate here.
            // API 33's platform providers lack an Ed25519 KeyFactory. This provider is test-only,
            // passed by instance and never installed globally; signing still uses AndroidKeyStore.
            val verificationProvider = BouncyCastleProvider()
            val publicKey = KeyFactory.getInstance("Ed25519", verificationProvider).generatePublic(
                X509EncodedKeySpec(OpenSshEd25519.spkiFromRaw(OpenSshEd25519.decode(exportedLine))),
            )
            val verifier = Signature.getInstance("Ed25519", verificationProvider)
            verifier.initVerify(publicKey)
            verifier.update(message)
            assertTrue(verifier.verify(signature))
            verifier.initVerify(publicKey)
            verifier.update("Tampered message".toByteArray())
            assertFalse(verifier.verify(signature))
            withContext(Dispatchers.IO) {
                val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
                val privateKey = store.getKey(key.id, null)
                assertNotNull(privateKey)
                assertNull(privateKey.encoded)
            }
        } finally {
            repository.delete(key.id)
        }
        assertFalse(repository.list().any { it.id == key.id })
        withContext(Dispatchers.IO) {
            val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
            assertFalse(store.containsAlias(key.id))
        }
    }
}
