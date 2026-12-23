package dev.welles.moviestick.data.stick

import kotlinx.serialization.json.Json

/** Reads the stick's folders (spec 5): only the json files and the names of the others, so it is fast even with
 *  hundreds of titles. Unreadable json is skipped, never fatal: a broken file must not hide the rest of the stick. */
object StickIndexer {
    const val ROOT = "MovieStick"
    const val MOVIES = "Filme"
    const val SERIES = "Serien"
    const val COLLECTIONS = "Sammlungen"
    const val STICK_FILE = "stick.json"

    private val json = Json { ignoreUnknownKeys = true }
    private val videoExtensions = setOf("mkv", "mp4")

    fun index(root: StickNode, stickId: String): StickContent {
        val titles = mutableListOf<StickTitle>()
        val incomplete = mutableListOf<IncompleteFile>()
        val series = mutableListOf<StickSeries>()
        val collections = mutableListOf<StickCollection>()

        root.child(MOVIES)?.children()?.filter { it.isDirectory }?.forEach { folder ->
            val files = folder.children()
            val poster = files.firstOrNull { it.name == "poster.jpg" }
            val metadata = files.firstOrNull { it.name == "item.json" }
            val video = files.firstOrNull { it.extension in videoExtensions && !it.name.startsWith(".") }
            incomplete += partsIn(files)
            val item = metadata?.let { read<StickItem>(it) }
            when {
                item != null && video != null -> titles += StickTitle(item, video.uri, poster?.uri, metadata.uri, video.length)
                video != null -> incomplete += IncompleteFile(video.uri, video.name, null, video.lastModified)
            }
        }

        root.child(SERIES)?.children()?.filter { it.isDirectory }?.forEach { seriesFolder ->
            val seriesFiles = seriesFolder.children()
            val info = seriesFiles.firstOrNull { it.name == "series.json" }?.let { read<SeriesInfo>(it) }
            val seasonPosters = mutableMapOf<Int, String>()
            var seriesId = info?.jellyfinId
            seriesFiles.filter { it.isDirectory }.forEach { season ->
                val files = season.children()
                incomplete += partsIn(files)
                val byBase = files.groupBy { it.name.substringBeforeLast('.') }
                val parsed = mutableSetOf<String>()
                files.filter { it.extension == "json" }.forEach { metadata ->
                    val item = read<StickItem>(metadata) ?: return@forEach
                    parsed += metadata.name.substringBeforeLast('.')
                    val video = byBase[metadata.name.substringBeforeLast('.')]?.firstOrNull { it.extension in videoExtensions }
                    if (video != null) {
                        val still = byBase[metadata.name.substringBeforeLast('.')]?.firstOrNull { it.extension == "jpg" }
                        titles += StickTitle(item, video.uri, still?.uri, metadata.uri, video.length)
                        seriesId = seriesId ?: item.item.seriesId
                        item.item.seasonNumber?.let { number ->
                            files.firstOrNull { it.name == "poster.jpg" }?.let { seasonPosters[number] = it.uri }
                        }
                    }
                }
                // Videos without a readable json, like movies.
                files.filter { it.extension in videoExtensions && !it.name.startsWith(".") }
                    .filter { video -> video.name.substringBeforeLast('.') !in parsed }
                    .forEach { incomplete += IncompleteFile(it.uri, it.name, null, it.lastModified) }
            }
            val id = seriesId ?: return@forEach
            series += StickSeries(
                info ?: SeriesInfo(id, titles.firstOrNull { it.item.item.seriesId == id }?.item?.item?.seriesName ?: seriesFolder.name),
                seriesFiles.firstOrNull { it.name == "poster.jpg" }?.uri,
                seasonPosters,
            )
        }

        root.child(COLLECTIONS)?.children()?.filter { it.isDirectory }?.forEach { folder ->
            val files = folder.children()
            val info = files.firstOrNull { it.name == "collection.json" }?.let { read<CollectionInfo>(it) } ?: return@forEach
            collections += StickCollection(info, files.firstOrNull { it.name == "poster.jpg" }?.uri)
        }

        // Series only with episodes, collections only with at least one of their movies on the stick.
        val ids = titles.map { it.id }.toSet()
        val seriesWithEpisodes = titles.mapNotNull { it.item.item.seriesId }.toSet()
        return StickContent(
            stickId = stickId,
            titles = titles.distinctBy { it.id },
            // One entry per id, also if two folders hold the same series or collection (renamed in Jellyfin, another
            // device loaded into the new name): the lists are keyed by id.
            series = series.filter { it.info.jellyfinId in seriesWithEpisodes }
                .groupBy { it.info.jellyfinId }
                .map { (_, same) -> same.first().copy(posterUri = same.firstNotNullOfOrNull { it.posterUri }, seasonPosters = same.fold(emptyMap()) { all, s -> s.seasonPosters + all }) }
                .sortedBy { it.info.name.lowercase() },
            collections = collections.filter { c -> c.info.movieIds.any { it in ids } }
                .distinctBy { it.info.jellyfinId }
                .map { it.copy(info = it.info.copy(movieIds = it.info.movieIds.distinct())) }
                .sortedBy { it.info.name.lowercase() },
            incomplete = incomplete,
        )
    }

    /** Unfinished downloads: ".<name>.<device id>.part". */
    private fun partsIn(files: List<StickNode>): List<IncompleteFile> = files
        .filter { it.name.endsWith(".part") }
        .map { IncompleteFile(it.uri, it.name, ownerOf(it.name), it.lastModified) }

    /** The device id in ".<name>.<device id>.part", or null for other names. */
    fun ownerOf(partName: String): String? {
        val parts = partName.removeSuffix(".part").split('.')
        return parts.lastOrNull()?.takeIf { parts.size >= 3 && it.length == 36 && it.count { c -> c == '-' } == 4 }
    }

    fun partName(fileName: String, deviceId: String) = ".$fileName.$deviceId.part"

    /** A broken JSON file only drops its title; an I/O error (stick pulled out) aborts the scan instead of making
     *  the stick look emptier than it is. */
    private inline fun <reified T> read(node: StickNode): T? {
        val text = node.readText()
        return try {
            json.decodeFromString<T>(text)
        } catch (e: kotlinx.serialization.SerializationException) {
            null
        } catch (e: IllegalArgumentException) {
            null
        }
    }

    private val StickNode.extension: String get() = name.substringAfterLast('.', "").lowercase()
}
