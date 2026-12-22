package dev.welles.moviestick.data.stick

import kotlinx.serialization.json.Json
import java.time.Instant
import java.util.UUID

/** The stick cannot be written (write-protected or full): it is there, but the app cannot set it up. */
class StickNotWritableException(cause: Throwable) : Exception("The stick cannot be written", cause)

/** The stick's own file exists but cannot be read: never replaced, as other devices know the stick by its id. */
class StickUnreadableException(cause: Throwable) : Exception("stick.json cannot be read", cause)

/** Prepares a chosen folder as a stick (spec 5): MovieStick/ and stick.json with the stick's id, created only
 *  if missing. */
object StickSetup {
    data class Prepared(val root: StickNode, val stickId: String)

    private val json = Json { ignoreUnknownKeys = true }

    fun prepare(top: StickNode, writer: StickWriter): Prepared {
        // FAT and exFAT ignore case: "moviestick" is the same folder there, and a new one would get another name.
        val existing = top.children().firstOrNull { it.name.equals(StickIndexer.ROOT, ignoreCase = true) }
        if (existing != null && !existing.isDirectory) throw StickNotWritableException(IllegalStateException("${existing.name} is a file"))
        val root = existing ?: create { writer.createDirectory(top, StickIndexer.ROOT) }
        // An empty file (a first write that failed) holds no id anybody knows: it counts as missing.
        val file = root.child(StickIndexer.STICK_FILE)?.takeIf { it.length > 0 || it.readText().isNotBlank() }
        if (file != null) {
            val id = try {
                json.decodeFromString<StickInfo>(file.readText()).stickId
            } catch (e: Exception) {
                throw StickUnreadableException(e)
            }
            return Prepared(root, id)
        }
        val info = StickInfo(stickId = UUID.randomUUID().toString(), createdAt = Instant.now().toString())
        create { writer.writeText(root, StickIndexer.STICK_FILE, json.encodeToString(StickInfo.serializer(), info)) }
        return Prepared(root, info.stickId)
    }

    private fun <T> create(block: () -> T): T = try {
        block()
    } catch (e: Exception) {
        throw StickNotWritableException(e)
    }
}
