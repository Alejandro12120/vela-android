package io.github.alejandro12120.vela.terminal

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.drawable.Icon
import android.os.Build
import android.os.IBinder
import io.github.alejandro12120.vela.MainActivity
import io.github.alejandro12120.vela.R
import io.github.alejandro12120.vela.VelaApplication

/** Owns only foreground status; SessionHolder owns channels and the shared SSH transport. */
class TerminalService : Service() {
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val session = (application as VelaApplication).session
        if (intent?.action == DISCONNECT) {
            session.leaveSession(keepTransfers = true)
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf(startId)
            return START_NOT_STICKY
        }
        if (!session.terminal.active) {
            stopSelf(startId)
            return START_NOT_STICKY
        }
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(NotificationChannel(CHANNEL, getString(R.string.terminal_title), NotificationManager.IMPORTANCE_LOW))
        val open = PendingIntent.getActivity(this, 40,
            Intent(this, MainActivity::class.java).setAction(OPEN_TERMINAL).addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val disconnect = PendingIntent.getService(this, 41,
            Intent(this, TerminalService::class.java).setAction(DISCONNECT),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val notification = Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_terminal)
            .setContentTitle(getString(R.string.terminal_connected, intent?.getStringExtra(SERVER) ?: session.sessionServer?.displayName.orEmpty()))
            .setContentIntent(open)
            .setCategory(Notification.CATEGORY_SERVICE)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .addAction(Notification.Action.Builder(Icon.createWithResource(this, R.drawable.ic_close), getString(R.string.disconnect), disconnect).build())
            .build()
        try {
            // Notification denial does not prohibit starting a foreground service.
            if (Build.VERSION.SDK_INT >= 34) {
                startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
            } else startForeground(NOTIFICATION_ID, notification)
        } catch (_: RuntimeException) {
            session.terminal.serviceStartFailed()
            stopSelf(startId)
        }
        return START_NOT_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        private const val CHANNEL = "terminal"
        private const val NOTIFICATION_ID = 4
        private const val DISCONNECT = "io.github.alejandro12120.vela.DISCONNECT_TERMINAL"
        const val OPEN_TERMINAL = "io.github.alejandro12120.vela.OPEN_TERMINAL"
        const val SERVER = "server"
    }
}
