package com.prism.music.data.podcast.sync

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.HttpUrl
import org.junit.Assert.*
import org.junit.Test

class PodcastSyncTest {
    private data class Call(val method: String, val url: HttpUrl, val body: String?)

    private fun endpoint(kind: PodcastSyncKind) = PodcastSyncEndpoint(kind,
        "https://sync.example.org/podcast", "listener name", "shield-tv")

    @Test fun nextcloudUsesOfficialPathsAndNeverSendsRemove() {
        val calls = mutableListOf<Call>()
        val api = PodcastSyncApi(endpoint(PodcastSyncKind.NEXTCLOUD)) { method, url, body ->
            calls += Call(method, url, body)
            when {
                url.encodedPath.endsWith("/subscriptions") -> """{"add":["https://example.org/feed"],"remove":[],"timestamp":1}"""
                url.encodedPath.endsWith("/episode_action") -> """{"actions":[],"timestamp":2}"""
                else -> "{}"
            }
        }
        api.register()
        assertTrue(calls.isEmpty())
        assertEquals(listOf("https://example.org/feed"), api.subscriptions().added)
        api.uploadSubscriptions(listOf("https://example.org/new"))
        assertTrue(api.episodeActions().isEmpty())
        val action = SyncEpisodeAction("https://example.org/feed", "https://example.org/episode.mp3",
            "play", "2026-12-31T10:00:00", position = 45, total = 100, started = 0)
        api.uploadActions(List(31) { action })
        assertEquals(5, calls.size)
        assertEquals("/podcast/index.php/apps/gpoddersync/subscriptions", calls[0].url.encodedPath)
        assertEquals("0", calls[0].url.queryParameter("since"))
        assertEquals("/podcast/index.php/apps/gpoddersync/subscription_change/create", calls[1].url.encodedPath)
        assertTrue(Json.parseToJsonElement(calls[1].body!!).jsonObject["remove"]!!.jsonArray.isEmpty())
        assertEquals("/podcast/index.php/apps/gpoddersync/episode_action/create", calls[3].url.encodedPath)
        assertEquals(30, Json.parseToJsonElement(calls[3].body!!).jsonArray.size)
        assertEquals(1, Json.parseToJsonElement(calls[4].body!!).jsonArray.size)
        assertEquals("play", Json.parseToJsonElement(calls[4].body!!).jsonArray[0].jsonObject["action"]!!.jsonPrimitive.content)
    }

    @Test fun gpodderRegistersOnlyItsOwnDeviceAndEncodesUser() {
        val calls = mutableListOf<Call>()
        val api = PodcastSyncApi(endpoint(PodcastSyncKind.GPODDER)) { method, url, body ->
            calls += Call(method, url, body)
            if (method == "GET") """{"add":[],"remove":[],"timestamp":1}""" else "{}"
        }
        api.register()
        api.subscriptions()
        assertEquals(listOf(
            "/podcast/api/2/auth/listener%20name/login.json",
            "/podcast/api/2/devices/listener%20name/shield-tv.json",
            "/podcast/api/2/subscriptions/listener%20name/shield-tv.json",
        ), calls.map { it.url.encodedPath })
        assertTrue(calls.none { "sync-devices" in it.url.encodedPath })
    }

    @Test fun noCredentialsInServerUrlOrPlainHttp() {
        for (url in listOf("http://example.org", "https://user:pass@example.org", "https://example.org?token=s",
            "https://example.org#section")) {
            assertThrows(PodcastSyncFailure.Invalid::class.java) {
                endpoint(PodcastSyncKind.GPODDER).copy(server = url).validated()
            }
        }
        assertEquals("https://example.org", endpoint(PodcastSyncKind.NEXTCLOUD)
            .copy(server = "example.org/index.php").validated().server)
    }

    @Test fun firstSyncUnionsLibrariesButLaterDoesNotResurrectLocalRemoval() {
        val first = planSyncSubscriptions(setOf("a", "b"), setOf("b", "c"), emptySet(), emptySet())
        assertEquals(setOf("a"), first.upload)
        assertEquals(setOf("c"), first.import)
        val later = planSyncSubscriptions(setOf("a", "d"), setOf("a", "b", "c", "e"),
            setOf("a", "b", "c"), setOf("a", "b", "c"))
        assertEquals(setOf("d"), later.upload)
        assertEquals(setOf("e"), later.import)
    }

    @Test fun furthestProgressWinsAndPlayedIsNeverReset() {
        val farther = SyncPosition(60_000, 120_000, 1_000)
        val laterButBehind = SyncPosition(40_000, 120_000, 2_000)
        assertEquals(farther, preferSyncPosition(farther, laterButBehind))
        assertEquals(farther, preferSyncPosition(laterButBehind, farther))
        val end = SyncPosition(120_000, 120_000, 3_000, true)
        assertEquals(end, preferSyncPosition(end, laterButBehind))
        assertEquals(end, preferSyncPosition(laterButBehind, end))
        val otherCut = farther.copy(positionMs = 61_000, durationMs = 130_000)
        assertEquals(farther, preferSyncPosition(farther, otherCut))
    }

    @Test fun parsesUtcPlaybackAndRejectsInvalidProgressOrNonplayActions() {
        val action = SyncEpisodeAction(action = "play", timestamp = "2026-12-31T10:00:00",
            position = 39, total = 99)
        assertNotNull(SyncPosition.from(action))
        val parsed = SyncPosition.from(action)!!
        assertEquals(39_000L, parsed.positionMs)
        assertEquals("2026-12-31T10:00:00", SyncEpisodeAction.timestampAt(parsed.updatedAt))
        assertNull(SyncPosition.from(action.copy(action = "delete")))
        assertNull(SyncPosition.from(action.copy(position = 100)))
        assertNull(SyncPosition.from(action.copy(timestamp = "bad")))
        assertNull(SyncPosition.from(action.copy(total = -1)))
    }

    @Test fun mediaQueriesAreNotStrippedAndCredentialsRejected() {
        assertNotEquals(syncMediaKey("https://example.org/e?id=1"), syncMediaKey("https://example.org/e?id=2"))
        assertEquals("https://example.org/e?id=1", syncMediaKey("http://example.org/e?id=1#part"))
        assertNull(syncMediaKey("https://user:pass@example.org/feed"))
    }
}
