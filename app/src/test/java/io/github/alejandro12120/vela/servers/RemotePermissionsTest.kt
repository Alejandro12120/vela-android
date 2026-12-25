package io.github.alejandro12120.vela.servers

import io.github.alejandro12120.vela.R
import io.github.alejandro12120.vela.core.ChmodJob
import io.github.alejandro12120.vela.core.ChmodOutcome
import io.github.alejandro12120.vela.core.ChmodScope
import io.github.alejandro12120.vela.core.ConnectException
import io.github.alejandro12120.vela.core.Connection
import io.github.alejandro12120.vela.core.NoHandle
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class RemotePermissionsTest {
    private fun outcome(
        items: Int = 0,
        skipped: Int = 0,
        failed: Int = 0,
        firstError: String? = null,
        cancelled: Boolean = false,
    ) = ChmodOutcome(items.toULong(), skipped.toULong(), failed.toULong(), firstError, cancelled)

    private class FakeJob : ChmodJob(NoHandle) {
        val result = CompletableDeferred<ChmodOutcome>()
        @Volatile var cancelled = false
        override suspend fun finish(): ChmodOutcome = result.await()
        override fun processed(): ULong = 5uL
        override fun cancel() { cancelled = true }
    }

    private class FakeChmodConnection(val job: FakeJob) : Connection(NoHandle) {
        val calls = mutableListOf<String>()
        override suspend fun startChmod(path: String, mask: UInt, bits: UInt, scope: ChmodScope): ChmodJob {
            calls.add("$path ${mask.toString(8)} ${bits.toString(8)} $scope")
            return job
        }
    }

    private val change = ModeChange("022".toInt(8), "020".toInt(8))

    @Test
    fun summarizesWhatTheChangeDid() {
        val updated = NoticeText(R.string.permissions_updated)
        assertEquals(listOf(updated), permissionsNotice(outcome(items = 1), ChmodScope.SELECTED))
        assertEquals(
            listOf(NoticeText(R.plurals.permissions_updated_items, quantity = 12)),
            permissionsNotice(outcome(items = 12), ChmodScope.EVERYTHING),
        )
        assertEquals(
            listOf(NoticeText(R.string.permissions_nothing)),
            permissionsNotice(outcome(), ChmodScope.FILES_INSIDE),
        )
        assertEquals(
            listOf(NoticeText(R.plurals.permissions_links_skipped, quantity = 1)),
            permissionsNotice(outcome(skipped = 1), ChmodScope.SELECTED),
        )
        assertEquals(
            listOf(
                NoticeText(R.plurals.permissions_stopped, quantity = 40),
                NoticeText(R.plurals.permissions_links_skipped, quantity = 2),
            ),
            permissionsNotice(outcome(items = 40, skipped = 2, cancelled = true), ChmodScope.EVERYTHING),
        )
    }

    @Test
    fun partialFailuresNeverClaimSuccessOrExposePaths() {
        assertEquals(
            listOf(
                NoticeText(R.plurals.permissions_failed_items, quantity = 2),
                NoticeText(R.string.permissions_first_error, "Operation not permitted"),
            ),
            permissionsNotice(
                outcome(items = 12, failed = 2, firstError = "Operation not permitted"), ChmodScope.EVERYTHING,
            ),
        )
        val redacted = permissionsNotice(
            outcome(items = 12, failed = 1, firstError = "Cannot open '/var/private/file'"), ChmodScope.EVERYTHING,
        )
        assertEquals("Cannot open [item]", redacted.last().arg)
        assertEquals(
            listOf(NoticeText(R.plurals.permissions_failed_items, quantity = 1)),
            permissionsNotice(outcome(items = 3, failed = 1, firstError = "token=secret"), ChmodScope.EVERYTHING),
        )
    }

    @Test
    fun onlyACertainTotalFailureKeepsTheDialogOpen() {
        assertTrue(changedNothing(outcome(items = 1, failed = 1), ChmodScope.SELECTED))
        assertTrue(changedNothing(outcome(items = 0, failed = 1), ChmodScope.FILES_INSIDE))
        assertFalse(changedNothing(outcome(items = 1, failed = 1), ChmodScope.EVERYTHING))
        assertFalse(changedNothing(outcome(items = 0, skipped = 1), ChmodScope.SELECTED))
    }

    @Test
    fun reportsProgressAndReturnsTheOutcome() = runBlocking {
        val job = FakeJob()
        val connection = FakeChmodConnection(job)
        val progress = CompletableDeferred<ULong>()
        val done = outcome(items = 12)
        val result = withTimeout(5_000) {
            changePermissions(connection, "/a", change, ChmodScope.EVERYTHING, onStarted = {}) {
                progress.complete(it)
                job.result.complete(done)
            }
        }
        assertEquals(done, result)
        assertEquals(5uL, progress.await())
        assertEquals(listOf("/a 22 20 EVERYTHING"), connection.calls)
    }

    @Test
    fun aRefusedItemIsAnSftpErrorWithItsReason() = runBlocking {
        val job = FakeJob().apply { result.complete(outcome(items = 1, failed = 1, firstError = "Operation not permitted")) }
        try {
            changePermissions(FakeChmodConnection(job), "/a", change, ChmodScope.SELECTED, {}, {})
            fail("The refused change was reported as done")
        } catch (failure: ConnectException.Sftp) {
            assertEquals("Operation not permitted", sftpErrorDetail(failure))
        }
    }

    @Test
    fun leavingTheSessionStopsTheNativeWalk() = runBlocking {
        val job = FakeJob()
        val started = CompletableDeferred<ChmodJob>()
        val running = launch {
            changePermissions(FakeChmodConnection(job), "/a", change, ChmodScope.EVERYTHING, { started.complete(it) }, {})
        }
        withTimeout(5_000) {
            assertEquals(job, started.await())
            assertFalse(job.cancelled)
            running.cancelAndJoin()
        }
        assertTrue(job.cancelled)
    }
}
