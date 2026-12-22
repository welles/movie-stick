package dev.welles.moviestick.data.stick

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
    fun writeText(parent: StickNode, name: String, text: String): StickNode
    fun delete(node: StickNode): Boolean
}
