package io.github.theaeltra.lacecode.workbench

import android.content.ContentResolver
import android.database.Cursor
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import android.provider.OpenableColumns
import java.io.ByteArrayInputStream
import java.io.IOException
import java.io.InputStream

/** Providers are other apps, and they throw whatever they like. */
internal inline fun <T> asking(action: () -> T): T =
    try {
        action()
    } catch (error: RuntimeException) {
        throw IOException(error)
    }

/** A file from the picker or the share sheet. Blocking. */
internal fun sharedFile(resolver: ContentResolver, uri: Uri): ImportItem {
    val name = try {
        asking {
            resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
                if (it.moveToFirst() && !it.isNull(0)) it.getString(0) else null
            }
        }
    } catch (_: IOException) {
        null
    }
    return SharedFile(resolver, uri, name ?: uri.lastPathSegment.orEmpty())
}

private class SharedFile(
    private val resolver: ContentResolver,
    private val uri: Uri,
    override val name: String,
) : ImportItem {
    override val isFolder = false

    override fun children() = emptyList<ImportItem>()

    override fun open(): InputStream {
        // A file URI could point to private files of Lace Code itself.
        if (uri.scheme != ContentResolver.SCHEME_CONTENT) throw IOException("not a content URI")
        return asking { resolver.openInputStream(uri) } ?: throw IOException("the provider gave no content")
    }
}

/** A folder from the picker. Blocking. */
internal fun pickedFolder(resolver: ContentResolver, tree: Uri): ImportItem {
    val folder = asking { DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree)) }
    return resolver.documents(folder) { PickedDocument(resolver, tree, it) }.firstOrNull()
        ?: throw IOException("the folder is gone")
}

private val Columns = arrayOf(Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME, Document.COLUMN_MIME_TYPE)

private fun <T> ContentResolver.documents(uri: Uri, read: (Cursor) -> T): List<T> = asking {
    query(uri, Columns, null, null, null)?.use { cursor ->
        buildList { while (cursor.moveToNext()) add(read(cursor)) }
    } ?: throw IOException("the provider gave no answer")
}

private class PickedDocument(
    private val resolver: ContentResolver,
    private val tree: Uri,
    cursor: Cursor,
) : ImportItem {
    private val id: String = cursor.getString(0)
    override val name: String = cursor.getString(1).orEmpty()
    override val isFolder = cursor.getString(2) == Document.MIME_TYPE_DIR

    override fun children(): List<ImportItem> {
        val uri = asking { DocumentsContract.buildChildDocumentsUriUsingTree(tree, id) }
        return resolver.documents(uri) { PickedDocument(resolver, tree, it) }
    }

    override fun open(): InputStream =
        asking { resolver.openInputStream(DocumentsContract.buildDocumentUriUsingTree(tree, id)) }
            ?: throw IOException("the provider gave no content")
}

/** Text that was shared without a file. */
internal class SharedText(private val text: String, title: String?) : ImportItem {
    override val name = "${title?.ifBlank { null } ?: "shared"}.txt"
    override val isFolder = false

    override fun children() = emptyList<ImportItem>()

    override fun open(): InputStream = ByteArrayInputStream(text.toByteArray())
}
