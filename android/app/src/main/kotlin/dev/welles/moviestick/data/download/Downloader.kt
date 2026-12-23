package dev.welles.moviestick.data.download

import dev.welles.moviestick.data.api.ApiException
import dev.welles.moviestick.data.api.JobInfo
import dev.welles.moviestick.data.stick.CollectionInfo
import dev.welles.moviestick.data.stick.SeriesInfo
import dev.welles.moviestick.data.stick.StickIndexer
import dev.welles.moviestick.data.stick.StickItem
import dev.welles.moviestick.data.stick.StickNode
import dev.welles.moviestick.data.stick.StickWriter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import java.security.MessageDigest

/** The file arrived, but not as the server made it (size or checksum): it is deleted and loaded again. */
class DownloadCorruptException(message: String) : Exception(message)

/** The rest of the file does not fit on the stick; the part already there stays for later. */
class StickFullException : Exception("Not enough space on the stick")

/** The video's name is taken by another title's video (without json): it is not replaced. */
class ForeignVideoException(name: String) : java.io.IOException("$name belongs to another title")

/** The job was cancelled during the transfer; its part file is deleted. */
class DownloadCancelledException : Exception("Cancelled")

/** Loads one finished file onto the stick (spec 5): first as ".<name>.<device id>.part", resumed with Range after an
 *  interruption, checked against size and SHA-256, renamed, then its json (only a title with its json counts as
 *  complete), then posters, series.json and the collections, which are optional.
 *
 *  Errors: [ApiException] for the server or network, [DownloadCorruptException] for a broken file, anything else
 *  for the stick (full, pulled out). */
class Downloader(private val api: DownloadApi, private val deviceId: String) {
    private val json = Json { ignoreUnknownKeys = true; prettyPrint = true; encodeDefaults = true }

    /** Where a title goes: its folder, the video's name, the json's name and, for an episode, its series' folder. */
    private class Place(
        val folder: StickNode,
        val videoName: String,
        val metadataName: String,
        val series: StickNode? = null,
        /** The name with the id, as the plain one is taken. */
        val withId: Boolean = false,
    )

    /** [onProgress] gets the bytes on the stick and the file's size. Returns once the title is on the stick and the
     *  server knows it. */
    suspend fun download(
        job: JobInfo,
        root: StickNode,
        writer: StickWriter,
        onProgress: (Long, Long) -> Unit = { _, _ -> },
        /** Free bytes on the stick, null if unknown. */
        freeBytes: () -> Long? = { null },
        isCancelled: () -> Boolean = { false },
        /** The title is complete on the stick (its json written), called before the server is told. */
        onStored: () -> Unit = {},
        /** Called before anything of the title is written to the stick. */
        onWriting: () -> Unit = {},
    ) =
        withContext(Dispatchers.IO) {
            val variantId = job.variantId ?: throw ApiException("not_ready", "Die Datei ist noch nicht fertig.")
            val item = api.variantItem(variantId)
            if (item.sizeBytes <= 0 || item.sha256.isBlank()) throw ApiException("not_ready", "Die Datei ist noch nicht fertig.")
            var place = placeFor(item, root, writer, withId = false)
            var video: StickNode?
            while (true) {
                val metadata = place.folder.child(place.metadataName)
                val existing = metadata?.let { readItem(it) }
                video = place.folder.child(place.videoName)
                val same = existing?.item?.jellyfinId == item.item.jellyfinId
                if (same && existing.sha256.equals(item.sha256, ignoreCase = true) && video != null && video.length == item.sizeBytes) {
                    // Already there (loaded by another device, or the confirmation got lost); posters missed by an
                    // interruption come now.
                    decorate(item, place, root, writer)
                    onStored()
                    api.downloaded(job.id)
                    return@withContext
                }
                if ((metadata == null || same) && video != null && video.length == item.sizeBytes &&
                    sha256(writer, video).equals(item.sha256, ignoreCase = true)
                ) {
                    // Checked and renamed, but stopped before its (new) json: taken as it is instead of loaded again.
                    finish(job, item, place, root, writer, onStored, onWriting)
                    return@withContext
                }
                // A video without json that is not this file: maybe another device's, just before its json. Never
                // deleted: this title goes under the name with its id.
                if (metadata == null && video != null && !place.withId) {
                    place = placeFor(item, root, writer, withId = true)
                    continue
                }
                // Only an older version of this very title (its json says so) is replaced, never another's video.
                if (video != null && !same) throw ForeignVideoException(place.videoName)
                break
            }

            val part = try {
                transfer(variantId, item, place, writer, onProgress, freeBytes, isCancelled, onWriting)
            } catch (e: StickFullException) {
                // No empty folders left of a title that did not fit.
                removeIfEmpty(place.folder, writer)
                place.series?.let { removeIfEmpty(it, writer) }
                throw e
            }
            // Cancelled while it was checked: it does not go on the stick.
            if (isCancelled()) {
                writer.delete(part)
                throw DownloadCancelledException()
            }
            video?.let { writer.delete(it) }
            writer.rename(part, place.videoName)
            finish(job, item, place, root, writer, onStored, onWriting)
        }

    private fun removeIfEmpty(folder: StickNode, writer: StickWriter) {
        if (folder.children().isEmpty()) writer.delete(folder)
    }

    private suspend fun finish(
        job: JobInfo, item: StickItem, place: Place, root: StickNode, writer: StickWriter, onStored: () -> Unit, onWriting: () -> Unit,
    ) {
        onWriting()
        writer.writeText(place.folder, place.metadataName, json.encodeToString(StickItem.serializer(), item))
        onStored()
        decorate(item, place, root, writer)
        api.downloaded(job.id)
    }

    /** Deletes this device's part file of [item], if there is one (its job was cancelled), under the plain name
     *  and the one with the id. Creates no folders. */
    fun discard(item: StickItem, root: StickNode, writer: StickWriter) {
        val meta = item.item
        val places: List<Pair<StickNode, String>> = if (meta.type == "episode" && meta.seriesId != null) {
            val parent = root.child(StickIndexer.SERIES) ?: return
            val series = parent.child(folderName(parent, StickNames.seriesFolder(meta), meta.seriesId, ::seriesIdOf)) ?: return
            val season = series.child(StickNames.seasonFolder(meta)) ?: return
            listOf(episodeBase(season, meta), StickNames.withId(StickNames.episodeBase(meta), meta.jellyfinId)).map { season to "$it.mkv" }
        } else {
            val parent = root.child(StickIndexer.MOVIES) ?: return
            val name = StickNames.movieFolder(meta)
            listOf(folderName(parent, name, meta.jellyfinId, ::movieIdOf), StickNames.withId(name, meta.jellyfinId))
                .mapNotNull { parent.child(it) }.map { it to "${it.name}.mkv" }
        }
        for ((folder, videoName) in places.distinct()) folder.child(StickIndexer.partName(videoName, deviceId))?.let { writer.delete(it) }
    }

    private suspend fun sha256(writer: StickWriter, node: StickNode): String {
        val digest = MessageDigest.getInstance("SHA-256")
        hashInto(writer, node, digest) { false }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    /** Reads [node] into [digest]; its length. Minutes for a big file on a slow stick: a stop of the worker or a
     *  cancel ([isCancelled], then [DownloadCancelledException]) ends it. */
    private suspend fun hashInto(writer: StickWriter, node: StickNode, digest: MessageDigest, isCancelled: () -> Boolean): Long =
        writer.openRead(node).use { input ->
            val buffer = ByteArray(BUFFER)
            var total = 0L
            var reads = 0
            while (true) {
                if (++reads % 16 == 0) {
                    kotlin.coroutines.coroutineContext.ensureActive()
                    if (isCancelled()) throw DownloadCancelledException()
                }
                val n = input.read(buffer)
                if (n < 0) break
                digest.update(buffer, 0, n)
                total += n
            }
            total
        }

    /** Downloads into the part file (resuming it) and checks it; the complete, checked part file. */
    private suspend fun transfer(
        variantId: String,
        item: StickItem,
        place: Place,
        writer: StickWriter,
        onProgress: (Long, Long) -> Unit,
        freeBytes: () -> Long?,
        isCancelled: () -> Boolean,
        onWriting: () -> Unit,
    ): StickNode {
        val partName = StickIndexer.partName(place.videoName, deviceId)
        var part = place.folder.child(partName)
        // Only the rest has to fit: what is in the part file already uses its space. Checked before the part is
        // read back, which takes long for a big file; with nothing missing no space is needed.
        val missing = item.sizeBytes - (part?.length?.takeIf { it <= item.sizeBytes } ?: 0)
        val free = freeBytes()
        if (missing > 0 && free != null && free < missing + SPACE_MARGIN) throw StickFullException()
        onWriting()
        val digest = MessageDigest.getInstance("SHA-256")
        var offset = 0L
        if (part != null) {
            // Its bytes are hashed again: they are what is on the stick, whatever happened before.
            offset = try {
                hashInto(writer, part, digest, isCancelled)
            } catch (e: DownloadCancelledException) {
                writer.delete(part)
                throw e
            }
            if (offset > item.sizeBytes) {
                writer.delete(part)
                part = null
                offset = 0
                digest.reset()
            }
        }
        if (part == null) part = writer.createFile(place.folder, partName)
        onProgress(offset, item.sizeBytes)

        if (offset < item.sizeBytes) {
            val target = part
            var cancelled = false
            api.variantFile(variantId, offset) { partial, reader ->
                if (offset > 0 && !partial) {
                    // The server sent the whole file: start over.
                    writer.delete(target)
                    part = writer.createFile(place.folder, partName)
                    offset = 0
                    digest.reset()
                }
                writer.openAppend(part!!).use { output ->
                    val buffer = ByteArray(BUFFER)
                    var written = offset
                    var reported = 0L
                    while (true) {
                        if (isCancelled()) {
                            cancelled = true
                            break
                        }
                        val n = reader.read(buffer)
                        if (n < 0) break
                        output.write(buffer, 0, n)
                        digest.update(buffer, 0, n)
                        written += n
                        if (written > item.sizeBytes) break
                        if (written - reported >= PROGRESS_STEP) {
                            reported = written
                            onProgress(written, item.sizeBytes)
                        }
                    }
                    offset = written
                }
            }
            if (cancelled) {
                writer.delete(part!!)
                throw DownloadCancelledException()
            }
        }
        onProgress(offset, item.sizeBytes)

        val hash = digest.digest().joinToString("") { "%02x".format(it) }
        if (offset != item.sizeBytes || !hash.equals(item.sha256, ignoreCase = true)) {
            writer.delete(part!!)
            throw DownloadCorruptException("Expected ${item.sizeBytes} bytes with ${item.sha256}, got $offset with $hash")
        }
        return part!!
    }

    /** Where [item] goes; [withId]: under the name with its id in any case. */
    private fun placeFor(item: StickItem, root: StickNode, writer: StickWriter, withId: Boolean): Place {
        val meta = item.item
        if (meta.type == "episode" && meta.seriesId != null) {
            val seriesParent = writer.createDirectory(root, StickIndexer.SERIES)
            val series = ownFolder(seriesParent, StickNames.seriesFolder(meta), meta.seriesId, writer, ::seriesIdOf)
            val season = writer.createDirectory(series, StickNames.seasonFolder(meta))
            val base = if (withId) StickNames.withId(StickNames.episodeBase(meta), meta.jellyfinId) else episodeBase(season, meta)
            return Place(season, "$base.mkv", "$base.json", series, withId)
        }
        val moviesParent = writer.createDirectory(root, StickIndexer.MOVIES)
        val name = StickNames.movieFolder(meta)
        val folder = if (withId) writer.createDirectory(moviesParent, StickNames.withId(name, meta.jellyfinId))
        else ownFolder(moviesParent, name, meta.jellyfinId, writer, ::movieIdOf)
        return Place(folder, "${folder.name}.mkv", "item.json", withId = withId)
    }

    private fun ownFolder(parent: StickNode, name: String, id: String, writer: StickWriter, idOf: (StickNode) -> String?): StickNode =
        writer.createDirectory(parent, folderName(parent, name, id, idOf))

    /** [name], unless that folder belongs to another title (by [idOf]): then the name with the id. */
    private fun folderName(parent: StickNode, name: String, id: String, idOf: (StickNode) -> String?): String {
        // FAT and exFAT ignore case: a folder differing only in case (a title renamed so) is the same folder.
        val existing = parent.children().firstOrNull { it.name.equals(name, ignoreCase = true) }
        val owner = existing?.takeIf { it.isDirectory }?.let(idOf)
        return when {
            existing == null -> name
            owner == null || owner == id -> existing.name
            else -> StickNames.withId(name, id)
        }
    }

    /** "S01E02 - Name", unless another episode has that name in the season (specials without numbers, or a json
     *  that cannot be read): then with the id, so neither replaces the other's video. */
    private fun episodeBase(season: StickNode, meta: dev.welles.moviestick.data.stick.ItemMetadata): String {
        val base = StickNames.episodeBase(meta)
        val json = season.child("$base.json") ?: return base
        return if (readItem(json)?.item?.jellyfinId == meta.jellyfinId) base else StickNames.withId(base, meta.jellyfinId)
    }

    /** A folder whose item.json cannot be read counts as another title's: its video is not replaced. */
    private fun movieIdOf(folder: StickNode): String? =
        folder.child("item.json")?.let { readItem(it)?.item?.jellyfinId ?: UNKNOWN_OWNER }

    private fun seriesIdOf(folder: StickNode): String? = folder.child("series.json")?.let { readSeries(it)?.jellyfinId }
        // A folder without series.json: by its episodes.
        ?: folder.children().firstOrNull { it.isDirectory }?.children()
            ?.firstOrNull { it.name.endsWith(".json") }?.let { readItem(it)?.item?.seriesId }

    /** Posters, series.json and the collections: helpful, not essential, so a failure here does not fail the file. */
    private suspend fun decorate(item: StickItem, place: Place, root: StickNode, writer: StickWriter) {
        val meta = item.item
        val series = place.series
        if (series != null && meta.seriesId != null) {
            run {
                optional { if (series.child("series.json") == null) {
                    val details = api.item(meta.seriesId)
                    writer.writeText(series, "series.json", json.encodeToString(SeriesInfo.serializer(), SeriesInfo(details.id, details.name, details.overview, details.year)))
                } }
                optional { poster(series, meta.seriesId, writer) }
            }
            meta.seasonId?.let { seasonId -> optional { poster(place.folder, seasonId, writer) } }
            // The episode's own still, next to its video under the same name.
            optional { still(place.folder, place.metadataName.substringBeforeLast('.') + ".jpg", meta.jellyfinId, writer) }
        } else {
            optional { poster(place.folder, meta.jellyfinId, writer) }
        }
        for (collection in item.collections) optional {
            val details = api.collection(collection.id)
            val parent = writer.createDirectory(root, StickIndexer.COLLECTIONS)
            val folder = ownFolder(parent, StickNames.clean(details.collection.name), collection.id, writer) { folder ->
                folder.child("collection.json")?.let { runCatching { json.decodeFromString<CollectionInfo>(it.readText()).jellyfinId }.getOrNull() }
            }
            val info = CollectionInfo(
                details.collection.id, details.collection.name, details.collection.overview,
                // Only its movies come on the stick (series in a collection are not chosen with it).
                details.items.filter { it.type == "movie" }.map { it.id }, details.items.count { it.type == "movie" },
            )
            writer.writeText(folder, "collection.json", json.encodeToString(CollectionInfo.serializer(), info))
            poster(folder, collection.id, writer)
        }
    }

    private suspend fun poster(folder: StickNode, itemId: String, writer: StickWriter) {
        if (folder.child("poster.jpg") != null) return
        val bytes = api.image(itemId) ?: return
        writer.writeBytes(folder, "poster.jpg", bytes, "image/jpeg")
    }

    /** What [addStills] did: the ids the server answered for (still written, or none in Jellyfin), whether a still
     *  was written, and whether it stopped at an error of the server or the stick. */
    data class StillsResult(val answered: Set<String>, val wrote: Boolean, val failed: Boolean)

    /** Stills for episodes put on the stick before they came along (or whose still failed): [missing] maps the
     *  episodes' json uris to their ids. At most [limit] requests; stops at the first server error (gone, a login
     *  needed, or failing) or of the stick (gone, full, a name it refuses). */
    suspend fun addStills(missing: Map<String, String>, root: StickNode, writer: StickWriter, limit: Int): StillsResult = withContext(Dispatchers.IO) {
        val answered = mutableSetOf<String>()
        var wrote = false
        var requests = 0
        root.child(StickIndexer.SERIES)?.children()?.filter { it.isDirectory }?.forEach { series ->
            series.children().filter { it.isDirectory }.forEach { season ->
                for (json in season.children().filter { it.uri in missing }) {
                    if (requests >= limit) return@withContext StillsResult(answered, wrote, failed = false)
                    val id = missing.getValue(json.uri)
                    val base = json.name.substringBeforeLast('.')
                    val name = "$base.jpg"
                    if (season.child(name) != null) {
                        answered += id
                        continue
                    }
                    requests++
                    val bytes = try {
                        api.image(id, STILL_WIDTH)
                    } catch (e: ApiException) {
                        return@withContext StillsResult(answered, wrote, failed = true)
                    }
                    answered += id
                    // The episode may have been deleted meanwhile: no still without its video.
                    if (bytes == null || StickIndexer.videoExtensions.none { season.child("$base.$it") != null }) continue
                    try {
                        writer.writeBytes(season, name, bytes, "image/jpeg")
                    } catch (e: kotlinx.coroutines.CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        // Answered, but not on the stick: asked again after the pause.
                        return@withContext StillsResult(answered - id, wrote, failed = true)
                    }
                    wrote = true
                }
            }
        }
        StillsResult(answered, wrote, failed = false)
    }

    private suspend fun still(folder: StickNode, name: String, itemId: String, writer: StickWriter) {
        if (folder.child(name) != null) return
        val bytes = api.image(itemId, STILL_WIDTH) ?: return
        writer.writeBytes(folder, name, bytes, "image/jpeg")
    }

    private suspend fun optional(block: suspend () -> Unit) {
        try {
            block()
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            // Missing posters or collection info are fetched again with the next title.
        }
    }

    private fun readItem(node: StickNode): StickItem? = runCatching { json.decodeFromString<StickItem>(node.readText()) }.getOrNull()
    private fun readSeries(node: StickNode): SeriesInfo? = runCatching { json.decodeFromString<SeriesInfo>(node.readText()) }.getOrNull()

    private companion object {
        const val UNKNOWN_OWNER = "?"
        const val STILL_WIDTH = 640
        const val BUFFER = 256 * 1024
        const val PROGRESS_STEP = 4L * 1024 * 1024
        /** Kept free beyond the file (file system, json and posters). */
        const val SPACE_MARGIN = 64L * 1024 * 1024
    }
}
