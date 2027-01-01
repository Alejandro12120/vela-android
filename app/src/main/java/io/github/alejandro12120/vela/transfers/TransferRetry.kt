package io.github.alejandro12120.vela.transfers

const val MAX_RETRYABLE_TRANSFERS = 5

/** UI state for a failed, partially failed, or cancelled transfer that can be retried or dismissed. */
data class RetryableTransfer(
    val id: String,
    val name: String,
    val upload: Boolean,
    val message: String,
    val serverId: String?,
    val requiresPicker: Boolean,
)

internal sealed interface RetryPayload<U, L> {
    data class Upload<U, L>(
        val request: UploadRequest,
        val uris: List<U>,
        val resultFlags: Int,
        val heldGrants: List<U>,
        val leftovers: L?,
    ) : RetryPayload<U, L>

    data class FolderDownload<U, L>(
        val request: DownloadRequest,
        val uri: U,
        val resultFlags: Int,
        val heldGrants: List<U>,
    ) : RetryPayload<U, L>

    data class FileDownload<U, L>(
        val request: DownloadRequest,
    ) : RetryPayload<U, L>
}

internal sealed interface RetryAction<U, L> {
    data class RunUpload<U, L>(
        val state: RetryableTransfer,
        val payload: RetryPayload.Upload<U, L>,
    ) : RetryAction<U, L>

    data class RunFolderDownload<U, L>(
        val state: RetryableTransfer,
        val payload: RetryPayload.FolderDownload<U, L>,
    ) : RetryAction<U, L>

    data class PickDownload<U, L>(
        val id: String,
        val request: DownloadRequest,
    ) : RetryAction<U, L>
}

/**
 * Bounded per-session store of retryable transfers. Evicting, dismissing, or clearing
 * entries immediately invokes cleanup hooks for retained SAF grants and native leftovers.
 */
internal class RetryableTransferStore<U, L>(
    private val maxEntries: Int = MAX_RETRYABLE_TRANSFERS,
    private val onReleaseGrants: (List<U>) -> Unit,
    private val onDestroyLeftovers: (L) -> Unit,
) {
    private data class Record<U, L>(
        val state: RetryableTransfer,
        val payload: RetryPayload<U, L>,
    )

    private val records = mutableListOf<Record<U, L>>()

    val entries: List<RetryableTransfer>
        get() = records.map { it.state }

    fun forServer(serverId: String?): List<RetryableTransfer> =
        if (serverId == null) emptyList() else records.mapNotNull { it.state.takeIf { s -> s.serverId == serverId } }

    fun record(state: RetryableTransfer, payload: RetryPayload<U, L>) {
        val existing = records.indexOfFirst { it.state.id == state.id }
        if (existing >= 0) {
            release(records.removeAt(existing))
        }
        records.add(Record(state, payload))
        while (records.size > maxEntries) {
            release(records.removeAt(0))
        }
    }

    /**
     * Takes a retryable entry for execution. Single-file downloads that require the save picker
     * remain stored until the user completes the picker (and the caller calls [dismiss]).
     */
    fun takeForRetry(id: String): RetryAction<U, L>? {
        val index = records.indexOfFirst { it.state.id == id }
        if (index < 0) return null
        val record = records[index]
        return when (val payload = record.payload) {
            is RetryPayload.FileDownload -> RetryAction.PickDownload(record.state.id, payload.request)
            is RetryPayload.Upload -> {
                records.removeAt(index)
                RetryAction.RunUpload(record.state, payload)
            }
            is RetryPayload.FolderDownload -> {
                records.removeAt(index)
                RetryAction.RunFolderDownload(record.state, payload)
            }
        }
    }

    fun dismiss(id: String): Boolean {
        val index = records.indexOfFirst { it.state.id == id }
        if (index < 0) return false
        release(records.removeAt(index))
        return true
    }

    fun clearAll() {
        val snapshot = records.toList()
        records.clear()
        snapshot.forEach(::release)
    }

    fun clearForOtherServers(serverId: String?) {
        val iterator = records.iterator()
        val removed = mutableListOf<Record<U, L>>()
        while (iterator.hasNext()) {
            val record = iterator.next()
            if (record.state.serverId != serverId) {
                iterator.remove()
                removed.add(record)
            }
        }
        removed.forEach(::release)
    }

    private fun release(record: Record<U, L>) {
        when (val payload = record.payload) {
            is RetryPayload.Upload -> {
                if (payload.heldGrants.isNotEmpty()) onReleaseGrants(payload.heldGrants)
                payload.leftovers?.let(onDestroyLeftovers)
            }
            is RetryPayload.FolderDownload -> {
                if (payload.heldGrants.isNotEmpty()) onReleaseGrants(payload.heldGrants)
            }
            is RetryPayload.FileDownload -> Unit
        }
    }
}

/** Reference-counted URI permission lease book shared by production SAF grants and JVM tests. */
internal class GrantLeaseBook<U>(
    private val readFlag: Int,
    private val writeFlag: Int,
) {
    private data class Lease(var flags: Int, var users: Int)

    private val leases = mutableMapOf<U, Lease>()

    suspend fun acquire(
        uri: U,
        resultFlags: Int,
        readOnly: Boolean,
        takePermission: suspend (U, Int) -> Unit,
    ) {
        val needed = if (readOnly) readFlag else writeFlag
        check(resultFlags and needed != 0) { "Missing document grant" }
        val existing = leases[uri]
        val flags = needed or (existing?.flags ?: 0)
        if (existing == null || flags != existing.flags) {
            takePermission(uri, flags)
        }
        if (existing != null) {
            existing.flags = flags
            existing.users++
        } else {
            leases[uri] = Lease(flags, 1)
        }
    }

    suspend fun release(uri: U, releasePermission: suspend (U, Int) -> Unit) {
        val lease = leases[uri] ?: return
        lease.users--
        if (lease.users == 0) {
            leases.remove(uri)
            releasePermission(uri, lease.flags)
        }
    }

    fun activeUsers(uri: U): Int = leases[uri]?.users ?: 0

    fun isEmpty(): Boolean = leases.isEmpty()
}
