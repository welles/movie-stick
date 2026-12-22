package dev.welles.moviestick.data

import dev.welles.moviestick.data.api.ApiException
import dev.welles.moviestick.data.api.CollectionDetails
import dev.welles.moviestick.data.api.ItemDetails
import dev.welles.moviestick.data.api.JobInfo
import dev.welles.moviestick.data.api.LibraryItem
import dev.welles.moviestick.data.download.ChunkReader
import dev.welles.moviestick.data.download.DownloadApi
import dev.welles.moviestick.data.download.DownloadCorruptException
import dev.welles.moviestick.data.download.Downloader
import dev.welles.moviestick.data.download.StickNames
import dev.welles.moviestick.data.stick.ItemMetadata
import dev.welles.moviestick.data.stick.StickCollectionRef
import dev.welles.moviestick.data.stick.StickIndexer
import dev.welles.moviestick.data.stick.StickItem
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.security.MessageDigest

class DownloaderTest {
    private val device = "11111111-2222-3333-4444-555555555555"
    private val content = ByteArray(1_000_000) { (it % 251).toByte() }
    private val sha = MessageDigest.getInstance("SHA-256").digest(content).joinToString("") { "%02x".format(it) }

    private inner class FakeApi(var item: StickItem) : DownloadApi {
        val confirmed = mutableListOf<String>()
        val offsets = mutableListOf<Long>()
        var honourRange = true
        var corrupt = false
        /** Fails the transfer after this many bytes (network gone). */
        var failAfter: Long? = null

        override suspend fun jobs() = emptyList<JobInfo>()
        override suspend fun variantItem(variantId: String) = item
        override suspend fun <T> variantFile(variantId: String, offset: Long, block: suspend (Boolean, ChunkReader) -> T): T {
            offsets += offset
            val start = if (honourRange) offset.toInt() else 0
            val bytes = content.copyOfRange(start, content.size).also { if (corrupt) it[it.size - 1] = 0x7f }
            var position = 0
            return block(honourRange && offset > 0) { buffer ->
                val limit = failAfter
                if (limit != null && start + position >= limit) throw ApiException("unreachable", "weg")
                if (position >= bytes.size) return@block -1
                val n = minOf(buffer.size, bytes.size - position, 64 * 1024)
                bytes.copyInto(buffer, 0, position, position + n)
                position += n
                n
            }
        }
        override suspend fun image(itemId: String, maxWidth: Int) = "poster-$itemId".encodeToByteArray()
        override suspend fun item(itemId: String) = ItemDetails(itemId, "series", "Babylon Berlin", overview = "Berlin 1929")
        override suspend fun collection(collectionId: String) = CollectionDetails(
            ItemDetails(collectionId, "collection", "Boot Filmreihe"),
            listOf(LibraryItem("m0", "movie", "Vorher"), LibraryItem("m1", "movie", "Das Boot")),
        )
        override suspend fun downloaded(jobId: String) { confirmed += jobId }
        override suspend fun stickRemoved(itemIds: List<String>) = Unit
    }

    private fun movie(id: String = "m1", name: String = "Das Boot", collections: List<StickCollectionRef> = emptyList()) = StickItem(
        item = ItemMetadata(jellyfinId = id, type = "movie", name = name, year = 1981, imageTag = "t"),
        collections = collections, quality = "medium", sizeBytes = content.size.toLong(), sha256 = sha,
    )

    private fun episode() = StickItem(
        item = ItemMetadata(
            jellyfinId = "e1", type = "episode", name = "Folge: 1", seriesId = "s9", seriesName = "Babylon Berlin",
            seasonId = "season1", seasonNumber = 1, episodeNumber = 1,
        ),
        sizeBytes = content.size.toLong(), sha256 = sha,
    )

    private fun job(id: String = "j1") = JobInfo(id, "m1", "m1", "movie", "Das Boot", state = "ready", variantId = "v1")

    private fun stick() = MemoryNode("MovieStick")

    @Test
    fun movieGoesIntoItsFolderWithJsonPosterAndCollection() = runTest {
        val root = stick()
        val api = FakeApi(movie(collections = listOf(StickCollectionRef("c1", "Boot Filmreihe"))))
        Downloader(api, device).download(job(), root, MemoryWriter(root = root))

        assertArrayEquals(content, root.at("Filme/Das Boot (1981)/Das Boot (1981).mkv")!!.data)
        assertEquals("poster-m1", root.at("Filme/Das Boot (1981)/poster.jpg")!!.readText())
        assertEquals("m1", Json.decodeFromString<StickItem>(root.at("Filme/Das Boot (1981)/item.json")!!.readText()).item.jellyfinId)
        val collection = root.at("Sammlungen/Boot Filmreihe/collection.json")!!.readText()
        assertTrue(collection, collection.contains("\"m0\"") && collection.contains("\"total\": 2"))
        assertNotNull(root.at("Sammlungen/Boot Filmreihe/poster.jpg"))
        // No part file left, and the server knows.
        assertTrue(root.at("Filme/Das Boot (1981)")!!.children().none { it.name.endsWith(".part") })
        assertEquals(listOf("j1"), api.confirmed)

        // The indexer sees it as a complete title.
        val indexed = StickIndexer.index(root, "s")
        assertEquals(listOf("m1"), indexed.titles.map { it.id })
        assertEquals(listOf("c1"), indexed.collections.map { it.info.jellyfinId })
    }

    @Test
    fun episodeGoesIntoSeriesAndSeason() = runTest {
        val root = stick()
        Downloader(FakeApi(episode()), device).download(job(), root, MemoryWriter(root = root))
        val season = "Serien/Babylon Berlin/Staffel 01"
        assertNotNull(root.at("$season/S01E01 - Folge 1.mkv"))
        assertNotNull(root.at("$season/S01E01 - Folge 1.json"))
        assertNotNull(root.at("$season/poster.jpg"))
        assertTrue(root.at("Serien/Babylon Berlin/series.json")!!.readText().contains("Berlin 1929"))
        val indexed = StickIndexer.index(root, "s")
        assertEquals(listOf("s9"), indexed.series.map { it.info.jellyfinId })
        assertEquals(1, indexed.episodes("s9").size)
    }

    @Test
    fun interruptedDownloadResumesFromThePartFile() = runTest {
        val root = stick()
        val api = FakeApi(movie()).apply { failAfter = 300_000 }
        try {
            Downloader(api, device).download(job(), root, MemoryWriter(root = root))
            fail("no exception")
        } catch (e: ApiException) {
            assertEquals("unreachable", e.code)
        }
        val part = root.at("Filme/Das Boot (1981)/.Das Boot (1981).mkv.$device.part")!!
        assertTrue(part.data.size in 1..content.size)
        assertNull(root.at("Filme/Das Boot (1981)/item.json"))

        api.failAfter = null
        Downloader(api, device).download(job(), root, MemoryWriter(root = root))
        assertEquals(part.data.size.toLong(), content.size.toLong())
        assertEquals(listOf(0L, api.offsets[1]), api.offsets)
        assertTrue(api.offsets[1] > 0)
        assertArrayEquals(content, root.at("Filme/Das Boot (1981)/Das Boot (1981).mkv")!!.data)
    }

    @Test
    fun serverIgnoringTheRangeStartsOver() = runTest {
        val root = stick()
        root.dir("Filme") { dir("Das Boot (1981)") { file(".Das Boot (1981).mkv.$device.part").data = content.copyOfRange(0, 1000) } }
        val api = FakeApi(movie()).apply { honourRange = false }
        Downloader(api, device).download(job(), root, MemoryWriter(root = root))
        assertArrayEquals(content, root.at("Filme/Das Boot (1981)/Das Boot (1981).mkv")!!.data)
    }

    @Test
    fun brokenFileIsDeletedAndNotConfirmed() = runTest {
        val root = stick()
        val api = FakeApi(movie()).apply { corrupt = true }
        try {
            Downloader(api, device).download(job(), root, MemoryWriter(root = root))
            fail("no exception")
        } catch (e: DownloadCorruptException) {
            // expected
        }
        assertTrue(root.at("Filme/Das Boot (1981)")!!.children().isEmpty())
        assertTrue(api.confirmed.isEmpty())
    }

    @Test
    fun titleAlreadyOnTheStickIsOnlyConfirmed() = runTest {
        val root = stick()
        val api = FakeApi(movie())
        Downloader(api, device).download(job("j1"), root, MemoryWriter(root = root))
        Downloader(api, device).download(job("j2"), root, MemoryWriter(root = root))
        assertEquals(listOf(0L), api.offsets)
        assertEquals(listOf("j1", "j2"), api.confirmed)
    }

    @Test
    fun anotherTitleWithTheSameNameGetsItsOwnFolder() = runTest {
        val root = stick()
        Downloader(FakeApi(movie("m1")), device).download(job(), root, MemoryWriter(root = root))
        Downloader(FakeApi(movie("m2xxxxxxxx")), device).download(job("j2"), root, MemoryWriter(root = root))
        assertNotNull(root.at("Filme/Das Boot (1981) [m2xxxxxx]/Das Boot (1981) [m2xxxxxx].mkv"))
        assertEquals(2, StickIndexer.index(root, "s").titles.size)
    }

    @Test
    fun namesAreValidOnFat() {
        assertEquals("AC DC Live at River Plate", StickNames.clean("AC/DC: Live at \"River Plate\"?"))
        assertEquals("Titel", StickNames.clean(" ... "))
        assertEquals("Wer ist das", StickNames.clean("Wer ist das..."))
    }
}
