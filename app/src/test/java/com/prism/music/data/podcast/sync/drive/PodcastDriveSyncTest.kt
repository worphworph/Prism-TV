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
    private val client = DriveClient("123-example.apps.googleusercontent.com", "fixture-client-secret")
    private val feed = "https://feeds.example.org/show"
    private val ep = RssPodcasts.episodeId(RssPodcasts.showId(feed.toHttpUrl()), "episode")
    private val media = "https://feeds.example.org/episode.mp3"
    private fun position(ms: Long, duration: Long = 120_000, played: Boolean = false) =
        DrivePosition(feed, ep, media, ms, duration, 1_000, played)
    private fun snapshot(writer: String, vararg points: DrivePosition) =
        DriveSnapshot(DRIVE_SCHEMA, writer, listOf(feed), points.toList())
    private fun body(request: Request): String = Buffer().also { request.body?.writeTo(it) }.readUtf8()
    private fun successfulToken(refresh: String = "fixture-refresh") =
        DriveHttpResult(200, """{"access_token":"fixture-access","refresh_token":"$refresh","token_type":"Bearer","scope":"$DRIVE_SCOPE","expires_in":3600}""")
    private fun code(interval: Int = 5, expires: Int = 30) =
        DriveHttpResult(200, """{"device_code":"fixture-device","user_code":"ABCD-EFGH","verification_url":"https://www.google.com/device","interval":$interval,"expires_in":$expires}""")

    @Test fun importsInstalledJsonOnlyAndNeverUsesEndpointsFromIt() {
        val parsed = parseDriveClient("""{"installed":{"client_id":"123-example.apps.googleusercontent.com","client_secret":"fixture-client-secret","token_uri":"https://evil.example/token"}}""".encodeToByteArray())
        assertEquals(client, parsed)
        assertFalse(parsed.toString().contains("fixture-client-secret"))
        assertThrows(DriveFailure::class.java) {
            parseDriveClient("""{"web":{"client_id":"123-example.apps.googleusercontent.com","client_secret":"fixture-client-secret"}}""".encodeToByteArray())
        }
        assertThrows(DriveFailure::class.java) { parseDriveClient(ByteArray(MAX_CONFIG_BYTES + 1)) }
        assertFalse(officialVerificationUrl("https://google.com.evil.example/device"))
        assertFalse(officialVerificationUrl("https://user@www.google.com/device"))
        assertFalse(officialVerificationUrl("http://www.google.com/device"))
        assertTrue(officialVerificationUrl("https://www.google.com/device"))
    }

    @Test fun deviceCodeHonorsIntervalSlowDownAndOnlyDriveFile() = runBlocking {
        var clock = 0L
        val calls = mutableListOf<Pair<Long, Request>>()
        val replies = ArrayDeque(listOf(code(), DriveHttpResult(428, """{"error":"authorization_pending"}"""),
            DriveHttpResult(403, """{"error":"slow_down"}"""), successfulToken()))
        val oauth = DriveOAuth(DriveHttp { req, _ -> calls += clock to req; replies.removeFirst() },
            { clock }, { clock += it })
        var shown: DriveCodeDisplay? = null
        val token = oauth.authorize(client) { shown = it }
        assertEquals("ABCD-EFGH", shown?.code)
        assertEquals("https://www.google.com/device", shown?.url)
        assertEquals("fixture-refresh", token.refresh)
        assertEquals(listOf(0L, 5_000L, 10_000L, 20_000L), calls.map { it.first })
        assertEquals("https://oauth2.googleapis.com/device/code", calls[0].second.url.toString())
        assertTrue(body(calls[0].second).contains("scope=https%3A%2F%2Fwww.googleapis.com%2Fauth%2Fdrive.file"))
        assertFalse(body(calls[0].second).contains("client_secret"))
        assertEquals("https://oauth2.googleapis.com/token", calls[1].second.url.toString())
        assertTrue(body(calls[1].second).contains("device_code=fixture-device"))
        assertTrue(body(calls[1].second).contains("grant_type=urn%3Aietf%3Aparams%3Aoauth%3Agrant-type%3Adevice_code"))
        assertTrue(calls.all { it.second.url.host == "oauth2.googleapis.com" })
        assertFalse(token.toString().contains("fixture-access"))
    }

    @Test fun deviceExpiryAndDeniedDoNotKeepPolling() = runBlocking {
        var now = 0L
        var count = 0
        val expires = DriveOAuth(DriveHttp { _, _ -> count++; code(expires = 2) }, { now }, { now += it })
        assertEquals(DriveProblem.EXPIRED, try { expires.authorize(client) {}; null }
            catch (e: DriveFailure) { e.problem })
        assertEquals(1, count)
        now = 0L
        val deny = DriveOAuth(DriveHttp { _, _ ->
            count++; if (count == 2) code() else DriveHttpResult(403, """{"error":"access_denied"}""")
        }, { now }, { now += it })
        assertEquals(DriveProblem.DENIED, try { deny.authorize(client) {}; null }
            catch (e: DriveFailure) { e.problem })
        assertEquals(3, count)
    }

    @Test fun rejectsBroaderScopeAndRefreshUsesTokenEndpoint() = runBlocking {
        var now = 0L
        val oauth = DriveOAuth(DriveHttp { req, _ ->
            if (req.url.encodedPath == "/device/code") code()
            else successfulToken().copy(body = """{"access_token":"fixture","refresh_token":"fixture","token_type":"Bearer","scope":"https://www.googleapis.com/auth/drive"}""")
        }, { now }, { now += it })
        assertEquals(DriveProblem.WRONG_SCOPE, try { oauth.authorize(client) {}; null }
            catch (e: DriveFailure) { e.problem })
        val refresh = DriveOAuth(DriveHttp { req, _ ->
            assertEquals("/token", req.url.encodedPath)
            assertTrue(body(req).contains("grant_type=refresh_token"))
            assertTrue(body(req).contains("refresh_token=fixture-refresh"))
            DriveHttpResult(200, """{"access_token":"fixture-new-access","token_type":"Bearer","expires_in":3600}""")
        }, { 0L })
        assertEquals("fixture-new-access", refresh.refresh(client, "fixture-refresh").access)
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
