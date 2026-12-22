package dev.welles.moviestick.data

import dev.welles.moviestick.data.stick.StickNotWritableException
import dev.welles.moviestick.data.stick.StickSetup
import dev.welles.moviestick.data.stick.StickUnreadableException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Test

class StickSetupTest {
    @Test
    fun newStickGetsItsFolderAndId() {
        val top = MemoryNode("USB")
        val prepared = StickSetup.prepare(top, MemoryWriter())
        assertEquals("MovieStick", prepared.root.name)
        assertNotNull(prepared.root.child("stick.json"))
        // Prepared again: the same id.
        assertEquals(prepared.stickId, StickSetup.prepare(top, MemoryWriter()).stickId)
    }

    @Test(expected = StickUnreadableException::class)
    fun unreadableStickFileIsNeverReplaced() {
        val top = MemoryNode("USB").apply { dir("MovieStick") { file("stick.json", "{ broken") } }
        StickSetup.prepare(top, MemoryWriter())
    }

    @Test(expected = StickNotWritableException::class)
    fun writeProtectedStickIsNotWritable() {
        StickSetup.prepare(MemoryNode("USB"), MemoryWriter(failing = true))
    }

    @Test
    fun emptyStickFileFromAFailedWriteIsReplaced() {
        val top = MemoryNode("USB").apply { dir("MovieStick") { file("stick.json", "") } }
        val prepared = StickSetup.prepare(top, MemoryWriter())
        assertEquals(36, prepared.stickId.length)
        assertEquals(prepared.stickId, StickSetup.prepare(top, MemoryWriter(failing = true)).stickId)
    }

    @Test
    fun existingStickNeedsNoWriting() {
        val top = MemoryNode("USB").apply {
            dir("MovieStick") { file("stick.json", """{"formatVersion":1,"stickId":"abc","createdAt":"x"}""") }
        }
        assertEquals("abc", StickSetup.prepare(top, MemoryWriter(failing = true)).stickId)
    }

    @Test
    fun folderInOtherCaseIsTheSameFolder() {
        val top = MemoryNode("USB").apply {
            dir("moviestick") { file("stick.json", """{"formatVersion":1,"stickId":"abc","createdAt":"x"}""") }
        }
        val prepared = StickSetup.prepare(top, MemoryWriter(failing = true))
        assertEquals("abc", prepared.stickId)
        assertEquals(1, top.children().size)
    }

    @Test(expected = StickNotWritableException::class)
    fun fileInTheFoldersPlaceIsNotWritable() {
        StickSetup.prepare(MemoryNode("USB").apply { file("MovieStick", "x") }, MemoryWriter())
    }
}
