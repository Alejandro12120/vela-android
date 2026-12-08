package io.github.alejandro12120.vela.transfers

import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.nio.file.Files
import java.util.Locale
import java.util.concurrent.CancellationException

const val FALLBACK_MIME = "application/octet-stream"
private const val SPACE_RESERVE = 256L * 1024 * 1024

/** Keep the larger of 10% and 256 MiB free, with overflow-safe integer math. */
fun stagingLimit(available: Long): Long {
    val bytes = available.coerceAtLeast(0)
    val tenth = bytes / 10 + if (bytes % 10 == 0L) 0 else 1
    return (bytes - maxOf(tenth, SPACE_RESERVE)).coerceAtLeast(0)
}

fun downloadName(name: String): String =
    name.takeIf { it.isNotEmpty() && it != "." && it != ".." && '/' !in it && '\u0000' !in it }
        ?: "download"

fun mimeForName(name: String, lookup: (String) -> String?): String {
    val extension = name.substringAfterLast('.', "").lowercase(Locale.ROOT)
    return extension.takeIf { it.isNotEmpty() && name.lastIndexOf('.') > 0 }
        ?.let(lookup) ?: FALLBACK_MIME
}

enum class TransferPhase { QUEUED, PREPARING, PLANNING, COPYING, DOWNLOADING, UPLOADING, WAITING, SAVING, CANCELLING }

fun transferFraction(bytes: Long, total: Long?): Float? =
    total?.takeIf { it >= 0 }?.let {
        if (it == 0L) 1f else (bytes.toDouble() / it).coerceIn(0.0, 1.0).toFloat()
    }

fun formatBytes(bytes: Long): String {
    val value = bytes.coerceAtLeast(0)
    return when {
        value < 1024 -> "$value B"
        value < 1024 * 1024 -> String.format(Locale.ROOT, "%.1f KiB", value / 1024.0)
        value < 1024L * 1024 * 1024 -> String.format(Locale.ROOT, "%.1f MiB", value / (1024.0 * 1024))
        else -> String.format(Locale.ROOT, "%.1f GiB", value / (1024.0 * 1024 * 1024))
    }
}

/** A tiny destination interface shared by the real SAF writer and plain-file JVM tests. */
interface TreeDestination<T> {
    fun directory(parent: T, name: String): T
    fun file(parent: T, name: String): T
    fun output(document: T): OutputStream
}

/** Root is already created. Copies empty directories too; never follows staged symlinks. */
fun <T> copyStagedTree(
    source: File,
    destination: T,
    sink: TreeDestination<T>,
    cancelled: () -> Boolean,
    progress: (Long) -> Unit,
) {
    var bytes = 0L
    fun checkCancelled() {
        if (cancelled()) throw CancellationException("Download cancelled")
    }
    fun copy(file: File, document: T) {
        checkCancelled()
        if (Files.isSymbolicLink(file.toPath())) throw IOException("Unexpected staged link")
        if (file.isDirectory) {
            val children = file.listFiles()?.sortedBy { it.name } ?: throw IOException("Cannot read staging")
            for (child in children) {
                checkCancelled()
                if (Files.isSymbolicLink(child.toPath())) throw IOException("Unexpected staged link")
                val target = if (child.isDirectory) sink.directory(document, child.name)
                    else sink.file(document, child.name)
                copy(child, target)
            }
        } else {
            if (!file.isFile) throw IOException("Missing staged file")
            file.inputStream().buffered().use { input ->
                sink.output(document).buffered().use { output ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        checkCancelled()
                        val count = input.read(buffer)
                        if (count < 0) break
                        checkCancelled()
                        output.write(buffer, 0, count)
                        bytes += count
                        progress(bytes)
                    }
                }
            }
        }
        checkCancelled()
    }
    copy(source, destination)
}
