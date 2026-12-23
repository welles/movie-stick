package dev.welles.moviestick.data

import dev.welles.moviestick.data.stick.StickIndexer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class StickIndexerTest {
    private val device = "0f8fad5b-d9cb-469f-a165-70867728950e"

    private fun item(id: String, name: String, type: String = "movie", extra: String = "") = """
        {"formatVersion":1,"item":{"jellyfinId":"$id","type":"$type","name":"$name","runtimeSeconds":5400.0$extra},
         "collections":[],"quality":"medium","languages":"de","profileVersion":1,"sizeBytes":1000,"sha256":"abc",
         "tracks":{"audio":[{"language":"ger","title":"Deutsch","default":true,"forced":false}],"subtitles":[]},
         "createdAt":"2026-12-22T10:00:00Z","unknownField":42}
    """.trimIndent()

    private fun stick() = MemoryNode("MovieStick").apply {
        file("stick.json", """{"formatVersion":1,"stickId":"s1","createdAt":"2026-12-22T10:00:00Z"}""")
        dir("Filme") {
            dir("Das Boot (1981)") {
                file("Das Boot (1981).mkv", length = 1_200_000_000)
                file("poster.jpg", "x")
                file("item.json", item("m1", "Das Boot"))
            }
            dir("Heimat (1984)") {
                // Download still running on another device, no item.json yet.
                file(".Heimat (1984).mkv.$device.part", length = 300)
            }
            dir("Kaputt") {
                file("Kaputt.mkv", length = 10)
                file("item.json", "{ not json")
            }
        }
        dir("Serien") {
            dir("Babylon Berlin") {
                file("series.json", """{"jellyfinId":"s9","name":"Babylon Berlin"}""")
                file("poster.jpg", "x")
                dir("Staffel 01") {
                    file("poster.jpg", "x")
                    file("S01E02 - Folge 2.mkv", length = 500)
                    file("S01E02 - Folge 2.json", item("e2", "Folge 2", "episode", ""","seriesId":"s9","seriesName":"Babylon Berlin","seasonNumber":1,"episodeNumber":2"""))
                    file("S01E01 - Folge 1.mkv", length = 500)
                    file("S01E01 - Folge 1.jpg", "x")
                    file("S01E01 - Folge 1.json", item("e1", "Folge 1", "episode", ""","seriesId":"s9","seriesName":"Babylon Berlin","seasonNumber":1,"episodeNumber":1"""))
                    file("S01E03 - Folge 3.mkv", length = 500)
                }
            }
            dir("Leer") { file("series.json", """{"jellyfinId":"s0","name":"Leer"}""") }
        }
        dir("Sammlungen") {
            dir("Boot Filmreihe") {
                file("collection.json", """{"jellyfinId":"c1","name":"Boot Filmreihe","movieIds":["m1","m2"],"total":2}""")
            }
            dir("Fremde Reihe") {
                file("collection.json", """{"jellyfinId":"c2","name":"Fremde Reihe","movieIds":["m7"],"total":1}""")
            }
        }
    }

    @Test
    fun readsMoviesSeriesAndCollections() {
        val content = StickIndexer.index(stick(), "s1")

        assertEquals(listOf("Das Boot"), content.movies.map { it.item.item.name })
        val boot = content.movies.single()
        assertEquals(1_200_000_000, boot.sizeBytes)
        assertTrue(boot.posterUri!!.endsWith("poster.jpg"))

        assertEquals(listOf("Babylon Berlin"), content.series.map { it.info.name })
        assertEquals(listOf(1, 2), content.episodes("s9").map { it.item.item.episodeNumber })
        assertEquals(setOf(1), content.series.single().seasonPosters.keys)
        // An episode's own still, if it has one.
        assertEquals(listOf(true, false), content.episodes("s9").map { it.posterUri?.endsWith("S01E01 - Folge 1.jpg") == true })

        // Only collections with a movie on the stick.
        assertEquals(listOf("Boot Filmreihe"), content.collections.map { it.info.name })
    }

    @Test
    fun unfinishedAndBrokenFilesAreIncompleteNotFatal() {
        val content = StickIndexer.index(stick(), "s1")
        val names = content.incomplete.map { it.name }.toSet()
        assertTrue(".Heimat (1984).mkv.$device.part" in names)
        assertTrue("Kaputt.mkv" in names)
        assertTrue("S01E03 - Folge 3.mkv" in names)
        assertEquals(device, content.incomplete.single { it.name.endsWith(".part") }.ownerDeviceId)
    }

    @Test
    fun partNamesCarryTheDevice() {
        val name = StickIndexer.partName("Das Boot (1981).mkv", device)
        assertEquals(".Das Boot (1981).mkv.$device.part", name)
        assertEquals(device, StickIndexer.ownerOf(name))
        assertNull(StickIndexer.ownerOf(".something.part"))
    }

    @Test
    fun sameSeriesOrCollectionInTwoFoldersIsOneEntry() {
        val root = stick().apply {
            (child("Serien") as MemoryNode).dir("Babylon Berlin (neu)") {
                file("series.json", """{"jellyfinId":"s9","name":"Babylon Berlin"}""")
                dir("Staffel 02") {
                    file("S02E01 - Folge 1.mkv", length = 500)
                    file("S02E01 - Folge 1.json", item("e21", "Folge 1", "episode", ""","seriesId":"s9","seasonNumber":2,"episodeNumber":1"""))
                }
            }
            (child("Sammlungen") as MemoryNode).dir("Boot Filmreihe 2") {
                file("collection.json", """{"jellyfinId":"c1","name":"Boot Filmreihe","movieIds":["m1","m1"],"total":2}""")
            }
        }
        val content = StickIndexer.index(root, "s1")
        assertEquals(1, content.series.size)
        assertEquals(3, content.episodes("s9").size)
        assertEquals(1, content.collections.size)
        assertEquals(listOf("m1", "m2"), content.collections.single().info.movieIds)
    }

    @Test
    fun episodeWithBrokenJsonIsIncomplete() {
        val root = stick().apply {
            ((child("Serien") as MemoryNode).child("Babylon Berlin") as MemoryNode).child("Staffel 01").let { it as MemoryNode }.apply {
                file("S01E04 - Folge 4.mkv", length = 500)
                file("S01E04 - Folge 4.json", "{ broken")
            }
        }
        val content = StickIndexer.index(root, "s1")
        assertTrue("S01E04 - Folge 4.mkv" in content.incomplete.map { it.name })
        assertEquals(2, content.episodes("s9").size)
    }

    @Test
    fun emptyStickIsEmpty() {
        val content = StickIndexer.index(MemoryNode("MovieStick"), "s2")
        assertTrue(content.titles.isEmpty() && content.series.isEmpty() && content.collections.isEmpty())
    }
}
