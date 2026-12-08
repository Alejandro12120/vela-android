package io.github.alejandro12120.vela.transfers

import io.github.alejandro12120.vela.core.ConnectException
import java.io.IOException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TransferFailureTest {
    @Test
    fun prefersDisconnectThenFirstItemErrorThenTypedDetail() {
        assertEquals("Disconnected from the server", transferFailureReason(
            IOException("Staging failed"), "Permission denied", disconnected = true,
        ))
        assertEquals("Permission denied (os error 13)", transferFailureReason(
            IOException("Upload failed"), "Permission denied (os error 13)",
        ))
        assertEquals("The SFTP operation failed", transferFailureReason(ConnectException.Sftp("The SFTP operation failed")))
        assertEquals("Disconnected from the server", transferFailureReason(ConnectException.Network("SSH connection closed")))
        assertEquals("IOException: Cannot open source document", transferFailureReason(IOException("Cannot open source document")))
        assertEquals("IOException", transferFailureReason(IOException()))
    }

    @Test
    fun hidesPrivatePathsDocumentsCredentialsAndKeyMaterial() {
        val paths = transferFailureReason(IOException("Cannot read '/data/user/0/private folder/file.txt' or content://provider/private"))
        assertFalse(paths.contains("private"))
        assertFalse(paths.contains("provider"))
        assertFalse(paths.contains("/data"))
        for (detail in listOf("password=very-private", "token=very-private", "-----BEGIN OPENSSH PRIVATE KEY-----\nvery-private")) {
            assertFalse(transferFailureReason(IOException(detail)).contains("very-private"))
        }
        assertEquals("Could not authorize the SSH key", transferFailureReason(ConnectException.Signer("very-private")))
    }

    @Test
    fun emitsOneBoundedReasonSentenceAndAppendsItToEitherDirection() {
        val reason = transferFailureReason(IOException("Read failed. More internal details!"))
        assertEquals("IOException: Read failed", reason)
        assertEquals("Could not upload “photo”. IOException: Read failed.", withTransferReason("Could not upload “photo”.", reason))
        assertEquals("Could not download “photo”. IOException: Read failed.", withTransferReason("Could not download “photo”.", reason))
        assertTrue(transferFailureReason(IOException("word ".repeat(200))).length < 250)
        assertFalse(transferFailureReason(IOException("Read\nfailed\u0000")).contains('\n'))
    }
}
