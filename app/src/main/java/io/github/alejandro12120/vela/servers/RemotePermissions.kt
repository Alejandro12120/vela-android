package io.github.alejandro12120.vela.servers

import io.github.alejandro12120.vela.R
import io.github.alejandro12120.vela.core.ChmodJob
import io.github.alejandro12120.vela.core.ChmodOutcome
import io.github.alejandro12120.vela.core.ChmodScope
import io.github.alejandro12120.vela.core.ConnectException
import io.github.alejandro12120.vela.core.Connection
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Runs one permission change to its end. The native job is always cancelled and released, so a
 * cancelled coroutine also stops a long recursive walk. Throws when nothing could be changed.
 */
internal suspend fun changePermissions(
    connection: Connection,
    path: String,
    change: ModeChange,
    scope: ChmodScope,
    onStarted: (ChmodJob) -> Unit,
    onProcessed: (ULong) -> Unit,
): ChmodOutcome {
    // Assign inside IO so cancellation on dispatcher return cannot lose a running job.
    var started: ChmodJob? = null
    try {
        withContext(Dispatchers.IO) {
            started = connection.startChmod(path, change.mask.toUInt(), change.bits.toUInt(), scope)
        }
        val job = checkNotNull(started)
        onStarted(job)
        val outcome = coroutineScope {
            val progress = launch {
                while (true) {
                    onProcessed(job.processed())
                    delay(200)
                }
            }
            try {
                withContext(Dispatchers.IO) { job.finish() }
            } finally {
                progress.cancel()
            }
        }
        if (changedNothing(outcome, scope)) throw ConnectException.Sftp(outcome.firstError.orEmpty())
        return outcome
    } finally {
        started?.let {
            it.cancel()
            it.destroy()
        }
    }
}

/** True only when a failure certainly left every item as it was, so the dialog can stay open. */
internal fun changedNothing(outcome: ChmodOutcome, scope: ChmodScope): Boolean =
    outcome.failed > 0uL && (scope == ChmodScope.SELECTED || outcome.items == 0uL)

/** The snackbar after a change ends, whether complete, partly refused or stopped. */
internal fun permissionsNotice(outcome: ChmodOutcome, scope: ChmodScope): List<NoticeText> = buildList {
    val items = outcome.items.toQuantity()
    when {
        outcome.cancelled -> add(NoticeText(R.plurals.permissions_stopped, quantity = items))
        outcome.failed > 0uL -> Unit
        items == 0 -> if (outcome.skippedSymlinks == 0uL) add(NoticeText(R.string.permissions_nothing))
        scope == ChmodScope.SELECTED -> add(NoticeText(R.string.permissions_updated))
        else -> add(NoticeText(R.plurals.permissions_updated_items, quantity = items))
    }
    if (outcome.failed > 0uL) {
        add(NoticeText(R.plurals.permissions_failed_items, quantity = outcome.failed.toQuantity()))
        sftpErrorDetail(ConnectException.Sftp(outcome.firstError.orEmpty()))?.let {
            add(NoticeText(R.string.permissions_first_error, it))
        }
    }
    if (outcome.skippedSymlinks > 0uL) {
        add(NoticeText(R.plurals.permissions_links_skipped, quantity = outcome.skippedSymlinks.toQuantity()))
    }
}

internal fun ULong.toQuantity(): Int = coerceAtMost(Int.MAX_VALUE.toULong()).toInt()
