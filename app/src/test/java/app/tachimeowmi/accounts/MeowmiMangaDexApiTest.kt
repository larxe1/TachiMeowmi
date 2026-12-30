package app.tachimeowmi.accounts

import app.tachimeowmi.accounts.MeowmiMangaDexApi.CredentialStore
import app.tachimeowmi.accounts.MeowmiMangaDexApi.MangaDexException
import app.tachimeowmi.accounts.MeowmiMangaDexApi.Request
import app.tachimeowmi.accounts.MeowmiMangaDexApi.Response
import app.tachimeowmi.accounts.MeowmiMangaDexApi.SavedCredentials
import app.tachimeowmi.accounts.MeowmiMangaDexApi.Transport
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import java.util.concurrent.TimeUnit

/**
 * Every reply here is canned and every name, password, secret, token and ID is made up. Nothing in
 * this file opens a connection or uses a real MangaDex account.
 */
class MeowmiMangaDexApiTest {

    private class FakeStore(var saved: SavedCredentials? = null) : CredentialStore {
        var saveCount = 0
        override fun load(): SavedCredentials? = saved
        override fun save(credentials: SavedCredentials) {
            saved = credentials
            saveCount++
        }
        override fun clearSession() {
            saved = saved?.copy(refreshToken = null)
        }
        override fun clearAll() {
            saved = null
        }
    }

    private class FakeTransport(private val handler: (Request) -> Response) : Transport {
        val requests = mutableListOf<Request>()
        override suspend fun execute(request: Request): Response {
            requests += request
            return handler(request)
        }
    }

    private class Harness(store: FakeStore = FakeStore(), handler: (Request) -> Response) {
        var now = 0L
        val waits = mutableListOf<Long>()
        val store = store
        val transport = FakeTransport(handler)
        val api = MeowmiMangaDexApi(
            transport = transport,
            credentials = store,
            userAgent = USER_AGENT,
            nowMillis = { now },
            pause = { millis ->
                waits += millis
                now += millis
            },
        )
        val gets get() = transport.requests.filter { it.method == "GET" }
        val posts get() = transport.requests.filter { it.method == "POST" }
    }

    private inline fun <reified T : Throwable> expectFailure(block: () -> Unit): T {
        try {
            block()
        } catch (e: Throwable) {
            if (e is T) return e
            throw e
        }
        throw AssertionError("Expected ${T::class.simpleName} but nothing was thrown")
    }

    private fun fakeId(n: Int): String = "${n.toString().padStart(8, '0')}-0000-4000-8000-000000000000"

    private fun tokenReply(access: String = ACCESS, refresh: String? = REFRESH, expiresIn: Int = 900): Response {
        val refreshPart = refresh?.let { ""","refresh_token":"$it"""" }.orEmpty()
        return Response(200, """{"access_token":"$access"$refreshPart,"expires_in":$expiresIn}""")
    }

    private fun titleJson(id: String, title: String): String {
        return """{"id":"$id","type":"manga","attributes":{"title":{"en":"$title"},"contentRating":"safe",""" +
            """"availableTranslatedLanguages":["en",null]},"relationships":[{"id":"a","type":"author"},""" +
            """{"id":"c","type":"cover_art","attributes":{"fileName":"cover-$title.jpg"}}]}"""
    }

    private fun pageReply(ids: List<String>, total: Int): Response {
        val data = ids.joinToString(",") { titleJson(it, "T${it.take(8).trimStart('0').ifEmpty { "0" }}") }
        return Response(200, """{"result":"ok","data":[$data],"limit":100,"total":$total}""")
    }

    private fun offsetOf(url: String): Int = Regex("[?&]offset=(\\d+)").find(url)!!.groupValues[1].toInt()

    private fun signedInStore() = FakeStore(SavedCredentials(CLIENT_ID, SECRET, REFRESH))

    private fun isTokenCall(request: Request) = request.url == MeowmiMangaDexApi.TOKEN_URL

    @Test
    fun `sign-in sends the password once and saves only the refresh token and the client`() = runTest {
        val h = Harness { tokenReply() }

        h.api.signIn("  $USERNAME ", PASSWORD, " $CLIENT_ID ", " $SECRET ")

        val request = h.transport.requests.single()
        request.method shouldBe "POST"
        request.url shouldBe MeowmiMangaDexApi.TOKEN_URL
        request.form shouldBe mapOf(
            "grant_type" to "password",
            "username" to USERNAME,
            "password" to PASSWORD,
            "client_id" to CLIENT_ID,
            "client_secret" to SECRET,
        )
        request.headers shouldBe mapOf("User-Agent" to USER_AGENT)

        h.store.saved shouldBe SavedCredentials(CLIENT_ID, SECRET, REFRESH)
        h.store.saveCount shouldBe 1
        h.api.isSignedIn() shouldBe true
        // The password is not part of anything that is kept.
        listOf(h.store.saved!!.clientId, h.store.saved!!.clientSecret, h.store.saved!!.refreshToken)
            .none { it == PASSWORD } shouldBe true
    }

    @Test
    fun `a blank field is refused before anything is sent`() = runTest {
        val h = Harness { error("nothing should be sent") }

        expectFailure<MangaDexException.InvalidCredentials> { h.api.signIn("", PASSWORD, CLIENT_ID, SECRET) }
        expectFailure<MangaDexException.InvalidCredentials> { h.api.signIn(USERNAME, "", CLIENT_ID, SECRET) }
        expectFailure<MangaDexException.InvalidCredentials> { h.api.signIn(USERNAME, PASSWORD, "  ", SECRET) }
        expectFailure<MangaDexException.InvalidCredentials> { h.api.signIn(USERNAME, PASSWORD, CLIENT_ID, "") }

        h.transport.requests.size shouldBe 0
        h.store.saved shouldBe null
    }

    @Test
    fun `rejected sign-in details save nothing and are reported without echoing them`() = runTest {
        val h = Harness { Response(401, """{"error":"invalid_grant","error_description":"$PASSWORD"}""") }

        val failure = expectFailure<MangaDexException.InvalidCredentials> {
            h.api.signIn(USERNAME, PASSWORD, CLIENT_ID, SECRET)
        }

        h.store.saved shouldBe null
        h.api.isSignedIn() shouldBe false
        h.transport.requests.size shouldBe 1
        listOf(PASSWORD, SECRET, USERNAME).none { it in failure.toString() } shouldBe true
    }

    @Test
    fun `a sign-in reply without a refresh token is not treated as signed in`() = runTest {
        val h = Harness { tokenReply(refresh = null) }

        expectFailure<MangaDexException.BadResponse> { h.api.signIn(USERNAME, PASSWORD, CLIENT_ID, SECRET) }

        h.store.saved shouldBe null
    }

    @Test
    fun `secrets never appear when a request, reply, saved sign-in or error is printed`() = runTest {
        val h = Harness { request ->
            if (isTokenCall(request)) tokenReply() else Response(500, "boom $ACCESS $REFRESH")
        }
        h.api.signIn(USERNAME, PASSWORD, CLIENT_ID, SECRET)
        val failure = expectFailure<MangaDexException.ServerError> { h.api.fetchStatuses() }

        val printed = buildList {
            addAll(h.transport.requests.map { it.toString() })
            add(h.store.saved.toString())
            add(Response(200, "$ACCESS $REFRESH").toString())
            add(failure.toString())
            add(failure.message.orEmpty())
        }

        listOf(PASSWORD, SECRET, REFRESH, ACCESS).forEach { secret ->
            printed.none { secret in it } shouldBe true
        }
        failure.code shouldBe 500
    }

    @Test
    fun `nothing is requested while signed out`() = runTest {
        val h = Harness { error("nothing should be sent") }

        expectFailure<MangaDexException.SignInRequired> { h.api.fetchStatuses() }
        expectFailure<MangaDexException.SignInRequired> { h.api.fetchFollows() }

        h.transport.requests.size shouldBe 0
    }

    @Test
    fun `250 follows take exactly three pages and the token only goes to the API host`() = runTest {
        val all = (0 until 250).map(::fakeId)
        val h = Harness(signedInStore()) { request ->
            if (isTokenCall(request)) {
                tokenReply()
            } else {
                val offset = offsetOf(request.url)
                pageReply(all.drop(offset).take(100), total = all.size)
            }
        }

        val follows = h.api.fetchFollows()

        follows.map { it.id } shouldBe all
        h.gets.map { offsetOf(it.url) } shouldBe listOf(0, 100, 200)
        h.gets.forEach { request ->
            MeowmiMangaDexFollows.shouldSendAuth(request.url) shouldBe true
            request.headers["Authorization"] shouldBe "Bearer $ACCESS"
            request.headers["User-Agent"] shouldBe USER_AGENT
            // Square brackets are percent-encoded; a raw one would fail the host check above.
            ("includes%5B%5D=cover_art" in request.url) shouldBe true
            ('[' in request.url) shouldBe false
        }
        // One refresh to get a token, then the three pages. Nothing else.
        h.posts.size shouldBe 1
        h.transport.requests.size shouldBe 4
    }

    @Test
    fun `a short page moves on by what arrived and an empty page ends the list`() = runTest {
        val all = (0 until 130).map(::fakeId)
        val h = Harness(signedInStore()) { request ->
            if (isTokenCall(request)) {
                tokenReply()
            } else {
                // The server hands back only 60 at a time even though 100 were asked for.
                pageReply(all.drop(offsetOf(request.url)).take(60), total = 1000)
            }
        }

        val follows = h.api.fetchFollows()

        follows.size shouldBe 130
        h.gets.map { offsetOf(it.url) } shouldBe listOf(0, 60, 120, 130)
    }

    @Test
    fun `a title reply is read for its name, cover, rating and languages`() = runTest {
        val body = """{"data":[""" +
            titleJson(fakeId(1), "Alpha") + "," +
            """{"id":"${fakeId(2)}","attributes":{"title":{"ja-ro":"Beta Roman"}}},""" +
            """{"id":"not-an-id","attributes":{"title":{"en":"Broken"}}},""" +
            """"just a string"],"total":4}"""
        val h = Harness(signedInStore()) { if (isTokenCall(it)) tokenReply() else Response(200, body) }

        val titles = h.api.fetchFollows()

        titles.size shouldBe 2
        titles[0] shouldBe MeowmiMangaDexFollows.RemoteTitle(
            id = fakeId(1),
            title = "Alpha",
            coverFileName = "cover-Alpha.jpg",
            contentRating = "safe",
            languages = listOf("en"),
        )
        // No English name: the first name MangaDex gives is used. No cover or rating is invented.
        titles[1] shouldBe MeowmiMangaDexFollows.RemoteTitle(id = fakeId(2), title = "Beta Roman")
    }

    @Test
    fun `reading statuses are read as a map and an empty account gives an empty map`() = runTest {
        var body = """{"result":"ok","statuses":{"${fakeId(1)}":"reading","${fakeId(2)}":"dropped"}}"""
        val h = Harness(signedInStore()) { if (isTokenCall(it)) tokenReply() else Response(200, body) }

        h.api.fetchStatuses() shouldBe mapOf(fakeId(1) to "reading", fakeId(2) to "dropped")

        body = """{"result":"ok","statuses":[]}"""
        h.api.fetchStatuses() shouldBe emptyMap()
        h.gets.all { it.url == "https://api.mangadex.org/manga/status" } shouldBe true
    }

    @Test
    fun `246 missing titles are fetched in three batches that ask for every content rating`() = runTest {
        val ids = (0 until 246).map(::fakeId)
        val h = Harness(signedInStore()) { request ->
            if (isTokenCall(request)) {
                tokenReply()
            } else {
                val asked = Regex("ids%5B%5D=([0-9a-f-]+)").findAll(request.url).map { it.groupValues[1] }.toList()
                pageReply(asked, total = asked.size)
            }
        }

        val details = h.api.fetchDetails(ids + listOf("bogus", ids.first()))

        details.map { it.id } shouldBe ids
        h.gets.map { Regex("ids%5B%5D=").findAll(it.url).count() } shouldBe listOf(100, 100, 46)
        h.gets.forEach { request ->
            MeowmiMangaDexFollows.shouldSendAuth(request.url) shouldBe true
            listOf("safe", "suggestive", "erotica", "pornographic").forEach { rating ->
                ("contentRating%5B%5D=$rating" in request.url) shouldBe true
            }
            ("limit=100" in request.url) shouldBe true
            ("bogus" in request.url) shouldBe false
        }
    }

    @Test
    fun `no details request is made when there is nothing to fetch`() = runTest {
        val h = Harness(signedInStore()) { error("nothing should be sent") }

        h.api.fetchDetails(emptyList()) shouldBe emptyList()
        h.api.fetchDetails(listOf("bogus")) shouldBe emptyList()

        h.transport.requests.size shouldBe 0
    }

    @Test
    fun `a token close to running out is replaced before the next request`() = runTest {
        var issued = 0
        val h = Harness { request ->
            if (isTokenCall(request)) {
                issued++
                tokenReply(access = "$ACCESS-$issued")
            } else {
                Response(200, """{"statuses":{}}""")
            }
        }
        h.api.signIn(USERNAME, PASSWORD, CLIENT_ID, SECRET)

        h.now = 100_000L
        h.api.fetchStatuses()
        h.gets.last().headers["Authorization"] shouldBe "Bearer $ACCESS-1"
        h.posts.size shouldBe 1

        // 900 seconds of life with 20 seconds left: inside the safety margin, so refresh first.
        h.now = 880_000L
        h.api.fetchStatuses()

        h.posts.size shouldBe 2
        h.posts.last().form shouldBe mapOf(
            "grant_type" to "refresh_token",
            "refresh_token" to REFRESH,
            "client_id" to CLIENT_ID,
            "client_secret" to SECRET,
        )
        h.gets.last().headers["Authorization"] shouldBe "Bearer $ACCESS-2"
    }

    @Test
    fun `a rejected token is refreshed once and the request is tried once more`() = runTest {
        var issued = 0
        var getCount = 0
        val h = Harness(signedInStore()) { request ->
            when {
                isTokenCall(request) -> {
                    issued++
                    tokenReply(access = "$ACCESS-$issued")
                }
                ++getCount == 1 -> Response(401, "{}")
                else -> Response(200, """{"statuses":{"${fakeId(1)}":"reading"}}""")
            }
        }

        h.api.fetchStatuses() shouldBe mapOf(fakeId(1) to "reading")

        h.transport.requests.map { it.method } shouldBe listOf("POST", "GET", "POST", "GET")
        h.gets.map { it.headers["Authorization"] } shouldBe listOf("Bearer $ACCESS-1", "Bearer $ACCESS-2")
        h.store.saved shouldBe SavedCredentials(CLIENT_ID, SECRET, REFRESH)
    }

    @Test
    fun `a token rejected twice ends the session, keeps the client and stops asking`() = runTest {
        val h = Harness(signedInStore()) { if (isTokenCall(it)) tokenReply() else Response(401, "{}") }

        expectFailure<MangaDexException.SignInRequired> { h.api.fetchStatuses() }

        h.transport.requests.map { it.method } shouldBe listOf("POST", "GET", "POST", "GET")
        // The client id and secret stay so the user only signs in again; the refresh token is gone.
        h.store.saved shouldBe SavedCredentials(CLIENT_ID, SECRET, null)
        h.api.isSignedIn() shouldBe false

        expectFailure<MangaDexException.SignInRequired> { h.api.fetchStatuses() }
        h.transport.requests.size shouldBe 4
    }

    @Test
    fun `a refused refresh ends the session without touching the API`() = runTest {
        val h = Harness(signedInStore()) { if (isTokenCall(it)) Response(400, "{}") else error("no API call") }

        expectFailure<MangaDexException.SignInRequired> { h.api.fetchFollows() }

        h.transport.requests.single().method shouldBe "POST"
        h.store.saved shouldBe SavedCredentials(CLIENT_ID, SECRET, null)
    }

    @Test
    fun `a replacement refresh token from the sign-in service is the one that is kept`() = runTest {
        val h = Harness(signedInStore()) { request ->
            if (isTokenCall(request)) tokenReply(refresh = "$REFRESH-next") else Response(200, """{"statuses":{}}""")
        }

        h.api.fetchStatuses()

        h.store.saved shouldBe SavedCredentials(CLIENT_ID, SECRET, "$REFRESH-next")
        h.store.saveCount shouldBe 1
    }

    @Test
    fun `being told to slow down is reported with the time to wait and is not retried`() = runTest {
        val h = Harness(signedInStore()) { request ->
            if (isTokenCall(request)) {
                tokenReply()
            } else {
                Response(429, "", mapOf("x-ratelimit-retry-after" to " 1798560000 "))
            }
        }

        val failure = expectFailure<MangaDexException.RateLimited> { h.api.fetchFollows() }

        failure.retryAtEpochSeconds shouldBe 1798560000L
        h.gets.size shouldBe 1
        // Still signed in: slowing down is not a sign-in problem.
        h.store.saved shouldBe SavedCredentials(CLIENT_ID, SECRET, REFRESH)
    }

    @Test
    fun `a blocked or failing server is reported and not retried`() = runTest {
        var code = 403
        val h = Harness(signedInStore()) { if (isTokenCall(it)) tokenReply() else Response(code, "") }

        expectFailure<MangaDexException.ServerError> { h.api.fetchStatuses() }.code shouldBe 403
        code = 429
        expectFailure<MangaDexException.RateLimited> { h.api.fetchStatuses() }.retryAtEpochSeconds shouldBe null

        h.gets.size shouldBe 2
    }

    @Test
    fun `a reply that is not readable is reported as such`() = runTest {
        val h = Harness(signedInStore()) { if (isTokenCall(it)) tokenReply() else Response(200, "<html>nope</html>") }

        expectFailure<MangaDexException.BadResponse> { h.api.fetchStatuses() }
    }

    @Test
    fun `requests are spaced out and a natural pause is not lengthened`() = runTest {
        val h = Harness(signedInStore()) { request ->
            if (isTokenCall(request)) tokenReply() else Response(200, """{"statuses":{}}""")
        }

        // Token request first (no wait), then the status request straight after it.
        h.api.fetchStatuses()
        h.waits shouldBe listOf(MeowmiMangaDexApi.MIN_REQUEST_GAP_MILLIS)

        // 100 ms later only the remaining 250 ms is waited.
        h.now += 100L
        h.api.fetchStatuses()
        h.waits shouldBe listOf(350L, 250L)

        // After a long gap there is no wait at all.
        h.now += 5_000L
        h.api.fetchStatuses()
        h.waits shouldBe listOf(350L, 250L)
    }

    @Test
    fun `after a session ends, signing in again reuses the saved client and needs only name and password`() = runTest {
        var rejectApi = true
        val h = Harness(signedInStore()) { request ->
            when {
                isTokenCall(request) -> tokenReply(refresh = "$REFRESH-new")
                rejectApi -> Response(401, "{}")
                else -> Response(200, """{"statuses":{}}""")
            }
        }
        expectFailure<MangaDexException.SignInRequired> { h.api.fetchStatuses() }
        h.api.isSignedIn() shouldBe false
        h.api.hasSavedClient() shouldBe true

        rejectApi = false
        h.api.signInWithSavedClient(USERNAME, PASSWORD)

        h.posts.last().form shouldBe mapOf(
            "grant_type" to "password",
            "username" to USERNAME,
            "password" to PASSWORD,
            "client_id" to CLIENT_ID,
            "client_secret" to SECRET,
        )
        h.store.saved shouldBe SavedCredentials(CLIENT_ID, SECRET, "$REFRESH-new")
        h.api.isSignedIn() shouldBe true
        h.api.fetchStatuses() shouldBe emptyMap()
    }

    @Test
    fun `signing in again without a saved client is refused before anything is sent`() = runTest {
        val h = Harness { error("nothing should be sent") }

        h.api.hasSavedClient() shouldBe false
        expectFailure<MangaDexException.SignInRequired> { h.api.signInWithSavedClient(USERNAME, PASSWORD) }

        h.transport.requests.size shouldBe 0
    }

    @Test
    fun `signing out forgets everything that was saved`() = runTest {
        val h = Harness { tokenReply() }
        h.api.signIn(USERNAME, PASSWORD, CLIENT_ID, SECRET)

        h.api.signOut()

        h.store.saved shouldBe null
        h.api.isSignedIn() shouldBe false
        expectFailure<MangaDexException.SignInRequired> { h.api.fetchStatuses() }
        h.transport.requests.size shouldBe 1
    }

    @Test
    @Timeout(value = 10, unit = TimeUnit.SECONDS)
    fun `ServerError extracts sanitized detail from valid MangaDex error JSON and rejects unsafe text`() = runTest {
        val bodyWithSecrets = """{"errors":[{"title":"Bad Request","detail":""" +
            """"Invalid token sub format Bearer $ACCESS """ +
            """eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiIxMjMifQ.sig https://evil.example/cb\n\tline"}]}"""
        val detail = MeowmiMangaDexApi.extractSafeErrorDetail(bodyWithSecrets)
        detail shouldBe "Invalid token sub format line"

        val titleFallback = """{"errors":[{"title":"Validation Failed","detail":"   "}]}"""
        MeowmiMangaDexApi.extractSafeErrorDetail(titleFallback) shouldBe "Validation Failed"

        val longDetail = """{"errors":[{"detail":"${"a".repeat(220)}"}]}"""
        MeowmiMangaDexApi.extractSafeErrorDetail(longDetail)?.length shouldBe 160

        val passwordLeak = """{"errors":[{"detail":"bad password=$PASSWORD"}]}"""
        MeowmiMangaDexApi.extractSafeErrorDetail(passwordLeak) shouldBe null

        MeowmiMangaDexApi.extractSafeErrorDetail("<html>raw body $SECRET</html>") shouldBe null
        MeowmiMangaDexApi.extractSafeErrorDetail("""{"errors":[]}""") shouldBe null

        val h = Harness(signedInStore()) { request ->
            if (isTokenCall(request)) {
                tokenReply()
            } else {
                Response(400, """{"errors":[{"detail":"Invalid token sub format"}]}""")
            }
        }
        val error = expectFailure<MangaDexException.ServerError> { h.api.fetchFollows() }
        error.code shouldBe 400
        error.detail shouldBe "Invalid token sub format"
        error.message shouldBe "MangaDex returned an error (400): Invalid token sub format"
    }

    @Test
    @Timeout(value = 10, unit = TimeUnit.SECONDS)
    fun `fetchFollows clamps limit at MAX_COLLECTION_WINDOW`() = runTest {
        val maxWindow = MeowmiMangaDexApi.MAX_COLLECTION_WINDOW
        val h = Harness(signedInStore()) { request ->
            if (isTokenCall(request)) {
                tokenReply()
            } else {
                val offset = offsetOf(request.url)
                val limit = Regex("[?&]limit=(\\d+)").find(request.url)!!.groupValues[1].toInt()
                val remaining = (maxWindow - offset).coerceAtLeast(0)
                // Short page at offset 9900 puts the next request at 9950 so limit must clamp to 50.
                val count = if (offset == maxWindow - MeowmiMangaDexApi.PAGE_SIZE) 50 else minOf(limit, remaining)
                val ids = (offset until offset + count).map(::fakeId)
                pageReply(ids, total = maxWindow + 250)
            }
        }

        val follows = h.api.fetchFollows()

        follows.size shouldBe maxWindow
        h.gets.size shouldBe (maxWindow / MeowmiMangaDexApi.PAGE_SIZE) + 1
        val lastLimit = Regex("[?&]limit=(\\d+)").find(h.gets.last().url)!!.groupValues[1].toInt()
        lastLimit shouldBe 50
    }

    @Test
    @Timeout(value = 10, unit = TimeUnit.SECONDS)
    fun `fetchDetails splits 400 batches down to 25 and skips unresolvable chunks`() = runTest {
        val ids = (0 until 100).map(::fakeId)
        val badId = fakeId(12)
        val h = Harness(signedInStore()) { request ->
            if (isTokenCall(request)) {
                tokenReply()
            } else {
                val asked = Regex("ids%5B%5D=([0-9a-f-]+)").findAll(request.url).map { it.groupValues[1] }.toList()
                if (badId in asked) {
                    Response(400, """{"errors":[{"detail":"Invalid ID"}]}""")
                } else {
                    pageReply(asked, total = asked.size)
                }
            }
        }

        val details = h.api.fetchDetails(ids)

        // 100 (400) -> 50 (400) + 50 (ok) -> 25 (400, skipped) + 25 (ok)
        details.size shouldBe 75
        details.none { it.id == badId } shouldBe true
        h.gets.map { Regex("ids%5B%5D=").findAll(it.url).count() } shouldBe listOf(100, 50, 25, 25, 50)
    }

    @Test
    @Timeout(value = 10, unit = TimeUnit.SECONDS)
    fun `fetchDetails rethrows non-400 errors instead of splitting`() = runTest {
        val ids = (0 until 100).map(::fakeId)
        val h = Harness(signedInStore()) { request ->
            if (isTokenCall(request)) {
                tokenReply()
            } else {
                Response(500, """{"errors":[{"detail":"Upstream failure"}]}""")
            }
        }

        val error = expectFailure<MangaDexException.ServerError> { h.api.fetchDetails(ids) }
        error.code shouldBe 500
        h.gets.size shouldBe 1
    }

    @Test
    @Timeout(value = 10, unit = TimeUnit.SECONDS)
    fun `fetchPublicList loads name and titles without Authorization header even when signed in`() = runTest {
        val listId = fakeId(99)
        val id1 = fakeId(1)
        val id2 = fakeId(2)
        val h = Harness(signedInStore()) { request ->
            when {
                request.url == "https://api.mangadex.org/list/$listId" -> Response(
                    200,
                    """{
                        "result": "ok",
                        "data": {
                            "id": "$listId",
                            "type": "custom_list",
                            "attributes": {"name": "  Top Picks  "},
                            "relationships": [
                                {"id": "${id1.uppercase()}", "type": "manga"},
                                {"id": "$id1", "type": "manga"},
                                {"id": "$id2", "type": "manga"},
                                {"id": "${fakeId(3)}", "type": "user"},
                                {"id": "not-a-uuid", "type": "manga"}
                            ]
                        }
                    }""",
                )
                request.url.startsWith("https://api.mangadex.org/manga?") -> pageReply(listOf(id1, id2), total = 2)
                else -> error("unexpected request: $request")
            }
        }

        val result = h.api.fetchPublicList("https://www.mangadex.org/list/${listId.uppercase()}/top-picks?x=1#y")

        result.listId shouldBe listId
        result.listName shouldBe "Top Picks"
        result.titles.map { it.id } shouldBe listOf(id1, id2)
        h.posts.size shouldBe 0
        h.gets.size shouldBe 2
        h.gets.forEach { request ->
            request.headers.containsKey(MeowmiMangaDexApi.HEADER_AUTHORIZATION) shouldBe false
            request.headers shouldBe mapOf(MeowmiMangaDexApi.HEADER_USER_AGENT to USER_AGENT)
        }
    }

    @Test
    @Timeout(value = 10, unit = TimeUnit.SECONDS)
    fun `fetchPublicList rejects invalid input before sending any request`() = runTest {
        val h = Harness { error("nothing should be sent") }

        expectFailure<IllegalArgumentException> { h.api.fetchPublicList("https://evil.example/list/${fakeId(1)}") }
        expectFailure<IllegalArgumentException> { h.api.fetchPublicList("   ") }

        h.transport.requests.size shouldBe 0
    }

    @Test
    @Timeout(value = 10, unit = TimeUnit.SECONDS)
    fun `fetchPublicList maps 404 and 403 to ListNotFound and handles empty lists`() = runTest {
        val listId = fakeId(42)
        var code = 404
        var body = "{}"
        val h = Harness { Response(code, body) }

        expectFailure<MangaDexException.ListNotFound> { h.api.fetchPublicList(listId) }
        code = 403
        expectFailure<MangaDexException.ListNotFound> { h.api.fetchPublicList(listId) }

        code = 200
        body = """{"data":{"id":"$listId","type":"custom_list","attributes":{"name":"Empty"},"relationships":[]}}"""
        val empty = h.api.fetchPublicList(listId)
        empty shouldBe MeowmiMangaDexApi.PublicListResult(listId = listId, listName = "Empty", titles = emptyList())
        h.gets.size shouldBe 3
        h.gets.all { !it.headers.containsKey(MeowmiMangaDexApi.HEADER_AUTHORIZATION) } shouldBe true
    }

    @Test
    @Timeout(value = 10, unit = TimeUnit.SECONDS)
    fun `fetchPublicDetails never sends Authorization and splits 400 batches down to 25`() = runTest {
        val ids = (0 until 100).map(::fakeId)
        val badId = fakeId(12)
        val h = Harness(signedInStore()) { request ->
            val asked = Regex("ids%5B%5D=([0-9a-f-]+)").findAll(request.url).map { it.groupValues[1] }.toList()
            if (badId in asked) {
                Response(400, """{"errors":[{"detail":"Invalid ID"}]}""")
            } else {
                pageReply(asked, total = asked.size)
            }
        }

        val details = h.api.fetchPublicDetails(ids)

        details.size shouldBe 75
        details.none { it.id == badId } shouldBe true
        h.posts.size shouldBe 0
        h.gets.map { Regex("ids%5B%5D=").findAll(it.url).count() } shouldBe listOf(100, 50, 25, 25, 50)
        h.gets.forEach { request ->
            request.headers.containsKey(MeowmiMangaDexApi.HEADER_AUTHORIZATION) shouldBe false
            listOf("safe", "suggestive", "erotica", "pornographic").forEach { rating ->
                ("contentRating%5B%5D=$rating" in request.url) shouldBe true
            }
        }
    }

    @Test
    @Timeout(value = 10, unit = TimeUnit.SECONDS)
    fun `fetchPublicDetails makes no requests when empty and rethrows non-400 errors`() = runTest {
        var fail = false
        val h = Harness {
            if (fail) Response(500, """{"errors":[{"detail":"Server down"}]}""") else error("nothing expected")
        }

        h.api.fetchPublicDetails(emptyList()) shouldBe emptyList()
        h.api.fetchPublicDetails(listOf("not-an-id")) shouldBe emptyList()
        h.transport.requests.size shouldBe 0

        fail = true
        val error = expectFailure<MangaDexException.ServerError> { h.api.fetchPublicDetails(listOf(fakeId(1))) }
        error.code shouldBe 500
        h.gets.single().headers.containsKey(MeowmiMangaDexApi.HEADER_AUTHORIZATION) shouldBe false
    }

    private companion object {
        const val USER_AGENT = "TachiMeowmi/test (unit test)"
        const val USERNAME = "made-up-user"
        const val PASSWORD = "made-up-password-9f2c"
        const val CLIENT_ID = "personal-client-made-up"
        const val SECRET = "made-up-secret-71ab"
        const val ACCESS = "made-up-access-token-55e0"
        const val REFRESH = "made-up-refresh-token-c3d4"
    }
}
