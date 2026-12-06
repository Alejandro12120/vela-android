package io.github.alejandro12120.vela.keys

import java.nio.ByteBuffer
import java.util.Base64

/** RFC 8709 section 4: two RFC 4253 strings, algorithm name followed by the raw key. */
object OpenSshEd25519 {
    private const val ALGORITHM = "ssh-ed25519"
    private const val KEY_SIZE = 32
    private val algorithmBytes = ALGORITHM.toByteArray(Charsets.US_ASCII)
    // RFC 8410: Ed25519 OID 1.3.101.112, absent parameters, 256-bit BIT STRING.
    private val spkiPrefix = byteArrayOf(
        0x30, 0x2a, 0x30, 0x05, 0x06, 0x03, 0x2b, 0x65, 0x70, 0x03, 0x21, 0x00,
    )

    fun rawFromSpki(encoded: ByteArray): ByteArray {
        require(encoded.size == spkiPrefix.size + KEY_SIZE &&
            encoded.copyOfRange(0, spkiPrefix.size).contentEquals(spkiPrefix)) {
            "Expected an Ed25519 SubjectPublicKeyInfo with a 32-byte public key"
        }
        return encoded.copyOfRange(spkiPrefix.size, encoded.size)
    }

    fun spkiFromRaw(raw: ByteArray): ByteArray {
        require(raw.size == KEY_SIZE) { "Expected a 32-byte Ed25519 public key" }
        return spkiPrefix + raw
    }

    fun encode(raw: ByteArray, comment: String): String {
        require(raw.size == KEY_SIZE) { "Expected a 32-byte Ed25519 public key" }
        val blob = ByteBuffer.allocate(4 + algorithmBytes.size + 4 + KEY_SIZE)
            .putInt(algorithmBytes.size).put(algorithmBytes).putInt(KEY_SIZE).put(raw).array()
        val safeComment = comment.map { if (it.isWhitespace()) '_' else it }.joinToString("")
        return "$ALGORITHM ${Base64.getEncoder().encodeToString(blob)}" +
            if (safeComment.isEmpty()) "" else " $safeComment"
    }

    /** Decodes exactly one public key; comments are ignored, options/authorized_keys are not accepted. */
    fun decode(line: String): ByteArray {
        val fields = line.trim().split(Regex("\\s+"), limit = 3)
        require(fields.size >= 2 && fields[0] == ALGORITHM) { "Expected an ssh-ed25519 public key" }
        val blob = Base64.getDecoder().decode(fields[1])
        // Fixed lengths also reject truncated, oversized and trailing data before reading lengths.
        require(blob.size == 4 + algorithmBytes.size + 4 + KEY_SIZE) { "Invalid Ed25519 SSH blob length" }
        val buffer = ByteBuffer.wrap(blob)
        require(buffer.int == algorithmBytes.size) { "Invalid SSH algorithm length" }
        val algorithm = ByteArray(algorithmBytes.size).also { buffer.get(it) }
        require(algorithm.contentEquals(algorithmBytes)) { "Invalid SSH key algorithm" }
        require(buffer.int == KEY_SIZE) { "Invalid Ed25519 public key length" }
        return ByteArray(KEY_SIZE).also { buffer.get(it) }
    }
}
