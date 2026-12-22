package dev.welles.moviestick.ui

import dev.welles.moviestick.data.session.ServerAddress
import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dev.welles.moviestick.AppContainer
import dev.welles.moviestick.data.api.ApiException
import dev.welles.moviestick.data.api.Meta
import dev.welles.moviestick.data.session.Account
import dev.welles.moviestick.data.home.Place
import dev.welles.moviestick.data.stick.StickState
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.stateIn
import dev.welles.moviestick.data.db.ProgressEntity
import kotlinx.coroutines.launch

/** What the whole app shows: login, at home or away, the stick. */
class AppViewModel(private val container: AppContainer) : ViewModel() {
    val account: StateFlow<Account?> = container.session.account
    /** False while the stored login is still being read at start. */
    val accountLoaded: StateFlow<Boolean> = container.session.loaded
    val place: StateFlow<Place> = container.home.place
    val stick: StateFlow<StickState> = container.stick.state
    val serverUrl: StateFlow<String> = container.session.serverUrlFlow
    val deviceName: String = container.session.deviceName
    val meta: StateFlow<Meta?> = container.settings.meta
    val quality: StateFlow<String?> = container.settings.quality
    val languages: StateFlow<String?> = container.settings.languages

    fun effectiveQuality() = container.settings.effectiveQuality()
    fun effectiveLanguages() = container.settings.effectiveLanguages()
    fun setQuality(key: String) = container.settings.setQuality(key)
    fun setLanguages(key: String) = container.settings.setLanguages(key)

    fun stickChooser() = container.stick.chooseIntent()
    fun stickChosen(uri: Uri) = container.stick.choose(uri)
    fun refreshStick() = container.stick.refresh()
    fun checkHome() = container.home.check()

    /** Position and "watched" of the logged-in account (spec 3.5), by title. */
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    val progress: StateFlow<Map<String, ProgressEntity>> = container.session.account
        .flatMapLatest { container.progress.observe(it?.userId ?: "") }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyMap())

    /** "Als gesehen/ungesehen markieren"; synced right away at home. */
    fun mark(itemId: String, watched: Boolean) {
        val accountId = container.session.account.value?.userId ?: ""
        container.scope.launch {
            container.progress.mark(accountId, itemId, watched)
            container.syncProgress()
        }
    }

    /** The self-update (spec 3.6). */
    val update: StateFlow<dev.welles.moviestick.data.update.UpdateState> = container.updater.state
    /** A transfer to the stick runs: an update waits for it. */
    val transferring: StateFlow<Boolean> = container.downloads.status
        .map { it.transfer != null }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), false)
    fun installUpdate() = container.updater.install()
    fun checkUpdate() = container.updater.check()

    private val _messages = kotlinx.coroutines.flow.MutableSharedFlow<String>(extraBufferCapacity = 4)
    /** Short notes for a snackbar ("2 Titel gelöscht"). */
    val messages: kotlinx.coroutines.flow.SharedFlow<String> = _messages

    /** Deletions running or waiting. */
    private val _deleting = kotlinx.coroutines.flow.MutableStateFlow(0)
    val deleting: StateFlow<Boolean> = _deleting.map { it > 0 }.stateIn(viewModelScope, SharingStarted.Eagerly, false)

    /** "Vom Stick löschen" (spec 3.4); also away from home. One after another: the stick's scan lock queues them. */
    fun delete(ids: Set<String>) {
        if (ids.isEmpty()) return
        _deleting.update { it + 1 }
        container.scope.launch {
            try {
                val deleted = container.deleteFromStick(ids)
                _messages.tryEmit(
                    when {
                        deleted == ids.size -> if (deleted == 1) "Vom Stick gelöscht" else "$deleted Titel vom Stick gelöscht"
                        deleted == 0 -> "Löschen hat nicht geklappt. Ist der Stick eingesteckt?"
                        else -> "$deleted von ${ids.size} Titeln gelöscht"
                    },
                )
            } finally {
                _deleting.update { it - 1 }
            }
        }
    }

    /** A different server: the login belongs to the old one, so it ends there (best effort) and here before the
     *  address changes; the device token never goes to the new address. */
    /** False (nothing changed) if [url] is no http(s) address with a host. */
    fun setServerUrl(url: String): Boolean {
        val clean = ServerAddress.normalize(url) ?: return false
        val session = container.session
        if (clean != session.baseUrl) endLogin()
        session.setServerUrl(clean)
        container.home.check()
        return true
    }

    /** Logs out here at once, and on the server (also ends the Jellyfin session) in the background. */
    fun logout() = endLogin()

    /** Forgets the login immediately (the screen changes at once), then tells the server it was on, best effort:
     *  away from home or with a wrong address it would only wait. */
    private fun endLogin() {
        val session = container.session
        val token = session.token ?: return session.clearLogin()
        val server = session.baseUrl
        session.clearLogin()
        container.pendingLogout = container.scope.launch { container.api.logoutAt(server, token) }
    }

    /** The server no longer knows the device (it dropped the login, e.g. after Jellyfin ended the session on a
     *  later call): log in again. /api/auth/me does not ask Jellyfin itself, so a device removed there shows up with
     *  the next call that does. Only the login that was checked is cleared, not one made meanwhile. */
    fun checkSession() {
        val token = container.session.token ?: return
        viewModelScope.launch {
            try {
                container.api.me()
            } catch (e: ApiException) {
                if (e.needsLogin && container.session.token == token) container.session.clearLogin()
            }
        }
    }
}
