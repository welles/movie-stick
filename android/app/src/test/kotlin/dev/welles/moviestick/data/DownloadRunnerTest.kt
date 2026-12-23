package dev.welles.moviestick.data

import dev.welles.moviestick.data.api.ApiException
import dev.welles.moviestick.data.api.CollectionDetails
import dev.welles.moviestick.data.api.ItemDetails
import dev.welles.moviestick.data.api.JobInfo
import dev.welles.moviestick.data.download.ChunkReader
import dev.welles.moviestick.data.download.DownloadApi
import dev.welles.moviestick.data.download.DownloadRunner
import dev.welles.moviestick.data.download.DownloadSession
import dev.welles.moviestick.data.download.DownloadStick
import dev.welles.moviestick.data.download.DownloadTrigger
import dev.welles.moviestick.data.download.RunResult
import dev.welles.moviestick.data.stick.ItemMetadata
import dev.welles.moviestick.data.stick.StickIndexer
import dev.welles.moviestick.data.stick.StickItem
import dev.welles.moviestick.data.stick.StickNode
import dev.welles.moviestick.data.stick.StickState
import dev.welles.moviestick.data.stick.StickWriter
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.MessageDigest
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

class DownloadRunnerTest {
    private val device = "11111111-2222-3333-4444-555555555555"

    private fun bytesOf(id: String, size: Int = 200_000) = ByteArray(size) { (it + id.hashCode()).toByte() }
    private fun sha(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private inner class FakeApi : DownloadApi {
        var reachable = true
        val jobList = mutableListOf<JobInfo>()
        val files = mutableMapOf<String, ByteArray>()
        val items = mutableMapOf<String, StickItem>()
        /** Errors for a variant's file, or for every attempt up to a count (corrupt). */
        val fileErrors = mutableMapOf<String, ApiException>()
        val corruptTimes = mutableMapOf<String, Int>()
        /** Called for each chunk read (time passes); may throw (Wi-Fi drop). */
        var onChunk: (Int) -> Unit = {}
        val confirmed = mutableListOf<String>()

        fun add(id: String, name: String, state: String = "ready", size: Int = 200_000) {
            val bytes = bytesOf(id, size)
            files["v$id"] = bytes
            items["v$id"] = StickItem(
                item = ItemMetadata(jellyfinId = id, type = "movie", name = name, year = 2000),
                quality = "medium", sizeBytes = bytes.size.toLong(), sha256 = sha(bytes),
            )
            jobList += JobInfo("j$id", id, id, "movie", name, state = state, bytes = bytes.size.toLong(), variantId = "v$id")
        }

        override suspend fun isReachable(timeoutMillis: Long) = reachable
        override suspend fun jobs() = jobList.toList()
        var onVariantGone: () -> Unit = {}
        override suspend fun variantItem(variantId: String) = fileErrors[variantId]?.let { onVariantGone(); throw it } ?: items.getValue(variantId)
        override suspend fun <T> variantFile(variantId: String, offset: Long, block: suspend (Boolean, ChunkReader) -> T): T {
            fileErrors[variantId]?.let { throw it }
            val bytes = files.getValue(variantId).copyOfRange(offset.toInt(), files.getValue(variantId).size)
            val corruptLeft = corruptTimes[variantId] ?: 0
            if (corruptLeft > 0) {
                corruptTimes[variantId] = corruptLeft - 1
                bytes[bytes.size - 1] = (bytes[bytes.size - 1] + 1).toByte()
            }
            var position = 0
            var chunks = 0
            return block(offset > 0) { buffer ->
                if (position >= bytes.size) return@block -1
                onChunk(++chunks)
                val n = minOf(buffer.size, bytes.size - position, 16 * 1024)
                bytes.copyInto(buffer, 0, position, position + n)
                position += n
                n
            }
        }
        var stills: (String) -> ByteArray? = { null }
        val imageCalls = mutableListOf<String>()
        override suspend fun image(itemId: String, maxWidth: Int): ByteArray? { imageCalls += itemId; return stills(itemId) }
        override suspend fun item(itemId: String) = ItemDetails(itemId, "series", "Serie")
        override suspend fun collection(collectionId: String) = CollectionDetails(ItemDetails(collectionId, "collection", "S"), emptyList())
        var confirmFails = false
        override suspend fun downloaded(jobId: String) {
            if (confirmFails) throw ApiException("unreachable", "weg")
            confirmed += jobId
            jobList.replaceAll { if (it.id == jobId) it.copy(state = "downloaded") else it }
        }
        val removed = mutableListOf<String>()
        override suspend fun stickRemoved(itemIds: List<String>) { removed += itemIds }
    }

    /** Writes fail for names containing [refused] (a name the stick does not take). */
    private class PickyWriter(root: MemoryNode, private val refused: String?, private val full: Boolean) : StickWriter by MemoryWriter(root = root) {
        override fun createFile(parent: StickNode, name: String): StickNode {
            if (refused != null && name.contains(refused)) throw java.io.IOException("refused")
            if (full) throw java.io.IOException("write failed: ENOSPC (No space left on device)")
            return (parent as MemoryNode).file(name)
        }
    }

    private inner class FakeStick : DownloadStick {
        val root = MemoryNode("MovieStick")
        var present = true
        var free: Long? = null
        var refused: String? = null
        var fillsUp = false
        override val state = MutableStateFlow<StickState>(StickState.Reading)
        var stickId = "stick"
        var scanWorks = true
        var scans = 0
        override var lastRead = 0L
        override fun invalidate() { lastRead = 0 }
        override suspend fun scan(): Boolean {
            scans++
            if (!scanWorks) {
                lastRead = 0
                return false
            }
            state.value = if (present) StickState.Ready(StickIndexer.index(root, stickId), free, null, false) else StickState.Missing
            if (present) lastRead = now
            return true
        }
        override fun refresh() = Unit
        override fun openForWriting(): Pair<StickNode, StickWriter>? = if (present) root to PickyWriter(root, refused, fillsUp) else null
        override fun freeBytes() = free
        override fun delete(uri: String): Boolean {
            fun find(node: MemoryNode): MemoryNode? =
                if (node.uri == uri) node else node.children().firstNotNullOfOrNull { find(it as MemoryNode) }
            val node = find(root) ?: return false
            return root.parentOf(node)?.remove(node) ?: false
        }
    }

    private class FakeTrigger : DownloadTrigger {
        var nows = 0
        val laters = mutableListOf<Duration>()
        override fun now() { nows++ }
        override fun later(delay: Duration) { laters += delay }
        override var openJobs = false
    }

    private val session = object : DownloadSession {
        override val deviceId = device
        override var token: String? = "t"
        override fun load() = Unit
    }

    private var now = 1_000_000_000L
    private val api = FakeApi()
    private val stick = FakeStick()
    private val trigger = FakeTrigger()
    private val runner = DownloadRunner(api, session, stick, trigger, clock = { now })

    @Test
    fun readyFilesGoOnTheStickAndALaterRunWaitsForTheRest() = runTest {
        api.add("a", "Alpha")
        api.add("b", "Beta", state = "transcoding")
        assertEquals(RunResult.DONE, runner.run())
        assertEquals(listOf("ja"), api.confirmed)
        assertNotNull(stick.root.at("Filme/Alpha (2000)/item.json"))
        assertEquals(listOf(30.seconds), trigger.laters)
        assertNull(runner.status.value.paused)
    }

    @Test
    fun aCallerThatKeepsWaitingGetsWaitingAndOnlyAFallback() = runTest {
        api.add("b", "Beta", state = "queued")
        assertEquals(RunResult.WAITING, runner.run(keepWaiting = { true }))
        // No later run: it would replace (stop) the running worker.
        assertTrue(trigger.laters.isEmpty())
    }

    @Test
    fun awayFromHomeItLooksAgainOnlyWithOpenJobs() = runTest {
        api.reachable = false
        runner.run()
        assertEquals(DownloadRunner.AWAY, runner.status.value.paused)
        assertTrue(trigger.laters.isEmpty())

        api.reachable = true
        api.add("b", "Beta", state = "queued")
        runner.run()
        trigger.laters.clear()
        api.reachable = false
        runner.run()
        assertEquals(listOf(15.minutes), trigger.laters)
    }

    @Test
    fun aFileGoneFromTheCacheIsSkippedAndOtherErrorsFailOnlyThatTitle() = runTest {
        api.add("a", "Alpha")
        api.add("b", "Beta")
        api.add("c", "Gamma")
        api.fileErrors["va"] = ApiException("not_found", "weg", 404)
        api.fileErrors["vb"] = ApiException("broken", "Kaputt", 500)
        runner.run()
        assertEquals(listOf("jc"), api.confirmed)
        assertEquals(mapOf("jb" to "Kaputt"), runner.status.value.failed)
    }

    @Test
    fun aBrokenFileIsLoadedOnceMoreThenFails() = runTest {
        api.add("a", "Alpha")
        api.add("b", "Beta")
        api.corruptTimes["va"] = 1
        api.corruptTimes["vb"] = 2
        runner.run()
        assertEquals(listOf("ja"), api.confirmed)
        assertEquals(setOf("jb"), runner.status.value.failed.keys)
        // No part left of the failed one.
        assertTrue(stick.root.at("Filme/Beta (2000)")!!.children().isEmpty())
    }

    @Test
    fun aNameTheStickRefusesFailsThatTitleAndTheOthersGoOn() = runTest {
        api.add("a", "Alpha")
        api.add("b", "Beta")
        stick.refused = "Alpha"
        runner.run()
        assertEquals(listOf("jb"), api.confirmed)
        assertEquals(setOf("ja"), runner.status.value.failed.keys)
    }

    @Test
    fun aPulledStickPausesTheRun() = runTest {
        api.add("a", "Alpha")
        stick.present = false
        runner.run()
        assertEquals(DownloadRunner.INSERT, runner.status.value.paused)
        assertTrue(api.confirmed.isEmpty())
    }

    @Test
    fun aFullStickPausesAndBlocksKicksOnlyForAWhile() = runTest {
        api.add("a", "Alpha")
        stick.free = 1_000
        runner.run()
        assertEquals(DownloadRunner.FULL, runner.status.value.paused)
        assertFalse(runner.wouldTransfer(api.jobList))
        // Space may be freed unnoticed (on a computer): after a while the job list may start a run again.
        now += DownloadRunner.BLOCKING_PAUSE
        assertTrue(runner.wouldTransfer(api.jobList))
        stick.free = null
        runner.run()
        assertEquals(listOf("ja"), api.confirmed)
    }

    @Test
    fun cancellingAnInterruptedJobDeletesItsPart() = runTest {
        api.add("a", "Alpha")
        val folder = stick.root.dir("Filme").dir("Alpha (2000)")
        folder.file(StickIndexer.partName("Alpha (2000).mkv", device), "half")
        var told = false
        runner.cancel(api.jobList.single()) { told = true }
        assertTrue(told)
        assertTrue(folder.children().isEmpty())
        assertFalse(runner.wouldTransfer(api.jobList))
    }

    @Test
    fun aCancelTheServerRefusesLeavesTheJobToTransfer() = runTest {
        api.add("a", "Alpha")
        val folder = stick.root.dir("Filme").dir("Alpha (2000)")
        folder.file(StickIndexer.partName("Alpha (2000).mkv", device), "half")
        try {
            runner.cancel(api.jobList.single()) { throw ApiException("offline", "weg") }
        } catch (e: ApiException) {
            // expected
        }
        assertEquals(1, folder.children().size)
        assertTrue(runner.wouldTransfer(api.jobList))
    }

    @Test
    fun withoutLoginNothingHappens() = runTest {
        api.add("a", "Alpha")
        session.token = null
        runner.run()
        assertTrue(api.confirmed.isEmpty())
        assertTrue(trigger.laters.isEmpty())
    }

    @Test
    fun titlesMissingFromTheStickInUseAreReported() = runTest {
        api.add("a", "Alpha")
        runner.run()
        // Another, empty stick (or the folder deleted): Alpha can be chosen again.
        stick.root.children().toList().forEach { stick.root.remove(it as MemoryNode) }
        stick.stickId = "other"
        // The app reads a new stick by itself.
        stick.scan()
        runner.run()
        assertEquals(listOf("a"), api.removed)
    }

    @Test
    fun aFailedScanReportsNothing() = runTest {
        api.add("a", "Alpha")
        runner.run()
        stick.root.remove(stick.root.at("Filme")!!)
        stick.scanWorks = false
        // Something to transfer, so the run reads the stick, which fails: the old content is not fresh.
        api.add("c", "Gamma")
        runner.run()
        assertTrue(api.removed.isEmpty())
    }

    @Test
    fun aShortServerGapKeepsAForegroundWaitGoing() = runTest {
        api.add("b", "Beta", state = "transcoding")
        assertEquals(RunResult.WAITING, runner.run(keepWaiting = { true }))
        api.reachable = false
        repeat(DownloadRunner.MAX_MISSES - 1) {
            now += 30_000
            assertEquals(RunResult.WAITING, runner.run(keepWaiting = { true }))
        }
        assertTrue(trigger.laters.isEmpty())
        // Gone for longer (left home): a later run takes over.
        assertEquals(RunResult.DONE, runner.run(keepWaiting = { true }))
        assertEquals(listOf(15.minutes), trigger.laters)
    }

    @Test
    fun aStickFillingUpUnnoticedPausesInsteadOfFailingEveryTitle() = runTest {
        api.add("a", "Alpha")
        api.add("b", "Beta")
        stick.fillsUp = true
        runner.run()
        assertEquals(DownloadRunner.FULL, runner.status.value.paused)
        assertTrue(runner.status.value.failed.isEmpty())
        stick.fillsUp = false
        runner.run()
        assertEquals(listOf("ja", "jb"), api.confirmed)
    }

    @Test
    fun aNewProcessStillKnowsThereAreOpenJobs() = runTest {
        api.add("b", "Beta", state = "transcoding")
        runner.run()
        trigger.laters.clear()
        // The process died; the next one misses the server once.
        api.reachable = false
        DownloadRunner(api, session, stick, trigger, clock = { now }).run()
        assertEquals(listOf(15.minutes), trigger.laters)
    }

    @Test
    fun aRunOnTheRoadDoesNotWaitInTheForeground() = runTest {
        api.add("b", "Beta", state = "transcoding")
        runner.run()
        trigger.laters.clear()
        // Hours later, away from home, with the app open.
        now += 3 * 60 * 60 * 1000L
        api.reachable = false
        assertEquals(RunResult.DONE, runner.run(keepWaiting = { true }))
        assertEquals(listOf(15.minutes), trigger.laters)
    }

    @Test
    fun aWifiDropLateInALongTransferIsStillAGap() = runTest {
        api.add("a", "Alpha", size = 8 * 1024 * 1024)
        api.add("b", "Beta", state = "transcoding")
        var dropped = false
        api.onChunk = { chunk ->
            // Every chunk takes a while: the file takes longer than the gap window.
            now += 10_000
            if (chunk == 300 && !dropped) {
                dropped = true
                throw ApiException("unreachable", "weg")
            }
        }
        assertEquals(RunResult.WAITING, runner.run(keepWaiting = { true }))
        assertTrue(trigger.laters.isEmpty())
        // The next poll resumes and finishes it.
        runner.run(keepWaiting = { true })
        assertEquals(listOf("ja"), api.confirmed)
    }

    @Test
    fun aTitleThatDoesNotFitLeavesNoFolderAndWaitsForSpace() = runTest {
        api.add("a", "Alpha")
        stick.free = 1_000
        runner.run()
        assertNull(stick.root.at("Filme/Alpha (2000)"))
        api.fileErrors.clear()
        // Still full: not tried again (no variant asked for).
        api.fileErrors["va"] = ApiException("should_not_ask", "x", 500)
        runner.run()
        assertTrue(runner.status.value.failed.isEmpty())
        assertEquals(DownloadRunner.FULL, runner.status.value.paused)
        // Space freed: tried again.
        api.fileErrors.clear()
        stick.free = 100L * 1024 * 1024 * 1024
        runner.run()
        assertEquals(listOf("ja"), api.confirmed)
    }

    @Test
    fun pollsWithNothingToTransferDoNotReadTheStickEachTime() = runTest {
        api.add("b", "Beta", state = "transcoding")
        runner.run(keepWaiting = { true })
        val first = stick.scans
        repeat(5) {
            now += 30_000
            runner.run(keepWaiting = { true })
        }
        assertEquals(first, stick.scans)
        now += DownloadRunner.SCAN_INTERVAL
        runner.run(keepWaiting = { true })
        assertEquals(first + 1, stick.scans)
    }

    @Test
    fun aFileGoneFromTheCacheIsWaitedFor() = runTest {
        api.add("a", "Alpha")
        api.fileErrors["va"] = ApiException("gone", "weg", 404)
        // The server queues it again.
        api.onVariantGone = { api.jobList.replaceAll { if (it.id == "ja") it.copy(state = "queued") else it } }
        assertEquals(RunResult.DONE, runner.run())
        assertEquals(listOf(30.seconds), trigger.laters)
    }

    @Test
    fun aCancelledTitleThatDidNotFitNoLongerKeepsTheStickFull() = runTest {
        api.add("a", "Alpha", size = 2_000_000)
        api.add("b", "Beta", size = 1_000)
        stick.free = 64L * 1024 * 1024 + 500_000
        runner.run()
        assertEquals(listOf("jb"), api.confirmed)
        assertEquals(DownloadRunner.FULL, runner.status.value.paused)
        runner.cancel(api.jobList.first { it.id == "ja" }) { api.jobList.removeAll { it.id == "ja" } }
        runner.run()
        assertNull(runner.status.value.paused)
    }

    @Test
    fun aTitleThatDoesNotFitDoesNotMakeEveryPollReadTheStick() = runTest {
        api.add("a", "Alpha")
        api.add("b", "Beta", state = "transcoding")
        stick.free = 1_000
        runner.run(keepWaiting = { true })
        val first = stick.scans
        now += 30_000
        runner.run(keepWaiting = { true })
        assertEquals(first, stick.scans)
    }

    @Test
    fun cachedContentShownWhileReadingIsNotReported() = runTest {
        api.add("a", "Alpha")
        runner.run()
        // Plugged in again: the app shows the cached (here: empty) content while it reads the stick.
        stick.state.value = StickState.Ready(dev.welles.moviestick.data.stick.StickContent("stick"), null, null, refreshing = true)
        runner.run()
        assertTrue(api.removed.isEmpty())
    }

    private fun episodeOnStick(id: String, number: Int) {
        val season = stick.root.at("Serien/Babylon Berlin/Staffel 01")
            ?: stick.root.dir("Serien").dir("Babylon Berlin").dir("Staffel 01")
        season.file("S01E0$number - Folge $number.mkv", length = 10)
        season.file(
            "S01E0$number - Folge $number.json",
            """{"item":{"jellyfinId":"$id","type":"episode","name":"Folge $number","seriesId":"s9","seriesName":"Babylon Berlin","seasonNumber":1,"episodeNumber":$number},"sizeBytes":10,"sha256":"abc"}""",
        )
    }

    @Test
    fun episodesOnTheStickGetTheirStillsOnceTheServerAnswered() = runTest {
        episodeOnStick("e1", 1)
        episodeOnStick("e2", 2)
        api.stills = { id -> if (id == "e1") "still-e1".encodeToByteArray() else null }
        runner.run()
        assertEquals("still-e1", stick.root.at("Serien/Babylon Berlin/Staffel 01/S01E01 - Folge 1.jpg")!!.readText())
        assertNull(stick.root.at("Serien/Babylon Berlin/Staffel 01/S01E02 - Folge 2.jpg"))
        assertNotNull((stick.state.value as StickState.Ready).content.episodes("s9").first { it.id == "e1" }.posterUri)

        // e2 has none in Jellyfin: not asked again in this process.
        api.imageCalls.clear()
        now += 11.minutes.inWholeMilliseconds
        runner.run()
        assertTrue(api.imageCalls.isEmpty())
    }

    @Test
    fun aServerGoneDuringTheStillsMarksNothingAsDone() = runTest {
        episodeOnStick("e1", 1)
        episodeOnStick("e2", 2)
        api.stills = { throw ApiException("unreachable", "weg") }
        runner.run()
        assertEquals(1, api.imageCalls.size)

        api.stills = { id -> "still-$id".encodeToByteArray() }
        now += 11.minutes.inWholeMilliseconds
        runner.run()
        assertNotNull(stick.root.at("Serien/Babylon Berlin/Staffel 01/S01E01 - Folge 1.jpg"))
        assertNotNull(stick.root.at("Serien/Babylon Berlin/Staffel 01/S01E02 - Folge 2.jpg"))
    }

    @Test
    fun aStickFailingDuringTheStillsDoesNotEndTheRun() = runTest {
        episodeOnStick("e1", 1)
        api.add("b", "Beta", state = "transcoding")
        api.stills = { "still".encodeToByteArray() }
        stick.refused = ".jpg"
        assertEquals(RunResult.DONE, runner.run())
        // The files still being made get their later run; nothing shows as transferring.
        assertEquals(listOf(30.seconds), trigger.laters)
        assertNull(runner.status.value.transfer)

        // Not asked again before the pause, then written once the stick takes it.
        assertEquals(1, api.imageCalls.size)
        now += 5.minutes.inWholeMilliseconds
        runner.run()
        assertEquals(1, api.imageCalls.size)
        stick.refused = null
        now += 6.minutes.inWholeMilliseconds
        runner.run()
        assertNotNull(stick.root.at("Serien/Babylon Berlin/Staffel 01/S01E01 - Folge 1.jpg"))
    }

    @Test
    fun afterAServerErrorTheStillsWaitAndWithoutNewStillsTheStickIsNotReadAgain() = runTest {
        episodeOnStick("e1", 1)
        api.stills = { throw ApiException("broken", "Kaputt", 502) }
        runner.run()
        val scans = stick.scans
        assertEquals(1, api.imageCalls.size)

        // Within the pause: not asked, and nothing written, so no further read for the stills.
        now += 5.minutes.inWholeMilliseconds
        api.stills = { null }
        runner.run()
        assertEquals(1, api.imageCalls.size)
        assertEquals(scans, stick.scans)

        // After it: asked; Jellyfin has none, so the stick is not read again.
        now += 6.minutes.inWholeMilliseconds
        runner.run()
        assertEquals(2, api.imageCalls.size)
        assertEquals(scans + 1, stick.scans)
    }

    @Test
    fun anotherStickWithTheSameEpisodesIsAskedForAgain() = runTest {
        episodeOnStick("e1", 1)
        runner.run()
        assertEquals(1, api.imageCalls.size)

        stick.stickId = "other"
        now += 11.minutes.inWholeMilliseconds
        runner.run()
        assertEquals(2, api.imageCalls.size)
    }
}
