package dev.welles.moviestick.data.stick

import kotlinx.serialization.Serializable

// The stick's files (spec 5). item.json is written by the app from the server's /api/variants/{id}/item.

@Serializable
data class StickInfo(val formatVersion: Int = 1, val stickId: String, val createdAt: String)

@Serializable
data class ItemMetadata(
    val jellyfinId: String,
    val type: String,
    val name: String,
    val originalTitle: String? = null,
    val year: Int? = null,
    val overview: String? = null,
    val runtimeSeconds: Double = 0.0,
    val originalLanguage: String? = null,
    val imageTag: String? = null,
    val seriesId: String? = null,
    val seriesName: String? = null,
    val seasonId: String? = null,
    val seasonName: String? = null,
    val seasonNumber: Int? = null,
    val episodeNumber: Int? = null,
)

@Serializable
data class StickCollectionRef(val id: String, val name: String)

@Serializable
data class FileTrack(val language: String? = null, val title: String, val default: Boolean = false, val forced: Boolean = false)

@Serializable
data class FileTracks(val audio: List<FileTrack> = emptyList(), val subtitles: List<FileTrack> = emptyList())

@Serializable
data class StickItem(
    val formatVersion: Int = 1,
    val item: ItemMetadata,
    val collections: List<StickCollectionRef> = emptyList(),
    val quality: String = "",
    val languages: String = "",
    val profileVersion: Int = 0,
    val sizeBytes: Long = 0,
    val sha256: String = "",
    val tracks: FileTracks = FileTracks(),
    val createdAt: String = "",
)

@Serializable
data class SeriesInfo(val jellyfinId: String, val name: String, val overview: String? = null, val year: Int? = null)

@Serializable
data class CollectionInfo(
    val jellyfinId: String,
    val name: String,
    val overview: String? = null,
    val movieIds: List<String> = emptyList(),
    val total: Int = 0,
)

/** A playable file on the stick with what is known about it. Uris are the stick's document uris. */
@Serializable
data class StickTitle(
    val item: StickItem,
    val videoUri: String,
    val posterUri: String? = null,
    val metadataUri: String,
    val sizeBytes: Long,
) {
    val id: String get() = item.item.jellyfinId
    val isEpisode: Boolean get() = item.item.type == "episode"
}

@Serializable
data class StickSeries(val info: SeriesInfo, val posterUri: String? = null, val seasonPosters: Map<Int, String> = emptyMap())

@Serializable
data class StickCollection(val info: CollectionInfo, val posterUri: String? = null)

/** Everything on a stick. */
@Serializable
data class StickContent(
    val stickId: String,
    val titles: List<StickTitle> = emptyList(),
    val series: List<StickSeries> = emptyList(),
    val collections: List<StickCollection> = emptyList(),
    /** Unfinished downloads (".<name>.<device>.part") and video files without their json. */
    val incomplete: List<IncompleteFile> = emptyList(),
) {
    val movies: List<StickTitle> get() = titles.filter { !it.isEpisode }.sortedBy { it.item.item.name.lowercase() }
    fun episodes(seriesId: String): List<StickTitle> = titles.filter { it.item.item.seriesId == seriesId }
        .sortedWith(compareBy({ it.item.item.seasonNumber ?: 0 }, { it.item.item.episodeNumber ?: 0 }))
    val totalBytes: Long get() = titles.sumOf { it.sizeBytes }

    /** This content without the titles [ids] (deleted), and series or collections left with none of theirs. */
    fun without(ids: Set<String>): StickContent {
        val left = titles.filter { it.id !in ids }
        val leftIds = left.map { it.id }.toSet()
        val seriesIds = left.mapNotNull { it.item.item.seriesId }.toSet()
        return copy(
            titles = left,
            series = series.filter { it.info.jellyfinId in seriesIds },
            collections = collections.filter { c -> c.info.movieIds.any { it in leftIds } },
        )
    }

    /** A season as a whole (spec 3.4). */
    fun season(seriesId: String, number: Int): List<StickTitle> = episodes(seriesId).filter { (it.item.item.seasonNumber ?: 0) == number }

    /** A collection's movies on the stick (spec 3.4: deleting a collection deletes them). */
    fun collectionMovies(collectionId: String): List<StickTitle> {
        val ids = collections.firstOrNull { it.info.jellyfinId == collectionId }?.info?.movieIds?.toSet().orEmpty()
        return movies.filter { it.id in ids }
    }
}

@Serializable
data class IncompleteFile(val uri: String, val name: String, val ownerDeviceId: String?, val lastModified: Long)
