package io.github.alejandro12120.vela.transfers

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.drawable.Icon
import io.github.alejandro12120.vela.MainActivity
import io.github.alejandro12120.vela.R

/** Uses application context so timeout cancellation can post its result after the service stops. */
class TransferNotifications(private val context: Context) {
    private val manager = context.getSystemService(NotificationManager::class.java)

    init {
        manager.createNotificationChannel(NotificationChannel(
            CHANNEL, context.getString(R.string.transfers_title), NotificationManager.IMPORTANCE_LOW,
        ))
        manager.createNotificationChannel(NotificationChannel(
            DECISION_CHANNEL, context.getString(R.string.upload_decisions), NotificationManager.IMPORTANCE_HIGH,
        ))
    }

    fun decision(conflict: TransferConflict?) {
        if (conflict == null) {
            manager.cancel(DECISION_ID)
            return
        }
        if (context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED) {
            try {
                manager.notify(DECISION_ID, builder(
                    context.getString(R.string.upload_decision_title),
                    context.getString(R.string.upload_conflict_title, conflict.event.name),
                    DECISION_CHANNEL,
                    upload = true,
                ).setCategory(Notification.CATEGORY_STATUS).setOngoing(true).build())
            } catch (_: SecurityException) {
                // The in-app decision stays available if notifications are disabled.
            }
        }
    }

    fun completed(result: TransferCompletion) {
        if (context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED) {
            try {
                manager.notify(result.id, RESULT_ID, builder(result.name, result.message, upload = result.upload)
                    .setAutoCancel(true).setOngoing(false).build())
            } catch (_: SecurityException) {
                // Permission can be revoked between checking it and posting.
            }
        }
    }

    fun update(state: TransferState) {
        if (context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED) {
            try {
                manager.notify(NOTIFICATION_ID, ongoing(state))
            } catch (_: SecurityException) {
                // A notification permission change does not cancel the user's transfer.
            }
        }
    }

    private fun builder(name: String, text: String, channel: String = CHANNEL, upload: Boolean = false): Notification.Builder {
        val open = PendingIntent.getActivity(
            context, 0, Intent(context, MainActivity::class.java).addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP,
            ),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        return Notification.Builder(context, channel)
            .setSmallIcon(if (upload) R.drawable.ic_upload else R.drawable.ic_download)
            .setContentTitle(name)
            .setContentText(text)
            .setStyle(Notification.BigTextStyle().bigText(text))
            .setContentIntent(open)
            .setOnlyAlertOnce(true)
            .setCategory(Notification.CATEGORY_PROGRESS)
    }

    fun ongoing(state: TransferState): Notification {
        val cancel = PendingIntent.getService(
            context, 0, Intent(context, TransferService::class.java).setAction(CANCEL).setData(
                android.net.Uri.parse("vela-transfer:${state.id}"),
            ).putExtra(JOB_ID, state.id),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val phase = context.getString(state.phase.label())
        val text = if (state.total != null) context.getString(
            R.string.transfer_progress, phase, formatBytes(state.bytes), formatBytes(state.total),
        ) else phase
        val fraction = if (state.phase == TransferPhase.DOWNLOADING || state.phase == TransferPhase.SAVING ||
            state.phase == TransferPhase.UPLOADING) {
            transferFraction(state.bytes, state.total)
        } else null
        return builder(state.currentFile ?: state.name, text, upload = state.upload)
            .setOngoing(true)
            .setProgress(1000, ((fraction ?: 0f) * 1000).toInt(), fraction == null)
            .addAction(Notification.Action.Builder(
                Icon.createWithResource(context, R.drawable.ic_close), context.getString(R.string.cancel), cancel,
            ).build())
            .build()
    }

    companion object {
        private const val CHANNEL = "transfers"
        private const val RESULT_ID = 2
        private const val DECISION_CHANNEL = "transfer-decisions"
        private const val DECISION_ID = 3
        const val NOTIFICATION_ID = 1
        const val CANCEL = "io.github.alejandro12120.vela.CANCEL_TRANSFER"
        const val JOB_ID = "job"
    }
}
