package dev.welles.moviestick.data

import dev.welles.moviestick.data.home.HomeMonitor
import dev.welles.moviestick.data.home.Place
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

class HomeMonitorTest {
    @Test
    fun followsTheServer() = runTest {
        var reachable = true
        val monitor = HomeMonitor(this, isServerReachable = { reachable })
        assertEquals(Place.Unknown, monitor.place.value)
        monitor.check()
        advanceUntilIdle()
        assertEquals(Place.Home, monitor.place.value)
        reachable = false
        monitor.check()
        advanceUntilIdle()
        assertEquals(Place.Away, monitor.place.value)
    }

    @Test
    fun checkDuringACheckRunsOnceMoreAfterIt() {
        val scope = TestScope(StandardTestDispatcher())
        val answers = ArrayDeque(listOf(CompletableDeferred<Boolean>(), CompletableDeferred()))
        var calls = 0
        val monitor = HomeMonitor(scope, isServerReachable = { answers[calls++].await() })

        monitor.check()
        scope.testScheduler.runCurrent()
        // The network changes while the first check still waits for the old network.
        monitor.check()
        monitor.check()
        scope.testScheduler.runCurrent()
        answers[0].complete(false)
        scope.testScheduler.runCurrent()
        answers[1].complete(true)
        scope.advanceUntilIdle()

        assertEquals(2, calls)
        assertEquals(Place.Home, monitor.place.value)
    }
}
