package dev.welles.moviestick.data

import dev.welles.moviestick.data.api.ApiException
import dev.welles.moviestick.data.api.LoginRequest
import dev.welles.moviestick.data.api.ServerApi
import dev.welles.moviestick.data.api.ServerConnection
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class ServerApiTest {
    private val json = headersOf(HttpHeaders.ContentType, "application/json")
    private val connection = object : ServerConnection {
        override val baseUrl = "http://server.test"
        override val token: String? = "device-token"
        override val appVersion = "test"
    }

    @Test
    fun loginSendsTheDeviceAndReadsTheToken() = runTest {
        var sentBody = ""
        val engine = MockEngine { request ->
            sentBody = String((request.body as io.ktor.http.content.OutgoingContent.ByteArrayContent).bytes())
            assertEquals("/api/auth/login", request.url.encodedPath)
            respond("""{"token":"t1","user":{"id":"u1","name":"mama"},"extra":true}""", HttpStatusCode.OK, json)
        }
        val api = ServerApi(ServerApi.httpClient(engine), connection)
        val login = api.login(LoginRequest("dev-1", "Tablet", "mama", "geheim"))
        assertEquals("t1", login.token)
        assertEquals("mama", login.user.name)
        assertTrue(sentBody.contains("\"deviceId\":\"dev-1\""))
    }

    @Test
    fun serverErrorsBecomeApiExceptionsWithTheGermanMessage() = runTest {
        val engine = MockEngine {
            respond("""{"error":"jellyfin_session_ended","message":"Bitte neu anmelden."}""", HttpStatusCode.Unauthorized, json)
        }
        val api = ServerApi(ServerApi.httpClient(engine), connection)
        try {
            api.me()
            fail("no exception")
        } catch (e: ApiException) {
            assertEquals("jellyfin_session_ended", e.code)
            assertEquals("Bitte neu anmelden.", e.message)
            assertTrue(e.needsLogin)
        }
    }

    @Test
    fun theDeviceTokenIsSent() = runTest {
        val engine = MockEngine { request ->
            assertEquals("Bearer device-token", request.headers[HttpHeaders.Authorization])
            respond("""{"user":{"id":"u1","name":"mama"},"deviceName":"Tablet"}""", HttpStatusCode.OK, json)
        }
        assertEquals("Tablet", ServerApi(ServerApi.httpClient(engine), connection).me().deviceName)
    }

    @Test
    fun unreachableServerIsNotHome() = runTest {
        val engine = MockEngine { throw java.io.IOException("no route") }
        val api = ServerApi(ServerApi.httpClient(engine), connection)
        assertFalse(api.isReachable())
        try {
            api.meta()
            fail("no exception")
        } catch (e: ApiException) {
            assertEquals("unreachable", e.code)
        }
    }

    @Test
    fun onlyThisServerCountsAsHome() = runTest {
        suspend fun reachable(status: HttpStatusCode, body: String, headers: io.ktor.http.Headers = json) =
            ServerApi(ServerApi.httpClient(MockEngine { respond(body, status, headers) }), connection).isReachable()
        assertTrue(reachable(HttpStatusCode.OK, """{"status":"ok","version":"abc"}"""))
        // A captive portal or another device at the address.
        assertFalse(reachable(HttpStatusCode.OK, "<html>Login</html>", headersOf(HttpHeaders.ContentType, "text/html")))
        assertFalse(reachable(HttpStatusCode.OK, """{"status":"down"}"""))
        assertFalse(reachable(HttpStatusCode.Found, "", headersOf(HttpHeaders.Location, "http://portal.test/login")))
    }

    private suspend fun readAll(reader: dev.welles.moviestick.data.download.ChunkReader): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        val buffer = ByteArray(8)
        while (true) {
            val n = reader.read(buffer)
            if (n < 0) break
            out.write(buffer, 0, n)
        }
        return out.toByteArray()
    }

    @Test
    fun variantFileAsksForTheRestAndSaysWhetherItGotIt() = runTest {
        var range: String? = "unset"
        var status = HttpStatusCode.PartialContent
        val engine = MockEngine { request ->
            assertEquals("/api/variants/v%201/file", request.url.encodedPath)
            range = request.headers[HttpHeaders.Range]
            respond("rest of it".encodeToByteArray(), status)
        }
        val api = ServerApi(ServerApi.httpClient(engine), connection)
        val (partial, bytes) = api.variantFile("v 1", 10) { partial, reader -> partial to readAll(reader) }
        assertEquals("bytes=10-", range)
        assertTrue(partial)
        assertEquals("rest of it", bytes.decodeToString())

        status = HttpStatusCode.OK
        assertFalse(api.variantFile("v 1", 10) { partial, _ -> partial })
        api.variantFile("v 1", 0) { _, _ -> }
        assertEquals(null, range)
    }

    @Test
    fun variantFileErrorsComeAsApiExceptionsAndTheBlocksOwnUnchanged() = runTest {
        var status = HttpStatusCode.NotFound
        val engine = MockEngine { respond("""{"error":"not_found","message":"Gibt es nicht."}""", status, json) }
        val api = ServerApi(ServerApi.httpClient(engine), connection)
        try {
            api.variantFile("v1", 0) { _, _ -> }
            fail("no exception")
        } catch (e: ApiException) {
            assertEquals(404, e.status)
            assertEquals("not_found", e.code)
        }
        status = HttpStatusCode.OK
        try {
            api.variantFile("v1", 0) { _, _ -> throw java.io.IOException("stick gone") }
            fail("no exception")
        } catch (e: java.io.IOException) {
            assertEquals("stick gone", e.message)
        }
    }

    @Test
    fun anEndedLoginIsReportedWithTheTokenThatWasSent() = runTest {
        val ended = mutableListOf<String>()
        var code = "jellyfin_session_ended"
        val engine = MockEngine { respond("""{"error":"$code","message":"Bitte neu anmelden."}""", HttpStatusCode.Unauthorized, json) }
        val api = ServerApi(ServerApi.httpClient(engine), connection) { ended += it }
        runCatching { api.jobs() }
        assertEquals(listOf("device-token"), ended)
        code = "invalid_credentials"
        runCatching { api.jobs() }
        assertEquals(1, ended.size)
    }
}
