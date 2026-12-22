package dev.welles.moviestick.data

import dev.welles.moviestick.data.api.ApiException
import dev.welles.moviestick.data.api.LoginRequest
import dev.welles.moviestick.data.api.LoginResponse
import dev.welles.moviestick.data.api.QuickConnectStartRequest
import dev.welles.moviestick.data.api.QuickConnectStartResponse
import dev.welles.moviestick.data.api.QuickConnectState
import dev.welles.moviestick.data.api.UserInfo
import dev.welles.moviestick.data.login.LoginBackend
import dev.welles.moviestick.data.login.LoginFlow
import dev.welles.moviestick.data.login.LoginStore
import dev.welles.moviestick.data.session.Account
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class LoginFlowTest {
    private class FakeStore : LoginStore {
        override var baseUrl = "http://server.test"
        override val deviceId = "dev-1"
        override val deviceName = "Tablet"
        var saved: Pair<String, Account>? = null
        var failSave = false
        override fun saveLogin(token: String, account: Account) {
            if (failSave) throw java.security.GeneralSecurityException("keystore")
            saved = token to account
        }
    }

    private class FakeBackend : LoginBackend {
        var loginAnswer: suspend () -> LoginResponse = { LoginResponse("t1", UserInfo("u1", "mama")) }
        /** One answer per poll; the last one repeats. */
        val polls = ArrayDeque<() -> QuickConnectState>()
        var pollCount = 0
        val logouts = mutableListOf<Pair<String, String>>()
        override suspend fun logoutAt(baseUrl: String, token: String) { logouts += baseUrl to token }
        override suspend fun login(request: LoginRequest) = loginAnswer()
        override suspend fun startQuickConnect(request: QuickConnectStartRequest) = QuickConnectStartResponse("qc-1", "123456")
        override suspend fun quickConnectState(id: String): QuickConnectState {
            pollCount++
            val next = if (polls.size > 1) polls.removeFirst() else polls.first()
            return next()
        }
    }

    private val store = FakeStore()
    private val backend = FakeBackend()
    private var loggedIn = 0

    private fun TestScope.flow() = LoginFlow(
        scope = this,
        backend = backend,
        store = store,
        awaitPendingLogout = {},
        onLoggedIn = { loggedIn++ },
        now = { testScheduler.currentTime },
        storeContext = kotlin.coroutines.EmptyCoroutineContext,
    )

    private fun unreachable() = ApiException("unreachable", "Der Server ist nicht erreichbar.")
    private val pending = QuickConnectState("pending")

    @Test
    fun passwordLoginSavesTheAccount() = runTest {
        val flow = flow()
        flow.loginWithPassword(" mama ", "geheim")
        runCurrent()
        assertEquals(LoginFlow.State.Idle, flow.state.value)
        assertEquals("t1" to Account("u1", "mama"), store.saved)
        assertEquals(1, loggedIn)
    }

    @Test
    fun loginAnsweredAfterTheAddressChangedIsNotKept() = runTest {
        val answer = CompletableDeferred<LoginResponse>()
        backend.loginAnswer = { answer.await() }
        val flow = flow()
        flow.loginWithPassword("mama", "geheim")
        runCurrent()
        store.baseUrl = "http://other.test"
        answer.complete(LoginResponse("t1", UserInfo("u1", "mama")))
        runCurrent()
        assertEquals(LoginFlow.State.Failed("Die Server-Adresse wurde geändert. Bitte erneut anmelden."), flow.state.value)
        assertNull(store.saved)
        assertEquals(0, loggedIn)
        assertEquals(listOf("http://server.test" to "t1"), backend.logouts)
    }

    @Test
    fun loginThatCannotBeStoredFails() = runTest {
        store.failSave = true
        val flow = flow()
        flow.loginWithPassword("mama", "geheim")
        runCurrent()
        assertEquals(LoginFlow.State.Failed("Die Anmeldung lässt sich auf diesem Gerät nicht sicher speichern."), flow.state.value)
        assertEquals(0, loggedIn)
        assertEquals(listOf("http://server.test" to "t1"), backend.logouts)
    }

    @Test
    fun quickConnectWaitsThroughHiccupsUntilConfirmed() = runTest {
        backend.polls.addAll(listOf(
            { pending },
            { throw unreachable() },
            { throw ApiException("http_502", "Fehler", 502) },
            { QuickConnectState("authenticated", "t2", UserInfo("u2", "papa")) },
        ))
        val flow = flow()
        flow.startQuickConnect()
        runCurrent()
        assertEquals(LoginFlow.State.QuickConnect("123456"), flow.state.value)
        advanceUntilIdle()
        assertEquals(4, backend.pollCount)
        assertEquals(LoginFlow.State.Idle, flow.state.value)
        assertEquals("t2" to Account("u2", "papa"), store.saved)
    }

    @Test
    fun quickConnectStopsOnAClientError() = runTest {
        backend.polls.add { throw ApiException("not_found", "Unbekannte Anfrage.", 404) }
        val flow = flow()
        flow.startQuickConnect()
        advanceUntilIdle()
        assertEquals(LoginFlow.State.Failed("Unbekannte Anfrage."), flow.state.value)
        assertEquals(1, backend.pollCount)
    }

    @Test
    fun quickConnectExpiresWithTheServerOrAfterTenMinutes() = runTest {
        backend.polls.addAll(listOf({ pending }, { QuickConnectState("expired") }))
        val expired = flow()
        expired.startQuickConnect()
        advanceUntilIdle()
        assertEquals(LoginFlow.State.QuickConnectExpired, expired.state.value)

        // A server that stays unreachable does not keep the wait going forever.
        backend.polls.clear()
        backend.polls.add { throw unreachable() }
        val start = testScheduler.currentTime
        val unreachable = flow()
        unreachable.startQuickConnect()
        advanceUntilIdle()
        assertEquals(LoginFlow.State.QuickConnectExpired, unreachable.state.value)
        assertEquals(10 * 60_000L, testScheduler.currentTime - start)
    }

    @Test
    fun quickConnectEndsWhenTheAddressChanges() = runTest {
        backend.polls.add { pending }
        val flow = flow()
        flow.startQuickConnect()
        advanceTimeBy(5_000)
        store.baseUrl = "http://other.test"
        advanceUntilIdle()
        assertEquals(LoginFlow.State.Failed("Die Server-Adresse wurde geändert. Bitte erneut anmelden."), flow.state.value)
        assertEquals(2, backend.pollCount)
    }

    @Test
    fun cancelStopsPolling() = runTest {
        backend.polls.add { pending }
        val flow = flow()
        flow.startQuickConnect()
        advanceTimeBy(4_500)
        flow.cancel()
        advanceUntilIdle()
        assertEquals(LoginFlow.State.Idle, flow.state.value)
        assertEquals(2, backend.pollCount)
        assertNull(store.saved)
    }

    @Test
    fun cancelledPasswordLoginDoesNotLogIn() = runTest {
        val answer = CompletableDeferred<LoginResponse>()
        backend.loginAnswer = { answer.await() }
        val flow = flow()
        flow.loginWithPassword("mama", "geheim")
        runCurrent()
        assertEquals(LoginFlow.State.Busy, flow.state.value)
        flow.cancel()
        answer.complete(LoginResponse("t1", UserInfo("u1", "mama")))
        advanceUntilIdle()
        assertEquals(LoginFlow.State.Idle, flow.state.value)
        assertNull(store.saved)
        assertEquals(0, loggedIn)
    }
}
