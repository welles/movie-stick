package dev.welles.moviestick

import org.junit.Assert.assertTrue
import org.junit.Test

class BuildConfigTest {
    @Test
    fun defaultServerIsInTheHomeNetwork() {
        assertTrue(BuildConfig.DEFAULT_SERVER_URL.startsWith("http://10."))
    }
}
