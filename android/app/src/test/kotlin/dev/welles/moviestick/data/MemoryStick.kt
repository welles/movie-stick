package dev.welles.moviestick.data

import dev.welles.moviestick.data.stick.StickNode
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream

/** A stick in memory for tests: folders hold children, files hold bytes. */
class MemoryNode(
    override var name: String,
    text: String? = null,
    private val fixedLength: Long? = null,
    override val lastModified: Long = 0,
    private val parentUri: String = "mem:",
    private val folder: Boolean = text == null,
) : StickNode {
    var data: ByteArray = text?.encodeToByteArray() ?: ByteArray(0)
    private val kids = mutableListOf<MemoryNode>()
    override val uri: String get() = "$parentUri/$name"
    override val isDirectory: Boolean get() = folder
    override val length: Long get() = fixedLength ?: data.size.toLong()
    override fun children(): List<StickNode> = kids.toList()
    override fun readText(): String = if (folder) error("$name is a folder") else data.decodeToString()

    fun dir(name: String, block: MemoryNode.() -> Unit = {}): MemoryNode =
        MemoryNode(name, parentUri = uri).also { kids += it; it.block() }

    fun file(name: String, text: String = "", length: Long? = null, lastModified: Long = 0): MemoryNode {
        kids.removeAll { it.name == name }
        return MemoryNode(name, text, length, lastModified, uri, folder = false).also { kids += it }
    }

    fun remove(node: MemoryNode) = kids.remove(node)

    /** The node at a path like "Filme/Das Boot (1981)/item.json", or null. */
    fun at(path: String): MemoryNode? = path.split('/').fold(this as MemoryNode?) { node, part ->
        node?.kids?.firstOrNull { it.name == part }
    }

    fun parentOf(node: MemoryNode): MemoryNode? =
        if (node in kids) this else kids.firstNotNullOfOrNull { it.parentOf(node) }
}

/** Writes into a [MemoryNode] tree; [failing] makes every write throw (write-protected stick). */
class MemoryWriter(private val failing: Boolean = false, private val root: MemoryNode? = null) : dev.welles.moviestick.data.stick.StickWriter {
    override fun createDirectory(parent: StickNode, name: String): StickNode {
        if (failing) throw java.io.IOException("read-only")
        parent.children().firstOrNull { it.isDirectory && it.name.equals(name, ignoreCase = true) }?.let { return it }
        return (parent as MemoryNode).dir(name)
    }

    override fun writeBytes(parent: StickNode, name: String, bytes: ByteArray, mimeType: String): StickNode {
        if (failing) throw java.io.IOException("read-only")
        return (parent as MemoryNode).file(name).also { it.data = bytes }
    }

    override fun createFile(parent: StickNode, name: String): StickNode = writeBytes(parent, name, ByteArray(0), "")

    override fun openAppend(node: StickNode): OutputStream {
        if (failing) throw java.io.IOException("read-only")
        val target = node as MemoryNode
        return object : ByteArrayOutputStream() {
            override fun flush() {
                target.data += toByteArray()
                reset()
            }
            override fun close() = flush()
        }
    }

    override fun openRead(node: StickNode): InputStream = ByteArrayInputStream((node as MemoryNode).data)

    override fun rename(node: StickNode, newName: String): StickNode {
        val target = node as MemoryNode
        val parent = root?.parentOf(target) ?: error("rename needs the root")
        parent.children().firstOrNull { it.name == newName }?.let { parent.remove(it as MemoryNode) }
        target.name = newName
        return target
    }

    override fun delete(node: StickNode): Boolean = root?.parentOf(node as MemoryNode)?.remove(node) ?: false
}
