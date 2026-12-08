package io.github.alejandro12120.vela.transfers

import android.app.Application
import android.content.ClipData
import android.content.Intent
import android.net.Uri
import android.os.StatFs
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import io.github.alejandro12120.vela.R
import io.github.alejandro12120.vela.core.ConflictChoice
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

data class UploadRequest(val remoteDir: String, val directory: Boolean)

data class TransferConflict(
    val jobId: String,
    val event: TransferEvent.Conflict,
    val applyToAll: Boolean = false,
    val id: String = UUID.randomUUID().toString(),
)

data class TransferState(
    val id: String,
    val name: String,
    val phase: TransferPhase = TransferPhase.QUEUED,
    val bytes: Long = 0,
    val total: Long? = null,
    val currentFile: String? = null,
    val upload: Boolean = false,
)

data class TransferCompletion(val id: String, val name: String, val message: String, val upload: Boolean = false)

private class PendingTransfer(
    val request: DownloadRequest?,
    val upload: UploadRequest?,
    val uris: List<Uri>,
    var name: String,
) {
    val uri get() = uris.first()
    val acquired = mutableListOf<Uri>()
    val id: String = UUID.randomUUID().toString()
    val cancelled = AtomicBoolean(false)
    var native: TransferJob? = null
    var grant: Deferred<Unit>? = null
    var serviceFailure: Exception? = null
    var stopReason: String? = null
}

class TransferQueue(
    private val application: Application,
    private val scope: CoroutineScope,
    private val connection: () -> Connection?,
    private val onIdle: () -> Unit,
    private val onUploaded: (String) -> Unit,
) {
    private val pending = ArrayDeque<PendingTransfer>()
    private var running = false
    private val grants = DocumentGrants(application)
    private val stagingRoot = File(application.noBackupFilesDir, "transfer-staging")
    // Await this before creating any new job, so startup sweeping cannot race a live transfer.
    private val swept = scope.async(Dispatchers.IO) {
        check(stagingRoot.mkdirs() || stagingRoot.isDirectory)
        for (leftover in stagingRoot.listFiles() ?: throw IOException("Cannot inspect staging")) {
            check(leftover.deleteRecursively()) { "Cannot clean interrupted transfer" }
        }
    }
    var items by mutableStateOf<List<TransferState>>(emptyList())
        private set
    var messages by mutableStateOf<List<TransferCompletion>>(emptyList())
        private set
    var conflict by mutableStateOf<TransferConflict?>(null)
        private set
    private var visible = false
    val active get() = items.isNotEmpty()

    fun setVisible(value: Boolean) {
        visible = value
        updateDecisionNotification()
    }

    fun setApplyToAll(id: String, value: Boolean) {
        conflict?.takeIf { it.id == id }?.let { conflict = it.copy(applyToAll = value) }
    }

    fun answerConflict(id: String, choice: ConflictChoice) {
        val prompt = conflict?.takeIf { it.id == id } ?: return
        val job = pending.find { it.id == prompt.jobId } ?: return
        if (choice == ConflictChoice.CANCEL) {
            cancel(job.id)
            return
        }
        try {
            job.native?.answerConflict(choice, prompt.applyToAll)
            conflict = null
            update(job.id) { it.copy(phase = TransferPhase.UPLOADING) }
        } catch (_: Exception) {
            // Fail closed on a stale/invalid answer and unblock the native worker.
            cancel(job.id)
        }
        updateDecisionNotification()
    }

    private fun updateDecisionNotification() {
        notifications.decision(conflict?.takeUnless { visible })
    }
    private val notifications by lazy { TransferNotifications(application) }

    /** Called only by foreground UI after the system destination picker returns. */
    fun enqueue(request: DownloadRequest, uri: Uri, flags: Int) {
        enqueue(PendingTransfer(request, null, listOf(uri), request.name), flags)
    }

    fun enqueueUpload(request: UploadRequest, uris: List<Uri>, flags: Int) {
        if (uris.isEmpty()) return
        val label = application.getString(if (request.directory) R.string.upload_folder else R.string.upload_files)
        enqueue(PendingTransfer(null, request, uris.distinct(), label), flags)
    }

    private fun enqueue(job: PendingTransfer, flags: Int) {
        job.grant = scope.async {
            for (uri in job.uris) {
                grants.acquire(uri, flags, readOnly = job.upload != null)
                job.acquired.add(uri)
            }
        }
        pending.addLast(job)
        items = items + TransferState(job.id, job.name, upload = job.upload != null)
        try {
            // Give the service its own temporary grant before the Activity can finish;
            // the asynchronous persisted lease then outlives even service timeout cleanup.
            val grantFlags = flags and (
                Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION or
                    Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION or Intent.FLAG_GRANT_PREFIX_URI_PERMISSION
                )
            val clip = ClipData.newRawUri("Transfer documents", job.uri)
            job.uris.drop(1).forEach { clip.addItem(ClipData.Item(it)) }
            application.startForegroundService(
                Intent(application, TransferService::class.java).setData(job.uri).addFlags(grantFlags)
                    .also { it.clipData = clip },
            )
        } catch (failure: Exception) {
            job.cancelled.set(true)
            pending.remove(job)
            // No foreground work has begun. Clean the document created by the picker.
            scope.launch {
                withContext(Dispatchers.IO) {
                    if (job.request?.directory == false) SafDestination(application.contentResolver).delete(job.uri)
                }
                releaseGrant(job)
                finish(job, withTransferReason(application.getString(R.string.transfer_start_failed),
                    transferFailureReason(failure)))
            }
        }
    }

    fun acknowledge(id: String) { messages = messages.filterNot { it.id == id } }

    fun cancel(id: String) {
        val job = pending.find { it.id == id } ?: return
        job.cancelled.set(true)
        job.native?.cancel()
        if (conflict?.jobId == id) {
            conflict = null
            updateDecisionNotification()
        }
        update(job.id) { it.copy(phase = TransferPhase.CANCELLING) }
    }

    fun cancelAll() { pending.toList().forEach { cancel(it.id) } }

    fun serviceStartFailed(failure: Exception) {
        pending.forEach { it.serviceFailure = failure }
        cancelAll()
    }

    fun serviceStopped(reason: String) {
        pending.forEach { it.stopReason = reason }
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
                    val message = if (job.upload != null) runUpload(job) else runDownload(job)
                    pending.remove(job)
                    finish(job, message)
                }
            } finally {
                running = false
            }
        }
    }

    private fun finish(job: PendingTransfer, message: String) {
        items = items.filterNot { it.id == job.id }
        val result = TransferCompletion(job.id, job.name, message, upload = job.upload != null)
        messages = messages + result
        notifications.completed(result)
        if (!active) onIdle()
    }

    private fun update(id: String, change: (TransferState) -> TransferState) {
        items = items.map { if (it.id == id) change(it) else it }
    }

    private suspend fun runDownload(job: PendingTransfer): String {
        val request = checkNotNull(job.request)
        val staging = File(stagingRoot, job.id)
        val sink = SafDestination(application.contentResolver)
        // A file URI is created by ACTION_CREATE_DOCUMENT; a tree URI is only a parent grant.
        var created: Uri? = if (request.directory) null else job.uri
        var successful = false
        var skipped = 0L
        var folderLinks = 0L
        var failureMessage = R.string.transfer_failed
        var cleanupFailed = false
        var firstFailure: String? = null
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
            val active = connection() ?: throw IOException("Disconnected from the server")
            update(job.id) { it.copy(phase = TransferPhase.PLANNING) }
            job.native = withContext(Dispatchers.IO) {
                active.download(listOf(request.path), staging.absolutePath, limit.toULong())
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
                        TransferItemKind.FAILED, TransferItemKind.INCOMPLETE -> {
                            errors = true
                            if (firstFailure == null) firstFailure = event.message.takeIf { it.isNotBlank() }
                        }
                        TransferItemKind.SKIPPED -> {
                            if (event.message == "Skipped: link to a folder") folderLinks++
                        }
                        else -> Unit
                    }
                    is TransferEvent.Conflict -> throw IOException("Unexpected download conflict")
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
                if (source.isDirectory != request.directory) throw IOException("Remote item changed type")
                if (request.directory) {
                    // Preserve the selected link's display name, independent of the resolved basename.
                    created = sink.directory(sink.treeRoot(job.uri), downloadName(job.name))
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
            val base = application.getString(R.string.transfer_completed, job.name)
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
            application.getString(R.string.transfer_cancelled, job.name)
        } catch (failure: Exception) {
            if (job.cancelled.get()) application.getString(R.string.transfer_cancelled, job.name)
                else failureText(failureMessage, job, failure, firstFailure)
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
        val result = serviceResult(job, message)
        return if (cleanupFailed) "$result " + application.getString(R.string.transfer_cleanup_failed) else result
    }

    private suspend fun runUpload(job: PendingTransfer): String {
        val request = checkNotNull(job.upload)
        val staging = File(stagingRoot, job.id)
        var cleanupFailed = false
        var invalidNames = emptyList<String>()
        var started = false
        var firstFailure: String? = null
        val message = try {
            job.grant?.await()
            swept.await()
            checkCancelled(job)
            update(job.id) { it.copy(phase = TransferPhase.PREPARING) }
            val staged = withContext(Dispatchers.IO) {
                check(staging.mkdir()) { "Cannot create staging directory" }
                val limit = stagingLimit(StatFs(staging.absolutePath).availableBytes)
                if (limit == 0L) throw StagingLimitException()
                var lastUpdate = 0L
                stageUpload(
                    job.uris, staging, SafSource(application.contentResolver, job.cancelled::get), limit,
                    job.cancelled::get, ::uploadFileMetadata,
                ) { bytes, name ->
                    val now = System.nanoTime()
                    if (now - lastUpdate >= 100_000_000) {
                        lastUpdate = now
                        scope.launch {
                            if (!job.cancelled.get()) update(job.id) {
                                if (it.phase == TransferPhase.PREPARING || it.phase == TransferPhase.COPYING) {
                                    it.copy(phase = TransferPhase.COPYING, bytes = bytes, currentFile = name)
                                } else it
                            }
                        }
                    }
                }
            }
            invalidNames = staged.skipped
            checkCancelled(job)
            if (staged.sources.isEmpty()) throw IOException("No valid source names")
            if (staged.sources.size == 1) job.name = staged.sources.single().name
            update(job.id) { it.copy(name = job.name, phase = TransferPhase.PLANNING, bytes = 0, currentFile = null) }
            val active = connection() ?: throw IOException("Disconnected from the server")
            job.native = withContext(Dispatchers.IO) {
                active.upload(staged.sources.map { it.absolutePath }, request.remoteDir)
            }
            started = true
            if (job.cancelled.get()) job.native?.cancel()
            var summary: TransferEvent.Finished? = null
            while (true) {
                val event = job.native?.nextEvent() ?: break
                when (event) {
                    is TransferEvent.Status -> if (!job.cancelled.get()) {
                        val phase = when (event.status) {
                            TransferStatus.QUEUED -> TransferPhase.QUEUED
                            TransferStatus.PREPARING -> TransferPhase.PLANNING
                            else -> TransferPhase.UPLOADING
                        }
                        update(job.id) { it.copy(phase = phase) }
                    }
                    is TransferEvent.Planned -> update(job.id) { it.copy(total = event.bytes.asLong()) }
                    is TransferEvent.File -> update(job.id) { it.copy(currentFile = event.name) }
                    is TransferEvent.Progress -> update(job.id) { it.copy(bytes = event.bytes.asLong()) }
                    is TransferEvent.Conflict -> if (!job.cancelled.get()) {
                        conflict = TransferConflict(job.id, event)
                        update(job.id) { it.copy(phase = TransferPhase.WAITING, currentFile = event.name) }
                        updateDecisionNotification()
                    }
                    is TransferEvent.Finished -> {
                        summary = event
                        if (event.status == TransferStatus.CANCELLED) job.cancelled.set(true)
                    }
                    is TransferEvent.Item -> if (firstFailure == null &&
                        (event.kind == TransferItemKind.FAILED || event.kind == TransferItemKind.INCOMPLETE)) {
                        firstFailure = event.message.takeIf { it.isNotBlank() }
                    }
                    is TransferEvent.SizeLimit -> Unit
                }
            }
            checkCancelled(job)
            val result = summary ?: throw IOException("Missing upload result")
            if (result.status != TransferStatus.COMPLETED && result.status != TransferStatus.COMPLETED_WITH_ERRORS) {
                throw IOException("Upload failed")
            }
            buildString {
                append(if (result.errors == 0uL) application.getString(R.string.upload_completed, job.name)
                    else withTransferReason(application.getString(R.string.upload_completed_errors,
                        result.copied.asLong(), result.errors.asLong()), transferFailureReason(itemFailure = firstFailure)))
                val skipped = result.skipped.asLong() + staged.skipped.size
                if (skipped > 0) append(" " + application.resources.getQuantityString(
                    R.plurals.transfer_items_skipped, skipped.coerceAtMost(Int.MAX_VALUE.toLong()).toInt(), skipped,
                ))
            }
        } catch (_: StagingLimitException) {
            application.getString(R.string.upload_low_space, job.name)
        } catch (_: CancellationException) {
            job.cancelled.set(true)
            application.getString(R.string.upload_cancelled, job.name)
        } catch (failure: Exception) {
            if (job.cancelled.get()) application.getString(R.string.upload_cancelled, job.name)
                else failureText(R.string.upload_failed, job, failure, firstFailure)
        } finally {
            if (conflict?.jobId == job.id) {
                conflict = null
                updateDecisionNotification()
            }
            withContext(NonCancellable) {
                job.native?.let { native ->
                    native.cancel()
                    try {
                        while (native.nextEvent() != null) { /* wait for remote partial-file cleanup */ }
                    } catch (_: Exception) {
                        cleanupFailed = true
                    } finally {
                        native.destroy()
                        job.native = null
                    }
                }
                cleanupFailed = withContext(Dispatchers.IO) {
                    try { !staging.deleteRecursively() } catch (_: Exception) { true }
                } || cleanupFailed
                releaseGrant(job)
            }
            if (started) onUploaded(request.remoteDir)
        }
        val result = serviceResult(job, message)
        val withSkipped = if (invalidNames.isEmpty()) result else "$result " + application.getString(
            R.string.upload_invalid_names, invalidNames.size,
            invalidNames.take(3).joinToString(", ") { "“$it”" } + if (invalidNames.size > 3) "…" else "",
        )
        return if (cleanupFailed) "$withSkipped " + application.getString(R.string.upload_cleanup_failed) else withSkipped
    }

    private suspend fun failureText(resource: Int, job: PendingTransfer, failure: Exception, itemFailure: String?): String {
        val disconnected = try {
            connection()?.isConnected() != true
        } catch (_: Exception) {
            true
        }
        return withTransferReason(application.getString(resource, job.name),
            transferFailureReason(failure, itemFailure, disconnected))
    }

    private fun serviceResult(job: PendingTransfer, message: String): String {
        job.serviceFailure?.let {
            return withTransferReason(application.getString(R.string.transfer_start_failed), transferFailureReason(it))
        }
        return job.stopReason?.let {
            val resource = if (job.upload != null) R.string.upload_failed else R.string.transfer_failed
            withTransferReason(application.getString(resource, job.name), it)
        } ?: message
    }

    private fun checkCancelled(job: PendingTransfer) {
        if (job.cancelled.get()) throw CancellationException("Transfer cancelled")
    }

    private suspend fun releaseGrant(job: PendingTransfer) {
        try {
            job.grant?.await()
        } catch (_: Exception) {
            // Release every acquired URI even when a later URI was refused.
        }
        for (uri in job.acquired) {
            try {
                grants.release(uri)
            } catch (_: Exception) {
                // The provider may already have revoked this grant.
            }
        }
        job.acquired.clear()
    }
}

private fun ULong.asLong(): Long = coerceAtMost(Long.MAX_VALUE.toULong()).toLong()

/** Queued uploads/downloads may share a URI; retain the union of permissions until the last user ends. */
private class DocumentGrants(private val application: Application) {
    private val mutex = Mutex()
    private data class Lease(var flags: Int, var users: Int)
    private val leases = mutableMapOf<Uri, Lease>()

    suspend fun acquire(uri: Uri, resultFlags: Int, readOnly: Boolean): Unit = mutex.withLock {
        val needed = if (readOnly) Intent.FLAG_GRANT_READ_URI_PERMISSION else Intent.FLAG_GRANT_WRITE_URI_PERMISSION
        check(resultFlags and needed != 0) { "Missing document grant" }
        val existing = leases[uri]
        val flags = needed or (existing?.flags ?: 0)
        if (existing == null || flags != existing.flags) {
            withContext(Dispatchers.IO) { application.contentResolver.takePersistableUriPermission(uri, flags) }
        }
        if (existing != null) {
            existing.flags = flags
            existing.users++
        } else {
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
