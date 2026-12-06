package io.github.alejandro12120.vela

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.alejandro12120.vela.core.parseOpensshEd25519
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
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Assume.assumeFalse
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class KeystoreKeysTest {
    @Test
    fun pastedOpenSshKeyImportsAndSignsThroughRust() = runBlocking {
        assumeTrue("Ed25519 import needs Android 14", KeystoreKeys.canImportEd25519)
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val repository = KeystoreKeys(instrumentation.targetContext)
        val key = withContext(Dispatchers.IO) {
            val text = instrumentation.context.assets.open("ed25519").bufferedReader().use { it.readText() }
            val parsed = parseOpensshEd25519(text)
            try {
                repository.importEd25519(
                    "Pasted ${UUID.randomUUID()}", parsed.seed, parsed.publicKey, requireBiometric = false,
                )
            } finally {
                parsed.seed.fill(0)
            }
        }
        try {
            val expected = withContext(Dispatchers.IO) {
                instrumentation.context.assets.open("ed25519.pub").bufferedReader().use { it.readText().trim() }
            }
            assertEquals(
                expected.split(' ').take(2),
                repository.publicKeyOpenSsh(key.id).split(' ').take(2),
            )
            selfTestSigner(KeystoreSigner.create(repository, key.id))
            withContext(Dispatchers.IO) {
                val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
                assertNull(checkNotNull(store.getKey(key.id, null)).encoded)
            }
        } finally {
            repository.delete(key.id)
        }
        assertFalse(repository.list().any { it.id == key.id })
    }

    @Test
    fun importIsRefusedBeforeAndroid14() = runBlocking {
        assumeFalse(KeystoreKeys.canImportEd25519)
        val repository = KeystoreKeys(InstrumentationRegistry.getInstrumentation().targetContext)
        try {
            repository.importEd25519("Refused ${UUID.randomUUID()}", ByteArray(32), ByteArray(32), false)
            fail("Import must be refused before Android 14")
        } catch (_: IllegalStateException) {
        }
        Unit
    }

    @Test
    fun importedRfc8032KeyIsNonExportableAndSignsExactTestVector() = runBlocking {
        assumeTrue("Ed25519 import needs Android 14", KeystoreKeys.canImportEd25519)
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val repository = KeystoreKeys(context)
        val name = "Imported ${UUID.randomUUID()}"
        val seed = hex(
            "9d61b19deffd5a60ba844af492ec2cc4" +
                "4449c5697b326919703bac031cae7f60",
        )
        val publicKey = hex(
            "d75a980182b10ab7d54bfed3c964073a" +
                "0ee172f3daa62325af021a68f707511a",
        )
        val key = repository.importEd25519(name, seed, publicKey, requireBiometric = false)
        try {
            assertTrue("The consumed seed must be wiped", seed.all { it == 0.toByte() })
            assertTrue(key.createdAtMillis > 0)
            assertFalse(key.requiresBiometric)
            val reopened = KeystoreKeys(context)
            assertEquals(key, reopened.list().single { it.id == key.id })
            assertEquals(
                "ssh-ed25519 AAAAC3NzaC1lZDI1NTE5AAAAINdamAGCsQq31Uv+08lkBzoO4XLz2qYjJa8CGmj3B1Ea " +
                    name.replace(' ', '_'),
                reopened.publicKeyOpenSsh(key.id),
            )
            // RFC 8032 section 7.1 test 1: the empty-message signature proves which seed is used.
            assertArrayEquals(
                hex(
                    "e5564300c360ac729086e2cc806e828a" +
                        "84877f1eb8e5d974d873e06522490155" +
                        "5fb8821590a33bacc61e39701cf9b46b" +
                        "d25bf5f0595bbe24655141438e7a100b",
                ),
                reopened.sign(key.id, ByteArray(0)),
            )
            withContext(Dispatchers.IO) {
                val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
                val privateKey = checkNotNull(store.getKey(key.id, null))
                assertNull(privateKey.encoded)
                // KeyFactory.getKeySpec(KeyInfo) is not checked: Android 14 throws
                // "Key size not available" for imported Ed25519 keys (no KM_TAG_KEY_SIZE).
            }
            val duplicateSeed = hex(
                "9d61b19deffd5a60ba844af492ec2cc4" +
                    "4449c5697b326919703bac031cae7f60",
            )
            try {
                reopened.importEd25519(name.uppercase(), duplicateSeed, publicKey, requireBiometric = false)
                fail("Duplicate names must be rejected")
            } catch (_: DuplicateKeyNameException) {
                assertTrue("Rejected import seed must be wiped", duplicateSeed.all { it == 0.toByte() })
            }
            assertEquals(key, reopened.list().single { it.id == key.id })
        } finally {
            repository.delete(key.id)
        }
        assertFalse(repository.list().any { it.id == key.id })
        withContext(Dispatchers.IO) {
            val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
            assertFalse(store.containsAlias(key.id))
        }
    }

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

    private fun hex(value: String): ByteArray {
        require(value.length % 2 == 0)
        return value.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
    }
}
