package dev.welles.moviestick.data.stick

import kotlinx.serialization.json.Json

/** Deletes titles from the stick (spec 3.4), found by the uris of the index: no json has to be read for them.
 *  The video goes first: a json left without its video (stick pulled out meanwhile) is ignored by the index, a
 *  video left without its json would stay as an unknown file. Folders go once nothing but their posters and info
 *  files is left; one with anything else (another device's part file) stays. */
object StickEraser {
    private val json = Json { ignoreUnknownKeys = true }

    /** Returns the ids deleted. [remaining]: ids of the other titles on the stick, for the collections. */
    fun delete(
        root: StickNode,
        writer: StickWriter,
        titles: List<StickTitle>,
        remaining: Set<String>,
        /** Filled as titles go, so the ids already deleted survive an error part-way (stick pulled out). */
        deleted: MutableSet<String> = mutableSetOf(),
        /** Remove movie, season and series folders holding nothing but posters and info files, also ones left by an
         *  earlier deletion. Off while a download run is busy: it may be about to write into one of them (its folder
         *  exists, its part file not yet); empty folders are harmless (the index skips them). */
        tidy: Boolean = true,
    ): Set<String> {
        if (titles.isEmpty()) return deleted
        val videos = titles.associateBy { it.videoUri }
        val metadata = titles.associateBy { it.metadataUri }

        fun eraseIn(folder: StickNode): Boolean {
            val files = folder.children()
            val targets = files.filter { it.uri in videos || it.uri in metadata }
            if (targets.isEmpty()) return false
            for (video in targets.filter { it.uri in videos }) {
                val title = videos.getValue(video.uri)
                if (!writer.delete(video)) continue
                deleted += title.id
                files.firstOrNull { it.uri == title.metadataUri }?.let { writer.delete(it) }
                // An episode's still has its video's name (also when the saved index does not know it yet).
                if (title.isEpisode && title.item.item.seriesId != null) files.firstOrNull { it.name == video.name.substringBeforeLast('.') + ".jpg" }?.let { writer.delete(it) }
            }
            return true
        }

        root.child(StickIndexer.MOVIES)?.children()?.filter { it.isDirectory }?.forEach { folder ->
            eraseIn(folder)
            // Every folder left with nothing in it, also from an earlier deletion during a transfer.
            if (tidy) removeIfOnly(folder, writer, setOf(POSTER))
        }
        root.child(StickIndexer.SERIES)?.children()?.filter { it.isDirectory }?.forEach { series ->
            series.children().filter { it.isDirectory }.forEach { season ->
                eraseIn(season)
                if (tidy) removeIfOnly(season, writer, setOf(POSTER), stills = true)
            }
            if (tidy) removeIfOnly(series, writer, setOf(POSTER, SERIES_FILE))
        }
        // Collections without any of their movies left: their folder would only hold the info.
        if (deleted.isNotEmpty() && tidy) {
            // Titles that could not be deleted are still there too.
            val stillThere = remaining + titles.map { it.id }.filter { it !in deleted }
            root.child(StickIndexer.COLLECTIONS)?.children()?.filter { it.isDirectory }?.forEach { folder ->
                val info = folder.child(COLLECTION_FILE)?.let { runCatching { json.decodeFromString<CollectionInfo>(it.readText()) }.getOrNull() }
                    ?: return@forEach
                if (info.movieIds.any { it in deleted } && info.movieIds.none { it in stillThere }) {
                    removeIfOnly(folder, writer, setOf(POSTER, COLLECTION_FILE))
                }
            }
        }
        return deleted
    }

    /** How many of [ids] are off the stick after a deletion: from the stick read again ([onStick], its ids), which
     *  also counts titles whose files were already gone; without a fresh read, the [found] titles minus those
     *  [deleted] ones that were not. */
    fun offStick(ids: Set<String>, onStick: Set<String>?, found: Int, deleted: Int): Int =
        if (onStick != null) ids.count { it !in onStick } else ids.size - (found - deleted)

    /** Deletes [folder] if it holds nothing but files named in [disposable] (those go first). */
    private fun removeIfOnly(folder: StickNode, writer: StickWriter, disposable: Set<String>, stills: Boolean = false) {
        val left = folder.children()
        if (left.any { it.isDirectory || !(it.name in disposable || orphan(it, left, stills)) }) return
        left.forEach { writer.delete(it) }
        if (folder.children().isEmpty()) writer.delete(folder)
    }

    /** A title's json without its video (the stick went away between the deletes): the index ignores it. With
     *  [stills] (season folders) also an episode's still; other pictures someone put there stay. */
    private fun orphan(node: StickNode, folder: List<StickNode>, stills: Boolean): Boolean {
        val still = stills && node.name.endsWith(".jpg") && EPISODE.containsMatchIn(node.name)
        if (!node.name.endsWith(".json") && !still) return false
        val videos = folder.filter { (it.name.endsWith(".mkv") || it.name.endsWith(".mp4")) && !it.name.startsWith(".") }
        return if (node.name == "item.json") videos.isEmpty()
        else videos.none { it.name.substringBeforeLast('.') == node.name.substringBeforeLast('.') }
    }

    private const val POSTER = "poster.jpg"
    private val EPISODE = Regex("""^S\d+E\d+""")
    private const val SERIES_FILE = "series.json"
    private const val COLLECTION_FILE = "collection.json"
}
