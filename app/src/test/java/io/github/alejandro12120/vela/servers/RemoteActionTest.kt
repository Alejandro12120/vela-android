package io.github.alejandro12120.vela.servers

import io.github.alejandro12120.vela.R
import io.github.alejandro12120.vela.core.ConnectException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RemoteActionTest {
    @Test
    fun namesMatchRustValidationWithoutTrimming() {
        listOf("", ".", "..", "a/b", "a\u0000b").forEach { assertFalse(it, validRemoteName(it)) }
        listOf("folder", " spaced name ", ".hidden", "café", "a\\b").forEach { assertTrue(it, validRemoteName(it)) }
    }

    @Test
    fun reportsOnlyKnownFailureKindsWithoutExposingServerDetails() {
        assertEquals(R.string.remote_name_invalid, remoteOperationMessage(ConnectException.InvalidName()))
        assertEquals(R.string.remote_name_exists, remoteOperationMessage(ConnectException.AlreadyExists()))
        assertEquals(R.string.remote_delete_protected, remoteOperationMessage(ConnectException.ProtectedPath()))
        assertEquals(R.string.remote_item_now_folder, remoteOperationMessage(ConnectException.DirectoryConfirmationRequired()))
        assertEquals(R.string.remote_operation_failed, remoteOperationMessage(ConnectException.Sftp("server details")))
    }

    @Test
    fun extractsSafeSftpErrorDetailWithoutSecretsOrPaths() {
        assertEquals("Permission denied", sftpErrorDetail(ConnectException.Sftp("Permission denied")))
        assertEquals("No space left on device", sftpErrorDetail(ConnectException.Sftp("No space left on device.")))
        assertNull(sftpErrorDetail(ConnectException.Sftp("The SFTP operation failed")))
        assertNull(sftpErrorDetail(ConnectException.Sftp("The connection is closed")))
        assertNull(sftpErrorDetail(ConnectException.Sftp("   ")))
        assertNull(sftpErrorDetail(ConnectException.Network("No route to host")))
        assertNull(sftpErrorDetail(ConnectException.Sftp("password=super-secret")))
        assertNull(sftpErrorDetail(ConnectException.Sftp("/etc/shadow")))
        val redacted = sftpErrorDetail(ConnectException.Sftp("Cannot open '/var/private/file.txt'\nMore"))
        assertEquals("Cannot open [item] More", redacted)
        assertFalse(redacted!!.contains("private"))
        assertTrue(sftpErrorDetail(ConnectException.Sftp("word ".repeat(100)))!!.length <= 180)
    }
}
