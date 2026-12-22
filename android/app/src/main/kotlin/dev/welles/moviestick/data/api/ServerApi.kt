package dev.welles.moviestick.data.api

import dev.welles.moviestick.data.download.ChunkReader
import dev.welles.moviestick.data.download.DownloadApi
import dev.welles.moviestick.data.login.LoginBackend
import dev.welles.moviestick.data.stick.StickItem
import io.ktor.client.plugins.HttpTimeoutConfig
import io.ktor.client.request.delete
import io.ktor.client.request.parameter
import io.ktor.client.request.prepareGet
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.encodeURLPathPart
import io.ktor.utils.io.readAvailable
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
class ServerApi(
    private val http: HttpClient,
    private val connection: ServerConnection,
    /** The server ended the login sent with a request (its token): from any call, so the login screen comes. */
    private val loginEnded: (token: String) -> Unit = {},
) : LoginBackend, DownloadApi, dev.welles.moviestick.data.progress.ProgressApi {

    /** True if this server answers within [timeoutMillis]: the device is at home (spec 6.1). Any answer is not
     *  enough: a captive portal or another device at the address must not count as home, as the token and the
     *  password go out to it next. Redirects are not followed (see [httpClient]). */
    override suspend fun isReachable(timeoutMillis: Long): Boolean = try {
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
    suspend fun logoutAt(baseUrl: String, token: String) {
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

    // Catalog (spec 3.2). sort: "added" (newest first) or "name".

    suspend fun movies(search: String?, sort: String, start: Int, limit: Int): Page<LibraryItem> = list("movies", search, sort, start, limit)
    suspend fun shows(search: String?, sort: String, start: Int, limit: Int): Page<LibraryItem> = list("shows", search, sort, start, limit)
    suspend fun collections(search: String?, sort: String, start: Int, limit: Int): Page<LibraryItem> = list("collections", search, sort, start, limit)

    private suspend fun list(kind: String, search: String?, sort: String, start: Int, limit: Int): Page<LibraryItem> = call {
        http.get(url("/api/library/$kind")) {
            common()
            search?.trim()?.takeIf { it.isNotEmpty() }?.let { parameter("search", it) }
            parameter("sort", sort)
            parameter("start", start)
            parameter("limit", limit)
        }
    }

    override suspend fun item(itemId: String): ItemDetails = call { http.get(url("/api/library/items/${segment(itemId)}")) { common() } }

    suspend fun seasons(seriesId: String): List<Season> = call { http.get(url("/api/library/shows/${segment(seriesId)}/seasons")) { common() } }

    override suspend fun collection(collectionId: String): CollectionDetails =
        call { http.get(url("/api/library/collections/${segment(collectionId)}")) { common() } }

    /** The address of a poster for an image loader (which sends [token] itself). */
    fun imageUrl(itemId: String, tag: String?, maxWidth: Int): String =
        url("/api/library/items/${segment(itemId)}/image?type=Primary&maxWidth=$maxWidth") + (tag?.let { "&tag=${segment(it)}" } ?: "")

    val token: String? get() = connection.token

    override suspend fun image(itemId: String, maxWidth: Int): ByteArray? = try {
        call<ByteArray> { http.get(url("/api/library/items/${segment(itemId)}/image?type=Primary&maxWidth=$maxWidth")) { common() } }
    } catch (e: ApiException) {
        if (e.status == 404) null else throw e
    }

    // Jobs (spec 3.2, 4.3).

    suspend fun estimate(itemId: String, quality: String, languages: String): Estimate = call {
        http.get(url("/api/jobs/estimate")) {
            common()
            parameter("itemId", itemId)
            parameter("quality", quality)
            parameter("languages", languages)
        }
    }

    suspend fun createJobs(request: CreateJobsRequest): CreateJobsResponse = call { http.post(url("/api/jobs")) { common(); json(request) } }

    override suspend fun jobs(): List<JobInfo> = call { http.get(url("/api/jobs")) { common() } }

    suspend fun cancelJob(jobId: String) {
        call<Unit> { http.delete(url("/api/jobs/${segment(jobId)}")) { common() } }
    }

    suspend fun retryJob(jobId: String): JobInfo = call { http.post(url("/api/jobs/${segment(jobId)}/retry")) { common() } }

    override suspend fun downloaded(jobId: String) {
        call<Unit> { http.post(url("/api/jobs/${segment(jobId)}/downloaded")) { common() } }
    }

    override suspend fun stickRemoved(itemIds: List<String>) {
        call<Unit> { http.post(url("/api/stick/removed")) { common(); json(RemovedRequest(itemIds)) } }
    }

    override suspend fun syncProgress(items: List<ProgressEntry>): List<ProgressState> =
        call { http.post(url("/api/progress")) { common(); json(ProgressSyncRequest(items)) } }

    override suspend fun progress(itemIds: List<String>): List<ProgressState> =
        call { http.get(url("/api/progress")) { common(); parameter("ids", itemIds.joinToString(",")) } }

    override suspend fun variantItem(variantId: String): StickItem =
        call { http.get(url("/api/variants/${segment(variantId)}/item")) { common() } }

    /** Streams the file: no overall time limit (a film takes minutes), but a stalled connection fails. Errors of
     *  [block] (the stick) come out as they are, errors of the network as [ApiException]. */
    override suspend fun <T> variantFile(variantId: String, offset: Long, block: suspend (partial: Boolean, reader: ChunkReader) -> T): T {
        try {
            return http.prepareGet(url("/api/variants/${segment(variantId)}/file")) {
                common()
                if (offset > 0) header(HttpHeaders.Range, "bytes=$offset-")
                timeout { requestTimeoutMillis = HttpTimeoutConfig.INFINITE_TIMEOUT_MS; socketTimeoutMillis = 60_000 }
            }.execute { response ->
                if (!response.status.isSuccess()) throw failure(response)
                val channel = response.bodyAsChannel()
                val reader = ChunkReader { buffer ->
                    try {
                        channel.readAvailable(buffer, 0, buffer.size)
                    } catch (e: Exception) {
                        if (e is kotlinx.coroutines.CancellationException) throw e
                        throw unreachable()
                    }
                }
                try {
                    block(response.status == HttpStatusCode.PartialContent, reader)
                } catch (e: Exception) {
                    if (e is kotlinx.coroutines.CancellationException) throw e
                    throw BlockFailure(e)
                }
            }
        } catch (e: BlockFailure) {
            throw e.cause
        } catch (e: ApiException) {
            throw e
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            throw unreachable()
        }
    }

    private class BlockFailure(override val cause: Exception) : Exception(cause)

    private fun unreachable() = ApiException("unreachable", "Der Server ist nicht erreichbar.")

    private fun segment(value: String) = value.encodeURLPathPart()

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
            throw unreachable()
        }
        if (!response.status.isSuccess()) throw failure(response)
        if (T::class == Unit::class) return Unit as T
        return try {
            response.body()
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            throw ApiException("bad_response", "Die Antwort des Servers ist unverständlich.")
        }
    }

    /** The server's error answer as an exception. */
    private suspend fun failure(response: HttpResponse): ApiException {
        val error = try {
            JsonFormat.decodeFromString<ApiError>(response.bodyAsText())
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            null
        }
        val exception = ApiException(
            error?.error?.ifEmpty { null } ?: "http_${response.status.value}",
            error?.message?.ifEmpty { null } ?: "Der Server hat einen Fehler gemeldet (${response.status.value}).",
            response.status.value,
        )
        if (exception.needsLogin) {
            response.call.request.headers[HttpHeaders.Authorization]?.removePrefix("Bearer ")?.let(loginEnded)
        }
        return exception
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
