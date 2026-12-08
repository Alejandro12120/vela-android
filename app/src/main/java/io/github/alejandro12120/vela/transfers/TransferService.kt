package io.github.alejandro12120.vela.transfers

import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import io.github.alejandro12120.vela.R
import io.github.alejandro12120.vela.VelaApplication
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

class TransferService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val queue get() = (application as VelaApplication).session.transfers
    private val notifications by lazy { TransferNotifications(applicationContext) }
    private var updates: Job? = null
    private var lastStartId = 0
    private var stopRequested = false

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        lastStartId = startId
        stopRequested = false
        if (intent?.action == TransferNotifications.CANCEL) {
            intent.getStringExtra(TransferNotifications.JOB_ID)?.let(queue::cancel)
        }
        val first = queue.items.firstOrNull()
        if (first == null) {
            stopRequested = stopSelfResult(startId)
            if (stopRequested) stopForeground(STOP_FOREGROUND_REMOVE)
            return START_NOT_STICKY
        }
        // Promote synchronously before starting native transfer or staged-copy work.
        try {
            startForeground(
                TransferNotifications.NOTIFICATION_ID, notifications.ongoing(first),
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
            )
        } catch (failure: RuntimeException) {
            queue.serviceStartFailed(failure)
            queue.start() // Every job is cancelled; only cleanup runs without a foreground service.
            stopRequested = true
            stopSelf(startId)
            return START_NOT_STICKY
        }
        queue.start()
        if (updates?.isActive != true) {
            updates = scope.launch {
                while (queue.active) {
                    queue.items.firstOrNull()?.let { state ->
                        notifications.update(state)
                    }
                    delay(500)
                }
                // A newer start may already be queued in Android but not delivered here yet.
                stopRequested = stopSelfResult(lastStartId)
                if (stopRequested) stopForeground(STOP_FOREGROUND_REMOVE)
            }
        }
        return START_NOT_STICKY
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        updates?.cancel()
        stopRequested = true
        queue.serviceStopped(getString(R.string.transfer_timeout_reason))
        // The process queue drains native cancellation and removes staging/destination on IO.
        // Android gives only a few seconds here: stop the service without waiting for IO.
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        if (!stopRequested && queue.active) queue.serviceStopped(getString(R.string.transfer_service_stopped_reason))
        scope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

}

fun TransferPhase.label(): Int = when (this) {
    TransferPhase.QUEUED -> R.string.transfer_queued
    TransferPhase.PREPARING -> R.string.transfer_preparing
    TransferPhase.PLANNING -> R.string.transfer_planning
    TransferPhase.COPYING -> R.string.transfer_copying
    TransferPhase.DOWNLOADING -> R.string.transfer_downloading
    TransferPhase.UPLOADING -> R.string.transfer_uploading
    TransferPhase.WAITING -> R.string.transfer_waiting
    TransferPhase.SAVING -> R.string.transfer_saving
    TransferPhase.CANCELLING -> R.string.transfer_cancelling
}
