package io.github.alejandro12120.vela.terminal

import android.app.Application
import android.app.NotificationManager
import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Intent
import android.view.Choreographer
import io.github.alejandro12120.vela.R
import io.github.alejandro12120.vela.core.sanitizeDisplayText
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume

/** The Android and native helpers [TerminalHolder] uses, so its tab logic also runs in JVM tests. */
internal interface TerminalPlatform {
    var fontSp: Float

    /** Starts or refreshes the keep-alive service from the foreground; false when Android refuses. */
    fun startService(server: String): Boolean

    /** Updates the running service's notification, which is also allowed from the background. */
    fun updateService(server: String, terminals: Int)
    fun stopService()
    fun readClipboard(): String?
    fun writeClipboard(text: String)
    fun displayText(text: String): String
    suspend fun awaitFrame()
}

internal class AndroidTerminalPlatform(private val application: Application) : TerminalPlatform {
    private val preferences = application.getSharedPreferences("terminal", 0)
    private val clipboard = application.getSystemService(ClipboardManager::class.java)
    private val service get() = Intent(application, TerminalService::class.java)

    override var fontSp: Float
        get() = preferences.getFloat("font-sp", 0f)
        set(value) = preferences.edit().putFloat("font-sp", value).apply()

    override fun startService(server: String): Boolean = try {
        application.startForegroundService(service.putExtra(TerminalService.SERVER, server))
        true
    } catch (_: RuntimeException) { false }

    override fun updateService(server: String, terminals: Int) {
        application.getSystemService(NotificationManager::class.java)
            .notify(TerminalService.NOTIFICATION_ID, TerminalService.notification(application, server, terminals))
    }

    override fun stopService() { application.stopService(service) }

    // Only text already in the clip is used; resolving a URI could block or need a grant.
    override fun readClipboard(): String? = clipboard.primaryClip?.let { clip ->
        (0 until clip.itemCount).mapNotNull { clip.getItemAt(it).text }.joinToString("\n")
    }

    // API 33+ confirms the copy with the system clipboard overlay, so the app shows nothing itself.
    override fun writeClipboard(text: String) =
        clipboard.setPrimaryClip(ClipData.newPlainText(application.getString(R.string.terminal_title), text))

    override fun displayText(text: String): String = sanitizeDisplayText(text)

    override suspend fun awaitFrame(): Unit = suspendCancellableCoroutine { continuation ->
        val choreographer = Choreographer.getInstance()
        val callback = Choreographer.FrameCallback { if (continuation.isActive) continuation.resume(Unit) }
        choreographer.postFrameCallback(callback)
        continuation.invokeOnCancellation { choreographer.removeFrameCallback(callback) }
    }
}

/** Reads the description only: unlike reading the clip, that does not show a paste notice. */
internal fun ClipboardManager.hasTextClip(): Boolean = primaryClipDescription?.let {
    it.hasMimeType(ClipDescription.MIMETYPE_TEXT_PLAIN) || it.hasMimeType(ClipDescription.MIMETYPE_TEXT_HTML)
} == true
