package dev.welles.moviestick.data.api

import dev.welles.moviestick.data.login.LoginBackend
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.plugins.timeout
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.contentType
import io.ktor.http.isSuccess
import io.ktor.serialization.kotlinx.json.json
import kotlinx.serialization.json.Json

/** A failed call: [code] is the server's error code ("invalid_credentials", "jellyfin_session_ended", …) or
 *  "unreachable"; [message] is German and can be shown as it is. */
class ApiException(val code: String, override val message: String, val status: Int? = null) : Exception(message) {
    /** The device has to log in again. */
    val needsLogin: Boolean get() = status == 401 && code in setOf("not_logged_in", "jellyfin_session_ended")
}

/** Where and as whom the app talks to the server. */
interface ServerConnection {
    val baseUrl: String
    val token: String?
    val appVersion: String
}

/** The server's HTTP API (spec 4.4). Every call throws [ApiException] on failure. */
class ServerApi(private val http: HttpClient, private val connection: ServerConnection) : LoginBackend {

    /** True if this server answers within [timeoutMillis]: the device is at home (spec 6.1). Any answer is not
     *  enough: a captive portal or another device at the address must not count as home, as the token and the
     *  password go out to it next. Redirects are not followed (see [httpClient]). */
    suspend fun isReachable(timeoutMillis: Long = 3_000): Boolean = try {
        val response = http.get(url("/healthz")) { timeout { requestTimeoutMillis = timeoutMillis; connectTimeoutMillis = timeoutMillis } }
        response.status.value == 200 && JsonFormat.decodeFromString<Health>(response.bodyAsText()).status == "ok"
    } catch (e: Exception) {
        if (e is kotlinx.coroutines.CancellationException) throw e
        false
    }

    suspend fun meta(): Meta = call { http.get(url("/api/meta")) { common() } }

    override suspend fun login(request: LoginRequest): LoginResponse =
        call { http.post(url("/api/auth/login")) { common(); json(request) } }

    override suspend fun startQuickConnect(request: QuickConnectStartRequest): QuickConnectStartResponse =
        call { http.post(url("/api/auth/quickconnect")) { common(); json(request) } }

    override suspend fun quickConnectState(id: String): QuickConnectState =
        call { http.get(url("/api/auth/quickconnect/$id")) { common() } }

    suspend fun me(): MeResponse = call { http.get(url("/api/auth/me")) { common() } }

    suspend fun logout() {
        call<Unit> { http.post(url("/api/auth/logout")) { common() } }
    }

    /** Ends a login at the given server with its token (after the app has already forgotten it); best effort, short. */
    override suspend fun logoutAt(baseUrl: String, token: String) {
        try {
            http.post(baseUrl.trimEnd('/') + "/api/auth/logout") {
                header("X-App-Version", connection.appVersion)
                bearerAuth(token)
                timeout { requestTimeoutMillis = 5_000; connectTimeoutMillis = 3_000 }
            }
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
        }
    }

    private fun url(path: String) = connection.baseUrl.trimEnd('/') + path

    private fun HttpRequestBuilder.common() {
        header("X-App-Version", connection.appVersion)
        connection.token?.let { bearerAuth(it) }
    }

    private inline fun <reified T> HttpRequestBuilder.json(body: T) {
        contentType(ContentType.Application.Json)
        setBody(body)
    }

    private suspend inline fun <reified T> call(request: () -> HttpResponse): T {
        val response = try {
            request()
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            throw ApiException("unreachable", "Der Server ist nicht erreichbar.")
        }
        if (!response.status.isSuccess()) {
            val error = try {
                JsonFormat.decodeFromString<ApiError>(response.bodyAsText())
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                null
            }
            throw ApiException(
                error?.error?.ifEmpty { null } ?: "http_${response.status.value}",
                error?.message?.ifEmpty { null } ?: "Der Server hat einen Fehler gemeldet (${response.status.value}).",
                response.status.value,
            )
        }
        if (T::class == Unit::class) return Unit as T
        return try {
            response.body()
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            throw ApiException("bad_response", "Die Antwort des Servers ist unverständlich.")
        }
    }

    companion object {
        val JsonFormat = Json { ignoreUnknownKeys = true; explicitNulls = false }

        /** The client for the app; tests pass their own engine. */
        fun httpClient(engine: io.ktor.client.engine.HttpClientEngine? = null): HttpClient {
            val configure: io.ktor.client.HttpClientConfig<*>.() -> Unit = {
                expectSuccess = false
                followRedirects = false
                install(ContentNegotiation) { json(JsonFormat) }
                install(HttpTimeout) { requestTimeoutMillis = 30_000; connectTimeoutMillis = 5_000 }
            }
            return if (engine != null) HttpClient(engine, configure) else HttpClient(io.ktor.client.engine.okhttp.OkHttp, configure)
        }
    }
}
