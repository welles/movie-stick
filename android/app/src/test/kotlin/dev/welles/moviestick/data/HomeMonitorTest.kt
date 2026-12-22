package dev.welles.moviestick.data

import dev.welles.moviestick.data.home.HomeMonitor
import dev.welles.moviestick.data.home.Place
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

class HomeMonitorTest {
    @Test
    fun followsTheServer() = runTest {
        var reachable = true
        val monitor = HomeMonitor(this, isServerReachable = { reachable })
        assertEquals(Place.Unknown, monitor.place.value)
        assertEquals(Place.Home, monitor.checkNow())
        reachable = false
        assertEquals(Place.Away, monitor.checkNow())
        assertEquals(Place.Away, monitor.place.value)
    }
}
