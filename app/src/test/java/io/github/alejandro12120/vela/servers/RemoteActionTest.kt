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
        assertEquals(R.string.remote_move_invalid_destination, remoteOperationMessage(ConnectException.InvalidMoveDestination()))
        assertEquals(R.string.remote_move_invalid_destination, connectionMessage(ConnectException.InvalidMoveDestination()))
        assertEquals(R.string.remote_item_now_folder, remoteOperationMessage(ConnectException.DirectoryConfirmationRequired()))
        assertEquals(R.string.remote_operation_failed, remoteOperationMessage(ConnectException.Sftp("server details")))
    }

    @Test
    fun moveDestinationAllowsDifferentFolderAndSiblingPrefixButRejectsSameParentOrDescendant() {
        val folder = PendingMove(
            sourcePath = "/a/foo",
            sourceParent = "/a",
            name = "foo",
            displayName = "foo",
            isDirectory = true,
        )
        assertFalse(canMoveHere(folder, "/a"))
        assertFalse(canMoveHere(folder, "/a/"))
        assertEquals(MoveTargetState.SAME_FOLDER, moveTargetState(folder, "/a"))
        assertFalse(canMoveHere(folder, "/a/foo"))
        assertFalse(canMoveHere(folder, "/a/foo/"))
        assertFalse(canMoveHere(folder, "/a/foo/bar"))
        assertFalse(canMoveHere(folder, "/a/foo/bar/baz"))
        assertEquals(MoveTargetState.INSIDE_SOURCE, moveTargetState(folder, "/a/foo/bar"))
        assertTrue("Sibling prefix must be allowed", canMoveHere(folder, "/a/foobar"))
        assertTrue(canMoveHere(folder, "/a/foobar/sub"))
        assertTrue(canMoveHere(folder, "/"))
        assertTrue(canMoveHere(folder, "/other"))
        assertEquals(MoveTargetState.READY, moveTargetState(folder, "/a/foobar"))

        val rootFile = PendingMove(
            sourcePath = "/notes.txt",
            sourceParent = "/",
            name = "notes.txt",
            displayName = "notes.txt",
            isDirectory = false,
        )
        assertFalse(canMoveHere(rootFile, "/"))
        assertTrue(canMoveHere(rootFile, "/docs"))

        assertTrue(pendingMoveAffectedBy(folder, "/a/foo"))
        assertTrue(pendingMoveAffectedBy(folder, "/a"))
        assertFalse(pendingMoveAffectedBy(folder, "/a/foobar"))
        assertFalse(pendingMoveAffectedBy(null, "/a/foo"))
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
