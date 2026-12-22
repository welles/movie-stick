package dev.welles.moviestick.data

import dev.welles.moviestick.data.api.ApiException
import dev.welles.moviestick.data.api.ProgressEntry
import dev.welles.moviestick.data.api.ProgressState
import dev.welles.moviestick.data.db.ProgressEntity
import dev.welles.moviestick.data.progress.ProgressApi
import dev.welles.moviestick.data.progress.ProgressRepository
import dev.welles.moviestick.data.progress.ProgressRules
import dev.welles.moviestick.data.progress.ProgressStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ProgressRepositoryTest {
    private val a = "a".repeat(32)
    private val b = "b".repeat(32)
    private val c = "c".repeat(32)
    private val now = 1_800_000_000_000L
    private val jellyfinTime = "2027-01-15T08:00:00.000Z"

    private class MemoryStore : ProgressStore {
        val rows = MutableStateFlow<Map<Pair<String, String>, ProgressEntity>>(emptyMap())
        override fun observe(accountId: String): Flow<List<ProgressEntity>> = rows.map { m -> m.values.filter { it.accountId == accountId } }
        override suspend fun get(accountId: String, itemId: String) = rows.value[accountId to itemId]
        override suspend fun dirty(accountId: String) = rows.value.values.filter { it.accountId == accountId && it.dirty }
        override suspend fun getAll(accountId: String, itemIds: List<String>) = itemIds.mapNotNull { rows.value[accountId to it] }
        override suspend fun put(entity: ProgressEntity) {
            rows.value = rows.value + ((entity.accountId to entity.itemId) to entity)
        }

        override suspend fun delete(accountId: String, itemId: String) {
            rows.value = rows.value - (accountId to itemId)
        }
    }

    private inner class FakeApi : ProgressApi {
        val sent = mutableListOf<List<ProgressEntry>>()
        val asked = mutableListOf<List<String>>()
        var answer: (ProgressEntry) -> ProgressState? = { ProgressState(it.itemId, it.positionSeconds, it.played, jellyfinTime, "app") }
        var jellyfin: Map<String, ProgressState> = emptyMap()
        var fail = false
        var during: suspend () -> Unit = {}

        override suspend fun syncProgress(items: List<ProgressEntry>): List<ProgressState> {
            if (fail) throw ApiException("unreachable", "weg")
            sent += items
            during()
            return items.mapNotNull(answer)
        }

        override suspend fun progress(itemIds: List<String>): List<ProgressState> {
            if (fail) throw ApiException("unreachable", "weg")
            asked += itemIds
            return itemIds.mapNotNull { jellyfin[it] }
        }
    }

    private val store = MemoryStore()
    private val api = FakeApi()
    private var clock = now
    private val repository = ProgressRepository(store, api) { clock }

    @Test
    fun changesGoToTheServerAndTakeItsTime() = runTest {
        repository.watched("u", a, 600, 6000)
        assertTrue(repository.sync("u", listOf(a)))
        val entry = api.sent.single().single()
        assertEquals(a, entry.itemId)
        assertEquals(600, entry.positionSeconds)
        assertEquals(ProgressRules.formatTime(now), entry.updatedAt)
        val stored = store.get("u", a)!!
        assertFalse(stored.dirty)
        assertEquals(ProgressRules.parseTime(jellyfinTime), stored.updatedAt)
        // Sent titles are not asked for again.
        assertTrue(api.asked.isEmpty())
    }

    @Test
    fun jellyfinsNewerStateWins() = runTest {
        repository.watched("u", a, 600, 6000)
        api.answer = { ProgressState(it.itemId, 1800, false, jellyfinTime, "jellyfin") }
        repository.sync("u", listOf(a))
        assertEquals(1800, store.get("u", a)!!.positionSeconds)
    }

    @Test
    fun aChangeDuringTheSyncStaysForTheNextOne() = runTest {
        repository.watched("u", a, 600, 6000)
        api.during = { clock += 10_000; repository.watched("u", a, 610, 6000) }
        repository.sync("u", listOf(a))
        val stored = store.get("u", a)!!
        assertEquals(610, stored.positionSeconds)
        assertTrue(stored.dirty)
    }

    @Test
    fun titlesTheAccountDoesNotSeeKeepTheirState() = runTest {
        repository.watched("u", a, 600, 6000)
        api.answer = { null }
        repository.sync("u", listOf(a))
        val stored = store.get("u", a)!!
        assertEquals(600, stored.positionSeconds)
        // Sent again later: once the account may see the title, Jellyfin gets it.
        assertTrue(stored.dirty)
    }

    @Test
    fun otherTitlesOnTheStickComeFromJellyfin() = runTest {
        api.jellyfin = mapOf(
            b to ProgressState(b, 1200, false, jellyfinTime, "jellyfin"),
            c to ProgressState(c, 0, false, null, "jellyfin"),
        )
        repository.sync("u", listOf(b, c, "not-an-id"))
        assertEquals(listOf(listOf(b, c)), api.asked)
        assertEquals(1200, store.get("u", b)!!.positionSeconds)
        // Nothing to keep for an untouched title.
        assertNull(store.get("u", c))
    }

    @Test
    fun aStateNotSentYetIsNotOverwrittenByJellyfin() = runTest {
        clock = 1_000 // A clock reset to 1970: not sent, kept here.
        repository.watched("u", b, 600, 6000)
        api.jellyfin = mapOf(b to ProgressState(b, 1200, false, jellyfinTime, "jellyfin"))
        repository.sync("u", listOf(b))
        assertTrue(api.sent.isEmpty())
        assertEquals(600, store.get("u", b)!!.positionSeconds)
    }

    @Test
    fun manyTitlesGoInChunks() = runTest {
        val ids = (0 until 450).map { it.toString().padStart(32, '0') }
        repository.sync("u", ids)
        assertEquals(listOf(200, 200, 50), api.asked.map { it.size })
    }

    @Test
    fun failureKeepsEverythingForLater() = runTest {
        repository.watched("u", a, 600, 6000)
        api.fail = true
        assertFalse(repository.sync("u", listOf(a)))
        assertTrue(store.get("u", a)!!.dirty)
    }

    @Test
    fun anotherLoginStopsTheSync() = runTest {
        repository.watched("u", a, 600, 6000)
        var current = true
        api.during = { current = false }
        assertFalse(repository.sync("u", listOf(a, b)) { current })
        // The answer came for the old login: not stored, and nothing more asked.
        assertTrue(store.get("u", a)!!.dirty)
        assertTrue(api.asked.isEmpty())
    }

    @Test
    fun progressWithoutALoginGoesToTheAccount() = runTest {
        repository.watched("", a, 600, 6000)
        repository.watched("", b, 700, 6000)
        repository.watched("", c, 800, 6000)
        // The account's own state: newer for b, older for c.
        store.put(ProgressEntity("u", b, 100, false, now + 5, dirty = false))
        store.put(ProgressEntity("u", c, 100, false, now - 5, dirty = false))
        repository.sync("u", emptyList())
        assertNull(store.get("", a))
        assertNull(store.get("", c))
        assertEquals(setOf(a, c), api.sent.flatten().map { it.itemId }.toSet())
        assertEquals(100, store.get("u", b)!!.positionSeconds)
        assertEquals(800, store.get("u", c)!!.positionSeconds)
    }

    @Test
    fun aChangeFromAResetClockIsSentOnceTheClockIsRight() = runTest {
        clock = 1_000
        repository.watched("u", a, 600, 6000)
        clock = now
        repository.sync("u", listOf(a))
        assertEquals(ProgressRules.formatTime(now), api.sent.single().single().updatedAt)
    }

    @Test
    fun progressIsPerAccount() = runTest {
        repository.watched("u", a, 600, 6000)
        repository.sync("other", listOf(a))
        assertTrue(api.sent.isEmpty())
        assertNull(store.get("other", a))
    }
}
