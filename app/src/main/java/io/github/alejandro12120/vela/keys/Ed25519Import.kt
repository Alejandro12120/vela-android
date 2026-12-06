package io.github.alejandro12120.vela.keys

import android.security.keystore.KeyProperties
import java.io.ByteArrayInputStream
import java.security.KeyStore
import java.security.interfaces.EdECPrivateKey
import java.security.PublicKey
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.spec.NamedParameterSpec
import java.util.Date
import java.util.Optional
import javax.security.auth.x500.X500Principal

/** Import-only encodings; no software Ed25519 provider or private-key derivation is used. */
internal object Ed25519Import {
    fun pkcs8(seed: ByteArray): ByteArray = byteArrayOf(
        // RFC 8410 PrivateKeyInfo: version 0, Ed25519 OID, nested OCTET STRING seed.
        0x30, 0x2e, 0x02, 0x01, 0x00, 0x30, 0x05, 0x06,
        0x03, 0x2b, 0x65, 0x70, 0x04, 0x22, 0x04, 0x20,
    ) + seed

    fun entry(pkcs8: ByteArray, publicKey: ByteArray): KeyStore.PrivateKeyEntry {
        // Android 14 setPrivateKeyEntry adds KM_TAG_EC_CURVE from the key type: an EdECKey with
        // NamedParameterSpec.ED25519 maps to CURVE_25519 (getKeymasterEcCurve). The algorithm
        // name stays "EC", the only EC-family name KeyProperties maps to KM_ALGORITHM_EC.
        val key = object : EdECPrivateKey {
            override fun getAlgorithm(): String = KeyProperties.KEY_ALGORITHM_EC
            override fun getParams(): NamedParameterSpec = NamedParameterSpec.ED25519
            // Never hand out the raw private key; only the PKCS#8 import buffer below exists.
            override fun getBytes(): Optional<ByteArray> = Optional.empty()
            override fun getFormat(): String = "PKCS#8"
            // Return the owned buffer so the caller can wipe it after setEntry finishes.
            override fun getEncoded(): ByteArray = pkcs8
        }
        val algorithm = der(0x30, der(0x06, byteArrayOf(0x2b, 0x65, 0x70)))
        val name = X500Principal("CN=Vela SSH import").encoded
        val validity = der(
            0x30,
            der(0x18, "20000101000000Z".toByteArray(Charsets.US_ASCII)),
            der(0x18, "99991231235959Z".toByteArray(Charsets.US_ASCII)),
        )
        val tbs = der(
            0x30,
            der(0xa0, der(0x02, byteArrayOf(2))), // X.509 v3
            der(0x02, byteArrayOf(1)),
            algorithm, name, validity, name, OpenSshEd25519.spkiFromRaw(publicKey),
        )
        // AOSP setPrivateKeyEntry stores certificate bytes without verifying their signature.
        // This is a public-key container, never a trust credential. KeyMint also permits fake
        // certificate signatures for keys that cannot authorize certificate signing.
        val encoded = der(0x30, tbs, algorithm, der(0x03, ByteArray(65)))
        val parsed = CertificateFactory.getInstance("X.509")
            .generateCertificate(ByteArrayInputStream(encoded)) as X509Certificate
        return KeyStore.PrivateKeyEntry(key, arrayOf(EcNamedCertificate(parsed)))
    }

    /** Only the small public certificate uses this DER helper; private material goes straight to PKCS#8. */
    private fun der(tag: Int, vararg fields: ByteArray): ByteArray {
        val body = fields.fold(ByteArray(0)) { result, field -> result + field }
        require(body.size <= 255) { "Import certificate field is too large" }
        val length = if (body.size < 128) byteArrayOf(body.size.toByte())
        else byteArrayOf(0x81.toByte(), body.size.toByte())
        return byteArrayOf(tag.toByte()) + length + body
    }

    // PrivateKeyEntry compares JCA algorithm names before AndroidKeyStore sees the entry.
    // Android 13 Conscrypt returns the Ed25519 OID, whereas the import API requires "EC".
    // Normalize only this in-memory public-key name; getEncoded preserves the parsed Ed25519 DER.
    @Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")
    private class EcNamedCertificate(private val certificate: X509Certificate) : X509Certificate() {
        override fun getPublicKey(): PublicKey = object : PublicKey {
            override fun getAlgorithm(): String = KeyProperties.KEY_ALGORITHM_EC
            override fun getFormat(): String = "X.509"
            override fun getEncoded(): ByteArray = certificate.publicKey.encoded
        }

        override fun getEncoded(): ByteArray = certificate.encoded
        override fun checkValidity() = certificate.checkValidity()
        override fun checkValidity(date: Date) = certificate.checkValidity(date)
        override fun getVersion(): Int = certificate.version
        override fun getSerialNumber() = certificate.serialNumber
        override fun getIssuerDN() = certificate.issuerDN
        override fun getSubjectDN() = certificate.subjectDN
        override fun getNotBefore(): Date = certificate.notBefore
        override fun getNotAfter(): Date = certificate.notAfter
        override fun getTBSCertificate(): ByteArray = certificate.tbsCertificate
        override fun getSignature(): ByteArray = certificate.signature
        override fun getSigAlgName(): String = certificate.sigAlgName
        override fun getSigAlgOID(): String = certificate.sigAlgOID
        override fun getSigAlgParams(): ByteArray? = certificate.sigAlgParams
        override fun getIssuerUniqueID(): BooleanArray? = certificate.issuerUniqueID
        override fun getSubjectUniqueID(): BooleanArray? = certificate.subjectUniqueID
        override fun getKeyUsage(): BooleanArray? = certificate.keyUsage
        override fun getBasicConstraints(): Int = certificate.basicConstraints
        override fun hasUnsupportedCriticalExtension(): Boolean = certificate.hasUnsupportedCriticalExtension()
        override fun getCriticalExtensionOIDs(): MutableSet<String>? = certificate.criticalExtensionOIDs
        override fun getNonCriticalExtensionOIDs(): MutableSet<String>? = certificate.nonCriticalExtensionOIDs
        override fun getExtensionValue(oid: String): ByteArray? = certificate.getExtensionValue(oid)
        override fun verify(key: PublicKey) = certificate.verify(key)
        override fun verify(key: PublicKey, sigProvider: String) = certificate.verify(key, sigProvider)
        override fun toString(): String = certificate.toString()
    }
}
