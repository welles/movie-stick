package dev.welles.moviestick.data.stick

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.storage.StorageManager
import android.os.storage.StorageVolume
import android.provider.DocumentsContract
import dev.welles.moviestick.data.db.StickIndexDao
import dev.welles.moviestick.data.db.StickIndexEntity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json

/** Where the stick stands. */
sealed interface StickState {
    /** No folder chosen yet (first start, or after "Stick wechseln"). */
    data object NotChosen : StickState
    /** A stick is chosen, but not read yet (start): neither missing nor known. */
    data object Reading : StickState

    /** A folder is chosen but not reachable: the stick is not plugged in. */
    data object Missing : StickState

    /** The stick is there but cannot be set up (write-protected or full, or its stick.json cannot be read). */
    data object NotWritable : StickState

    /** The stick is there but cannot be read (and nothing read earlier is known to show instead). */
    data object Unreadable : StickState

    data class Ready(
        val content: StickContent,
        val freeBytes: Long?,
        val capacityBytes: Long?,
        /** True while the stick is read again; [content] is the last known state until then. */
        val refreshing: Boolean,
    ) : StickState
}

/** The chosen stick folder and its content (spec 5). */
class StickRepository(
    private val context: Context,
    private val dao: StickIndexDao,
    private val scope: CoroutineScope,
) : dev.welles.moviestick.data.download.DownloadStick {
    private val prefs = context.getSharedPreferences("stick", Context.MODE_PRIVATE)
    private val resolver = context.contentResolver
    private val json = Json { ignoreUnknownKeys = true }
    private val scanning = Mutex()

    private val _state = MutableStateFlow<StickState>(if (treeUri == null) StickState.NotChosen else StickState.Reading)
    override val state: StateFlow<StickState> = _state.asStateFlow()

    private val treeUri: Uri? get() = prefs.getString(KEY_TREE, null)?.let(Uri::parse)

    /** The folder the current [StickState.Ready] was read from. */
    @Volatile
    private var readyTree: Uri? = null

    /** Whether the shown content was really read (before, or from the cache), not the empty placeholder of a
     *  first scan: only then it may stand in for a scan that failed. */
    @Volatile
    private var shownIsReal = false

    private val volumeCallback = object : StorageManager.StorageVolumeCallback() {
        override fun onStateChanged(volume: StorageVolume) = refresh()
    }

    init {
        context.getSystemService(StorageManager::class.java)
            .registerStorageVolumeCallback(context.mainExecutor, volumeCallback)
    }

    /** The system's folder picker: the user picks the stick (its top level). */
    fun chooseIntent(): Intent = Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).addFlags(
        Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION,
    )

    /** The folder the picker returned: kept with a lasting permission; MovieStick/ and stick.json are created. */
    fun choose(uri: Uri) {
        val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
        resolver.takePersistableUriPermission(uri, flags)
        treeUri?.takeIf { it != uri }?.let { old -> runCatching { resolver.releasePersistableUriPermission(old, flags) } }
        prefs.edit().putString(KEY_TREE, uri.toString()).apply()
        lastRead = 0
        refresh()
    }

    /** Under the scan lock: a running scan cannot publish the forgotten stick afterwards. */
    fun forget() {
        scope.launch {
            scanning.withLock {
                treeUri?.let { runCatching { resolver.releasePersistableUriPermission(it, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION) } }
                prefs.edit().remove(KEY_TREE).apply()
                lastRead = 0
                _state.value = StickState.NotChosen
            }
        }
    }

    /// A scan was asked for while one runs: one more afterwards covers all of them.
    private val pending = java.util.concurrent.atomic.AtomicBoolean(false)

    /** Reads the stick again (start, plugged in, after a download). Requests while a scan is waiting are merged. */
    override fun refresh() {
        if (!pending.compareAndSet(false, true)) return
        scope.launch {
            scanning.withLock {
                pending.set(false)
                scanSafely()
            }
        }
    }

    @Volatile
    override var lastRead = 0L
        private set

    override fun invalidate() {
        lastRead = 0
    }

    override suspend fun scan(): Boolean = scanning.withLock { scanSafely() }

    /** A stick can vanish or refuse writing at any moment (pulled out, write-protected, full): then it counts as
     *  missing, or keeps its last content, never crashes the app. */
    private suspend fun scanSafely(): Boolean {
        try {
            scanUnsafe()
            // Only content actually read counts (not "Missing", nor the cached content shown while reading).
            lastRead = if ((_state.value as? StickState.Ready)?.refreshing == false) System.currentTimeMillis() else 0
            return true
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            android.util.Log.w("StickRepository", "Reading the stick failed", e)
            // What is shown now is not freshly read.
            lastRead = 0
            // The last content only if it is of this stick (not of the one before "Stick wechseln").
            val ready = (_state.value as? StickState.Ready)?.takeIf { readyTree != null && readyTree == treeUri && shownIsReal }
            val present = SafStickNode.root(resolver, treeUri ?: Uri.EMPTY) != null
            _state.value = when {
                ready != null && present -> ready.copy(refreshing = false)
                present && e is StickNotWritableException -> StickState.NotWritable
                present -> StickState.Unreadable
                else -> StickState.Missing
            }
            return false
        }
    }

    private suspend fun scanUnsafe() {
        withContext(Dispatchers.IO) {
            val tree = treeUri ?: return@withContext run { _state.value = StickState.NotChosen }
            val top = SafStickNode.root(resolver, tree) ?: return@withContext run { _state.value = StickState.Missing }
            val (root, stickId) = StickSetup.prepare(top, SafStickWriter(resolver, tree))

            // The last known content at once, then the fresh one.
            val (free, capacity) = space(tree)
            val cached = dao.get(stickId)?.let { runCatching { json.decodeFromString<StickContent>(it.contentJson) }.getOrNull() }
            val current = (_state.value as? StickState.Ready)?.content?.takeIf { it.stickId == stickId }
            readyTree = tree
            shownIsReal = current != null || cached != null
            _state.value = StickState.Ready(current ?: cached ?: StickContent(stickId), free, capacity, refreshing = true)

            val content = StickIndexer.index(root, stickId)
            // Still there after reading: a stick pulled out mid-scan must not leave a truncated index.
            if (SafStickNode.root(resolver, tree) == null) throw java.io.IOException("The stick went away while it was read")
            dao.put(StickIndexEntity(stickId, json.encodeToString(StickContent.serializer(), content), System.currentTimeMillis()))
            shownIsReal = true
            _state.value = StickState.Ready(content, free, capacity, refreshing = false)
        }
    }

    /** The stick's MovieStick folder and a writer for it, for downloads; null if no stick is there. Throws
     *  [StickNotWritableException] or [StickUnreadableException] like a scan. */
    override fun openForWriting(): Pair<StickNode, StickWriter>? {
        val tree = treeUri ?: return null
        val top = SafStickNode.root(resolver, tree) ?: return null
        val writer = SafStickWriter(resolver, tree)
        return StickSetup.prepare(top, writer).root to writer
    }

    /** Deletes these titles from the stick (spec 3.4) and reads it again; under the scan lock, so no scan indexes a
     *  half-deleted title. The list shows them gone at once, not only after the rescan. Returns how many of [ids]
     *  are off the stick now (ones already gone count), 0 without a readable, writable stick. [tidy]: see
     *  [StickEraser.delete]. */
    suspend fun deleteTitles(ids: Set<String>, tidy: () -> Boolean = { true }): Int = scanning.withLock {
        withContext(Dispatchers.IO) {
            val first = _state.value as? StickState.Ready ?: return@withContext 0
            val firstTitles = first.content.titles.count { it.id in ids }
            lastRead = 0
            // Asked here, under the lock: a run starting from now on scans first, which waits for this deletion.
            val tidyUp = tidy()
            val deleted = mutableSetOf<String>()
            var now: Set<String>? = null
            // A second pass for titles still there after the rescan: a title may be on the stick twice (two folders of
            // one series after a rename), and the index knows only one copy at a time.
            for (pass in 1..2) {
                val ready = _state.value as? StickState.Ready ?: break
                val titles = ready.content.titles.filter { it.id in ids }
                if (titles.isEmpty()) break
                val (root, writer) = try {
                    openForWriting()
                } catch (e: Exception) {
                    null
                } ?: break
                val deletedNow = mutableSetOf<String>()
                try {
                    StickEraser.delete(root, writer, titles, ready.content.titles.map { it.id }.toSet() - ids, deletedNow, tidyUp)
                } catch (e: Exception) {
                    // Those deleted before the error still count.
                    android.util.Log.w("StickRepository", "Deleting failed", e)
                }
                deleted += deletedNow
                if (deletedNow.isEmpty()) break
                val left = ready.content.without(deletedNow)
                // Also in the cache: a rescan that fails keeps showing this.
                runCatching { dao.put(StickIndexEntity(left.stickId, json.encodeToString(StickContent.serializer(), left), System.currentTimeMillis())) }
                _state.value = ready.copy(content = left, refreshing = true)
                val read = scanSafely()
                now = (_state.value as? StickState.Ready)?.takeIf { read && !it.refreshing }?.content?.titles?.map { it.id }?.toSet()
                if (now == null || ids.none { it in now }) break
            }
            if (deleted.isEmpty()) scanSafely()
            // Read again: what is off the stick now (also titles whose files were already gone). Else what this did.
            val current = now ?: (_state.value as? StickState.Ready)?.takeIf { !it.refreshing && lastRead > 0 }?.content?.titles?.map { it.id }?.toSet()
            // Another stick meanwhile (changed or swapped): titles of the old one are not on it, which says nothing.
            val shownStick = (_state.value as? StickState.Ready)?.content?.stickId
            if (shownStick != null && shownStick != first.content.stickId) deleted.size
            else StickEraser.offStick(ids, current, firstTitles, deleted.size)
        }
    }

    /** Free bytes on the stick, null if unknown. */
    override fun freeBytes(): Long? = treeUri?.let { space(it).first }

    /** Deletes a file by its uri (an unfinished download from the index). */
    override fun delete(uri: String): Boolean =
        runCatching { DocumentsContract.deleteDocument(resolver, Uri.parse(uri)) }.getOrDefault(false)

    /** Free and total space of the stick (null if unknown): from its storage volume's folder (the tree's root id is
     *  the volume's uuid, e.g. "1234-ABCD"), else from the provider's roots, which apps may not be allowed to read. */
    private fun space(tree: Uri): Pair<Long?, Long?> {
        val rootId = runCatching { DocumentsContract.getTreeDocumentId(tree).substringBefore(':') }.getOrNull() ?: return null to null
        val volume = context.getSystemService(StorageManager::class.java).storageVolumes
            .firstOrNull { it.uuid.equals(rootId, ignoreCase = true) || (rootId == "primary" && it.isPrimary) }
        volume?.directory?.let { directory ->
            runCatching { android.os.StatFs(directory.path) }.getOrNull()?.let { return it.availableBytes to it.totalBytes }
        }
        return rootsSpace(tree, rootId)
    }

    private fun rootsSpace(tree: Uri, rootId: String): Pair<Long?, Long?> = runCatching {
        val roots = DocumentsContract.buildRootsUri(tree.authority!!)
        resolver.query(
            roots,
            arrayOf(DocumentsContract.Root.COLUMN_ROOT_ID, DocumentsContract.Root.COLUMN_AVAILABLE_BYTES, DocumentsContract.Root.COLUMN_CAPACITY_BYTES),
            null, null, null,
        )?.use { cursor ->
            while (cursor.moveToNext()) {
                if (cursor.getString(0) == rootId) {
                    return@runCatching (if (cursor.isNull(1)) null else cursor.getLong(1)) to (if (cursor.isNull(2)) null else cursor.getLong(2))
                }
            }
            null to null
        } ?: (null to null)
    }.getOrDefault(null to null)

    private companion object {
        const val KEY_TREE = "tree_uri"
    }
}
