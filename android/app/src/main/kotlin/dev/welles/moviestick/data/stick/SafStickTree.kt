package dev.welles.moviestick.data.stick

import android.content.ContentResolver
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document

/** The stick through Android's Storage Access Framework: one query per folder, with names, types, sizes and dates
 *  (much faster than DocumentFile, which asks per file). */
class SafStickNode(
    private val resolver: ContentResolver,
    private val treeUri: Uri,
    val documentId: String,
    override val name: String,
    private val mimeType: String,
    override val length: Long,
    override val lastModified: Long,
) : StickNode {
    val documentUri: Uri = DocumentsContract.buildDocumentUriUsingTree(treeUri, documentId)
    override val uri: String get() = documentUri.toString()
    override val isDirectory: Boolean get() = mimeType == Document.MIME_TYPE_DIR

    override fun children(): List<StickNode> {
        if (!isDirectory) return emptyList()
        val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, documentId)
        val projection = arrayOf(
            Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME, Document.COLUMN_MIME_TYPE,
            Document.COLUMN_SIZE, Document.COLUMN_LAST_MODIFIED,
        )
        // A null cursor means the stick is gone (the provider returns null instead of throwing): an error, not an
        // empty folder, or a stick pulled out mid-scan would be indexed as partly empty.
        val cursor = resolver.query(childrenUri, projection, null, null, null) ?: throw java.io.IOException("$name is not reachable")
        return cursor.use { cursor ->
            buildList {
                while (cursor.moveToNext()) {
                    add(
                        SafStickNode(
                            resolver, treeUri,
                            documentId = cursor.getString(0),
                            name = cursor.getString(1) ?: "",
                            mimeType = cursor.getString(2) ?: "",
                            length = if (cursor.isNull(3)) 0 else cursor.getLong(3),
                            lastModified = if (cursor.isNull(4)) 0 else cursor.getLong(4),
                        ),
                    )
                }
            }
        }
    }

    override fun readText(): String =
        resolver.openInputStream(documentUri)?.use { it.readBytes().decodeToString() } ?: error("Cannot read $name")

    companion object {
        /** The folder the user chose; null if it is not reachable (stick pulled out, permission gone). */
        fun root(resolver: ContentResolver, treeUri: Uri): SafStickNode? = runCatching {
            val id = DocumentsContract.getTreeDocumentId(treeUri)
            val documentUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, id)
            resolver.query(
                documentUri,
                arrayOf(Document.COLUMN_DISPLAY_NAME, Document.COLUMN_MIME_TYPE, Document.COLUMN_LAST_MODIFIED),
                null, null, null,
            )?.use { cursor ->
                if (!cursor.moveToFirst()) null
                else SafStickNode(resolver, treeUri, id, cursor.getString(0) ?: "", cursor.getString(1) ?: "", 0, cursor.getLong(2))
            }
        }.getOrNull()
    }
}

class SafStickWriter(private val resolver: ContentResolver, private val treeUri: Uri) : StickWriter {
    override fun createDirectory(parent: StickNode, name: String): StickNode {
        parent.child(name)?.let { if (it.isDirectory) return it }
        val created = DocumentsContract.createDocument(resolver, (parent as SafStickNode).documentUri, Document.MIME_TYPE_DIR, name)
            ?: error("Cannot create $name")
        requireName(created, name)
        return node(created, name, Document.MIME_TYPE_DIR)
    }

    override fun writeText(parent: StickNode, name: String, text: String): StickNode {
        val existing = parent.child(name) as SafStickNode?
        val uri = existing?.documentUri
            ?: DocumentsContract.createDocument(resolver, (parent as SafStickNode).documentUri, "application/json", name)
            ?: error("Cannot create $name")
        if (existing == null) requireName(uri, name)
        try {
            resolver.openOutputStream(uri, "wt")?.use { it.write(text.encodeToByteArray()) } ?: error("Cannot write $name")
        } catch (e: Exception) {
            // No empty file left behind (a full stick, pulled out while writing).
            if (existing == null) runCatching { DocumentsContract.deleteDocument(resolver, uri) }
            throw e
        }
        return node(uri, name, "application/json")
    }

    override fun delete(node: StickNode): Boolean =
        runCatching { DocumentsContract.deleteDocument(resolver, (node as SafStickNode).documentUri) }.getOrDefault(false)

    /** The provider may pick another name if [name] is taken in some way ("MovieStick (1)"): such a document would
     *  never be found again, so it is removed and the write fails. */
    private fun requireName(uri: Uri, name: String) {
        val actual = resolver.query(uri, arrayOf(Document.COLUMN_DISPLAY_NAME), null, null, null)
            ?.use { if (it.moveToFirst()) it.getString(0) else null }
        if (actual != name) {
            runCatching { DocumentsContract.deleteDocument(resolver, uri) }
            error("$name was created as $actual")
        }
    }

    private fun node(uri: Uri, name: String, mime: String) =
        SafStickNode(resolver, treeUri, DocumentsContract.getDocumentId(uri), name, mime, 0, System.currentTimeMillis())
}
