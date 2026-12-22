package dev.welles.moviestick.data

import dev.welles.moviestick.data.stick.StickNode

/** A stick in memory for tests: folders are maps, files are text. */
class MemoryNode(
    override val name: String,
    private val text: String? = null,
    override val length: Long = text?.length?.toLong() ?: 0,
    override val lastModified: Long = 0,
    private val parentUri: String = "mem:",
) : StickNode {
    private val kids = mutableListOf<MemoryNode>()
    override val uri: String get() = "$parentUri/$name"
    override val isDirectory: Boolean get() = text == null
    override fun children(): List<StickNode> = kids
    override fun readText(): String = text ?: error("$name is a folder")

    fun dir(name: String, block: MemoryNode.() -> Unit = {}): MemoryNode =
        MemoryNode(name, parentUri = uri).also { kids += it; it.block() }

    fun file(name: String, text: String = "", length: Long = text.length.toLong(), lastModified: Long = 0) {
        kids += MemoryNode(name, text, length, lastModified, uri)
    }
}
