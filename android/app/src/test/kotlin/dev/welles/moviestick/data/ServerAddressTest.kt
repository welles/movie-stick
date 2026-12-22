package dev.welles.moviestick.data

import dev.welles.moviestick.data.session.ServerAddress
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ServerAddressTest {
    @Test
    fun acceptsHttpAddressesWithHost() {
        assertEquals("http://10.0.5.5:50230", ServerAddress.normalize(" http://10.0.5.5:50230/ "))
        assertEquals("https://moviestick.example", ServerAddress.normalize("https://moviestick.example"))
    }

    @Test
    fun rejectsEverythingElse() {
        listOf("", "10.0.5.5:50230", "ftp://10.0.5.5", "http://", "http://exa mple", "file:///sdcard").forEach {
            assertNull(it, ServerAddress.normalize(it))
        }
    }
}
