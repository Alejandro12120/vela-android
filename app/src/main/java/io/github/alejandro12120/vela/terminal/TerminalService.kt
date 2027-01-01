package io.github.alejandro12120.vela.terminal

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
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
        val notification = notification(this,
            intent?.getStringExtra(SERVER) ?: session.sessionServer?.displayName.orEmpty(), session.terminal.openCount)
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
        internal const val NOTIFICATION_ID = 4
        private const val DISCONNECT = "io.github.alejandro12120.vela.DISCONNECT_TERMINAL"
        const val OPEN_TERMINAL = "io.github.alejandro12120.vela.OPEN_TERMINAL"
        const val SERVER = "server"

        internal fun notification(context: Context, server: String, terminals: Int): Notification {
            context.getSystemService(NotificationManager::class.java).createNotificationChannel(
                NotificationChannel(CHANNEL, context.getString(R.string.terminal_title), NotificationManager.IMPORTANCE_LOW))
            val open = PendingIntent.getActivity(context, 40,
                Intent(context, MainActivity::class.java).setAction(OPEN_TERMINAL).addFlags(
                    Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
            val disconnect = PendingIntent.getService(context, 41,
                Intent(context, TerminalService::class.java).setAction(DISCONNECT),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
            return Notification.Builder(context, CHANNEL)
                .setSmallIcon(R.drawable.ic_terminal)
                .setContentTitle(context.resources.getQuantityString(R.plurals.terminal_connected, terminals, terminals, server))
                .setContentIntent(open)
                .setCategory(Notification.CATEGORY_SERVICE)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .addAction(Notification.Action.Builder(Icon.createWithResource(context, R.drawable.ic_close),
                    context.getString(R.string.disconnect), disconnect).build())
                .build()
        }
    }
}
