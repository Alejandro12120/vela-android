package io.github.alejandro12120.vela.transfers

import android.app.Application
import android.content.Intent
import android.net.Uri
import android.os.StatFs
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import io.github.alejandro12120.vela.R
import io.github.alejandro12120.vela.core.Connection
import io.github.alejandro12120.vela.core.TransferEvent
import io.github.alejandro12120.vela.core.TransferItemKind
import io.github.alejandro12120.vela.core.TransferJob
import io.github.alejandro12120.vela.core.TransferStatus
import java.io.File
import java.io.IOException
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** All mutable queue state is confined to Main; cancellation flags cross into the IO copier. */
data class DownloadRequest(val path: String, val name: String, val directory: Boolean)

data class TransferState(
    val id: String,
    val name: String,
    val phase: TransferPhase = TransferPhase.QUEUED,
    val bytes: Long = 0,
    val total: Long? = null,
    val currentFile: String? = null,
)

data class TransferCompletion(val id: String, val name: String, val message: String)

private class PendingDownload(val request: DownloadRequest, val uri: Uri) {
    val id: String = UUID.randomUUID().toString()
    val cancelled = AtomicBoolean(false)
    var native: TransferJob? = null
    var grant: Deferred<Unit>? = null
    var serviceFailure = false
}

class TransferQueue(
    private val application: Application,
    private val scope: CoroutineScope,
    private val connection: () -> Connection?,
    private val onIdle: () -> Unit,
) {
    private val pending = ArrayDeque<PendingDownload>()
    private var running = false
    private val grants = DestinationGrants(application)
    private val stagingRoot = File(application.noBackupFilesDir, "transfer-staging")
    // Await this before creating any new job, so startup sweeping cannot race a live download.
    private val swept = scope.async(Dispatchers.IO) {
        check(stagingRoot.mkdirs() || stagingRoot.isDirectory)
        for (leftover in stagingRoot.listFiles() ?: throw IOException("Cannot inspect staging")) {
            check(leftover.deleteRecursively()) { "Cannot clean interrupted download" }
        }
    }
    var items by mutableStateOf<List<TransferState>>(emptyList())
        private set
    var messages by mutableStateOf<List<TransferCompletion>>(emptyList())
        private set
    val active get() = items.isNotEmpty()
    private val notifications by lazy { TransferNotifications(application) }

    /** Called only by foreground UI after the system destination picker returns. */
    fun enqueue(request: DownloadRequest, uri: Uri, flags: Int) {
        val job = PendingDownload(request, uri)
        job.grant = scope.async { grants.acquire(uri, flags) }
        pending.addLast(job)
        items = items + TransferState(job.id, request.name)
        try {
            // Give the service its own temporary grant before the Activity can finish;
            // the asynchronous persisted lease then outlives even service timeout cleanup.
            val grantFlags = flags and (
                Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION or
                    Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION or Intent.FLAG_GRANT_PREFIX_URI_PERMISSION
                )
            application.startForegroundService(
                Intent(application, TransferService::class.java).setData(uri).addFlags(grantFlags),
            )
        } catch (_: Exception) {
            job.cancelled.set(true)
            pending.remove(job)
            // No foreground work has begun. Clean the document created by the picker.
            scope.launch {
                withContext(Dispatchers.IO) {
                    if (!request.directory) SafDestination(application.contentResolver).delete(uri)
                }
                releaseGrant(job)
                finish(job, application.getString(R.string.transfer_start_failed))
            }
        }
    }

    fun acknowledge(id: String) { messages = messages.filterNot { it.id == id } }

    fun cancel(id: String) {
        val job = pending.find { it.id == id } ?: return
        job.cancelled.set(true)
        job.native?.cancel()
        update(job.id) { it.copy(phase = TransferPhase.CANCELLING) }
    }

    fun cancelAll() { pending.toList().forEach { cancel(it.id) } }

    fun serviceStartFailed() {
        pending.forEach { it.serviceFailure = true }
        cancelAll()
    }

    /** Called after foreground promotion, or with all jobs cancelled to clean a failed start. */
    fun start() {
        if (running) return
        running = true
        scope.launch {
            try {
                while (pending.isNotEmpty()) {
                    val job = pending.first()
                    val message = run(job)
                    pending.remove(job)
                    finish(job, message)
                }
            } finally {
                running = false
            }
        }
    }

    private fun finish(job: PendingDownload, message: String) {
        items = items.filterNot { it.id == job.id }
        val result = TransferCompletion(job.id, job.request.name, message)
        messages = messages + result
        notifications.completed(result)
        if (!active) onIdle()
    }

    private fun update(id: String, change: (TransferState) -> TransferState) {
        items = items.map { if (it.id == id) change(it) else it }
    }

    private suspend fun run(job: PendingDownload): String {
        val staging = File(stagingRoot, job.id)
        val sink = SafDestination(application.contentResolver)
        // A file URI is created by ACTION_CREATE_DOCUMENT; a tree URI is only a parent grant.
        var created: Uri? = if (job.request.directory) null else job.uri
        var successful = false
        var skipped = 0L
        var folderLinks = 0L
        var failureMessage = R.string.transfer_failed
        var cleanupFailed = false
        val message = try {
            job.grant?.await()
            swept.await()
            checkCancelled(job)
            val limit = withContext(Dispatchers.IO) {
                check(staging.mkdir()) { "Cannot create staging directory" }
                stagingLimit(StatFs(staging.absolutePath).availableBytes)
            }
            if (limit == 0L) {
                failureMessage = R.string.transfer_low_space
                throw IOException("Not enough staging space")
            }
            val active = connection() ?: throw IOException("Disconnected")
            update(job.id) { it.copy(phase = TransferPhase.PLANNING) }
            job.native = withContext(Dispatchers.IO) {
                active.download(listOf(job.request.path), staging.absolutePath, limit.toULong())
            }
            if (job.cancelled.get()) job.native?.cancel()
            var completed = false
            var errors = false
            while (true) {
                val event = job.native?.nextEvent() ?: break
                when (event) {
                    is TransferEvent.Status -> if (!job.cancelled.get()) {
                        val phase = when (event.status) {
                            TransferStatus.QUEUED -> TransferPhase.QUEUED
                            TransferStatus.PREPARING -> TransferPhase.PLANNING
                            else -> TransferPhase.DOWNLOADING
                        }
                        update(job.id) { it.copy(phase = phase) }
                    }
                    is TransferEvent.Planned -> update(job.id) { it.copy(total = event.bytes.asLong()) }
                    is TransferEvent.SizeLimit -> {
                        failureMessage = R.string.transfer_low_space
                        errors = true
                    }
                    is TransferEvent.File -> update(job.id) { it.copy(currentFile = event.name) }
                    is TransferEvent.Progress -> update(job.id) { it.copy(bytes = event.bytes.asLong()) }
                    is TransferEvent.Item -> when (event.kind) {
                        TransferItemKind.FAILED, TransferItemKind.INCOMPLETE -> errors = true
                        TransferItemKind.SKIPPED -> {
                            if (event.message == "Skipped: link to a folder") folderLinks++
                        }
                        else -> Unit
                    }
                    is TransferEvent.Finished -> {
                        skipped = event.skipped.asLong()
                        completed = event.status == TransferStatus.COMPLETED && event.errors == 0uL
                        if (event.status == TransferStatus.CANCELLED && !errors) job.cancelled.set(true)
                    }
                }
            }
            checkCancelled(job)
            if (!completed || errors) throw IOException("Staging failed")
            update(job.id) { it.copy(phase = TransferPhase.SAVING, bytes = 0, currentFile = null) }
            withContext(Dispatchers.IO) {
                checkCancelled(job)
                val source = staging.listFiles()?.singleOrNull() ?: throw IOException("Missing staged item")
                if (source.isDirectory != job.request.directory) throw IOException("Remote item changed type")
                if (job.request.directory) {
                    // Preserve the selected link's display name, independent of the resolved basename.
                    created = sink.directory(sink.treeRoot(job.uri), downloadName(job.request.name))
                }
                var lastUpdate = 0L
                copyStagedTree(source, checkNotNull(created), sink, job.cancelled::get) { bytes ->
                    val now = System.nanoTime()
                    if (now - lastUpdate >= 100_000_000) {
                        lastUpdate = now
                        scope.launch { update(job.id) { it.copy(bytes = bytes) } }
                    }
                }
                checkCancelled(job)
            }
            checkCancelled(job)
            successful = true
            val base = application.getString(R.string.transfer_completed, job.request.name)
            buildString {
                append(base)
                if (folderLinks > 0) append(" " + application.resources.getQuantityString(
                    R.plurals.transfer_folder_links_skipped, folderLinks.coerceAtMost(Int.MAX_VALUE.toLong()).toInt(), folderLinks,
                ))
                val other = (skipped - folderLinks).coerceAtLeast(0)
                if (other > 0) append(" " + application.resources.getQuantityString(
                    R.plurals.transfer_items_skipped, other.coerceAtMost(Int.MAX_VALUE.toLong()).toInt(), other,
                ))
            }
        } catch (_: CancellationException) {
            job.cancelled.set(true)
            application.getString(R.string.transfer_cancelled, job.request.name)
        } catch (_: Exception) {
            if (job.cancelled.get()) application.getString(R.string.transfer_cancelled, job.request.name)
                else application.getString(failureMessage, job.request.name)
        } finally {
            withContext(NonCancellable) {
                job.native?.let { native ->
                    native.cancel()
                    try {
                        // Do not race staging deletion with the worker's partial-file cleanup.
                        while (native.nextEvent() != null) { /* drain until the worker closes */ }
                    } catch (_: Exception) {
                        cleanupFailed = true
                    } finally {
                        native.destroy()
                        job.native = null
                    }
                }
                val removalFailed = withContext(Dispatchers.IO) {
                    val destinationRemoved = successful || created?.let(sink::delete) != false
                    val stagingRemoved = try {
                        staging.deleteRecursively()
                    } catch (_: Exception) {
                        false
                    }
                    !destinationRemoved || !stagingRemoved
                }
                cleanupFailed = cleanupFailed || removalFailed
                releaseGrant(job)
            }
        }
        val result = if (job.serviceFailure) application.getString(R.string.transfer_start_failed) else message
        return if (cleanupFailed) "$result " + application.getString(R.string.transfer_cleanup_failed) else result
    }

    private fun checkCancelled(job: PendingDownload) {
        if (job.cancelled.get()) throw CancellationException("Download cancelled")
    }

    private suspend fun releaseGrant(job: PendingDownload) {
        try {
            job.grant?.await()
            grants.release(job.uri)
        } catch (_: Exception) {
            // A refused grant was never acquired, or the provider already revoked it.
        }
    }
}

private fun ULong.asLong(): Long = coerceAtMost(Long.MAX_VALUE.toULong()).toLong()

/** Multiple queued downloads may use the same tree; retain access until its last user ends. */
private class DestinationGrants(private val application: Application) {
    private val mutex = Mutex()
    private data class Lease(val flags: Int, var users: Int)
    private val leases = mutableMapOf<Uri, Lease>()

    suspend fun acquire(uri: Uri, resultFlags: Int): Unit = mutex.withLock {
        val existing = leases[uri]
        if (existing != null) {
            existing.users++
        } else {
            val flags = resultFlags and (Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
            check(flags and Intent.FLAG_GRANT_WRITE_URI_PERMISSION != 0) { "No destination write grant" }
            withContext(Dispatchers.IO) { application.contentResolver.takePersistableUriPermission(uri, flags) }
            leases[uri] = Lease(flags, 1)
        }
        Unit
    }

    suspend fun release(uri: Uri) = mutex.withLock {
        val lease = leases[uri] ?: return@withLock
        lease.users--
        if (lease.users == 0) {
            leases.remove(uri)
            withContext(Dispatchers.IO) { application.contentResolver.releasePersistableUriPermission(uri, lease.flags) }
        }
    }
}
