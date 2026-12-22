package dev.welles.moviestick.data.progress

import dev.welles.moviestick.data.api.ProgressEntry
import dev.welles.moviestick.data.api.ProgressState
import dev.welles.moviestick.data.db.ProgressEntity
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** The server's progress calls (spec 4.4). */
interface ProgressApi {
    suspend fun syncProgress(items: List<ProgressEntry>): List<ProgressState>
    suspend fun progress(itemIds: List<String>): List<ProgressState>
}

/** Where the progress is kept (Room; a map in tests). */
interface ProgressStore {
    fun observe(accountId: String): Flow<List<ProgressEntity>>
    suspend fun get(accountId: String, itemId: String): ProgressEntity?
    suspend fun dirty(accountId: String): List<ProgressEntity>
    suspend fun getAll(accountId: String, itemIds: List<String>): List<ProgressEntity>
    suspend fun put(entity: ProgressEntity)
    suspend fun delete(accountId: String, itemId: String)
}

/** Position and "watched" per account (spec 3.5): kept here, synced with Jellyfin through the server at home. */
class ProgressRepository(
    private val store: ProgressStore,
    private val api: ProgressApi,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    /** Changes here, and storing a sync's answers: each reads and writes a row without another in between. */
    private val local = Mutex()
    private val syncing = Mutex()

    fun observe(accountId: String): Flow<Map<String, ProgressEntity>> = store.observe(accountId).map { list -> list.associateBy { it.itemId } }

    suspend fun get(accountId: String, itemId: String): ProgressEntity? = store.get(accountId, itemId)

    /** Saves where playback stands; returns the stored state (null: nothing to store). */
    suspend fun watched(accountId: String, itemId: String, positionSeconds: Long, durationSeconds: Long): ProgressEntity? = local.withLock {
        val old = store.get(accountId, itemId)
        ProgressRules.watched(old, accountId, itemId, positionSeconds, durationSeconds, clock())?.also { store.put(it) }
    }

    suspend fun mark(accountId: String, itemId: String, watched: Boolean) = local.withLock {
        val old = store.get(accountId, itemId)
        ProgressRules.marked(old, accountId, itemId, watched, clock())?.let { store.put(it) }
    }

    /** Sends what changed here, then takes Jellyfin's state for the other titles on the stick (spec 3.5): per title
     *  the newer one wins (decided by the server). False if the server could not be asked. */
    suspend fun sync(
        accountId: String,
        stickItemIds: Collection<String>,
        /** False once another account logged in: the calls go with the current login, so the sync stops. */
        isCurrent: () -> Boolean = { true },
    ): Boolean = syncing.withLock {
        try {
            local.withLock { prepare(accountId) }
            val sent = mutableSetOf<String>()
            val dirty = local.withLock { store.dirty(accountId) }
                .filter { it.updatedAt >= ProgressRules.EARLIEST_MILLIS && ProgressRules.isJellyfinId(it.itemId) }
            for (chunk in dirty.chunked(MAX_ITEMS)) {
                if (!isCurrent()) return@withLock false
                val states = api.syncProgress(chunk.map { it.toEntry() }).associateBy { it.itemId }
                if (!isCurrent()) return@withLock false
                local.withLock {
                    for (entry in chunk) {
                        val current = store.get(accountId, entry.itemId)
                        // Changed during the call: the newer state goes with the next sync.
                        if (current == null || current.revision != entry.revision) continue
                        // No answer for it: the account does not see the title (yet). It keeps its state and stays to be
                        // sent, so Jellyfin gets it once the account may see the title.
                        val state = states[entry.itemId] ?: continue
                        store.put(ProgressRules.adopted(current, state, accountId))
                    }
                }
                sent += chunk.map { it.itemId }
            }
            val rest = stickItemIds.filter { it !in sent && ProgressRules.isJellyfinId(it) }.distinct()
            for (chunk in rest.chunked(MAX_ITEMS)) {
                val before = local.withLock { store.getAll(accountId, chunk) }.associateBy { it.itemId }
                if (!isCurrent()) return@withLock false
                val states = api.progress(chunk)
                if (!isCurrent()) return@withLock false
                local.withLock {
                    for (state in states) {
                        val current = store.get(accountId, state.itemId)
                        if (current?.revision != before[state.itemId]?.revision || current?.dirty == true) continue
                        if (current == null && !state.played && state.positionSeconds <= 0) continue
                        val next = ProgressRules.adopted(current, state, accountId)
                        if (next != current) store.put(next)
                    }
                }
            }
            true
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            false
        }
    }

    /** Before sending: what was watched without a login goes to this account (unless its own state for the title is
     *  newer), and changes made with a clock reset to before 2020 get the time now, once the clock is right again. */
    private suspend fun prepare(accountId: String) {
        if (accountId.isNotEmpty()) {
            for (row in store.dirty(NO_ACCOUNT)) {
                val own = store.get(accountId, row.itemId)
                // The newer state goes on (the server then decides against Jellyfin); an older one is dropped.
                if (own == null || row.updatedAt > own.updatedAt) {
                    store.put(row.copy(accountId = accountId, dirty = true, revision = (own?.revision ?: 0) + 1))
                }
                store.delete(NO_ACCOUNT, row.itemId)
            }
        }
        val now = clock()
        if (now < ProgressRules.EARLIEST_MILLIS) return
        for (row in store.dirty(accountId)) {
            if (row.updatedAt < ProgressRules.EARLIEST_MILLIS) store.put(row.copy(updatedAt = now, revision = row.revision + 1))
        }
    }

    private fun ProgressEntity.toEntry() = ProgressEntry(
        itemId = itemId,
        positionSeconds = positionSeconds,
        played = played,
        updatedAt = ProgressRules.formatTime(updatedAt),
        markedUnwatched = markedUnwatched,
    )

    private companion object {
        /** The server's limit per call. */
        const val MAX_ITEMS = 200
        /** Progress made without a login. */
        const val NO_ACCOUNT = ""
    }
}
