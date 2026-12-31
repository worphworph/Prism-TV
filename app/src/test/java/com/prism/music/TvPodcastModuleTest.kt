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
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performImeAction
import com.prism.music.data.podcast.RssEpisode
import com.prism.music.data.podcast.TvPodcastDirectory
import com.prism.music.data.podcast.matchTvPodcastEpisode
import com.prism.music.data.podcast.tvPodcastPreferredGenres
import com.prism.music.data.podcast.TvPodcastCountrySelection
import com.prism.music.data.podcast.tvPodcastCountries
import com.prism.music.data.podcast.tvPodcastCountryName
import com.prism.music.data.podcast.searchableTvPodcastCountries
import com.prism.music.data.podcast.mergeTvPodcastRegions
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
import org.junit.Assert.assertFalse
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
        assertEquals(listOf("A","B"), directory.top("PL", 1489).map { it.title })
        assertEquals(3, requests.size)
        directory.clearCharts()
        assertEquals(listOf("A","B"), directory.top("PL", 1489).map { it.title })
        assertEquals(5, requests.size)
    }

    @Test fun countriesMigrateWithPolandDefaultAndSeparateSelection() {
        val initial = TvPodcastCountrySelection.restore(null, null, null)
        assertEquals(listOf("PL"), initial.countries)
        assertEquals(listOf("PL"), initial.active)
        assertEquals(listOf("GB"), TvPodcastCountrySelection.restore(null, null, "GB").active)
        val migrated = TvPodcastCountrySelection.restore(null, "pl,GB,US,GB,no-such-store", "DE")
        assertEquals(listOf("PL", "GB", "US"), migrated.countries)
        assertEquals(migrated.countries, migrated.active)
        val added = migrated.add("JP")
        assertEquals(listOf("PL", "GB", "US", "JP"), added.countries)
        assertEquals(migrated.active, added.active)
        val toggled = added.toggle("JP").toggle("PL")
        assertEquals(added.countries, toggled.countries)
        assertEquals(listOf("GB", "US", "JP"), toggled.active)
        val reordered = toggled.move("JP", -1)
        assertEquals(listOf("PL", "GB", "JP", "US"), reordered.countries)
        assertEquals(listOf("GB", "JP", "US"), reordered.active)
        val removed = reordered.remove("GB")
        assertEquals(listOf("PL", "JP", "US"), removed.countries)
        assertEquals(listOf("JP", "US"), removed.active)
        val restored = TvPodcastCountrySelection.restore(removed.countries.joinToString(","), removed.active.joinToString(","), null)
        assertEquals(removed.countries, restored.countries)
        assertEquals(removed.active, restored.active)
        assertEquals(emptyList<String>(), TvPodcastCountrySelection.restore("PL", "", "GB").active)
        assertEquals(emptyList<String>(), TvPodcastCountrySelection.restore("", "", "GB").countries)
        assertEquals(listOf("PL"), initial.toggle("PL").countries)
        assertTrue(initial.toggle("PL").active.isEmpty())
    }

    @Test fun allAppleCountriesAreAvailableAndSearchUsesLocalizedNames() {
        assertEquals(175, tvPodcastCountries.size)
        assertTrue(listOf("PL","JP","GB","AF","XK","ZA","AU","BR","CN","UA","US").all { it in tvPodcastCountries })
        assertFalse("ZZ" in tvPodcastCountries)
        val more = TvPodcastCountrySelection.restore(null, "PL,GB,US,DE,FR,IT,ES,CA", null).add("JP").toggle("JP")
        assertEquals(9, more.active.size)
        val polish = java.util.Locale.forLanguageTag("pl")
        assertEquals("Japonia", tvPodcastCountryName("JP", polish))
        assertTrue("JP" in searchableTvPodcastCountries(emptyList(), "Japonia", polish))
        assertTrue("IT" in searchableTvPodcastCountries(emptyList(), "wlochy", polish))
        assertTrue("JP" in searchableTvPodcastCountries(emptyList(), "Japan", polish))
        assertFalse("JP" in searchableTvPodcastCountries(listOf("JP"), "Japan", polish))
        assertEquals(setOf("PL","GB","JP"), TvPodcastCountrySelection.restore("JP,PL,GB","JP,PL,GB",null).sort(polish).active.toSet())
    }

    @Test fun manyCountriesUseBoundedConcurrencyAndCacheWithNoEmptyFallback() = runBlocking {
        val requested = java.util.Collections.synchronizedList(mutableListOf<String>())
        val concurrent = java.util.concurrent.atomic.AtomicInteger()
        val peak = java.util.concurrent.atomic.AtomicInteger()
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val n = concurrent.incrementAndGet()
            peak.updateAndGet { old -> maxOf(old, n) }
            try {
                val request = chain.request()
                val region = request.url.queryParameter("country")!!
                requested += region
                Thread.sleep(15)
                val response = """{"results":[{"collectionId":"$region","collectionName":"$region show","feedUrl":"https://example.org/$region"}]}"""
                Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("OK").body(response.toResponseBody()).build()
            } finally { concurrent.decrementAndGet() }
        }.build()
        val directory = TvPodcastDirectory(client)
        val countries = listOf("PL","GB","JP","US","DE","FR","IT","ES","CA")
        assertEquals(countries, directory.searchShows("news", countries).items.map { it.id })
        assertEquals(countries.toSet(), requested.toSet())
        assertTrue(peak.get() in 1..3)
        assertEquals(9, requested.size)
        assertEquals(9, directory.searchShows("news", countries).items.size)
        assertEquals(9, requested.size)
        assertTrue(directory.searchShows("news", emptyList()).items.isEmpty())
        assertEquals(9, requested.size)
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

    @Test fun countryEditorAndCheckboxesAreSeparatePilotActions() {
        c.network.setOfflineMode(true)
        val prefs = RuntimeEnvironment.getApplication().getSharedPreferences("tv_podcast_directory", android.content.Context.MODE_PRIVATE)
        prefs.edit().clear().commit()
        try {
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
            fun ok(tag: String) {
                compose.waitUntil(5_000) { seen(tag) }
                compose.onNode(hasTestTag(tag)).requestFocus().performKeyInput { pressKey(Key.DirectionCenter) }
            }
            val entry = "tv_podcasts/countries"
            compose.waitUntil(5_000) { seen("tv_podcasts/country/PL") }
            compose.onNode(hasTestTag("tv_podcasts/country/PL")).assertIsOn()
            ok("$entry/manage")
            ok("$entry/add")
            ok("$entry/add/search")
            compose.waitUntil(5_000) { seen("$entry/add/search/input") }
            compose.onNode(hasTestTag("$entry/add/search/input")).performTextInput("Japan")
            // Finish typing before using the TV's list.
            compose.onNode(hasTestTag("$entry/add/search/input")).performImeAction()
            ok("$entry/add/JP")
            ok("$entry/up/JP")
            ok("$entry/back")
            compose.waitUntil(5_000) { seen("tv_podcasts/country/JP") }
            compose.onNode(hasTestTag("tv_podcasts/country/JP")).assertIsOff()
            ok("tv_podcasts/country/JP")
            compose.onNode(hasTestTag("tv_podcasts/country/JP")).assertIsOn()
            ok("tv_podcasts/country/PL")
            compose.onNode(hasTestTag("tv_podcasts/country/PL")).assertIsOff()
            compose.runOnIdle {
                assertEquals("JP,PL", prefs.getString("country_list_v2", null))
                assertEquals("JP", prefs.getString("stores", null))
            }
            ok("$entry/manage")
            ok("$entry/remove/PL")
            ok("$entry/back")
            compose.waitUntil(5_000) { seen("tv_podcasts/country/JP") }
            compose.onNode(hasTestTag("tv_podcasts/country/PL")).assertDoesNotExist()
            compose.runOnIdle {
                assertEquals("JP", prefs.getString("country_list_v2", null))
                assertEquals("JP", prefs.getString("stores", null))
            }
        } finally { prefs.edit().clear().commit() }
    }
}
