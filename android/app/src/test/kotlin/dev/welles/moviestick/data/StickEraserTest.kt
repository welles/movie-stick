package dev.welles.moviestick.data

import dev.welles.moviestick.data.stick.StickEraser
import dev.welles.moviestick.data.stick.StickIndexer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class StickEraserTest {
    private val device = "0f8fad5b-d9cb-469f-a165-70867728950e"

    private fun item(id: String, name: String, type: String = "movie", extra: String = "") =
        """{"item":{"jellyfinId":"$id","type":"$type","name":"$name"$extra},"sizeBytes":10,"sha256":"abc"}"""

    private fun episode(id: String, season: Int, number: Int) =
        item(id, "Folge $number", "episode", ""","seriesId":"s9","seriesName":"Babylon Berlin","seasonNumber":$season,"episodeNumber":$number""")

    private fun stick() = MemoryNode("MovieStick").apply {
        file("stick.json", """{"formatVersion":1,"stickId":"s1","createdAt":"2026-12-22T10:00:00Z"}""")
        dir("Filme") {
            dir("Das Boot (1981)") {
                file("Das Boot (1981).mkv", length = 1000)
                file("poster.jpg", "x")
                file("item.json", item("m1", "Das Boot"))
            }
            dir("U 47 (1958)") {
                file("U 47 (1958).mkv", length = 1000)
                file("item.json", item("m2", "U 47"))
                // Another device loads it again.
                file(".U 47 (1958).mkv.$device.part", length = 10)
            }
        }
        dir("Serien") {
            dir("Babylon Berlin") {
                file("series.json", """{"jellyfinId":"s9","name":"Babylon Berlin"}""")
                file("poster.jpg", "x")
                dir("Staffel 01") {
                    file("poster.jpg", "x")
                    file("S01E01 - Folge 1.mkv", length = 500)
                    file("S01E01 - Folge 1.json", episode("e1", 1, 1))
                    file("S01E02 - Folge 2.mkv", length = 500)
                    file("S01E02 - Folge 2.json", episode("e2", 1, 2))
                    file("S01E02 - Folge 2.jpg", "x")
                    file("S01E01 - Folge 1.jpg", "x")
                }
                dir("Staffel 02") {
                    file("S02E01 - Folge 1.mkv", length = 500)
                    file("S02E01 - Folge 1.json", episode("e3", 2, 1))
                }
            }
        }
        dir("Sammlungen") {
            dir("Boot") { file("collection.json", """{"jellyfinId":"c1","name":"Boot","movieIds":["m1"],"total":3}"""); file("poster.jpg", "x") }
            dir("U-Boote") { file("collection.json", """{"jellyfinId":"c2","name":"U-Boote","movieIds":["m1","m2"],"total":2}""") }
        }
    }

    private fun erase(root: MemoryNode, vararg ids: String): Set<String> {
        val content = StickIndexer.index(root, "s1")
        val titles = content.titles.filter { it.id in ids }
        return StickEraser.delete(root, MemoryWriter(root = root), titles, content.titles.map { it.id }.toSet() - ids.toSet())
    }

    @Test
    fun `a movie goes with its folder, a collection only once none of its movies is left`() {
        val root = stick()
        assertEquals(setOf("m1"), erase(root, "m1"))
        assertNull(root.at("Filme/Das Boot (1981)"))
        assertNull(root.at("Sammlungen/Boot"))
        // U 47 is still there.
        assertNotNull(root.at("Sammlungen/U-Boote/collection.json"))
        assertEquals(listOf("m2", "e1", "e2", "e3"), StickIndexer.index(root, "s1").titles.map { it.id })
    }

    @Test
    fun `a folder with another device's part file stays`() {
        val root = stick()
        assertEquals(setOf("m2"), erase(root, "m2"))
        assertNull(root.at("Filme/U 47 (1958)/U 47 (1958).mkv"))
        assertNull(root.at("Filme/U 47 (1958)/item.json"))
        assertNotNull(root.at("Filme/U 47 (1958)/.U 47 (1958).mkv.$device.part"))
    }

    @Test
    fun `a season goes as a whole, the series once no season is left`() {
        val root = stick()
        assertEquals(setOf("e1", "e2"), erase(root, "e1", "e2"))
        assertNull(root.at("Serien/Babylon Berlin/Staffel 01"))
        assertNotNull(root.at("Serien/Babylon Berlin/series.json"))
        assertEquals(setOf("e3"), erase(root, "e3"))
        assertNull(root.at("Serien/Babylon Berlin"))
        assertNotNull(root.at("Serien"))
    }

    @Test
    fun `one episode leaves the rest of its season`() {
        val root = stick()
        assertEquals(setOf("e2"), erase(root, "e2"))
        assertNotNull(root.at("Serien/Babylon Berlin/Staffel 01/S01E01 - Folge 1.mkv"))
        assertNotNull(root.at("Serien/Babylon Berlin/Staffel 01/poster.jpg"))
        assertNull(root.at("Serien/Babylon Berlin/Staffel 01/S01E02 - Folge 2.json"))
        assertNull(root.at("Serien/Babylon Berlin/Staffel 01/S01E02 - Folge 2.jpg"))
        assertNotNull(root.at("Serien/Babylon Berlin/Staffel 01/S01E01 - Folge 1.jpg"))
    }

    @Test
    fun `a video that cannot be deleted keeps its json`() {
        val root = stick()
        val content = StickIndexer.index(root, "s1")
        val writer = object : dev.welles.moviestick.data.stick.StickWriter by MemoryWriter(root = root) {
            override fun delete(node: dev.welles.moviestick.data.stick.StickNode): Boolean =
                if (node.name.endsWith(".mkv")) false else MemoryWriter(root = root).delete(node)
        }
        assertEquals(emptySet<String>(), StickEraser.delete(root, writer, content.titles.filter { it.id == "m1" }, emptySet()))
        assertNotNull(root.at("Filme/Das Boot (1981)/item.json"))
        assertNotNull(root.at("Sammlungen/Boot"))
    }

    @Test
    fun `a collection stays while one of its movies could not be deleted`() {
        val root = stick()
        val content = StickIndexer.index(root, "s1")
        val writer = object : dev.welles.moviestick.data.stick.StickWriter by MemoryWriter(root = root) {
            override fun delete(node: dev.welles.moviestick.data.stick.StickNode): Boolean =
                if (node.name == "Das Boot (1981).mkv") false else MemoryWriter(root = root).delete(node)
        }
        val deleted = StickEraser.delete(root, writer, content.titles.filter { it.id == "m1" || it.id == "m2" }, setOf("e1", "e2", "e3"))
        assertEquals(setOf("m2"), deleted)
        assertNotNull(root.at("Sammlungen/U-Boote/collection.json"))
    }

    @Test
    fun `titles deleted before an error are still reported`() {
        val root = stick()
        val content = StickIndexer.index(root, "s1")
        val writer = object : dev.welles.moviestick.data.stick.StickWriter by MemoryWriter(root = root) {
            override fun delete(node: dev.welles.moviestick.data.stick.StickNode): Boolean =
                if (node.name.startsWith("S01E02")) throw java.io.IOException("gone") else MemoryWriter(root = root).delete(node)
        }
        val deleted = mutableSetOf<String>()
        runCatching { StickEraser.delete(root, writer, content.titles.filter { it.id == "m1" || it.id == "e2" }, emptySet(), deleted) }
        assertEquals(setOf("m1"), deleted)
    }

    @Test
    fun `during a transfer no folder is removed`() {
        val root = stick()
        val content = StickIndexer.index(root, "s1")
        assertEquals(setOf("e3"), StickEraser.delete(root, MemoryWriter(root = root), content.titles.filter { it.id == "e3" }, emptySet(), tidy = false))
        assertNotNull(root.at("Serien/Babylon Berlin/Staffel 02"))
        assertNull(root.at("Serien/Babylon Berlin/Staffel 02/S02E01 - Folge 1.mkv"))
        // A later deletion without a run tidies the folder left behind.
        assertEquals(setOf("m1"), erase(root, "m1"))
        assertNull(root.at("Serien/Babylon Berlin/Staffel 02"))
        assertNotNull(root.at("Serien/Babylon Berlin/Staffel 01"))
    }

    @Test
    fun `the list without deleted titles drops emptied series and collections`() {
        val content = StickIndexer.index(stick(), "s1").without(setOf("m1", "e1", "e2", "e3"))
        assertEquals(listOf("m2"), content.titles.map { it.id })
        assertEquals(emptyList<String>(), content.series.map { it.info.jellyfinId })
        assertEquals(listOf("c2"), content.collections.map { it.info.jellyfinId })
    }

    @Test
    fun `a json left without its video goes with its folder`() {
        val root = stick()
        // Video gone, json still there (stick pulled out between the two deletes).
        root.at("Serien/Babylon Berlin/Staffel 02")!!.let { it.remove(it.at("S02E01 - Folge 1.mkv")!!) }
        root.at("Filme/Das Boot (1981)")!!.let { it.remove(it.at("Das Boot (1981).mkv")!!) }
        assertEquals(setOf("m2"), erase(root, "m2"))
        assertNull(root.at("Serien/Babylon Berlin/Staffel 02"))
        assertNull(root.at("Filme/Das Boot (1981)"))
        assertNotNull(root.at("Serien/Babylon Berlin/Staffel 01/S01E01 - Folge 1.json"))
    }

    @Test
    fun `the count trusts the stick read again, else what was found and deleted`() {
        val ids = setOf("a", "b", "c")
        // b was already gone (stale index), c could not be deleted.
        assertEquals(2, StickEraser.offStick(ids, onStick = setOf("c", "x"), found = 3, deleted = 1))
        // No fresh read: c and b were found, only b deleted; a was not on the stick at all.
        assertEquals(2, StickEraser.offStick(ids, onStick = null, found = 2, deleted = 1))
    }

    @Test
    fun `pictures someone put on the stick stay, a lone episode still goes with its season`() {
        val root = stick()
        root.at("Filme/Das Boot (1981)")!!.file("fanart.jpg", "x")
        // A still whose video went earlier (the stick was pulled between the deletes).
        root.at("Serien/Babylon Berlin/Staffel 02")!!.file("S02E05 - Folge 5.jpg", "x")
        erase(root, "m1", "e3")
        assertNotNull(root.at("Filme/Das Boot (1981)/fanart.jpg"))
        assertNull(root.at("Serien/Babylon Berlin/Staffel 02"))
    }
}
