package io.github.alejandro12120.vela.keys

import java.nio.ByteBuffer
import java.util.Base64
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class OpenSshEd25519Test {
    private val testKey = hex("d75a980182b10ab7d54bfed3c964073a0ee172f3daa62325af021a68f707511a")

    @Test
    fun publishedEd25519Vector() {
        // RFC 8032 section 7.1, TEST 1 public key:
        // https://www.rfc-editor.org/rfc/rfc8032#section-7.1
        // RFC 8709 section 4 / RFC 4253 section 5 SSH strings give this 51-byte blob:
        // 0000000b || ASCII("ssh-ed25519") || 00000020 || the 32 published key bytes.
        // Its independently derived Base64 is the fixture below (no private key is used).
        val line = "ssh-ed25519 AAAAC3NzaC1lZDI1NTE5AAAAINdamAGCsQq31Uv+08lkBzoO4XLz2qYjJa8CGmj3B1Ea rfc8032-test-1"
        assertEquals(line, OpenSshEd25519.encode(testKey, "rfc8032-test-1"))
        assertArrayEquals(testKey, OpenSshEd25519.decode(line))
    }

    @Test
    fun openSshAndSpkiRoundTrip() {
        val raw = ByteArray(32) { it.toByte() }
        val spki = OpenSshEd25519.spkiFromRaw(raw)
        assertArrayEquals(raw, OpenSshEd25519.rawFromSpki(spki))
        val line = OpenSshEd25519.encode(OpenSshEd25519.rawFromSpki(spki), "Work key\nphone\tSSH")
        assertEquals("Work_key_phone_SSH", line.substringAfterLast(' '))
        assertArrayEquals(raw, OpenSshEd25519.decode(line))
        assertArrayEquals(raw, OpenSshEd25519.decode(OpenSshEd25519.encode(raw, "")))
    }

    @Test
    fun rejectsWrongSpkiOidLengthAndParameters() {
        val spki = OpenSshEd25519.spkiFromRaw(testKey)
        val x25519 = spki.copyOf().apply { this[8] = 0x6e }
        assertThrows(IllegalArgumentException::class.java) { OpenSshEd25519.rawFromSpki(x25519) }
        assertThrows(IllegalArgumentException::class.java) { OpenSshEd25519.rawFromSpki(spki.copyOf(43)) }
        assertThrows(IllegalArgumentException::class.java) { OpenSshEd25519.rawFromSpki(spki + byteArrayOf(0)) }
        assertThrows(IllegalArgumentException::class.java) { OpenSshEd25519.rawFromSpki(byteArrayOf()) }
        assertThrows(IllegalArgumentException::class.java) { OpenSshEd25519.spkiFromRaw(ByteArray(31)) }
        assertThrows(IllegalArgumentException::class.java) { OpenSshEd25519.encode(ByteArray(33), "") }
    }

    @Test
    fun rejectsMalformedSshStrings() {
        val valid = OpenSshEd25519.encode(testKey, "")
        val blob = Base64.getDecoder().decode(valid.substringAfter(' '))
        fun line(bytes: ByteArray) = "ssh-ed25519 ${Base64.getEncoder().encodeToString(bytes)}"
        val wrongLength = blob.copyOf().apply { ByteBuffer.wrap(this).putInt(Int.MAX_VALUE) }
        val wrongAlgorithm = blob.copyOf().apply { this[4] = 'x'.code.toByte() }
        val wrongKeyLength = blob.copyOf().apply { ByteBuffer.wrap(this).putInt(15, 31) }
        for (invalid in listOf(
            "ssh-rsa ${valid.substringAfter(' ')}", "ssh-ed25519", "ssh-ed25519 !!!",
            line(blob.copyOf(50)), line(blob + byteArrayOf(0)), line(wrongLength),
            line(wrongAlgorithm), line(wrongKeyLength),
        )) {
            assertThrows(IllegalArgumentException::class.java) { OpenSshEd25519.decode(invalid) }
        }
    }

    private fun hex(value: String): ByteArray = value.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
}
