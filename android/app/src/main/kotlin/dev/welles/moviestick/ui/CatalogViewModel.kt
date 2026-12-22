package dev.welles.moviestick.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dev.welles.moviestick.AppContainer
import dev.welles.moviestick.data.api.ApiException
import dev.welles.moviestick.data.api.CreateJobsRequest
import dev.welles.moviestick.data.api.Estimate
import dev.welles.moviestick.data.api.ItemDetails
import dev.welles.moviestick.data.api.JobInfo
import dev.welles.moviestick.data.api.LibraryItem
import dev.welles.moviestick.data.api.Page
import dev.welles.moviestick.data.api.Season
import dev.welles.moviestick.data.download.DownloadStatus
import dev.welles.moviestick.data.home.Place
import dev.welles.moviestick.data.stick.StickState
import kotlinx.coroutines.Job
import androidx.compose.foundation.lazy.grid.LazyGridState
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/** Choosing from Jellyfin (spec 3.2): lists with search and sort, details, choosing for the stick, the jobs. */
class CatalogViewModel(private val container: AppContainer) : ViewModel() {
    enum class Section(val label: String) { Movies("Filme"), Series("Serien"), Collections("Sammlungen"), Jobs("Aufträge") }
    enum class Sort(val key: String, val label: String) { Added("added", "Neueste"), Name("name", "A–Z") }

    data class ListState(
        val items: List<LibraryItem> = emptyList(),
        val total: Int = 0,
        val loading: Boolean = false,
        val error: String? = null,
    ) {
        val hasMore: Boolean get() = items.size < total
    }

    /** An opened title: its details, and what choosing it would add. */
    data class Detail(
        val item: LibraryItem,
        val details: ItemDetails? = null,
        val estimate: Estimate? = null,
        val seasons: List<Season> = emptyList(),
        val seasonEstimates: Map<String, Estimate> = emptyMap(),
        val movies: List<LibraryItem> = emptyList(),
        val loading: Boolean = true,
        val error: String? = null,
    )

    /** Choosing [itemId] needs more space than the stick has left. */
    data class SpaceWarning(val itemId: String, val neededBytes: Long, val freeBytes: Long)

    var section by mutableStateOf(Section.Movies)
        private set
    var search by mutableStateOf("")
    /** The search the list was loaded with. */
    var searched = ""
        private set
    var sort by mutableStateOf(Sort.Added)
        private set

    /** The grid's scroll position, kept while the screen leaves (back from another app, stick briefly gone). */
    val gridState = LazyGridState()

    private val _list = MutableStateFlow(ListState())
    val list: StateFlow<ListState> = _list.asStateFlow()
    private var loading: Job? = null

    /** Opened titles, the last one shown (a movie opened from a collection lies on top of it). */
    val stack = mutableStateListOf<Detail>()

    private val _jobs = MutableStateFlow<List<JobInfo>>(emptyList())
    val jobs: StateFlow<List<JobInfo>> = _jobs.asStateFlow()
    val downloads: StateFlow<DownloadStatus> = container.downloads.status
    val stick: StateFlow<StickState> = container.stick.state

    private val _message = MutableStateFlow<String?>(null)
    /** A short note for the user (snackbar). */
    val message: StateFlow<String?> = _message.asStateFlow()
    private val _spaceWarning = MutableStateFlow<SpaceWarning?>(null)
    val spaceWarning: StateFlow<SpaceWarning?> = _spaceWarning.asStateFlow()

    fun imageUrl(itemId: String, tag: String?, maxWidth: Int) = container.api.imageUrl(itemId, tag, maxWidth)
    val token: String? get() = container.session.token

    fun select(section: Section) {
        if (section == this.section) return
        this.section = section
        stack.clear()
        reload()
    }

    fun sortBy(sort: Sort) {
        if (sort == this.sort) return
        this.sort = sort
        reload()
    }

    /** Whether the server is known to be this home's right now. Not while the home check is pending (back in the
     *  foreground): the device may be elsewhere, and the token must not go to another host at the address. The
     *  screen stays (list and scroll position) but asks nothing until it is known. Read from the home check itself,
     *  not pushed by the screen, so a poll restarting with the activity never sees a stale value. */
    val online: Boolean get() = container.home.place.value == Place.Home

    /** The home check answered "at home": loads what is missing. */
    fun wentOnline() {
        if (!online) return
        // Titles opened while it was not known.
        stack.filter { it.details == null }.forEach { loadDetail(it.item) }
        if (section == Section.Jobs) refreshJobs()
        else if ((_list.value.items.isEmpty() && !_list.value.loading) || search.trim() != searched) reload()
    }

    private fun notYet() {
        _message.value = "Einen Moment, die Verbindung wird noch geprüft"
    }

    /** The list from the start (new section, search or sort). */
    fun reload() {
        // Loaded once the check answered (an empty list loads then): not the old section's or sort's items meanwhile.
        if (!online) {
            loading?.cancel()
            _list.value = ListState()
            return
        }
        loading?.cancel()
        if (section == Section.Jobs) return refreshJobs()
        searched = search.trim()
        _list.value = ListState(loading = true)
        gridState.requestScrollToItem(0)
        loading = viewModelScope.launch { load(start = 0) }
    }

    /** The next page; [auto] (scrolled near the end) not after a failed one, only "Erneut versuchen" retries. */
    fun loadMore(auto: Boolean = false) {
        if (!online) return
        val state = _list.value
        if (auto && state.error != null) return
        if (state.loading || !state.hasMore || loading?.isActive == true) return
        _list.update { it.copy(loading = true, error = null) }
        loading = viewModelScope.launch { load(start = state.items.size) }
    }

    private suspend fun load(start: Int) {
        val api = container.api
        // The text the list was loaded with: typing before the next search starts must not mix pages.
        val query = searched.ifEmpty { null }
        try {
            val page: Page<LibraryItem> = when (section) {
                Section.Movies -> api.movies(query, sort.key, start, PAGE)
                Section.Series -> api.shows(query, sort.key, start, PAGE)
                Section.Collections -> api.collections(query, sort.key, start, PAGE)
                Section.Jobs -> return
            }
            // A title added meanwhile shifts the pages: no item twice (the grid keys by id).
            _list.update { ListState(((if (start == 0) emptyList() else it.items) + page.items).distinctBy { item -> item.id }, page.total) }
        } catch (e: ApiException) {
            _list.update { it.copy(loading = false, error = e.message) }
        }
    }

    /** Opens a title: from the list it replaces what is open (on the tablet the list stays beside the details), from
     *  a collection's list ([nested]) it goes on top, so "Zurück" leads back to the collection. */
    fun open(item: LibraryItem, nested: Boolean = false) {
        if (!nested) stack.clear()
        else if (stack.lastOrNull()?.item?.id == item.id) return
        stack += Detail(item)
        loadDetail(item)
    }

    fun back() {
        if (stack.isNotEmpty()) stack.removeAt(stack.lastIndex)
    }

    private fun loadDetail(item: LibraryItem) {
        if (!online) return
        viewModelScope.launch {
            val api = container.api
            val quality = container.settings.effectiveQuality()
            val languages = container.settings.effectiveLanguages()
            try {
                val details = api.item(item.id)
                var detail = Detail(item, details, loading = false)
                when (item.type) {
                    "series" -> {
                        val seasons = api.seasons(item.id)
                        detail = detail.copy(seasons = seasons)
                        update(item.id) { detail }
                        val estimates = seasons.associate { it.id to api.estimate(it.id, quality, languages) }
                        detail = detail.copy(seasonEstimates = estimates)
                    }
                    "collection" -> {
                        val collection = api.collection(item.id)
                        detail = detail.copy(movies = collection.items, estimate = api.estimate(item.id, quality, languages))
                    }
                    else -> detail = detail.copy(estimate = api.estimate(item.id, quality, languages))
                }
                update(item.id) { detail }
            } catch (e: ApiException) {
                update(item.id) { it.copy(loading = false, error = e.message) }
            }
        }
    }

    private fun update(itemId: String, change: (Detail) -> Detail) {
        val index = stack.indexOfLast { it.item.id == itemId }
        if (index >= 0) stack[index] = change(stack[index])
    }

    /** "Auf den Stick": warns first if the stick is too small for this and the open jobs (spec 3.2). */
    fun choose(itemId: String, estimate: Estimate?, force: Boolean = false) {
        if (!online) return notYet()
        _spaceWarning.value = null
        val free = (container.stick.state.value as? StickState.Ready)?.freeBytes
        val needed = (estimate?.estimatedBytes ?: 0) + _jobs.value.filter { it.isOpen }.sumOf { it.bytes }
        if (!force && free != null && needed > free) {
            _spaceWarning.value = SpaceWarning(itemId, needed, free)
            return
        }
        viewModelScope.launch {
            try {
                val created = container.api.createJobs(
                    CreateJobsRequest(itemId, container.settings.effectiveQuality(), container.settings.effectiveLanguages()),
                )
                _message.value = when (created.created.size) {
                    0 -> "Schon ausgewählt"
                    1 -> "Kommt auf den Stick"
                    else -> "${created.created.size} Titel kommen auf den Stick"
                }
                container.scheduler.now()
                refreshJobs()
                stack.toList().forEach { loadDetail(it.item) }
            } catch (e: ApiException) {
                _message.value = e.message
            }
        }
    }

    fun dismissSpaceWarning() {
        _spaceWarning.value = null
    }

    fun messageShown() {
        _message.value = null
    }

    fun refreshJobs() {
        if (!online) return
        viewModelScope.launch {
            try {
                val jobs = container.api.jobs()
                _jobs.value = jobs
                // Files got ready while no run waits for them (the next "later" run may be minutes away): start one,
                // at most once a minute.
                val now = System.currentTimeMillis()
                if (downloads.value.transfer == null && container.downloads.wouldTransfer(jobs) && now - lastKick > 60_000) {
                    lastKick = now
                    container.scheduler.now()
                }
            } catch (e: ApiException) {
                // Shown again with the next poll.
            }
        }
    }

    fun cancel(job: JobInfo) {
        if (!online) return notYet()
        viewModelScope.launch {
            try {
                container.downloads.cancel(job) { container.api.cancelJob(job.id) }
                refreshJobs()
            } catch (e: ApiException) {
                _message.value = e.message
            }
        }
    }

    /** A failed transfer is tried again here; a file the server could not make is made again there. */
    fun retry(job: JobInfo) {
        if (job.id in downloads.value.failed) return container.downloads.retry(job.id)
        if (!online) return notYet()
        viewModelScope.launch {
            try {
                container.api.retryJob(job.id)
                container.scheduler.now()
                refreshJobs()
            } catch (e: ApiException) {
                _message.value = e.message
            }
        }
    }

    private var lastKick = 0L

    init {
        // Another account or server: its library and play state are others, so nothing of the last one stays. The
        // screen loads again when it shows (after the login).
        viewModelScope.launch {
            combine(container.session.account, container.session.serverUrlFlow) { account, url -> account?.userId to url }
                .distinctUntilChanged()
                .drop(1)
                .collect {
                    loading?.cancel()
                    _list.value = ListState()
                    stack.clear()
                    _jobs.value = emptyList()
                    search = ""
                    searched = ""
                }
        }
    }

    private companion object {
        const val PAGE = 60
    }
}
