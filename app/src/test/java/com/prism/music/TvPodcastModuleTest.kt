package com.prism.music

import androidx.activity.ComponentActivity
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.remember
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.isFocused
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.requestFocus
import com.prism.music.data.podcast.RssEpisode
import com.prism.music.data.podcast.TvPodcastDirectory
import com.prism.music.data.podcast.matchTvPodcastEpisode
import com.prism.music.data.podcast.tvPodcastPreferredGenres
import com.prism.music.data.podcast.tvPodcastRegions
import com.prism.music.data.podcast.toggleTvPodcastRegion
import com.prism.music.data.podcast.mergeTvPodcastRegions
import com.prism.music.data.podcast.MAX_TV_PODCAST_REGIONS
import com.prism.music.data.prefs.AppSettings
import com.prism.music.ui.theme.LocalContainer
import com.prism.music.ui.tv.LocalTvFocusMemory
import com.prism.music.ui.tv.LocalTvScreen
import com.prism.music.ui.tv.TvFocusMemory
import com.prism.music.ui.tv.TvNav
import com.prism.music.ui.tv.TvRoute
import com.prism.music.ui.tv.TvTheme
import com.prism.music.ui.tv.podcasts.TvPodcastsPage
import com.prism.music.ui.tv.podcasts.nextTvPodcastSpeed
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@OptIn(ExperimentalTestApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w960dp-h540dp-land-xhdpi", application = android.app.Application::class)
class TvPodcastModuleTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val made = lazy { AppContainer(RuntimeEnvironment.getApplication()) }
    private val c by made
    @After fun close() { made.closeAfterTest() }

    @Test fun directoryResultsAreBoundedAndDeduplicated() {
        val json = JSONObject("""{"results":[
          {"collectionId":7,"collectionName":"One","feedUrl":"https://example.org/a","genreIds":["1489","1303","999"]},
          {"collectionId":8,"collectionName":"Duplicate","feedUrl":"https://example.org/a"},
          {"collectionId":9,"collectionName":"Bad","feedUrl":"file:///etc/passwd"},
          {"trackId":10,"trackName":"Two","feedUrl":"https://example.org/b"}]}""")
        val shows = TvPodcastDirectory.parseShows(json)
        assertEquals(listOf("One","Two"), shows.map { it.title })
        assertEquals(setOf(1489,1303), shows.first().genres)
    }

    @Test fun publicEpisodeNeverOpensAnUnverifiedOrAmbiguousLink() {
        val one = RssEpisode("1","Hello","https://example.org/1.mp3")
        val two = RssEpisode("2","Hello","https://example.org/2.mp3")
        assertEquals(one, matchTvPodcastEpisode(listOf(one,two), one.audioUrl, "Different title"))
        assertNull(matchTvPodcastEpisode(listOf(one,two),"https://example.org/untrusted.mp3","Hello"))
        assertNull(matchTvPodcastEpisode(listOf(one),null,"Unknown"))
        assertEquals(one, matchTvPodcastEpisode(listOf(one),null,"  HELLO  "))
    }

    @Test fun recommendationsStartEmptyAndFavorActuallyHeardGenres() {
        assertEquals(emptyList<Int>(), tvPodcastPreferredGenres(emptyMap(), emptySet()))
        assertEquals(listOf(1489,1303), tvPodcastPreferredGenres(mapOf("a" to setOf(1303), "b" to setOf(1489)), setOf("b")))
    }

    @Test fun countrySpecificChartPreservesRankAndEpisodeSearchUsesSameCountry() = runBlocking {
        val requests = java.util.Collections.synchronizedList(mutableListOf<okhttp3.HttpUrl>())
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            requests += request.url
            val body = when {
                request.url.encodedPath.contains("/rss/") -> """{"feed":{"entry":[{"id":{"attributes":{"im:id":"7"}}},{"id":{"attributes":{"im:id":"9"}}}]}}"""
                request.url.encodedPath == "/lookup" -> """{"results":[{"collectionId":9,"collectionName":"B","feedUrl":"https://example.org/b"},{"collectionId":7,"collectionName":"A","feedUrl":"https://example.org/a"}]}"""
                else -> """{"results":[{"trackId":10,"trackName":"Episode","collectionName":"A","feedUrl":"https://example.org/a","episodeUrl":"https://example.org/ep.mp3","trackTimeMillis":8000}]}"""
            }
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("OK").body(body.toResponseBody()).build()
        }.build()
        val directory = TvPodcastDirectory(client)
        assertEquals(listOf("A","B"), directory.top("PL", 1489).map { it.title })
        assertEquals("Episode", directory.searchEpisodes("gość", "PL").single().title)
        assertTrue(requests.first().encodedPath.contains("/pl/rss/"))
        assertEquals("pl", requests[1].queryParameter("country"))
        assertEquals("PL", requests[2].queryParameter("country"))
        assertEquals("gość", requests[2].queryParameter("term"))
    }

    @Test fun regionsMigrateAndRemainNonemptyWithBoundedSelection() {
        assertEquals(listOf("GB"), tvPodcastRegions(null, "GB", "PL"))
        assertEquals(listOf("PL", "GB", "US"), tvPodcastRegions("pl,GB,US,GB,no-such-store", "DE"))
        assertEquals(listOf("DE"), tvPodcastRegions("", "invalid", "DE"))
        assertEquals(listOf("PL"), toggleTvPodcastRegion(listOf("PL"), "PL"))
        assertEquals(listOf("PL","GB"), toggleTvPodcastRegion(listOf("PL"), "GB"))
        assertEquals(listOf("GB"), toggleTvPodcastRegion(listOf("PL","GB"), "PL"))
        val six = tvPodcastRegions("PL,GB,US,DE,FR,IT,ES,CA")
        assertEquals(MAX_TV_PODCAST_REGIONS, six.size)
        assertEquals(six, toggleTvPodcastRegion(six, "AU"))
    }

    @Test fun regionalRoundRobinDoesNotDrownOtherStoresAndDeduplicates() {
        assertEquals(listOf("A","B","C","X","D"), mergeTvPodcastRegions(listOf(listOf("A","X","D"), listOf("B","A"), listOf("C","X")), 5) { it })
        assertEquals(listOf("A","B"), mergeTvPodcastRegions(listOf(listOf("A","C"), listOf("B","D")), 2) { it })
    }

    @Test fun searchesAllSelectedRegionsAndKeepsPartialResults() = runBlocking {
        val requested = java.util.Collections.synchronizedList(mutableListOf<String>())
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            val region = request.url.queryParameter("country")!!
            requested += region
            val episode = request.url.queryParameter("entity") == "podcastEpisode"
            val common = if (episode)
                """{"trackId":1,"trackName":"Common episode","feedUrl":"https://example.org/common"}"""
                else """{"collectionId":1,"collectionName":"Common show","feedUrl":"https://example.org/common"}"""
            val local = if (episode)
                """{"trackId":2,"trackName":"$region episode","feedUrl":"https://example.org/$region"}"""
                else """{"collectionId":2,"collectionName":"$region show","feedUrl":"https://example.org/$region"}"""
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1)
                .code(if (region == "DE") 503 else 200).message("fixture")
                .body("""{"results":[$common,$local]}""".toResponseBody()).build()
        }.build()
        val directory = TvPodcastDirectory(client)
        val shows = directory.searchShows("test", listOf("PL","GB","DE"))
        assertEquals(listOf("Common show","PL show","GB show"), shows.items.map { it.title })
        assertEquals(listOf("DE"), shows.failedRegions)
        val episodes = directory.searchEpisodes("test", listOf("PL","GB","DE"))
        assertEquals(listOf("Common episode","PL episode","GB episode"), episodes.items.map { it.title })
        assertEquals(listOf("DE"), episodes.failedRegions)
        assertEquals(setOf("PL","GB","DE"), requested.toSet())
        assertEquals(6, requested.size)
    }

    @Test fun speedCyclesWithoutTouchingMusicSpeed() {
        assertEquals(1.25f, nextTvPodcastSpeed(1f))
        assertEquals(0.75f, nextTvPodcastSpeed(2f))
    }

    @Test fun tvPodcastSectionOpensAndSearchIsReachableWithDpad() {
        c.network.setOfflineMode(true)
        compose.setContent {
            TvTheme(AppSettings()) {
                val memory = remember { TvFocusMemory() }
                CompositionLocalProvider(LocalContainer provides c, LocalTvFocusMemory provides memory, LocalTvScreen provides "section:PODCASTS") {
                    val nav = remember { TvNav(mutableStateListOf<TvRoute>(), memory) { "section:PODCASTS" } }
                    TvPodcastsPage(nav)
                }
            }
        }
        fun seen(tag: String) = compose.onAllNodes(hasTestTag(tag), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
        compose.waitUntil(5_000) { seen("tv_podcasts/tab/DISCOVER") }
        compose.onNode(hasTestTag("tv_podcasts/tab/DISCOVER")).requestFocus().performKeyInput { pressKey(Key.DirectionRight) }
        compose.waitUntil(5_000) { compose.onAllNodes(hasTestTag("tv_podcasts/tab/SEARCH") and isFocused(), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }
        compose.onNode(hasTestTag("tv_podcasts/tab/SEARCH")).performKeyInput { pressKey(Key.DirectionCenter) }
        compose.waitUntil(5_000) { seen("tv_podcasts/search") }
        compose.onNode(hasTestTag("tv_podcasts/search")).requestFocus().performKeyInput { pressKey(Key.DirectionCenter) }
        compose.waitUntil(5_000) { seen("tv_podcasts/search/input") }
    }
}
