package io.github.alejandro12120.vela.transfers

import android.content.ContentResolver
import android.net.Uri
import android.provider.DocumentsContract
import android.webkit.MimeTypeMap
import java.io.IOException
import java.io.OutputStream

fun downloadMime(name: String): String = mimeForName(name) {
    MimeTypeMap.getSingleton().getMimeTypeFromExtension(it)
}

class SafDestination(private val resolver: ContentResolver) : TreeDestination<Uri> {
    override fun directory(parent: Uri, name: String): Uri =
        create(parent, DocumentsContract.Document.MIME_TYPE_DIR, name)

    override fun file(parent: Uri, name: String): Uri = create(parent, downloadMime(name), name)

    private fun create(parent: Uri, mime: String, name: String): Uri =
        DocumentsContract.createDocument(resolver, parent, mime, name)
            ?: throw IOException("The destination could not create an item")

    override fun output(document: Uri): OutputStream =
        resolver.openOutputStream(document, "wt") ?: throw IOException("Cannot open destination")

    fun delete(document: Uri): Boolean = try {
        DocumentsContract.deleteDocument(resolver, document)
    } catch (_: Exception) {
        false
    }

    fun treeRoot(tree: Uri): Uri = DocumentsContract.buildDocumentUriUsingTree(
        tree, DocumentsContract.getTreeDocumentId(tree),
    )
}
