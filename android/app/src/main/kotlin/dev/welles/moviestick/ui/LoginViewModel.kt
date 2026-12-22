package dev.welles.moviestick.ui

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dev.welles.moviestick.AppContainer
import dev.welles.moviestick.data.api.ApiException
import dev.welles.moviestick.data.api.LoginRequest
import dev.welles.moviestick.data.api.QuickConnectStartRequest
import dev.welles.moviestick.data.api.UserInfo
import dev.welles.moviestick.data.session.Account
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue

/** Login with the Jellyfin account (spec 3.1, 4.1): password or Quick Connect. */
class LoginViewModel(private val container: AppContainer) : ViewModel() {
    sealed interface State {
        data object Idle : State
        data object Busy : State
        data class Failed(val message: String) : State
        /** Waiting for the code to be confirmed in another Jellyfin app. */
        data class QuickConnect(val code: String) : State
        data object QuickConnectExpired : State
    }

    /** Kept here, not in the screen: survives the screen leaving and coming back (app in the background, a home
     *  check that failed once). The password is not kept. */
    var username by androidx.compose.runtime.mutableStateOf("")

    private val _state = MutableStateFlow<State>(State.Idle)
    val state: StateFlow<State> = _state.asStateFlow()
    private var polling: Job? = null

    fun loginWithPassword(username: String, password: String) {
        if (username.isBlank() || _state.value == State.Busy) return
        cancelQuickConnect()
        _state.value = State.Busy
        viewModelScope.launch {
            try {
                container.pendingLogout?.join()
                val session = container.session
                val server = session.baseUrl
                val result = container.api.login(LoginRequest(session.deviceId, session.deviceName, username.trim(), password))
                done(result.token, result.user, server)
            } catch (e: ApiException) {
                _state.value = State.Failed(e.message)
            }
        }
    }

    fun startQuickConnect() {
        cancelQuickConnect()
        _state.value = State.Busy
        polling = viewModelScope.launch {
            try {
                container.pendingLogout?.join()
                val session = container.session
                val server = session.baseUrl
                val start = container.api.startQuickConnect(QuickConnectStartRequest(session.deviceId, session.deviceName))
                _state.value = State.QuickConnect(start.code)
                // As long as the server keeps the code (10 min), not forever if it stays unreachable.
                val until = System.currentTimeMillis() + 10 * 60_000
                while (System.currentTimeMillis() < until && session.baseUrl == server) {
                    delay(2_000)
                    val state = try {
                        container.api.quickConnectState(start.id)
                    } catch (e: ApiException) {
                        // A short hiccup (Wi-Fi, Jellyfin answering 5xx) does not end the wait: the server keeps the request
                        // (also a confirmed one) for the next poll.
                        if (e.code == "unreachable" || (e.status ?: 0) >= 500) continue else throw e
                    }
                    when (state.status) {
                        "authenticated" -> {
                            val token = state.token ?: throw ApiException("bad_response", "Die Antwort des Servers ist unverständlich.")
                            val user = state.user ?: throw ApiException("bad_response", "Die Antwort des Servers ist unverständlich.")
                            return@launch done(token, user, server)
                        }
                        "expired" -> return@launch run { _state.value = State.QuickConnectExpired }
                    }
                }
                _state.value = State.QuickConnectExpired
            } catch (e: ApiException) {
                _state.value = State.Failed(e.message)
            }
        }
    }

    fun cancelQuickConnect() {
        val wasPolling = polling?.isActive == true
        polling?.cancel()
        polling = null
        val state = _state.value
        if (state is State.QuickConnect || state == State.QuickConnectExpired || (wasPolling && state == State.Busy)) _state.value = State.Idle
    }

    /** A fresh start when the login is opened again: no old error. */
    fun reset() {
        if (_state.value !is State.QuickConnect && _state.value != State.Busy) _state.value = State.Idle
    }

    /** [server] is the address the login was made at: a token from there is never kept for another address. */
    private fun done(token: String, user: UserInfo, server: String) {
        if (container.session.baseUrl != server) {
            _state.value = State.Failed("Die Server-Adresse wurde geändert. Bitte erneut anmelden.")
            return
        }
        try {
            container.session.saveLogin(token, Account(user.id, user.name))
        } catch (e: Exception) {
            // Keystore or keyset broken (GeneralSecurityException, IOException, ProviderException …).
            _state.value = State.Failed("Die Anmeldung lässt sich auf diesem Gerät nicht sicher speichern.")
            return
        }
        container.home.check()
        _state.value = State.Idle
    }
}
