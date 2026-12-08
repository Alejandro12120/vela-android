package io.github.alejandro12120.vela.transfers

import io.github.alejandro12120.vela.servers.validRemoteName
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.CancellationException

/** Provider-independent copier, also used by JVM tests. Modified times are milliseconds. */
data class SourceDocument<T>(val id: T, val name: String, val directory: Boolean, val modified: Long?)

interface TreeSource<T> {
    fun document(id: T): SourceDocument<T>
    fun children(document: SourceDocument<T>): List<SourceDocument<T>>
    fun input(document: SourceDocument<T>): InputStream
}

class StagingLimitException : IOException("Not enough staging space")

data class UploadStaging(val sources: List<File>, val skipped: List<String>, val bytes: Long)

/** Each selected root has its own container so duplicate filenames reach remote conflict handling. */
fun <T> stageUpload(
    selected: List<T>,
    staging: File,
    source: TreeSource<T>,
    limit: Long,
    cancelled: () -> Boolean,
    fileMetadata: (File, Long?) -> Unit,
    progress: (Long, String) -> Unit,
): UploadStaging {
    var bytes = 0L
    var entries = 0
    val skipped = mutableListOf<String>()
    val roots = mutableListOf<File>()
    fun checkCancelled() {
        if (cancelled()) throw CancellationException("Upload cancelled")
    }
    fun copy(document: SourceDocument<T>, parent: File, depth: Int): File? {
        checkCancelled()
        entries++
        if (depth > 128 || entries > 250_000) throw IOException("Source tree is too large")
        if (!validRemoteName(document.name)) {
            skipped.add(document.name)
            return null
        }
        val target = File(parent, document.name)
        // A provider with repeated sibling display names must never overwrite staged data.
        if (target.exists()) {
            skipped.add(document.name)
            return null
        }
        progress(bytes, document.name)
        if (document.directory) {
            check(target.mkdir()) { "Cannot create staged folder" }
            for (child in source.children(document)) copy(child, target, depth + 1)
        } else {
            check(target.createNewFile()) { "Cannot create staged file" }
            source.input(document).buffered().use { input ->
                target.outputStream().buffered().use { output ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        checkCancelled()
                        val count = input.read(buffer)
                        if (count < 0) break
                        checkCancelled()
                        if (count.toLong() > limit - bytes) throw StagingLimitException()
                        output.write(buffer, 0, count)
                        bytes += count
                        progress(bytes, document.name)
                    }
                }
            }
            fileMetadata(target, document.modified)
        }
        checkCancelled()
        return target
    }
    for ((index, id) in selected.withIndex()) {
        checkCancelled()
        val parent = File(staging, index.toString().padStart(10, '0'))
        check(parent.mkdir()) { "Cannot create staged selection" }
        copy(source.document(id), parent, 0)?.let(roots::add)
    }
    return UploadStaging(roots, skipped, bytes)
}
