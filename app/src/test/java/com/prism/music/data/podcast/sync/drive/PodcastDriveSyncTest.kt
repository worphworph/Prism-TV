package com.prism.music.data.podcast.sync.drive

import com.prism.music.data.podcast.RssPodcasts
import kotlinx.coroutines.runBlocking
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Request
import okio.Buffer
import org.junit.Assert.*
import org.junit.Test

class PodcastDriveSyncTest {
    private val writerA = "a".repeat(32)
    private val writerB = "b".repeat(32)
    private val session = "a".repeat(43)
    private val proof = "b".repeat(43)
    private val browser = "$DRIVE_AUTH_ORIGIN/oauth/authorize?session=$session"
    private val wrappedRefresh = "v1." + "c".repeat(16) + "." + "d".repeat(28)
    private val feed = "https://feeds.example.org/show"
    private val ep = RssPodcasts.episodeId(RssPodcasts.showId(feed.toHttpUrl()), "episode")
    private val media = "https://feeds.example.org/episode.mp3"
    private fun position(ms: Long, duration: Long = 120_000, played: Boolean = false) =
        DrivePosition(feed, ep, media, ms, duration, 1_000, played)
    private fun snapshot(writer: String, vararg points: DrivePosition) =
        DriveSnapshot(DRIVE_SCHEMA, writer, listOf(feed), points.toList())
    private fun body(request: Request): String = Buffer().also { request.body?.writeTo(it) }.readUtf8()
    private fun successfulToken(refresh: String = wrappedRefresh) =
        DriveHttpResult(200, """{"access_token":"fixture-access","refresh_token":"$refresh","token_type":"Bearer","scope":"$DRIVE_SCOPE"}""")
    private fun started(interval: Int = 3, expires: Int = 30, url: String = browser) =
        DriveHttpResult(200, """{"session":"$session","proof":"$proof","authorization_url":"$url","interval":$interval,"expires_in":$expires}""")

    @Test fun browserUrlIsRestrictedToExactRelayAndSession() {
        assertTrue(officialBrowserUrl(browser, session))
        assertFalse(officialBrowserUrl(browser.replace("https:", "http:"), session))
        assertFalse(officialBrowserUrl(browser.replace(".workers.dev", ".workers.dev.evil.example"), session))
        assertFalse(officialBrowserUrl(browser.replace("/oauth/authorize", "/oauth/callback"), session))
        assertFalse(officialBrowserUrl(browser + "&redirect_uri=https://evil.example", session))
        assertFalse(officialBrowserUrl(browser, "z".repeat(43)))
        assertFalse(officialBrowserUrl(browser, "bad"))
    }

    @Test fun opensBrowserAutomaticallyAndPollsOnlyUsingPrivateProof() = runBlocking {
        var clock = 0L
        val calls = mutableListOf<Pair<Long, Request>>()
        val replies = ArrayDeque(listOf(started(), DriveHttpResult(202, """{"error":"authorization_pending"}"""), successfulToken()))
        val oauth = DriveOAuth(DriveHttp { req, _ -> calls += clock to req; replies.removeFirst() },
            { clock }, { clock += it })
        var shown: String? = null
        val token = oauth.authorize { shown = it; assertEquals(1, calls.size) }
        assertEquals(browser, shown)
        assertFalse(shown!!.contains(proof))
        assertEquals(wrappedRefresh, token.refresh)
        assertEquals(listOf(0L, 3_000L, 6_000L), calls.map { it.first })
        assertEquals(listOf("/oauth/start", "/oauth/poll", "/oauth/poll"), calls.map { it.second.url.encodedPath })
        assertEquals("{}", body(calls[0].second))
        assertTrue(calls.drop(1).all { body(it.second).contains(session) && body(it.second).contains(proof) })
        assertTrue(calls.all { !body(it.second).contains("client_secret") && !body(it.second).contains("device_code") })
        assertTrue(calls.all { it.second.url.host == "prism-tv-auth.mariusz-pucek.workers.dev" })
        assertFalse(token.toString().contains("fixture-access"))
    }

    @Test fun expiryDenialAndBrowserFailureCancelWithoutUnauthorizedPolling() = runBlocking {
        var now = 0L
        val expiryCalls = mutableListOf<String>()
        val expires = DriveOAuth(DriveHttp { req, _ ->
            expiryCalls += req.url.encodedPath
            if (req.url.encodedPath == "/oauth/start") started(expires = 2) else DriveHttpResult(200, "{}")
        }, { now }, { now += it })
        assertEquals(DriveProblem.EXPIRED, try { expires.authorize {}; null }
            catch (e: DriveFailure) { e.problem })
        assertEquals(listOf("/oauth/start", "/oauth/cancel"), expiryCalls)
        now = 0L
        val deniedCalls = mutableListOf<String>()
        val deny = DriveOAuth(DriveHttp { req, _ ->
            deniedCalls += req.url.encodedPath
            when (req.url.encodedPath) {
                "/oauth/start" -> started()
                "/oauth/poll" -> DriveHttpResult(400, """{"error":"access_denied"}""")
                else -> DriveHttpResult(200, "{}")
            }
        }, { now }, { now += it })
        assertEquals(DriveProblem.DENIED, try { deny.authorize {}; null }
            catch (e: DriveFailure) { e.problem })
        assertEquals(listOf("/oauth/start", "/oauth/poll", "/oauth/cancel"), deniedCalls)
        val browserCalls = mutableListOf<String>()
        val unavailable = DriveOAuth(DriveHttp { req, _ ->
            browserCalls += req.url.encodedPath
            if (req.url.encodedPath == "/oauth/start") started() else DriveHttpResult(200, "{}")
        }, { now }, { now += it })
        assertEquals(DriveProblem.BROWSER, try { unavailable.authorize { throw DriveFailure(DriveProblem.BROWSER) }; null }
            catch (e: DriveFailure) { e.problem })
        assertEquals(listOf("/oauth/start", "/oauth/cancel"), browserCalls)
    }

    @Test fun rejectsUntrustedBrowserAndBroaderScopeAndRefreshUsesRelay() = runBlocking {
        var now = 0L
        val untrusted = DriveOAuth(DriveHttp { _, _ -> started(url = "https://evil.example/auth") }, { now }, { now += it })
        assertEquals(DriveProblem.INVALID_RESPONSE, try { untrusted.authorize { fail("untrusted URL opened") }; null }
            catch (e: DriveFailure) { e.problem })
        val oauth = DriveOAuth(DriveHttp { req, _ ->
            when (req.url.encodedPath) {
                "/oauth/start" -> started()
                "/oauth/poll" -> successfulToken().copy(body = """{"access_token":"fixture","refresh_token":"$wrappedRefresh","token_type":"Bearer","scope":"https://www.googleapis.com/auth/drive"}""")
                else -> DriveHttpResult(200, "{}")
            }
        }, { now }, { now += it })
        assertEquals(DriveProblem.WRONG_SCOPE, try { oauth.authorize {}; null }
            catch (e: DriveFailure) { e.problem })
        val refresh = DriveOAuth(DriveHttp { req, _ ->
            assertEquals("/oauth/refresh", req.url.encodedPath)
            assertEquals("$DRIVE_AUTH_ORIGIN/oauth/refresh", req.url.toString())
            assertTrue(body(req).contains(wrappedRefresh))
            assertFalse(body(req).contains("client_secret"))
            DriveHttpResult(200, """{"access_token":"fixture-new-access","token_type":"Bearer","scope":"$DRIVE_SCOPE"}""")
        }, { 0L })
        assertEquals("fixture-new-access", refresh.refresh(wrappedRefresh).access)
        assertEquals(DriveProblem.NOT_AUTHORIZED, try { refresh.refresh("legacy-google-token"); null } catch (e: DriveFailure) { e.problem })
    }

    @Test fun mergesAdditivelyWithoutRewindAndPreservesDistinctEpisodeCuts() {
        val local = snapshot(writerA, position(50_000))
        val remote = snapshot(writerB, position(40_000), position(85_000, 130_000))
            .copy(feeds = listOf(feed, "https://example.org/other"))
        val merged = mergeDriveSnapshots(writerA, listOf(local, remote))
        assertEquals(setOf(feed, "https://example.org/other"), merged.feeds.toSet())
        assertEquals(2, merged.progress.size)
        assertEquals(50_000L, merged.progress.first { it.durationMs == 120_000L }.positionMs)
        assertEquals(85_000L, merged.progress.first { it.durationMs == 130_000L }.positionMs)
        val finished = mergeDriveSnapshots(writerA, listOf(merged, snapshot(writerB, position(120_000, played = true))))
        assertTrue(finished.progress.first { it.durationMs == 120_000L }.played)
        assertEquals(finished, DriveSnapshot.parse(finished.encoded(), writerA))
        assertThrows(DriveFailure::class.java) { DriveSnapshot.parse(finished.encoded(), writerB) }
        assertThrows(DriveFailure::class.java) { snapshot(writerA, position(200_000)).encoded() }
    }

    private fun meta(writer: String, id: String = "file-1", owned: Boolean = true): String =
        """{"id":"$id","name":"${driveSnapshotName(writer)}","mimeType":"application/json","appProperties":{"prismPodcastSync":"1","prismPodcastWriter":"$writer"},"ownedByMe":$owned,"trashed":false,"size":"512"}"""

    @Test fun driveListUsesAppPropertiesOwnedFilesAndBoundedResponses() = runBlocking {
        val api = DriveFiles(DriveHttp { req, max ->
            assertEquals("Bearer fixture-access", req.header("Authorization"))
            assertEquals("www.googleapis.com", req.url.host)
            assertTrue(req.url.queryParameter("q")!!.contains("prismPodcastSync"))
            assertTrue(max <= MAX_SNAPSHOT_BYTES)
            DriveHttpResult(200, """{"files":[${meta(writerA)},${meta(writerB, "file-2", false)}]}""")
        }, "fixture-access")
        assertEquals(listOf(writerA), api.list().map { it.writer() })
        val duplicate = DriveFiles(DriveHttp { _, _ ->
            DriveHttpResult(200, """{"files":[${meta(writerA)},${meta(writerA, "other-file")}]}""")
        }, "fixture-access")
        assertEquals(DriveProblem.FILE_CONFLICT, try { duplicate.list(); null } catch (e: DriveFailure) { e.problem })
    }

    @Test fun generatedIdIsUsedForCreateAndOnlyOwnWriterIsUpdatedWithEtag() = runBlocking {
        val calls = mutableListOf<Request>()
        val api = DriveFiles(DriveHttp { req, _ ->
            calls += req
            when {
                req.url.encodedPath.endsWith("generateIds") -> DriveHttpResult(200, """{"ids":["fixed-id"]}""")
                req.method == "POST" || req.method == "PATCH" ->
                    DriveHttpResult(200, meta(writerA, "fixed-id"))
                else -> DriveHttpResult(200, snapshot(writerA).encoded(), "\"rev-one\"")
            }
        }, "fixture-access")
        val id = api.generateId()
        val uploaded = api.create(id, snapshot(writerA, position(50_000)))
        assertEquals("fixed-id", uploaded.id)
        assertTrue(body(calls[1]).contains("fixed-id"))
        assertTrue(body(calls[1]).contains("prismPodcastWriter"))
        assertEquals("multipart", calls[1].url.queryParameter("uploadType"))
        val existing = api.read(uploaded)
        assertEquals("\"rev-one\"", existing.etag)
        api.update(existing, snapshot(writerA, position(50_000)))
        assertEquals("PATCH", calls.last().method)
        assertEquals("\"rev-one\"", calls.last().header("If-Match"))
        val old = calls.size
        assertEquals(DriveProblem.INVALID_RESPONSE,
            try { api.update(existing, snapshot(writerB)); null } catch (e: DriveFailure) { e.problem })
        assertEquals(old, calls.size)
        assertTrue(calls.none { it.method == "DELETE" })
    }

    @Test fun preconditionFailureIsExplicitAndNoUnconditionalRetryOccurs() = runBlocking {
        var calls = 0
        val api = DriveFiles(DriveHttp { req, _ ->
            calls++
            assertEquals("\"old\"", req.header("If-Match"))
            DriveHttpResult(412, "{}")
        }, "fixture-access")
        val m = driveJson.decodeFromString<DriveFileMeta>(meta(writerA))
        val current = DriveFileSnapshot(m, snapshot(writerA), "\"old\"")
        val failure = try { api.update(current, snapshot(writerA, position(60_000))); null } catch (e: DriveFailure) { e }
        assertEquals(DriveProblem.FILE_CONFLICT, failure?.problem)
        assertEquals(412, failure?.http)
        assertEquals(1, calls)
    }
}
