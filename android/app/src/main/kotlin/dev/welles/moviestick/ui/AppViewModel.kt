package dev.welles.moviestick.ui

import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dev.welles.moviestick.AppContainer
import dev.welles.moviestick.data.api.ApiException
import dev.welles.moviestick.data.session.Account
import dev.welles.moviestick.data.home.Place
import dev.welles.moviestick.data.stick.StickState
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

/** What the whole app shows: login, at home or away, the stick. */
class AppViewModel(private val container: AppContainer) : ViewModel() {
    val account: StateFlow<Account?> = container.session.account
    val place: StateFlow<Place> = container.home.place
    val stick: StateFlow<StickState> = container.stick.state
    val serverUrl: StateFlow<String> = container.session.serverUrlFlow
    val deviceName: String = container.session.deviceName

    fun stickChooser() = container.stick.chooseIntent()
    fun stickChosen(uri: Uri) = container.stick.choose(uri)
    fun refreshStick() = container.stick.refresh()
    fun checkHome() = container.home.check()

    fun setServerUrl(url: String) {
        container.session.setServerUrl(url)
        container.home.check()
    }

    /** Logs out on the server (also ends the Jellyfin session) and here; here even if the server cannot be reached. */
    fun logout() {
        viewModelScope.launch {
            try {
                container.api.logout()
            } catch (_: ApiException) {
            }
            container.session.clearLogin()
        }
    }

    /** The server no longer knows the device (removed in Jellyfin): log in again. */
    fun checkSession() {
        if (container.session.token == null) return
        viewModelScope.launch {
            try {
                container.api.me()
            } catch (e: ApiException) {
                if (e.needsLogin) container.session.clearLogin()
            }
        }
    }
}
