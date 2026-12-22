package dev.welles.moviestick.data.download

import dev.welles.moviestick.data.stick.StickNode
import dev.welles.moviestick.data.stick.StickState
import dev.welles.moviestick.data.stick.StickWriter
import kotlinx.coroutines.flow.StateFlow
import kotlin.time.Duration

/** The stick, as the download runs need it (implemented by the stick repository). */
interface DownloadStick {
    val state: StateFlow<StickState>
    /** Reads the stick again; true if that worked (else the state may show the last known content). */
    suspend fun scan(): Boolean
    /** When the stick was last read completely (by anyone), 0 if not yet: the state shows that content then. */
    val lastRead: Long
    /** Something is written to the stick: what was read before no longer counts as fresh. */
    fun invalidate()
    fun refresh()
    /** The MovieStick folder and a writer, or null without a stick; throws if the stick cannot be set up. */
    fun openForWriting(): Pair<StickNode, StickWriter>?
    fun freeBytes(): Long?
    fun delete(uri: String): Boolean
}

/** Starts later runs (implemented by the scheduler). */
interface DownloadTrigger {
    fun now()
    fun later(delay: Duration)
    /** Whether the last job list had open jobs (stored). */
    var openJobs: Boolean
}

/** The login, as the download runs need it (implemented by the session store). */
interface DownloadSession {
    val deviceId: String
    val token: String?
    /** Reads the stored login if not done yet (blocking). */
    fun load()
}
