package io.github.alejandro12120.vela

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.alejandro12120.vela.servers.Server
import io.github.alejandro12120.vela.servers.ServerAuth
import io.github.alejandro12120.vela.servers.ServerStore
import java.io.File
import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ServerStoreTest {
    @Test
    fun roundTripUpdateAndDeleteInAnIsolatedDirectory() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val directory = File(context.cacheDir, "server-store-test-${UUID.randomUUID()}")
        assertTrue(directory.mkdirs())
        try {
            val store = ServerStore(directory)
            val original = Server("one", "Home", "example.com", 22, "user", "key-one", initialRemotePath = "/var/www")
            val other = Server("two", "", "::1", 2222, "another", "", ServerAuth.PASSWORD, "projects")
            assertTrue(store.load().isEmpty())
            store.save(original)
            store.save(other)
            assertEquals(listOf(original, other), ServerStore(directory).load())
            val edited = original.copy(name = "Work", port = 2200, keyId = "", auth = ServerAuth.PASSWORD, initialRemotePath = "")
            store.save(edited)
            assertEquals(listOf(edited, other), ServerStore(directory).load())
            store.delete(original.id)
            assertEquals(listOf(other), ServerStore(directory).load())
            store.delete(other.id)
            assertTrue(ServerStore(directory).load().isEmpty())
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun loadsLegacyVersionOneEntriesWithoutAuthFieldAsKeyServers() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val directory = File(context.cacheDir, "server-store-legacy-${UUID.randomUUID()}")
        assertTrue(directory.mkdirs())
        try {
            File(directory, "servers.json").writeText(
                """{"version":1,"servers":[{"id":"legacy","name":"Old","host":"example.com","port":22,"user":"alice","keyId":"key-1"}]}""",
            )
            assertEquals(
                listOf(Server("legacy", "Old", "example.com", 22, "alice", "key-1", ServerAuth.KEY)),
                ServerStore(directory).load(),
            )
        } finally {
            directory.deleteRecursively()
        }
    }
}
