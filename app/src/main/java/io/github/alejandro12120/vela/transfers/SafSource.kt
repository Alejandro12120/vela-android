package io.github.alejandro12120.vela.transfers

import android.content.ContentResolver
import android.database.Cursor
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import android.system.Os
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.CancellationException

class SafSource(
    private val resolver: ContentResolver,
    private val cancelled: () -> Boolean,
) : TreeSource<Uri> {
    override fun document(id: Uri): SourceDocument<Uri> {
        val uri = if (DocumentsContract.isTreeUri(id)) {
            DocumentsContract.buildDocumentUriUsingTree(id, DocumentsContract.getTreeDocumentId(id))
        } else id
        return resolver.query(uri, null, null, null, null)?.use { cursor ->
            if (!cursor.moveToFirst()) throw IOException("Missing source document")
            read(cursor, uri)
        } ?: throw IOException("Cannot inspect source document")
    }

    override fun children(document: SourceDocument<Uri>): List<SourceDocument<Uri>> {
        val children = DocumentsContract.buildChildDocumentsUriUsingTree(
            document.id, DocumentsContract.getDocumentId(document.id),
        )
        return resolver.query(children, null, null, null, null)?.use { cursor ->
            buildList {
                while (cursor.moveToNext()) {
                    if (cancelled()) throw CancellationException("Upload cancelled")
                    if (size >= 250_000) throw IOException("Source tree is too large")
                    val id = cursor.getString(cursor.getColumnIndexOrThrow(Document.COLUMN_DOCUMENT_ID))
                    add(read(cursor, DocumentsContract.buildDocumentUriUsingTree(document.id, id)))
                }
            }
        } ?: throw IOException("Cannot list source folder")
    }

    override fun input(document: SourceDocument<Uri>): InputStream =
        resolver.openInputStream(document.id) ?: throw IOException("Cannot open source document")

    private fun read(cursor: Cursor, uri: Uri): SourceDocument<Uri> {
        val name = cursor.stringOrNull(Document.COLUMN_DISPLAY_NAME) ?: ""
        val directory = cursor.stringOrNull(Document.COLUMN_MIME_TYPE) == Document.MIME_TYPE_DIR
        val column = cursor.getColumnIndex(Document.COLUMN_LAST_MODIFIED)
        val modified = if (column < 0 || cursor.isNull(column)) null else cursor.getLong(column).takeIf { it >= 0 }
        return SourceDocument(uri, name, directory, modified)
    }
}

private fun Cursor.stringOrNull(name: String): String? {
    val index = getColumnIndex(name)
    return if (index < 0 || isNull(index)) null else getString(index)
}

/** Upstream uploads copy local file metadata; Android's private 0600 is not a remote default. */
fun uploadFileMetadata(file: File, modified: Long?) {
    Os.chmod(file.absolutePath, 0x1a4) // 0644
    if (modified != null && !file.setLastModified(modified)) throw IOException("Cannot preserve modified time")
}
