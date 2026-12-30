package app.tachimeowmi.accounts

import app.tachimeowmi.accounts.MeowmiMangaDexFollows.RemoteTitle
import kotlinx.coroutines.delay
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import java.net.URLEncoder

/**
 * Read-only MangaDex account client for the Follows screen.
 *
 * Sign-in uses the user's own personal API client (MangaDex's documented route for a single owner).
 * The password is sent once to MangaDex's sign-in address and is never stored or logged; only the
 * refresh token and the client id and secret are handed to [credentials]. Every request is checked
 * with [MeowmiMangaDexFollows.shouldSendAuth] before the account token is attached, so the token can
 * only go to the two MangaDex API hosts. Nothing here changes anything on the MangaDex account.
 *
 * The network is reached through [transport] so tests can supply canned replies.
 */
class MeowmiMangaDexApi(
    private val transport: Transport,
    private val credentials: CredentialStore,
    private val userAgent: String,
    private val nowMillis: () -> Long = System::currentTimeMillis,
    private val pause: suspend (Long) -> Unit = { delay(it) },
) {

    fun interface Transport {
        suspend fun execute(request: Request): Response
    }

    /** What survives between app starts. Implementations must keep it encrypted and out of backups. */
    interface CredentialStore {
        fun load(): SavedCredentials?
        fun save(credentials: SavedCredentials)

        /** Forgets the refresh token only, so the user signs in again without retyping the client. */
        fun clearSession()
        fun clearAll()
    }

    /** Holds secrets, so it never prints them. */
    data class SavedCredentials(
        val clientId: String,
        val clientSecret: String,
        val refreshToken: String?,
    ) {
        override fun toString(): String = "SavedCredentials(redacted)"
    }

    /** May carry a password or token in [headers] or [form], so only the method and host are printed. */
    data class Request(
        val method: String,
        val url: String,
        val headers: Map<String, String> = emptyMap(),
        val form: Map<String, String> = emptyMap(),
    ) {
        override fun toString(): String = "Request($method ${url.substringBefore('?')})"
    }

    data class Response(
        val code: Int,
        val body: String,
        val headers: Map<String, String> = emptyMap(),
    ) {
        override fun toString(): String = "Response($code)"
    }

    /** Result of loading a public MangaDex custom list without authentication. */
    data class PublicListResult(
        val listId: String,
        val listName: String,
        val titles: List<RemoteTitle>,
    )

    /** Messages are fixed text: no reply body, address, token or password is ever placed in them. */
    sealed class MangaDexException(message: String) : Exception(message) {
        class SignInRequired : MangaDexException("Sign in to MangaDex again.")
        class InvalidCredentials : MangaDexException("MangaDex did not accept these sign-in details.")
        class ListNotFound : MangaDexException("That MangaDex list was not found or is private.")
        class RateLimited(val retryAtEpochSeconds: Long?) : MangaDexException("MangaDex asked the app to slow down.")
        class ServerError(val code: Int, val detail: String? = null) :
            MangaDexException(
                if (detail.isNullOrBlank()) {
                    "MangaDex returned an error ($code)."
                } else {
                    "MangaDex returned an error ($code): $detail"
                },
            )
        class BadResponse : MangaDexException("MangaDex sent a reply the app could not read.")
    }

    private var accessToken: String? = null
    private var accessTokenExpiresAtMillis: Long = 0L
    private var lastRequestAtMillis: Long? = null

    fun isSignedIn(): Boolean = credentials.load()?.refreshToken != null

    fun signOut() {
        accessToken = null
        accessTokenExpiresAtMillis = 0L
        credentials.clearAll()
    }

    /**
     * Signs in once with the account password and the user's own personal client. On success only
     * the refresh token and the client id and secret are saved; the password is not kept anywhere.
     */
    suspend fun signIn(username: String, password: String, clientId: String, clientSecret: String) {
        val user = username.trim()
        val id = clientId.trim()
        val secret = clientSecret.trim()
        if (user.isEmpty() || password.isEmpty() || id.isEmpty() || secret.isEmpty()) {
            throw MangaDexException.InvalidCredentials()
        }

        val response = sendTokenRequest(
            mapOf(
                "grant_type" to "password",
                "username" to user,
                "password" to password,
                "client_id" to id,
                "client_secret" to secret,
            ),
        )
        when (response.code) {
            in 200..299 -> Unit
            400, 401 -> throw MangaDexException.InvalidCredentials()
            else -> throw errorFor(response)
        }

        val reply = parseObject(response.body)
        val newAccessToken = reply.string("access_token")
        val refreshToken = reply.string("refresh_token")
        if (newAccessToken == null || refreshToken == null) throw MangaDexException.BadResponse()

        credentials.save(SavedCredentials(clientId = id, clientSecret = secret, refreshToken = refreshToken))
        rememberAccessToken(newAccessToken, reply.int("expires_in"))
    }

    /** True when the client id and secret are still saved, so signing in again needs only the name and password. */
    fun hasSavedClient(): Boolean = credentials.load() != null

    /** Signs in again after a session ended, reusing the client id and secret that are still saved. */
    suspend fun signInWithSavedClient(username: String, password: String) {
        val saved = credentials.load() ?: throw MangaDexException.SignInRequired()
        signIn(username, password, saved.clientId, saved.clientSecret)
    }

    /** Reading status of every title on the account: MangaDex ID to status value. One request. */
    suspend fun fetchStatuses(): Map<String, String> {
        val statuses = parseObject(authorizedGet("$API_URL/manga/status"))["statuses"]
        // MangaDex sends an empty list instead of an empty object when the account has no statuses.
        if (statuses !is JsonObject) return emptyMap()
        return statuses.mapNotNull { (id, value) ->
            (value as? JsonPrimitive)?.contentOrNull?.let { id to it }
        }.toMap()
    }

    /** Every followed title, [PAGE_SIZE] per request, stopping at MangaDex's collection limit. */
    suspend fun fetchFollows(): List<RemoteTitle> {
        val titles = mutableListOf<RemoteTitle>()
        var offset = 0
        while (offset < MAX_COLLECTION_WINDOW) {
            val limit = minOf(PAGE_SIZE, MAX_COLLECTION_WINDOW - offset)
            val url = "$API_URL/user/follows/manga?limit=$limit&offset=$offset&${param("includes[]", COVER_ART)}"
            val reply = parseObject(authorizedGet(url))
            val page = reply.array("data")
            if (page.isEmpty()) break
            titles += page.mapNotNull(::parseTitle)
            // Advance by what actually arrived, never by what was asked for.
            offset += page.size
            val total = reply.int("total") ?: break
            if (offset >= total) break
        }
        return titles
    }

    /** Name and cover for [ids], at most [PAGE_SIZE] per request. IDs that look wrong are skipped. */
    suspend fun fetchDetails(ids: List<String>): List<RemoteTitle> {
        return fetchDetailsBatched(ids, ::authorizedGet)
    }

    /**
     * Loads a public MangaDex custom list without sending any `Authorization` header. Validates
     * [listIdOrUrl] with [MeowmiMangaDexFollows.parseListId] before making any network request.
     */
    suspend fun fetchPublicList(listIdOrUrl: String): PublicListResult {
        val listId = MeowmiMangaDexFollows.parseListId(listIdOrUrl)
            ?: throw IllegalArgumentException("Enter a valid MangaDex list link or ID.")
        val reply = parseObject(publicGet("$API_URL/list/$listId", notFoundOn403Or404 = true))
        val data = reply["data"] as? JsonObject ?: throw MangaDexException.BadResponse()
        val listName = (data["attributes"] as? JsonObject)?.string("name")?.trim().orEmpty()
        val mangaIds = data.array("relationships")
            .mapNotNull { it as? JsonObject }
            .filter { it.string("type") == "manga" }
            .mapNotNull { MeowmiMangaDexFollows.normalizeId(it.string("id")) }
            .distinct()
        val titles = if (mangaIds.isEmpty()) emptyList() else fetchPublicDetails(mangaIds)
        return PublicListResult(
            listId = listId,
            listName = listName,
            titles = titles,
        )
    }

    /**
     * Name and cover for [ids] using unauthenticated public requests only. Never attaches an
     * `Authorization` header. Same batching and 400 split fallback as [fetchDetails].
     */
    suspend fun fetchPublicDetails(ids: List<String>): List<RemoteTitle> {
        return fetchDetailsBatched(ids) { url -> publicGet(url) }
    }

    private suspend fun fetchDetailsBatched(
        ids: List<String>,
        fetch: suspend (String) -> String,
    ): List<RemoteTitle> {
        val clean = ids.mapNotNull(MeowmiMangaDexFollows::normalizeId).distinct()
        val results = mutableListOf<RemoteTitle>()
        for (batch in MeowmiMangaDexFollows.chunkIds(clean)) {
            results += fetchDetailsBatchWithRetry(batch, fetch)
        }
        return results
    }

    private suspend fun fetchDetailsBatchWithRetry(
        batch: List<String>,
        fetch: suspend (String) -> String,
    ): List<RemoteTitle> {
        if (batch.isEmpty()) return emptyList()
        val query = buildList {
            add("limit=$PAGE_SIZE")
            add(param("includes[]", COVER_ART))
            // The API leaves adult titles out unless every rating is asked for by name.
            CONTENT_RATINGS.forEach { add(param("contentRating[]", it)) }
            batch.forEach { add(param("ids[]", it)) }
        }.joinToString("&")
        return try {
            parseObject(fetch("$API_URL/manga?$query")).array("data").mapNotNull(::parseTitle)
        } catch (e: MangaDexException.ServerError) {
            if (e.code != 400) throw e
            if (batch.size <= MIN_DETAIL_RETRY_CHUNK_SIZE) {
                // Skip unresolvable batches so the rest of the library still loads.
                return emptyList()
            }
            val mid = batch.size / 2
            fetchDetailsBatchWithRetry(batch.subList(0, mid), fetch) +
                fetchDetailsBatchWithRetry(batch.subList(mid, batch.size), fetch)
        }
    }

    private suspend fun publicGet(url: String, notFoundOn403Or404: Boolean = false): String {
        val response = send(Request("GET", url, mapOf(HEADER_USER_AGENT to userAgent)))
        if (notFoundOn403Or404 && (response.code == 403 || response.code == 404)) {
            throw MangaDexException.ListNotFound()
        }
        if (response.code !in 200..299) throw errorFor(response)
        return response.body
    }

    private suspend fun authorizedGet(url: String): String {
        // The token never leaves for an address that is not one of MangaDex's two API hosts.
        if (!MeowmiMangaDexFollows.shouldSendAuth(url)) {
            throw IllegalArgumentException("Refusing to send the MangaDex token to another address.")
        }

        var response = send(Request("GET", url, authHeaders(currentAccessToken(forceRefresh = false))))
        if (response.code == 401) {
            // The token ran out early: get one new token and try exactly once more.
            response = send(Request("GET", url, authHeaders(currentAccessToken(forceRefresh = true))))
            if (response.code == 401) {
                forgetSession()
                throw MangaDexException.SignInRequired()
            }
        }
        if (response.code !in 200..299) throw errorFor(response)
        return response.body
    }

    private suspend fun currentAccessToken(forceRefresh: Boolean): String {
        val cached = accessToken
        if (!forceRefresh && cached != null && nowMillis() < accessTokenExpiresAtMillis - EXPIRY_MARGIN_MILLIS) {
            return cached
        }

        val saved = credentials.load() ?: throw MangaDexException.SignInRequired()
        val refreshToken = saved.refreshToken ?: throw MangaDexException.SignInRequired()
        val response = sendTokenRequest(
            mapOf(
                "grant_type" to "refresh_token",
                "refresh_token" to refreshToken,
                "client_id" to saved.clientId,
                "client_secret" to saved.clientSecret,
            ),
        )
        when (response.code) {
            in 200..299 -> Unit
            400, 401 -> {
                forgetSession()
                throw MangaDexException.SignInRequired()
            }
            else -> throw errorFor(response)
        }

        val reply = parseObject(response.body)
        val newAccessToken = reply.string("access_token") ?: throw MangaDexException.BadResponse()
        // The sign-in service may hand out a replacement refresh token; keep the newest one.
        val newRefreshToken = reply.string("refresh_token")
        if (newRefreshToken != null && newRefreshToken != refreshToken) {
            credentials.save(saved.copy(refreshToken = newRefreshToken))
        }
        rememberAccessToken(newAccessToken, reply.int("expires_in"))
        return newAccessToken
    }

    private suspend fun sendTokenRequest(form: Map<String, String>): Response {
        return send(Request("POST", TOKEN_URL, mapOf(HEADER_USER_AGENT to userAgent), form))
    }

    /** Sends one request, keeping a small gap after the previous one so the app stays well under the limit. */
    private suspend fun send(request: Request): Response {
        val last = lastRequestAtMillis
        if (last != null) {
            val wait = MIN_REQUEST_GAP_MILLIS - (nowMillis() - last)
            if (wait > 0) pause(wait)
        }
        lastRequestAtMillis = nowMillis()
        return transport.execute(request)
    }

    private fun authHeaders(token: String): Map<String, String> {
        return mapOf(HEADER_USER_AGENT to userAgent, HEADER_AUTHORIZATION to "Bearer $token")
    }

    private fun rememberAccessToken(token: String, expiresInSeconds: Int?) {
        accessToken = token
        val lifetime = (expiresInSeconds ?: DEFAULT_TOKEN_LIFETIME_SECONDS).coerceAtLeast(0)
        accessTokenExpiresAtMillis = nowMillis() + lifetime * 1000L
    }

    private fun forgetSession() {
        accessToken = null
        accessTokenExpiresAtMillis = 0L
        credentials.clearSession()
    }

    /** A 429 is reported, never retried here: MangaDex blocks apps that keep asking after one. */
    private fun errorFor(response: Response): MangaDexException {
        if (response.code != 429) {
            return MangaDexException.ServerError(
                code = response.code,
                detail = extractSafeErrorDetail(response.body),
            )
        }
        val retryAt = response.headers.entries
            .firstOrNull { it.key.equals(HEADER_RETRY_AFTER, ignoreCase = true) }
            ?.value?.trim()?.toLongOrNull()
        return MangaDexException.RateLimited(retryAt)
    }

    private fun parseTitle(element: JsonElement): RemoteTitle? = MeowmiMangaDexFollows.parseMangaDexTitle(element)

    private fun parseObject(body: String): JsonObject {
        return try {
            json.parseToJsonElement(body) as? JsonObject
        } catch (_: SerializationException) {
            null
        } ?: throw MangaDexException.BadResponse()
    }

    private fun JsonObject.string(key: String): String? = (this[key] as? JsonPrimitive)?.contentOrNull

    private fun JsonObject.int(key: String): Int? {
        val value = this[key] as? JsonPrimitive ?: return null
        return value.intOrNull ?: value.longOrNull?.toInt()
    }

    private fun JsonObject.array(key: String): List<JsonElement> = (this[key] as? JsonArray).orEmpty()

    companion object {
        const val API_URL = "https://${MeowmiMangaDexFollows.API_HOST}"
        const val TOKEN_URL =
            "https://${MeowmiMangaDexFollows.AUTH_HOST}/realms/mangadex/protocol/openid-connect/token"
        const val PAGE_SIZE = MeowmiMangaDexFollows.PAGE_SIZE

        /** MangaDex does not serve anything past this many items of one collection. */
        const val MAX_COLLECTION_WINDOW = 10_000

        /** About three requests a second, under MangaDex's limit of roughly five. */
        const val MIN_REQUEST_GAP_MILLIS = 350L

        const val HEADER_AUTHORIZATION = "Authorization"
        const val HEADER_USER_AGENT = "User-Agent"
        const val HEADER_RETRY_AFTER = "X-RateLimit-Retry-After"

        private const val COVER_ART = "cover_art"
        private const val DEFAULT_TOKEN_LIFETIME_SECONDS = 900
        private const val EXPIRY_MARGIN_MILLIS = 30_000L
        private const val MIN_DETAIL_RETRY_CHUNK_SIZE = 25
        private const val MAX_ERROR_DETAIL_LENGTH = 160
        private val CONTENT_RATINGS = listOf("safe", "suggestive", "erotica", "pornographic")
        private val json = Json { ignoreUnknownKeys = true }

        private val BEARER_TOKEN_REGEX = Regex("(?i)bearer\\s+[A-Za-z0-9._~+/=-]+")
        private val JWT_REGEX = Regex("eyJ[A-Za-z0-9_-]*\\.[A-Za-z0-9_-]*\\.[A-Za-z0-9_-]*")
        private val LONG_THREE_PART_TOKEN_REGEX = Regex(
            "\\b[A-Za-z0-9_-]{10,}\\.[A-Za-z0-9_-]{10,}\\.[A-Za-z0-9_-]{10,}\\b",
        )
        private val URL_REGEX = Regex("(?i)\\b(?:https?|ftp)://\\S+")
        private val CONTROL_CHAR_REGEX = Regex("[\\u0000-\\u001F\\u007F]+")
        private val MULTI_SPACE_REGEX = Regex("\\s+")
        private val SECRET_ASSIGNMENT_REGEX = Regex(
            "(?i)(?:password|passwd|client_secret|refresh_token|access_token|secret|api_key)\\s*[:=]",
        )

        internal fun extractSafeErrorDetail(body: String): String? {
            if (body.isBlank()) return null
            val root = try {
                json.parseToJsonElement(body) as? JsonObject
            } catch (_: Exception) {
                null
            } ?: return null

            val firstError = (root["errors"] as? JsonArray)
                ?.firstOrNull() as? JsonObject
                ?: return null

            val raw = (firstError["detail"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
                ?: (firstError["title"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
                ?: return null

            if (SECRET_ASSIGNMENT_REGEX.containsMatchIn(raw)) return null

            val cleaned = raw
                .replace(BEARER_TOKEN_REGEX, "")
                .replace(JWT_REGEX, "")
                .replace(LONG_THREE_PART_TOKEN_REGEX, "")
                .replace(URL_REGEX, "")
                .replace(CONTROL_CHAR_REGEX, " ")
                .replace(MULTI_SPACE_REGEX, " ")
                .trim()

            if (cleaned.isEmpty()) return null
            return cleaned.take(MAX_ERROR_DETAIL_LENGTH).trim().ifEmpty { null }
        }

        /** One query piece with the name and value percent-encoded, square brackets included. */
        private fun param(name: String, value: String): String {
            return "${URLEncoder.encode(name, "UTF-8")}=${URLEncoder.encode(value, "UTF-8")}"
        }
    }
}
