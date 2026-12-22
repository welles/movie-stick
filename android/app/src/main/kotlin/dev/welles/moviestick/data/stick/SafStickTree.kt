package dev.welles.moviestick.data.stick

import android.content.ContentResolver
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream

/** The stick through Android's Storage Access Framework: one query per folder, with names, types, sizes and dates
 *  (much faster than DocumentFile, which asks per file). */
class SafStickNode(
    private val resolver: ContentResolver,
    private val treeUri: Uri,
    val documentId: String,
    override val name: String,
    val mimeType: String,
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
        // FAT and exFAT ignore case: a folder differing only in case is this one.
        parent.children().firstOrNull { it.isDirectory && it.name.equals(name, ignoreCase = true) }?.let { return it }
        val created = DocumentsContract.createDocument(resolver, (parent as SafStickNode).documentUri, Document.MIME_TYPE_DIR, name)
            ?: error("Cannot create $name")
        requireName(created, name)
        return node(created, name, Document.MIME_TYPE_DIR, 0)
    }

    override fun writeBytes(parent: StickNode, name: String, bytes: ByteArray, mimeType: String): StickNode {
        val existing = parent.child(name) as SafStickNode?
        val uri = existing?.documentUri
            ?: DocumentsContract.createDocument(resolver, (parent as SafStickNode).documentUri, mimeType, name)
            ?: error("Cannot create $name")
        if (existing == null) requireName(uri, name)
        try {
            openSynced(uri, "wt").use { it.write(bytes) }
        } catch (e: Exception) {
            // No empty file left behind (a full stick, pulled out while writing).
            if (existing == null) runCatching { DocumentsContract.deleteDocument(resolver, uri) }
            throw e
        }
        return node(uri, name, mimeType, bytes.size.toLong())
    }

    /** As a binary file: with a video type, providers may add ".mkv" to the part file's name. */
    override fun createFile(parent: StickNode, name: String): StickNode {
        val uri = DocumentsContract.createDocument(resolver, (parent as SafStickNode).documentUri, BINARY, name)
            ?: error("Cannot create $name")
        requireName(uri, name)
        return node(uri, name, BINARY, 0)
    }

    override fun openAppend(node: StickNode): OutputStream = openSynced((node as SafStickNode).documentUri, "wa")

    /** A stream that is on the stick when closed (fsync), not only in the page cache: a title counts as complete,
     *  and the server is told, right after its writes, and the stick may be pulled any moment then. */
    private fun openSynced(uri: Uri, mode: String): OutputStream {
        val descriptor = resolver.openFileDescriptor(uri, mode) ?: throw IOException("Cannot write $uri")
        return object : java.io.FileOutputStream(descriptor.fileDescriptor) {
            override fun close() {
                try {
                    flush()
                    // Not on the stick: a write failure, before the title counts as complete.
                    try {
                        fd.sync()
                    } catch (e: java.io.SyncFailedException) {
                        throw IOException("Writing to the stick failed", e)
                    }
                } finally {
                    try {
                        super.close()
                    } finally {
                        descriptor.close()
                    }
                }
            }
        }
    }

    override fun openRead(node: StickNode): InputStream =
        resolver.openInputStream((node as SafStickNode).documentUri) ?: throw IOException("Cannot read ${node.name}")

    override fun rename(node: StickNode, newName: String): StickNode {
        val renamed = DocumentsContract.renameDocument(resolver, (node as SafStickNode).documentUri, newName)
            ?: throw IOException("Cannot rename ${node.name}")
        val actual = displayName(renamed)
        if (actual != newName) {
            // Under another name it would be neither the part nor the video: back to the part, to be renamed again.
            runCatching { DocumentsContract.renameDocument(resolver, renamed, node.name) }
            throw IOException("${node.name} was renamed to $actual instead of $newName")
        }
        return node(renamed, newName, node.mimeType, node.length)
    }

    override fun delete(node: StickNode): Boolean =
        runCatching { DocumentsContract.deleteDocument(resolver, (node as SafStickNode).documentUri) }.getOrDefault(false)

    /** The provider may pick another name if [name] is taken in some way ("MovieStick (1)"): such a document would
     *  never be found again, so it is removed and the write fails. */
    private fun requireName(uri: Uri, name: String) {
        val actual = displayName(uri)
        if (actual != name) {
            runCatching { DocumentsContract.deleteDocument(resolver, uri) }
            error("$name was created as $actual")
        }
    }

    private fun displayName(uri: Uri): String? =
        resolver.query(uri, arrayOf(Document.COLUMN_DISPLAY_NAME), null, null, null)
            ?.use { if (it.moveToFirst()) it.getString(0) else null }

    private fun node(uri: Uri, name: String, mime: String, length: Long) =
        SafStickNode(resolver, treeUri, DocumentsContract.getDocumentId(uri), name, mime, length, System.currentTimeMillis())

    private companion object {
        const val BINARY = "application/octet-stream"
    }
}
