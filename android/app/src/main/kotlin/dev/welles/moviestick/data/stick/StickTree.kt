package dev.welles.moviestick.data.stick

import java.io.InputStream
import java.io.OutputStream

/** A file or folder on the stick; the app reads the stick only through this, so the index can be tested without
 *  Android's Storage Access Framework. */
interface StickNode {
    val name: String
    val uri: String
    val isDirectory: Boolean
    val length: Long
    val lastModified: Long
    fun children(): List<StickNode>
    fun readText(): String
    fun child(name: String): StickNode? = children().firstOrNull { it.name == name }
}

/** Writing on the stick (create folders and files, delete). */
interface StickWriter {
    fun createDirectory(parent: StickNode, name: String): StickNode
    /** Creates or replaces a small file in one go. */
    fun writeBytes(parent: StickNode, name: String, bytes: ByteArray, mimeType: String): StickNode
    fun writeText(parent: StickNode, name: String, text: String): StickNode =
        writeBytes(parent, name, text.encodeToByteArray(), "application/json")
    /** An empty file to fill with [openAppend]. */
    fun createFile(parent: StickNode, name: String): StickNode
    fun openAppend(node: StickNode): OutputStream
    fun openRead(node: StickNode): InputStream
    /** The node under its new name. */
    fun rename(node: StickNode, newName: String): StickNode
    fun delete(node: StickNode): Boolean
}
