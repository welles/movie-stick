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
import java.time.Instant
import java.util.UUID

/** Where the stick stands. */
sealed interface StickState {
    /** No folder chosen yet (first start, or after "Stick wechseln"). */
    data object NotChosen : StickState

    /** A folder is chosen but not reachable: the stick is not plugged in. */
    data object Missing : StickState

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
) {
    private val prefs = context.getSharedPreferences("stick", Context.MODE_PRIVATE)
    private val resolver = context.contentResolver
    private val json = Json { ignoreUnknownKeys = true }
    private val scanning = Mutex()

    private val _state = MutableStateFlow<StickState>(if (treeUri == null) StickState.NotChosen else StickState.Missing)
    val state: StateFlow<StickState> = _state.asStateFlow()

    private val treeUri: Uri? get() = prefs.getString(KEY_TREE, null)?.let(Uri::parse)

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
        refresh()
    }

    fun forget() {
        treeUri?.let { runCatching { resolver.releasePersistableUriPermission(it, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION) } }
        prefs.edit().remove(KEY_TREE).apply()
        _state.value = StickState.NotChosen
    }

    /** Reads the stick again (start, plugged in, after a download). */
    fun refresh() {
        scope.launch { scan() }
    }

    suspend fun scan() = scanning.withLock {
        withContext(Dispatchers.IO) {
            val tree = treeUri ?: return@withContext run { _state.value = StickState.NotChosen }
            val top = SafStickNode.root(resolver, tree) ?: return@withContext run { _state.value = StickState.Missing }
            val writer = SafStickWriter(resolver, tree)
            val root = runCatching { top.child(StickIndexer.ROOT) ?: writer.createDirectory(top, StickIndexer.ROOT) }.getOrNull()
                ?: return@withContext run { _state.value = StickState.Missing }
            val stickId = stickIdOf(root, writer)

            // The last known content at once, then the fresh one.
            val (free, capacity) = space(tree)
            val cached = dao.get(stickId)?.let { runCatching { json.decodeFromString<StickContent>(it.contentJson) }.getOrNull() }
            val current = (_state.value as? StickState.Ready)?.content?.takeIf { it.stickId == stickId }
            _state.value = StickState.Ready(current ?: cached ?: StickContent(stickId), free, capacity, refreshing = true)

            val content = StickIndexer.index(root, stickId)
            dao.put(StickIndexEntity(stickId, json.encodeToString(StickContent.serializer(), content), System.currentTimeMillis()))
            _state.value = StickState.Ready(content, free, capacity, refreshing = false)
        }
    }

    private fun stickIdOf(root: StickNode, writer: StickWriter): String {
        root.child(StickIndexer.STICK_FILE)?.let { file ->
            runCatching { json.decodeFromString<StickInfo>(file.readText()).stickId }.getOrNull()?.let { return it }
        }
        val info = StickInfo(stickId = UUID.randomUUID().toString(), createdAt = Instant.now().toString())
        writer.writeText(root, StickIndexer.STICK_FILE, json.encodeToString(StickInfo.serializer(), info))
        return info.stickId
    }

    /** Free and total space of the stick, from its storage root (null if the provider does not say). */
    private fun space(tree: Uri): Pair<Long?, Long?> = runCatching {
        val rootId = DocumentsContract.getTreeDocumentId(tree).substringBefore(':')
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
