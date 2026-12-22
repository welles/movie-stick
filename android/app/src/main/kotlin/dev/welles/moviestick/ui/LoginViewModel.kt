package dev.welles.moviestick.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dev.welles.moviestick.AppContainer
import dev.welles.moviestick.data.login.LoginFlow
import kotlinx.coroutines.launch

/** The login screen's state; the logic is in [LoginFlow]. */
class LoginViewModel(container: AppContainer) : ViewModel() {
    /** Kept here, not in the screen: survives the screen leaving and coming back (app in the background, a home
     *  check that failed once). The password is not kept. */
    var username by mutableStateOf("")

    private val flow = LoginFlow(
        scope = viewModelScope,
        backend = container.api,
        store = container.session,
        awaitPendingLogout = { container.pendingLogout?.join() },
        logoutInBackground = { server, token ->
            container.pendingLogout = container.scope.launch { container.api.logoutAt(server, token) }
        },
        onLoggedIn = { container.home.check() },
    )
    val state = flow.state

    fun loginWithPassword(username: String, password: String) = flow.loginWithPassword(username, password)
    fun startQuickConnect() = flow.startQuickConnect()
    fun cancel() = flow.cancel()
    fun reset() = flow.reset()
}
