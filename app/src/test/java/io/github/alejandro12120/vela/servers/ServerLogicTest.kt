package io.github.alejandro12120.vela.servers

import io.github.alejandro12120.vela.R
import io.github.alejandro12120.vela.core.ConnectException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ServerLogicTest {
    @Test
    fun acceptsDnsIpv4AndUnbracketedIpv6() {
        listOf("server.example.com", "192.168.1.10", "::1", "2001:db8::1", "my-host", "host_name")
            .forEach { assertTrue(it, validHost(it)) }
    }

    @Test
    fun rejectsKnownHostsPatternsAndLineInjection() {
        listOf("", " ", "host name", "host\nother", "*.example.com", "!host", "host,other", "[::1]", "ssh://host", "café")
            .forEach { assertFalse(it, validHost(it)) }
    }

    @Test
    fun requiresAnUnsignedDecimalPortWithinRange() {
        assertEquals(1, parsePort("1"))
        assertEquals(22, parsePort("22"))
        assertEquals(65535, parsePort("65535"))
        listOf("", "0", "65536", "-1", "+22", "2.2", " 22", "22 ", "99999999999999999999")
            .forEach { assertNull(it, parsePort(it)) }
    }

    @Test
    fun breadcrumbsIncludeRootAndAbsoluteAncestors() {
        assertEquals(listOf(Breadcrumb("/", "/")), breadcrumbs("/"))
        assertEquals(
            listOf(Breadcrumb("/", "/"), Breadcrumb("home", "/home"), Breadcrumb("user name", "/home/user name")),
            breadcrumbs("/home/user name/"),
        )
        assertEquals("/", parentPath("/"))
        assertEquals("/home", parentPath("/home/user"))
        assertEquals("/folder", childPath("/", "folder"))
        assertEquals("/home/folder", childPath("/home/", "folder"))
    }

    @Test
    fun mapsTypedFailuresToActionableMessagesWithoutExportingDetails() {
        assertEquals(R.string.connection_auth_failed, connectionMessage(ConnectException.AuthFailed()))
        assertEquals(
            R.string.connection_password_auth_failed,
            connectionMessage(ConnectException.AuthFailed(), usesPassword = true),
        )
        assertEquals(R.string.connection_cancelled, connectionMessage(ConnectException.AuthCancelled()))
        assertEquals(R.string.connection_cancelled, connectionMessage(ConnectException.HostKeyRejected()))
        assertEquals(R.string.host_key_changed_body, connectionMessage(ConnectException.HostKeyChanged("SHA256:new")))
        assertEquals(R.string.connection_network_failed, connectionMessage(ConnectException.Network("internal details")))
        assertEquals(R.string.connection_protocol_failed, connectionMessage(ConnectException.Protocol("internal details")))
        assertEquals(R.string.connection_signer_failed, connectionMessage(ConnectException.Signer("sensitive details")))
        assertEquals(R.string.folder_load_failed, connectionMessage(ConnectException.Sftp("internal details")))
        assertEquals(R.string.connection_failed, connectionMessage(IllegalStateException("internal details")))
    }

    @Test
    fun serverAuthTracksKeyAndPasswordModes() {
        val keyServer = Server("k", "Key", "example.com", 22, "alice", "key-1")
        val passwordServer = Server("p", "Pass", "example.com", 22, "alice", "", ServerAuth.PASSWORD)
        assertFalse(keyServer.usesPassword)
        assertTrue(passwordServer.usesPassword)
    }

    @Test
    fun validatesAndResolvesInitialRemotePath() {
        listOf("", "   ", "/", "/var/www", "/var/www/", "~", "~/projects", "projects/app", "my folder")
            .forEach { assertTrue(it, validInitialRemotePath(it)) }
        listOf("..", "/var/../etc", "~/../secret", "a\nb", "a\rb", "a\u0000b")
            .forEach { assertFalse(it, validInitialRemotePath(it)) }

        assertEquals("/home/alice", resolveInitialRemotePath("/home/alice", ""))
        assertEquals("/home/alice", resolveInitialRemotePath("/home/alice/", "   "))
        assertEquals("/home/alice", resolveInitialRemotePath("/home/alice", "~"))
        assertEquals("/home/alice/projects", resolveInitialRemotePath("/home/alice", "~/projects/"))
        assertEquals("/home/alice/projects/app", resolveInitialRemotePath("/home/alice", "projects/app"))
        assertEquals("/var/www", resolveInitialRemotePath("/home/alice", "/var/www/"))
        assertEquals("/", resolveInitialRemotePath("/home/alice", "///"))
        assertEquals("/home/alice", resolveInitialRemotePath("/home/alice", "/var/../etc"))
    }
}
