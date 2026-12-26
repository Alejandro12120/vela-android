package io.github.alejandro12120.vela.transfers

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class TransferRetryTest {
    private class FakeLeftovers(val tag: String) {
        var destroyed = false
    }

    private val readFlag = 1
    private val writeFlag = 2

    private fun uploadEntry(
        id: String,
        serverId: String? = "srv-a",
        uris: List<String> = listOf("content://doc/$id"),
        leftovers: FakeLeftovers? = FakeLeftovers(id),
    ): Pair<RetryableTransfer, RetryPayload.Upload<String, FakeLeftovers>> =
        RetryableTransfer(
            id = id,
            name = "file-$id.txt",
            upload = true,
            message = "Could not upload “file-$id.txt”. Disconnected from the server.",
            serverId = serverId,
            requiresPicker = false,
        ) to RetryPayload.Upload(
            request = UploadRequest("/remote", directory = false),
            uris = uris,
            resultFlags = readFlag,
            heldGrants = uris,
            leftovers = leftovers,
        )

    private fun folderDownloadEntry(
        id: String,
        serverId: String? = "srv-a",
        uri: String = "content://tree/$id",
    ): Pair<RetryableTransfer, RetryPayload.FolderDownload<String, FakeLeftovers>> =
        RetryableTransfer(
            id = id,
            name = "folder-$id",
            upload = false,
            message = "Download of “folder-$id” cancelled.",
            serverId = serverId,
            requiresPicker = false,
        ) to RetryPayload.FolderDownload(
            request = DownloadRequest("/remote/folder-$id", "folder-$id", directory = true),
            uri = uri,
            resultFlags = writeFlag,
            heldGrants = listOf(uri),
        )

    private fun fileDownloadEntry(
        id: String,
        serverId: String? = "srv-a",
    ): Pair<RetryableTransfer, RetryPayload.FileDownload<String, FakeLeftovers>> =
        RetryableTransfer(
            id = id,
            name = "report-$id.pdf",
            upload = false,
            message = "Could not download “report-$id.pdf”. Disconnected from the server.",
            serverId = serverId,
            requiresPicker = true,
        ) to RetryPayload.FileDownload(
            request = DownloadRequest("/remote/report-$id.pdf", "report-$id.pdf", directory = false),
        )

    @Test
    fun capsStoredEntriesAndEvictsOldestWithGrantAndLeftoversCleanup() {
        val released = mutableListOf<List<String>>()
        val destroyed = mutableListOf<String>()
        val store = RetryableTransferStore<String, FakeLeftovers>(
            maxEntries = MAX_RETRYABLE_TRANSFERS,
            onReleaseGrants = { released.add(it) },
            onDestroyLeftovers = { it.destroyed = true; destroyed.add(it.tag) },
        )

        val leftovers = (1..6).map { FakeLeftovers("L$it") }
        for (index in 1..6) {
            val (state, payload) = uploadEntry("job-$index", leftovers = leftovers[index - 1])
            store.record(state, payload)
        }

        assertEquals(MAX_RETRYABLE_TRANSFERS, store.entries.size)
        assertEquals(listOf("job-2", "job-3", "job-4", "job-5", "job-6"), store.entries.map { it.id })
        assertEquals(listOf(listOf("content://doc/job-1")), released)
        assertEquals(listOf("L1"), destroyed)
        assertTrue(leftovers[0].destroyed)
        for (i in 1..5) assertFalse(leftovers[i].destroyed)
    }

    @Test
    fun preservesSameServerEntriesOnReconnectAndClearsOnDifferentServerOrLeave() {
        val released = mutableListOf<List<String>>()
        val destroyed = mutableListOf<String>()
        val store = RetryableTransferStore<String, FakeLeftovers>(
            onReleaseGrants = { released.add(it) },
            onDestroyLeftovers = { it.destroyed = true; destroyed.add(it.tag) },
        )

        val leftA = FakeLeftovers("A")
        val leftB = FakeLeftovers("B")
        val (stateA, payloadA) = uploadEntry("a1", serverId = "srv-a", leftovers = leftA)
        val (stateB, payloadB) = uploadEntry("b1", serverId = "srv-b", leftovers = leftB)
        store.record(stateA, payloadA)
        store.record(stateB, payloadB)

        assertEquals(listOf("a1"), store.forServer("srv-a").map { it.id })
        assertEquals(listOf("b1"), store.forServer("srv-b").map { it.id })
        assertEquals(emptyList<RetryableTransfer>(), store.forServer(null))

        // Reconnect to srv-a preserves srv-a and cleans up any other server's entries.
        store.clearForOtherServers("srv-a")
        assertEquals(listOf("a1"), store.entries.map { it.id })
        assertFalse(leftA.destroyed)
        assertTrue(leftB.destroyed)
        assertEquals(listOf(listOf("content://doc/b1")), released)
        assertEquals(listOf("B"), destroyed)

        // Leaving session or connecting to a different server clears everything cleanly.
        store.clearAll()
        assertEquals(emptyList<RetryableTransfer>(), store.entries)
        assertTrue(leftA.destroyed)
        assertEquals(listOf(listOf("content://doc/b1"), listOf("content://doc/a1")), released)
        assertEquals(listOf("B", "A"), destroyed)
    }

    @Test
    fun uploadFolderDownloadAndFileDownloadRetryBehaviorsMatchContract() {
        val released = mutableListOf<List<String>>()
        val destroyed = mutableListOf<String>()
        val store = RetryableTransferStore<String, FakeLeftovers>(
            onReleaseGrants = { released.add(it) },
            onDestroyLeftovers = { it.destroyed = true; destroyed.add(it.tag) },
        )

        val upLeft = FakeLeftovers("up")
        val (upState, upPayload) = uploadEntry("u1", leftovers = upLeft)
        val (dirState, dirPayload) = folderDownloadEntry("d1")
        val (fileState, filePayload) = fileDownloadEntry("f1")
        store.record(upState, upPayload)
        store.record(dirState, dirPayload)
        store.record(fileState, filePayload)

        // Upload retry removes the entry and hands over leftovers/grants without releasing them early.
        val upAction = store.takeForRetry("u1") as RetryAction.RunUpload
        assertSame(upLeft, upAction.payload.leftovers)
        assertEquals(listOf("content://doc/u1"), upAction.payload.heldGrants)
        assertFalse(upLeft.destroyed)
        assertTrue(released.isEmpty())
        assertNull(store.takeForRetry("u1"))

        // Folder download retry removes the entry and hands over the retained tree grant.
        val dirAction = store.takeForRetry("d1") as RetryAction.RunFolderDownload
        assertEquals("content://tree/d1", dirAction.payload.uri)
        assertEquals(listOf("content://tree/d1"), dirAction.payload.heldGrants)
        assertTrue(released.isEmpty())

        // Single-file download requires the save picker and stays in the store until picked/dismissed.
        assertTrue(fileState.requiresPicker)
        val fileAction = store.takeForRetry("f1") as RetryAction.PickDownload
        assertEquals(filePayload.request, fileAction.request)
        assertEquals(listOf("f1"), store.entries.map { it.id })

        // Dismissing after picker completion removes it cleanly with no grant release.
        assertTrue(store.dismiss("f1"))
        assertFalse(store.dismiss("f1"))
        assertTrue(store.entries.isEmpty())
        assertTrue(released.isEmpty())
        assertTrue(destroyed.isEmpty())
    }

    @Test
    fun dismissReleasesGrantsAndDestroysLeftovers() {
        val released = mutableListOf<List<String>>()
        val destroyed = mutableListOf<String>()
        val store = RetryableTransferStore<String, FakeLeftovers>(
            onReleaseGrants = { released.add(it) },
            onDestroyLeftovers = { it.destroyed = true; destroyed.add(it.tag) },
        )
        val left = FakeLeftovers("dismiss-me")
        val (state, payload) = uploadEntry("u-dismiss", leftovers = left)
        store.record(state, payload)

        assertTrue(store.dismiss("u-dismiss"))
        assertTrue(store.entries.isEmpty())
        assertTrue(left.destroyed)
        assertEquals(listOf(listOf("content://doc/u-dismiss")), released)
        assertEquals(listOf("dismiss-me"), destroyed)
    }

    @Test
    fun grantLeaseBookHandsOverRetryWithoutGapAndTracksUnionOfPermissions() = runBlocking {
        val taken = mutableListOf<Pair<String, Int>>()
        val released = mutableListOf<Pair<String, Int>>()
        val book = GrantLeaseBook<String>(readFlag = readFlag, writeFlag = writeFlag)

        // Initial upload acquires read lease.
        book.acquire("content://doc/1", readFlag, readOnly = true) { u, f -> taken.add(u to f) }
        assertEquals(1, book.activeUsers("content://doc/1"))
        assertEquals(listOf("content://doc/1" to readFlag), taken)

        // Retry acquires new lease BEFORE releasing old lease: zero gap, no extra take or premature release.
        book.acquire("content://doc/1", readFlag, readOnly = true) { u, f -> taken.add(u to f) }
        assertEquals(2, book.activeUsers("content://doc/1"))
        book.release("content://doc/1") { u, f -> released.add(u to f) }
        assertEquals(1, book.activeUsers("content://doc/1"))
        assertTrue(released.isEmpty())
        assertEquals(1, taken.size)

        // Concurrent write user upgrades the same URI to READ|WRITE.
        book.acquire("content://doc/1", readFlag or writeFlag, readOnly = false) { u, f -> taken.add(u to f) }
        assertEquals(2, book.activeUsers("content://doc/1"))
        assertEquals(listOf("content://doc/1" to readFlag, "content://doc/1" to (readFlag or writeFlag)), taken)

        // Releasing both users releases the combined union exactly once.
        book.release("content://doc/1") { u, f -> released.add(u to f) }
        assertTrue(released.isEmpty())
        book.release("content://doc/1") { u, f -> released.add(u to f) }
        assertEquals(listOf("content://doc/1" to (readFlag or writeFlag)), released)
        assertTrue(book.isEmpty())
    }

    @Test
    fun grantLeaseBookRejectsMissingRequiredFlag() = runBlocking {
        val book = GrantLeaseBook<String>(readFlag = readFlag, writeFlag = writeFlag)
        var threw = false
        try {
            book.acquire("content://doc/bad", resultFlags = readFlag, readOnly = false) { _, _ -> }
        } catch (_: IllegalStateException) {
            threw = true
        }
        assertTrue(threw)
        assertTrue(book.isEmpty())
    }
}
