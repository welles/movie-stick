package dev.welles.moviestick.data.download

import dev.welles.moviestick.data.stick.ItemMetadata
import java.util.Locale

/** Folder and file names on the stick (spec 5): readable, and valid on FAT and exFAT. */
object StickNames {
    private val forbidden = Regex("[\\\\/:*?\"<>|\\p{Cntrl}]")
    private val spaces = Regex("\\s+")

    /** At most [MAX_BYTES] bytes in UTF-8, so ".<name>.mkv.<device id>.part" stays within the file systems' 255. */
    fun clean(name: String): String {
        // No dot at the start either: such names are hidden, and the stick's index takes them for part files.
        val cleaned = name.replace(forbidden, " ").replace(spaces, " ").trim('.', ' ')
        return cut(cleaned, MAX_BYTES).ifEmpty { "Titel" }
    }

    /** At most [bytes] bytes in UTF-8; cut after a dot or space, it would end in one again, which FAT drops. */
    private fun cut(text: String, bytes: Int): String {
        var cut = text
        while (cut.encodeToByteArray().size > bytes) cut = cut.dropLast(1)
        // No half of a character outside the BMP (an emoji) left at the end.
        if (cut.isNotEmpty() && cut.last().isHighSurrogate()) cut = cut.dropLast(1)
        return cut.trimEnd('.', ' ')
    }

    private const val MAX_BYTES = 150

    /** "Das Boot (1981)" */
    fun movieFolder(item: ItemMetadata): String = clean(if (item.year != null) "${item.name} (${item.year})" else item.name)

    fun seriesFolder(item: ItemMetadata): String = clean(item.seriesName ?: "Serie")

    fun seasonFolder(item: ItemMetadata): String = "Staffel %02d".format(Locale.ROOT, item.seasonNumber ?: 0)

    /** "S01E02 - Name" */
    fun episodeBase(item: ItemMetadata): String =
        clean("S%02dE%02d - %s".format(Locale.ROOT, item.seasonNumber ?: 0, item.episodeNumber ?: 0, item.name))

    /** Another title already uses the name: the id's start keeps them apart. */
    fun withId(name: String, id: String): String {
        val suffix = " [${clean(id).take(8)}]"
        // The name gives way, so the id always stays (else the result could be the other title's name again).
        return cut(clean(name), MAX_BYTES - suffix.encodeToByteArray().size) + suffix
    }
}
