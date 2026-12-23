package dev.welles.moviestick.data

import dev.welles.moviestick.data.api.ApiException
import dev.welles.moviestick.data.api.CollectionDetails
import dev.welles.moviestick.data.api.ItemDetails
import dev.welles.moviestick.data.api.JobInfo
import dev.welles.moviestick.data.api.LibraryItem
import dev.welles.moviestick.data.download.ChunkReader
import dev.welles.moviestick.data.download.DownloadApi
import dev.welles.moviestick.data.download.DownloadCancelledException
import dev.welles.moviestick.data.download.DownloadCorruptException
import dev.welles.moviestick.data.download.StickFullException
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
import org.junit.Assert.assertFalse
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

        override suspend fun isReachable(timeoutMillis: Long) = true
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
        // The episode's own still next to its video.
        assertEquals("poster-e1", root.at("$season/S01E01 - Folge 1.jpg")!!.readText())
        assertNotNull(indexed.episodes("s9").single().posterUri)
    }

    @Test
    fun stillsComeLaterForEpisodesWithout() = runTest {
        val root = stick()
        val downloader = Downloader(FakeApi(episode()), device)
        downloader.download(job(), root, MemoryWriter(root = root))
        val season = "Serien/Babylon Berlin/Staffel 01"
        root.at(season)!!.let { folder -> MemoryWriter(root = root).delete(folder.child("S01E01 - Folge 1.jpg")!!) }
        val title = StickIndexer.index(root, "s").episodes("s9").single()
        assertEquals(null, title.posterUri)

        val result = downloader.addStills(mapOf(title.metadataUri to title.id), root, MemoryWriter(root = root), limit = 10)
        assertEquals(Downloader.StillsResult(setOf("e1"), wrote = true, failed = false), result)
        assertEquals("poster-e1", root.at("$season/S01E01 - Folge 1.jpg")!!.readText())
    }

    @Test
    fun noStillForAnEpisodeDeletedMeanwhile() = runTest {
        val root = stick()
        val downloader = Downloader(FakeApi(episode()), device)
        downloader.download(job(), root, MemoryWriter(root = root))
        val season = root.at("Serien/Babylon Berlin/Staffel 01")!!
        MemoryWriter(root = root).delete(season.child("S01E01 - Folge 1.jpg")!!)
        val title = StickIndexer.index(root, "s").episodes("s9").single()
        // Deleted after the list of missing stills was made.
        MemoryWriter(root = root).delete(season.child("S01E01 - Folge 1.mkv")!!)

        val result = downloader.addStills(mapOf(title.metadataUri to title.id), root, MemoryWriter(root = root), limit = 10)
        assertFalse(result.wrote)
        assertNull(season.child("S01E01 - Folge 1.jpg"))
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
    fun onlyTheRestHasToFitOnTheStick() = runTest {
        val root = stick()
        val api = FakeApi(movie()).apply { failAfter = 600_000 }
        runCatching { Downloader(api, device).download(job(), root, MemoryWriter(root = root)) }
        api.failAfter = null
        // 1 MB file, about 600 KB there: 64 MB margin + the missing 400 KB fit, the whole MB plus margin would not.
        val free = 64L * 1024 * 1024 + 450_000
        Downloader(api, device).download(job(), root, MemoryWriter(root = root), freeBytes = { free })
        assertEquals(listOf("j1"), api.confirmed)
        try {
            Downloader(FakeApi(movie("m2xxxxxxxx", "Anderer")), device).download(job("j2"), root, MemoryWriter(root = root), freeBytes = { free })
            fail("no exception")
        } catch (e: StickFullException) {
            // expected
        }
    }

    @Test
    fun cancelledTransferStopsAndDeletesItsPart() = runTest {
        val root = stick()
        val api = FakeApi(movie())
        var reads = 0
        try {
            Downloader(api, device).download(job(), root, MemoryWriter(root = root), isCancelled = { ++reads > 3 })
            fail("no exception")
        } catch (e: DownloadCancelledException) {
            // expected
        }
        assertTrue(root.at("Filme/Das Boot (1981)")!!.children().isEmpty())
        assertTrue(api.confirmed.isEmpty())
    }

    @Test
    fun aCheckedVideoWithoutItsJsonIsTakenInsteadOfLoadedAgain() = runTest {
        val root = stick()
        val api = FakeApi(movie())
        Downloader(api, device).download(job(), root, MemoryWriter(root = root))
        val folder = root.at("Filme/Das Boot (1981)")!!
        folder.remove(folder.at("item.json")!!)
        Downloader(api, device).download(job("j2"), root, MemoryWriter(root = root))
        assertEquals(listOf(0L), api.offsets)
        assertNotNull(folder.at("item.json"))
        assertEquals(listOf("j1", "j2"), api.confirmed)
    }

    @Test
    fun discardDeletesOnlyThisDevicesPart() = runTest {
        val root = stick()
        val folder = root.dir("Filme").dir("Das Boot (1981)")
        folder.file(StickIndexer.partName("Das Boot (1981).mkv", device), "half")
        folder.file(StickIndexer.partName("Das Boot (1981).mkv", "other-device"), "half")
        Downloader(FakeApi(movie()), device).discard(movie(), root, MemoryWriter(root = root))
        assertEquals(listOf(StickIndexer.partName("Das Boot (1981).mkv", "other-device")), folder.children().map { it.name })
        // Nothing there: no folders made.
        val empty = stick()
        Downloader(FakeApi(movie()), device).discard(episode(), empty, MemoryWriter(root = empty))
        assertTrue(empty.children().isEmpty())
    }

    @Test
    fun aLongNameKeepsItsIdSuffix() {
        val long = StickNames.clean("x".repeat(300))
        val withId = StickNames.withId(long, "abcdef123456")
        assertTrue(withId.endsWith(" [abcdef12]"))
        assertTrue(withId.encodeToByteArray().size <= 150)
        assertTrue(withId != long)
    }

    @Test
    fun namesAreValidOnFat() {
        assertEquals("AC DC Live at River Plate", StickNames.clean("AC/DC: Live at \"River Plate\"?"))
        assertEquals("Titel", StickNames.clean(" ... "))
        assertEquals("Wer ist das", StickNames.clean("Wer ist das..."))
        // No dot at the start: hidden, and taken for a part file.
        assertEquals("45", StickNames.clean(".45"))
        assertEquals("And Justice for All", StickNames.clean("...And Justice for All"))
        // Cut right after a dot: no dot at the end.
        val long = "a".repeat(149) + ". und mehr"
        assertEquals("a".repeat(149), StickNames.clean(long))
        // Non-Latin names are cut by bytes.
        assertTrue(StickNames.clean("映画".repeat(100)).encodeToByteArray().size <= 150)
    }

    @Test
    fun aNewVariantStoppedBeforeItsJsonGetsItsJson() = runTest {
        val root = stick()
        val api = FakeApi(movie())
        Downloader(api, device).download(job(), root, MemoryWriter(root = root))
        // The json of an older variant of the same title, same size, other checksum.
        val json = root.at("Filme/Das Boot (1981)/item.json")!!
        json.data = json.data.decodeToString().replace(sha, "0".repeat(64)).encodeToByteArray()
        Downloader(api, device).download(job("j2"), root, MemoryWriter(root = root))
        assertEquals(listOf(0L), api.offsets)
        assertTrue(root.at("Filme/Das Boot (1981)/item.json")!!.readText().contains(sha))
    }

    @Test
    fun anotherEpisodeWithTheSameNameKeepsItsVideo() = runTest {
        val root = stick()
        Downloader(FakeApi(episode()), device).download(job(), root, MemoryWriter(root = root))
        val other = episode().let { it.copy(item = it.item.copy(jellyfinId = "e2xxxxxxxx")) }
        Downloader(FakeApi(other), device).download(job("j2"), root, MemoryWriter(root = root))
        val season = root.at("Serien/Babylon Berlin/Staffel 01")!!
        assertNotNull(season.at("S01E01 - Folge 1.mkv"))
        assertNotNull(season.at("S01E01 - Folge 1 [e2xxxxxx].mkv"))
    }

    @Test
    fun aFolderWithAnUnreadableJsonKeepsItsVideo() = runTest {
        val root = stick()
        val folder = root.dir("Filme").dir("Das Boot (1981)")
        folder.file("item.json", "kaputt")
        folder.file("Das Boot (1981).mkv", "fremd")
        Downloader(FakeApi(movie()), device).download(job(), root, MemoryWriter(root = root))
        assertEquals("fremd", folder.at("Das Boot (1981).mkv")!!.readText())
        assertNotNull(root.at("Filme/Das Boot (1981) [m1]/Das Boot (1981) [m1].mkv"))
    }

    @Test
    fun aForeignVideoWithoutJsonIsNeverReplaced() = runTest {
        val root = stick()
        val folder = root.dir("Filme").dir("Das Boot (1981)")
        folder.file("Das Boot (1981).mkv", "anderes Gerät, noch ohne json")
        Downloader(FakeApi(movie()), device).download(job(), root, MemoryWriter(root = root))
        assertEquals("anderes Gerät, noch ohne json", folder.at("Das Boot (1981).mkv")!!.readText())
        assertNotNull(root.at("Filme/Das Boot (1981) [m1]/item.json"))
    }

    @Test
    fun aFolderDifferingOnlyInCaseIsTheSameFolder() = runTest {
        val root = stick()
        root.dir("Filme").dir("DAS BOOT (1981)")
        Downloader(FakeApi(movie()), device).download(job(), root, MemoryWriter(root = root))
        assertEquals(listOf("DAS BOOT (1981)"), root.at("Filme")!!.children().map { it.name })
        assertNotNull(root.at("Filme/DAS BOOT (1981)/DAS BOOT (1981).mkv"))
    }
}
