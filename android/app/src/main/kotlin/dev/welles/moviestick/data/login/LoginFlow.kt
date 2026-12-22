package dev.welles.moviestick.data.login

import dev.welles.moviestick.data.api.ApiException
import dev.welles.moviestick.data.api.LoginRequest
import dev.welles.moviestick.data.api.LoginResponse
import dev.welles.moviestick.data.api.QuickConnectStartRequest
import dev.welles.moviestick.data.api.QuickConnectStartResponse
import dev.welles.moviestick.data.api.QuickConnectState
import dev.welles.moviestick.data.api.UserInfo
import dev.welles.moviestick.data.session.Account
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/** The server calls a login needs (implemented by the server API). */
interface LoginBackend {
    suspend fun login(request: LoginRequest): LoginResponse
    suspend fun startQuickConnect(request: QuickConnectStartRequest): QuickConnectStartResponse
    suspend fun quickConnectState(id: String): QuickConnectState
}

/** Where a login is made and kept (implemented by the session store). */
interface LoginStore {
    val baseUrl: String
    val deviceId: String
    val deviceName: String
    /** Throws if the login cannot be stored safely (Keystore). */
    fun saveLogin(token: String, account: Account)
}

/** Login with the Jellyfin account (spec 3.1, 4.1): password or Quick Connect. */
class LoginFlow(
    private val scope: CoroutineScope,
    private val backend: LoginBackend,
    private val store: LoginStore,
    /** Waits for a logout still running in the background, so it cannot end the new login. */
    private val awaitPendingLogout: suspend () -> Unit,
    private val onLoggedIn: () -> Unit,
    /** Monotonic milliseconds: a changed wall clock does not shorten or stretch the wait. */
    private val now: () -> Long = { System.nanoTime() / 1_000_000 },
    private val pollMillis: Long = 2_000,
    /** As long as the server keeps the code, not forever if it stays unreachable. */
    private val quickConnectMillis: Long = 10 * 60_000,
) {
    sealed interface State {
        data object Idle : State
        data object Busy : State
        data class Failed(val message: String) : State
        /** Waiting for the code to be confirmed in another Jellyfin app. */
        data class QuickConnect(val code: String) : State
        data object QuickConnectExpired : State
    }

    private val _state = MutableStateFlow<State>(State.Idle)
    val state: StateFlow<State> = _state.asStateFlow()
    /** The running login (password or Quick Connect). */
    private var running: Job? = null

    fun loginWithPassword(username: String, password: String) {
        if (username.isBlank() || _state.value == State.Busy) return
        cancel()
        _state.value = State.Busy
        running = scope.launch {
            try {
                awaitPendingLogout()
                val server = store.baseUrl
                val result = backend.login(LoginRequest(store.deviceId, store.deviceName, username.trim(), password))
                done(result.token, result.user, server)
            } catch (e: ApiException) {
                _state.value = State.Failed(e.message)
            }
        }
    }

    fun startQuickConnect() {
        cancel()
        _state.value = State.Busy
        running = scope.launch {
            try {
                awaitPendingLogout()
                val server = store.baseUrl
                val start = backend.startQuickConnect(QuickConnectStartRequest(store.deviceId, store.deviceName))
                _state.value = State.QuickConnect(start.code)
                val until = now() + quickConnectMillis
                while (now() < until) {
                    delay(pollMillis)
                    if (store.baseUrl != server) return@launch addressChanged()
                    val state = try {
                        backend.quickConnectState(start.id)
                    } catch (e: ApiException) {
                        // A short hiccup (Wi-Fi, Jellyfin answering 5xx) does not end the wait: the server keeps the
                        // request (also a confirmed one) for the next poll.
                        if (e.code == "unreachable" || (e.status ?: 0) >= 500) continue else throw e
                    }
                    when (state.status) {
                        "authenticated" -> {
                            val token = state.token ?: throw badResponse()
                            val user = state.user ?: throw badResponse()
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

    /** Leaving the login on purpose: a running login ends without logging in, also one whose answer is still on
     *  its way. */
    fun cancel() {
        val wasRunning = running?.isActive == true
        running?.cancel()
        running = null
        val state = _state.value
        if (state is State.QuickConnect || state == State.QuickConnectExpired || (wasRunning && state == State.Busy)) _state.value = State.Idle
    }

    /** A fresh start when the login is opened again: no old error. */
    fun reset() {
        if (_state.value !is State.QuickConnect && _state.value != State.Busy) _state.value = State.Idle
    }

    /** [server] is the address the login was made at: a token from there is never kept for another address. */
    private fun done(token: String, user: UserInfo, server: String) {
        if (store.baseUrl != server) return addressChanged()
        try {
            store.saveLogin(token, Account(user.id, user.name))
        } catch (e: Exception) {
            // Keystore or keyset broken (GeneralSecurityException, IOException, ProviderException …).
            _state.value = State.Failed("Die Anmeldung lässt sich auf diesem Gerät nicht sicher speichern.")
            return
        }
        onLoggedIn()
        _state.value = State.Idle
    }

    private fun addressChanged() {
        _state.value = State.Failed("Die Server-Adresse wurde geändert. Bitte erneut anmelden.")
    }

    private fun badResponse() = ApiException("bad_response", "Die Antwort des Servers ist unverständlich.")
}
