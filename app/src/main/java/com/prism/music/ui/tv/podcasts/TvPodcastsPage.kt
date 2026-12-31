package com.prism.music.ui.tv.podcasts

import android.content.Context
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import com.prism.music.AppContainer
import com.prism.music.R
import com.prism.music.data.friendlyMessage
import com.prism.music.data.innertube.SearchFilter
import com.prism.music.data.model.Episode
import com.prism.music.data.model.PodcastItem
import com.prism.music.data.model.Song
import com.prism.music.data.model.SongItem
import com.prism.music.data.podcast.RssPodcasts
import com.prism.music.data.podcast.RssShow
import com.prism.music.data.podcast.TvDirectoryEpisode
import com.prism.music.data.podcast.TvDirectoryShow
import com.prism.music.data.podcast.TvPodcastDirectory
import com.prism.music.data.podcast.matchTvPodcastEpisode
import com.prism.music.data.podcast.song
import com.prism.music.data.podcast.TvPodcastCountrySelection
import com.prism.music.data.podcast.tvPodcastGenres
import com.prism.music.data.podcast.tvPodcastPreferredGenres
import com.prism.music.data.podcast.TvRegionalResults
import com.prism.music.tr
import com.prism.music.ui.components.Artwork
import com.prism.music.ui.screens.playEpisode
import com.prism.music.ui.theme.LocalContainer
import com.prism.music.ui.theme.PrismIcons
import com.prism.music.ui.tv.LocalTvFocusMemory
import com.prism.music.ui.tv.LocalTvScreen
import com.prism.music.ui.tv.TvButton
import com.prism.music.ui.tv.TvCard
import com.prism.music.ui.tv.TvNav
import com.prism.music.ui.tv.TvIconButton
import com.prism.music.ui.tv.TvRoute
import com.prism.music.ui.tv.TvSongRow
import com.prism.music.ui.tv.rememberedFocus
import com.prism.music.ui.tv.tvItem
import com.prism.music.ui.tv.tvTime
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale

private const val TAG = "tv_podcasts"
private const val PREFS = "tv_podcast_directory"
private const val STORE = "store" // legacy single-country preference
private const val STORES = "stores"
private const val COUNTRY_LIST = "country_list_v2"
private const val GENRE_PREFIX = "genre:"
private enum class PodcastTab { DISCOVER, SEARCH, LIBRARY }
internal fun pod(en: String, pl: String) = if (Locale.getDefault().language == "pl") pl else en
private fun Context.podcastPrefs() = getSharedPreferences(PREFS, Context.MODE_PRIVATE)

/** One persisted selection shared by the podcast pages and Settings; no background requests. */
@Composable
internal fun rememberPodcastCountrySelection(): Pair<TvPodcastCountrySelection, (TvPodcastCountrySelection) -> Unit> {
    val context = LocalContext.current
    val prefs = remember(context) { context.podcastPrefs() }
    fun read() = TvPodcastCountrySelection.restore(
        prefs.getString(COUNTRY_LIST, null), prefs.getString(STORES, null), prefs.getString(STORE, null),
    )
    var selected by remember(prefs) { mutableStateOf(read()) }
    fun update(next: TvPodcastCountrySelection) {
        selected = next
        prefs.edit().putString(COUNTRY_LIST, next.countries.joinToString(","))
            .putString(STORES, next.active.joinToString(",")).apply()
    }
    DisposableEffect(prefs) {
        val listener = android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == COUNTRY_LIST || key == STORES || key == STORE) selected = read()
        }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        if (!prefs.contains(COUNTRY_LIST)) update(read()) else selected = read()
        onDispose { prefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }
    return selected to ::update
}
private fun encodeGenres(genres: Set<Int>) = genres.joinToString(",")
private fun decodeGenres(value: String?) = value.orEmpty().split(",").mapNotNull { it.toIntOrNull() }.toSet()
private fun tabLabel(tab: PodcastTab) = when (tab) {
    PodcastTab.DISCOVER -> pod("Discover", "Odkrywaj")
    PodcastTab.SEARCH -> tr(R.string.search)
    PodcastTab.LIBRARY -> tr(R.string.library)
}

private data class Fetch<T>(val value: T? = null, val error: String? = null, val loading: Boolean = true)
@Composable
private fun <T> fetch(key: Any?, online: Boolean, pause: Long = 0, block: suspend () -> T): Fetch<T> {
    val state by produceState(Fetch<T>(), key, online) {
        value = Fetch()
        if (!online) {
            value = Fetch(error = pod("Offline", "Offline"), loading = false)
            return@produceState
        }
        if (pause > 0) delay(pause)
        try {
            value = Fetch(withContext(Dispatchers.IO) { block() }, loading = false)
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) { value = Fetch(error = e.friendlyMessage(), loading = false) }
    }
    return state
}
private data class PodcastCard(val id: String, val title: String, val author: String?, val art: String?, val open: () -> Unit)

private fun LazyListScope.podcastShelf(name: String, key: String, cards: List<PodcastCard>) {
    if (cards.isEmpty()) return
    item(key = key) {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Heading(name)
            LazyRow(Modifier.rememberedFocus(), contentPadding = PaddingValues(horizontal = 5.dp, vertical = 6.dp),
                horizontalArrangement = Arrangement.spacedBy(24.dp)) {
                items(cards.distinctBy { it.id }, key = { it.id }) { card ->
                    TvCard(card.art, card.title, card.author, card.open, Modifier.tvItem("$TAG/$key/${card.id}"))
                }
            }
        }
    }
}
@Composable internal fun Heading(title: String) {
    Text(title, style = MaterialTheme.typography.titleLarge, color = MaterialTheme.colorScheme.onSurface)
}
@Composable internal fun Hint(label: String) {
    Text(label, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
}
private fun LazyListScope.status(key: String, result: Fetch<*>) {
    if (result.loading || result.error != null) item(key) {
        Hint(result.error ?: tr(R.string.one_moment))
    }
}

private fun doPlay(c: AppContainer, nav: TvNav, song: Song, from: String) {
    playEpisode(c, song, from)
    nav.go(TvRoute.Player)
}

@Composable
private fun PodcastEpisodeRow(song: Song, played: Boolean, left: Long?, tag: String, onPlay: () -> Unit) {
    val duration = when {
        left != null && left > 0 -> tvTime(left) + pod(" left", " pozostało")
        song.durationSec > 0 -> tvTime(song.durationSec * 1000L)
        else -> null
    }
    val c = LocalContainer.current
    // Reuse Prism's existing queue; the main row still plays/resumes on OK.
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        TvSongRow(if (played) "✓  ${song.title}" else song.title, song.artistText, duration, onPlay,
            Modifier.weight(1f).tvItem(tag), art = song.thumbnail)
        TvIconButton(PrismIcons.Queue, tr(R.string.add_to_queue), {
            c.player.addToQueue(song)
        }, Modifier.tvItem("$tag/queue"))
    }
}
private fun LazyListScope.episodes(
    title: String, key: String, songs: List<Song>, played: Set<String>, progress: Map<String, Long>, play: (Song) -> Unit,
) {
    if (songs.isEmpty()) return
    item("$key/title") { Heading(title) }
    items(songs.distinctBy { it.id }, key = { "$key/${it.id}" }) { song ->
        PodcastEpisodeRow(song, song.id in played, progress[song.id], "$TAG/$key/${song.id}") { play(song) }
    }
}

/** TV keyboard opens only after OK; Back leaves editing, never the entire podcast place. */
@Composable
internal fun PodcastInput(
    value: String, hint: String, id: String, onChange: (String) -> Unit, submitted: () -> Unit = {},
) {
    var typing by remember { mutableStateOf(false) }
    val focus = remember { FocusRequester() }
    val keyboard = LocalSoftwareKeyboardController.current
    val close = { keyboard?.hide(); typing = false; submitted() }
    if (typing) {
        BackHandler { close() }
        LaunchedEffect(Unit) { runCatching { focus.requestFocus() }; keyboard?.show() }
        com.prism.music.ui.tv.HoldsAmbient()
        val scheme = MaterialTheme.colorScheme
        BasicTextField(value = value, onValueChange = { onChange(it.take(600)) }, singleLine = true,
            textStyle = MaterialTheme.typography.titleMedium.copy(color = scheme.onSurface),
            cursorBrush = SolidColor(scheme.primary),
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
            keyboardActions = KeyboardActions(onSearch = { close() }, onDone = { close() }),
            modifier = Modifier.fillMaxWidth().height(52.dp).background(scheme.surfaceVariant, RoundedCornerShape(16.dp))
                .focusRequester(focus).testTag("$TAG/$id/input"),
            decorationBox = { inner ->
                Box(Modifier.fillMaxSize().padding(horizontal = 18.dp), contentAlignment = Alignment.CenterStart) {
                    if (value.isBlank()) Hint(hint)
                    inner()
                }
            })
    } else {
        TvButton(value.ifBlank { hint }.take(90), { typing = true }, Modifier.tvItem("$TAG/$id"))
    }
}

/**
 * The TV's podcast section. RSS engine and player are owned by Prism; the only additional data are
 * country and genre metadata in private preferences. No directory requests until Discover/Search is visible.
 * Section and selected show survive leaving it for the player via the shell's saveable state holder.
 */
@Composable
fun TvPodcastsPage(nav: TvNav) {
    val c = LocalContainer.current
    val context = LocalContext.current
    val prefs = remember(context) { context.podcastPrefs() }
    val scope = rememberCoroutineScope()
    val directory = remember(c) { TvPodcastDirectory(c.http) }
    val online by c.network.online.collectAsState()
    val settings by c.settings.flow.collectAsState()
    val resume by c.episodes.inProgress.collectAsState()
    val played by c.episodes.played.collectAsState()
    val progress = remember(resume) { resume.associate { it.song.id to it.leftMs } }
    val store by produceState<RssPodcasts?>(null, c) { value = withContext(Dispatchers.IO) { c.rssPodcasts } }
    val feeds by if (store != null) store!!.shows.collectAsState() else remember { mutableStateOf(emptyList<RssShow>()) }

    var tab by rememberSaveable { mutableStateOf(PodcastTab.DISCOVER) }
    val (countrySelection, updateCountries) = rememberPodcastCountrySelection()
    val regions = countrySelection.active
    var editingCountries by rememberSaveable { mutableStateOf(false) }
    var genre by rememberSaveable { mutableIntStateOf(0) }
    var query by rememberSaveable { mutableStateOf("") }
    var selected by rememberSaveable { mutableStateOf("") }  // YTM or RSS id
    var pendingFeed by rememberSaveable { mutableStateOf("") }
    var pendingTitle by rememberSaveable { mutableStateOf("") }
    var pendingAuthor by rememberSaveable { mutableStateOf("") }
    var pendingArt by rememberSaveable { mutableStateOf<String?>(null) }
    var pendingEpisode by rememberSaveable { mutableStateOf<String?>(null) }
    var pendingAudio by rememberSaveable { mutableStateOf<String?>(null) }
    var pendingGenres by rememberSaveable { mutableStateOf("") }
    var manual by rememberSaveable { mutableStateOf(false) }
    var address by rememberSaveable { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var notice by rememberSaveable { mutableStateOf<String?>(null) }
    var refresh by rememberSaveable { mutableIntStateOf(0) }
    val memory = LocalTvFocusMemory.current
    val sectionKey = LocalTvScreen.current

    if (editingCountries) {
        val closeEditor = { editingCountries = false; memory.opening(sectionKey) }
        BackHandler { closeEditor() }
        TvPodcastCountryManager(countrySelection, updateCountries, closeEditor, "$sectionKey/countries")
        return
    }

    // New detail pages take focus independently; Back lands on the preceding card, not the music navigation rail.
    val detailKey = "$sectionKey/detail/${selected.ifBlank { if (manual) "rss" else pendingFeed }}"
    val atDetail = selected.isNotBlank() || pendingFeed.isNotBlank() || manual
    fun clearDetail() {
        if (busy) return
        selected = ""; pendingFeed = ""; pendingEpisode = null; pendingAudio = null; manual = false; notice = null
        memory.opening(sectionKey)
    }
    fun selectShow(id: String) {
        selected = id; pendingFeed = ""; manual = false; notice = null; memory.opening("$sectionKey/detail/$id")
    }
    fun chooseDirectory(feed: String, title: String, author: String, art: String?, genres: Set<Int>, episode: String? = null, audio: String? = null) {
        pendingFeed = feed; pendingTitle = title; pendingAuthor = author; pendingArt = art
        pendingGenres = encodeGenres(genres); pendingEpisode = episode; pendingAudio = audio
        selected = ""; manual = false; notice = null; memory.opening("$sectionKey/detail/$feed")
    }
    fun chooseDirectory(show: TvDirectoryShow) = chooseDirectory(show.feed, show.title, show.author, show.art, show.genres)
    fun chooseEpisode(ep: TvDirectoryEpisode) = chooseDirectory(ep.feed, ep.show, "", ep.art, ep.genre, ep.title, ep.audio)
    val play: (Song) -> Unit = { song -> doPlay(c, nav, song, tr(R.string.podcasts)) }

    // Explicit follow (or follow & play). A search result never mutates RSS library by merely being opened.
    // Only a unique match in Prism's validated feed can be played from Apple's episode result.
    fun follow() {
        if (busy || store == null || !online) return
        val feed = (if (manual) address else pendingFeed).trim()
        if (feed.isBlank()) return
        val episode = pendingEpisode.takeUnless { manual }
        val audio = pendingAudio.takeUnless { manual }
        val genres = if (manual) "" else pendingGenres
        val rss = store ?: return
        busy = true; notice = null
        scope.launch {
            try {
                val existing = rss.shows.value.firstOrNull { it.feedUrl.equals(feed, true) }
                val show = existing ?: rss.add(feed)
                if (genres.isNotBlank()) prefs.edit().putString(GENRE_PREFIX + show.id, genres).apply()
                val match = episode?.let { matchTvPodcastEpisode(show.episodes, audio, it) }
                selected = show.id; pendingFeed = ""; pendingEpisode = null; pendingAudio = null; manual = false
                memory.opening("$sectionKey/detail/${show.id}")
                if (episode != null && match == null)
                    notice = pod("That episode is not uniquely present in this feed. Choose from its verified episodes.", "Nie znaleziono jednoznacznie tego odcinka w kanale. Wybierz odcinek z oficjalnej listy.")
                if (match != null) play(match.song(show))
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { notice = e.friendlyMessage() }
            finally { busy = false }
        }
    }

    if (atDetail) {
        BackHandler { clearDetail() }
        CompositionLocalProvider(LocalTvScreen provides detailKey) {
            when {
                selected.startsWith(Song.RSS_PREFIX) -> {
                    val show = feeds.firstOrNull { it.id == selected }
                    RssDetail(show, store, busy, notice, online, played, progress, play, onExit = { clearDetail() },
                        onRemove = { id ->
                            val rss = store
                            if (rss != null && !busy) {
                                busy = true
                                scope.launch {
                                    try {
                                        rss.remove(id).forEach { ep -> c.episodes.forget(ep); c.episodes.unmarkPlayed(ep) }
                                        prefs.edit().remove(GENRE_PREFIX + id).apply()
                                        busy = false
                                        clearDetail()
                                    } catch (e: CancellationException) { throw e }
                                    catch (e: Exception) { notice = e.friendlyMessage() }
                                    finally { busy = false }
                                }
                            }
                        })
                }
                selected.isNotBlank() -> YoutubeDetail(c, selected, online, settings.isLoggedIn, played, progress, play, ::clearDetail)
                else -> LazyColumn(Modifier.fillMaxSize().testTag("$TAG/follow"),
                    contentPadding = PaddingValues(32.dp), verticalArrangement = Arrangement.spacedBy(18.dp)) {
                    item { TvButton(tr(R.string.cancel), ::clearDetail, Modifier.tvItem("$TAG/follow/back", entry = true)) }
                    if (manual) {
                        item { Heading(pod("Add podcast by RSS", "Dodaj podcast z RSS")) }
                        item { PodcastInput(address, pod("Feed address (URL)", "Adres kanału (URL)"), "rss_address", { address = it }) }
                    } else {
                        item {
                            Row(horizontalArrangement = Arrangement.spacedBy(20.dp)) {
                                Artwork(pendingArt, Modifier.size(100.dp), RoundedCornerShape(8.dp), size = 256)
                                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                    Heading(pendingTitle.ifBlank { pendingFeed })
                                    if (pendingAuthor.isNotBlank()) Hint(pendingAuthor)
                                    pendingEpisode?.let { Text(it, style = MaterialTheme.typography.titleMedium) }
                                }
                            }
                        }
                    }
                    item {
                        val isFollowing = feeds.any { it.feedUrl.equals(pendingFeed, true) }
                        val label = when {
                            busy -> tr(R.string.one_moment)
                            pendingEpisode != null && isFollowing -> pod("Play from followed podcast", "Odtwórz z obserwowanego podcastu")
                            pendingEpisode != null -> pod("Follow and play episode", "Obserwuj i odtwórz odcinek")
                            isFollowing -> pod("Open podcast", "Otwórz podcast")
                            else -> pod("Follow podcast", "Obserwuj podcast")
                        }
                        TvButton(label, ::follow, Modifier.tvItem("$TAG/follow/action"), primary = true)
                    }
                    item { Hint(pod("Playback uses the show's verified RSS feed.", "Odtwarzanie przez zweryfikowany kanał RSS podcastu.")) }
                    if (notice != null) item { Hint(notice!!) }
                    if (!online) item { Hint(pod("Offline", "Offline")) }
                }
            }
        }
        return
    }

    // Category personalisation only uses followed shows and listening progress stored on this device.
    val recommendations = remember(feeds, resume, refresh) {
        tvPodcastPreferredGenres(feeds.associate { it.id to decodeGenres(prefs.getString(GENRE_PREFIX + it.id, null)) },
            resume.mapNotNull { it.song.podcastId }.toSet())
    }
    val followed = remember(feeds) { feeds.map { it.feedUrl }.toSet() }
    val topChart = if (tab == PodcastTab.DISCOVER && regions.isNotEmpty()) fetch(Triple(regions, genre, refresh), online) { directory.top(regions, genre) } else null
    // A larger selection still gets a cross-region chart for every recommendation, but two shelves
    // keep the amount of network work small on old TVs.
    val personal = if (tab == PodcastTab.DISCOVER && genre == 0 && regions.isNotEmpty()) recommendations.take(if (regions.size > 2) 2 else 3).map { g ->
        androidx.compose.runtime.key(g) {
            g to fetch(Triple(regions, g, refresh), online) {
                val found = directory.top(regions, g)
                found.copy(items = found.items.filterNot { it.feed in followed })
            }
        }
    } else emptyList()
    val ytHome = if (tab == PodcastTab.DISCOVER) fetch(refresh, online) { c.ytm.podcastsHome() } else null
    val searchKey = query.trim() to regions
    val searching = tab == PodcastTab.SEARCH && query.trim().length >= 2
    val publicShows = if (searching && regions.isNotEmpty()) fetch(searchKey, online, 400) { directory.searchShows(query, regions) } else null
    val publicEpisodes = if (searching && regions.isNotEmpty()) fetch(searchKey, online, 400) { directory.searchEpisodes(query, regions) } else null
    val ytShows = if (searching) fetch(query, online, 400) { c.ytm.search(query.trim(), SearchFilter.PODCASTS).items.filterIsInstance<PodcastItem>() } else null
    val ytEpisodes = if (searching) fetch(query, online, 400) { c.ytm.search(query.trim(), SearchFilter.EPISODES).items.filterIsInstance<SongItem>().map { it.song } } else null
    LazyColumn(Modifier.fillMaxSize().testTag(TAG), contentPadding = PaddingValues(horizontal = 30.dp, vertical = 24.dp),
        verticalArrangement = Arrangement.spacedBy(18.dp)) {
        item("title") { Heading(tr(R.string.podcasts)) }
        item("tabs") {
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                PodcastTab.entries.forEach { t ->
                    TvButton(tabLabel(t), { tab = t }, Modifier.tvItem("$TAG/tab/${t.name}", entry = t == PodcastTab.DISCOVER), primary = tab == t)
                }
            }
        }
        if (tab != PodcastTab.LIBRARY) item("countries") {
            TvPodcastCountrySelector(countrySelection, { updateCountries(countrySelection.toggle(it)) }) {
                editingCountries = true
                memory.opening("$sectionKey/countries")
            }
        }
        when (tab) {
            PodcastTab.DISCOVER -> {
                item("genres") {
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Hint(pod("Categories", "Kategorie"))
                        LazyRow(Modifier.rememberedFocus(), contentPadding = PaddingValues(4.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            items(tvPodcastGenres, key = { it.id }) { g ->
                                TvButton(pod(g.en, g.pl), { genre = g.id }, Modifier.tvItem("$TAG/genre/${g.id}"), primary = genre == g.id)
                            }
                        }
                        TvButton(pod("Refresh discovery", "Odśwież odkrywanie"), { directory.clearCharts(); refresh++ }, Modifier.tvItem("$TAG/discover/refresh"))
                    }
                }
                item("directory-heading") { Heading(pod("Public podcasts", "Podcasty publiczne") + podcastRegionSummary(regions)) }
                topChart?.let { chart ->
                    val label = tvPodcastGenres.first { it.id == genre }
                    directoryShelf(pod(label.en, label.pl), "top", chart, ::chooseDirectory)
                }
                if (personal.isNotEmpty()) {
                    item("personal-heading") { Heading(pod("Based on the podcasts you follow", "Na podstawie obserwowanych podcastów")) }
                    personal.forEach { (g, result) ->
                        val label = tvPodcastGenres.first { it.id == g }
                        directoryShelf(pod(label.en, label.pl), "recommended/$g", result, ::chooseDirectory)
                    }
                }
                item("youtube-heading") { Heading("YouTube Music") }
                ytHome?.let { result ->
                    status("ytm-discovery/state", result)
                    if (result.value?.isEmpty() == true) item("ytm-discovery/empty") { Hint(tr(R.string.no_results)) }
                    result.value.orEmpty().take(12).forEachIndexed { i, shelf ->
                        val cards = shelf.items.mapNotNull { item ->
                            when (item) {
                                is PodcastItem -> PodcastCard(item.id, item.title, item.subtitle, item.thumbnail) { selectShow(item.id) }
                                is SongItem -> item.song.takeIf { it.isEpisode }?.let { ss -> PodcastCard(ss.id, ss.title, ss.artistText, ss.thumbnail) { play(ss) } }
                                else -> null
                            }
                        }
                        podcastShelf(shelf.title, "ytm-discovery/$i", cards)
                    }
                }
            }
            PodcastTab.SEARCH -> {
                item("search") { PodcastInput(query, pod("Search shows and episodes", "Szukaj podcastów i odcinków"), "search", { query = it }) }
                if (query.trim().length >= 2) {
                    publicShows?.let { directoryShelf(pod("Public podcast shows", "Podcasty publiczne"), "directory-shows", it, ::chooseDirectory) }
                    ytShows?.let {
                        val title = "YouTube Music · " + tr(R.string.shows)
                        status("ytm-shows/state", it)
                        if (it.value?.isEmpty() == true) item("ytm-shows/empty") { Heading(title); Hint(tr(R.string.no_results)) }
                        podcastShelf(title, "ytm-shows", it.value.orEmpty().map { p ->
                            PodcastCard(p.id, p.title, p.subtitle, p.thumbnail) { selectShow(p.id) }
                        })
                    }
                    item("public-episodes/title") { Heading(pod("Public episodes", "Odcinki publiczne")) }
                    publicEpisodes?.let { result ->
                        status("public-episodes/state", result)
                        result.value?.let { regional ->
                            directoryWarnings("public-episodes", regional.failedRegions)
                            if (regional.items.isEmpty() && regional.failedRegions.size < regions.size)
                                item("public-episodes/empty") { Hint(tr(R.string.no_results)) }
                        }
                        items(result.value?.items.orEmpty(), key = { "public-episode/" + it.feed + it.id }) { e ->
                            TvSongRow(e.title, e.show, e.durationMs.takeIf { it > 0 }?.let(::tvTime),
                                { chooseEpisode(e) }, Modifier.fillMaxWidth().tvItem("$TAG/public-episode/" + e.feed + e.id), art = e.art)
                        }
                    }
                    ytEpisodes?.let { result ->
                        val title = "YouTube Music · " + tr(R.string.episodes)
                        status("ytm-episodes/state", result)
                        if (result.value?.isEmpty() == true) item("ytm-episodes/empty") { Heading(title); Hint(tr(R.string.no_results)) }
                        episodes(title, "ytm-episodes", result.value.orEmpty(), played, progress, play)
                    }
                } else item { Hint(pod("Type at least two characters to search both sources.", "Wpisz co najmniej dwa znaki, aby przeszukać oba źródła.")) }
            }
            PodcastTab.LIBRARY -> {
                item("rss-add") {
                    TvButton(pod("Add by RSS address", "Dodaj przez adres RSS"), {
                        manual = true; address = ""; memory.opening("$sectionKey/detail/rss")
                    }, Modifier.tvItem("$TAG/rss/add"))
                }
                episodes(tr(R.string.continue_listening), "resume", resume.map { it.song }, played, progress, play)
                podcastShelf(pod("Followed podcasts (RSS)", "Obserwowane podcasty (RSS)"), "rss-shows", feeds.map { f ->
                    PodcastCard(f.id, f.title, f.author, f.image) { selectShow(f.id) }
                })
                if (feeds.isEmpty() && store != null) item("empty-rss") { Hint(pod("Follow a podcast from Discover or Search.", "Obserwuj podcast z Odkrywaj lub Szukaj.")) }
                if (settings.isLoggedIn) item("ytm-library") { YoutubeLibrary(c, online, refresh, ::selectShow, play) }
                else item("signin") { Hint(pod("Connect YouTube Music for its saved shows and episodes. RSS works without an account.", "Połącz YouTube Music, aby mieć zapisane podcasty i odcinki. RSS działa bez konta.")) }
            }
        }
    }
}

private fun LazyListScope.directoryWarnings(key: String, failed: List<String>) {
    if (failed.isNotEmpty()) item("$key/regions-unavailable") {
        Hint(pod("Unavailable catalogue regions: ", "Niedostępne katalogi: ") + failed.joinToString(", "))
    }
}

private fun LazyListScope.directoryShelf(title: String, key: String, result: Fetch<TvRegionalResults<TvDirectoryShow>>, onShow: (TvDirectoryShow) -> Unit) {
    status("$key/state", result)
    result.value?.let { regional ->
        directoryWarnings(key, regional.failedRegions)
        if (regional.items.isEmpty() && regional.failedRegions.isEmpty())
            item("$key/empty") { Heading(title); Hint(tr(R.string.no_results)) }
        podcastShelf(title, key, regional.items.map { show ->
            PodcastCard(show.feed, show.title, show.author, show.art) { onShow(show) }
        })
    }
}

@Composable
private fun HorizontalEpisodes(cards: List<PodcastCard>, key: String) {
    // A horizontal lazy row rather than eagerly mounting every episode in a nested vertical list.
    LazyRow(Modifier.rememberedFocus(), contentPadding = PaddingValues(6.dp), horizontalArrangement = Arrangement.spacedBy(22.dp)) {
        items(cards.distinctBy { it.id }, key = { it.id }) { card ->
            TvCard(card.art, card.title, card.author, card.open, Modifier.tvItem("$TAG/$key/${card.id}"), width = 168.dp)
        }
    }
}

@Composable
private fun YoutubeLibrary(c: AppContainer, online: Boolean, refresh: Int, show: (String) -> Unit, play: (Song) -> Unit) {
    val shows = fetch(refresh, online) { c.ytm.libraryPodcasts() }
    val eps = fetch(refresh, online) { c.ytm.savedEpisodes() }
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Heading("YouTube Music · " + tr(R.string.your_shows))
        when {
            shows.loading -> Hint(tr(R.string.one_moment))
            shows.error != null -> Hint(shows.error)
            shows.value.isNullOrEmpty() -> Hint(tr(R.string.no_results))
            else -> HorizontalEpisodes(shows.value.map { p -> PodcastCard(p.id, p.title, p.subtitle, p.thumbnail) { show(p.id) } }, "ytm-saved-shows")
        }
        Heading(tr(R.string.episodes_for_later))
        when {
            eps.loading -> Hint(tr(R.string.one_moment))
            eps.error != null -> Hint(eps.error)
            eps.value.isNullOrEmpty() -> Hint(tr(R.string.no_results))
            else -> HorizontalEpisodes(eps.value.map { s -> PodcastCard(s.id, s.title, s.artistText, s.thumbnail) { play(s) } }, "ytm-saved-episodes")
        }
    }
}

@Composable
private fun DetailHeading(title: String, author: String?, art: String?, description: String?) {
    var expanded by rememberSaveable(title) { mutableStateOf(false) }
    Row(horizontalArrangement = Arrangement.spacedBy(18.dp), verticalAlignment = Alignment.CenterVertically) {
        Artwork(art, Modifier.size(120.dp), shape = RoundedCornerShape(8.dp), size = 360)
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Heading(title)
            author?.takeIf { it.isNotBlank() }?.let { Hint(it) }
            description?.takeIf { it.isNotBlank() }?.let {
                Text(it, style = MaterialTheme.typography.bodyMedium, maxLines = if (expanded) 20 else 3, overflow = TextOverflow.Ellipsis)
                TvButton(if (expanded) pod("Show less", "Pokaż mniej") else pod("Read description", "Czytaj opis"), { expanded = !expanded }, Modifier.tvItem("$TAG/detail/description"))
            }
        }
    }
}
@Composable
private fun RssDetail(show: RssShow?, store: RssPodcasts?, busy: Boolean, notice: String?, online: Boolean,
    played: Set<String>, progress: Map<String, Long>, play: (Song) -> Unit, onExit: () -> Unit, onRemove: (String) -> Unit) {
    var query by rememberSaveable(show?.id) { mutableStateOf("") }
    var refresh by remember { mutableIntStateOf(0) }
    var problem by remember { mutableStateOf<String?>(null) }
    var loading by remember { mutableStateOf(false) }
    var removing by remember { mutableStateOf(false) }
    val c = LocalContainer.current
    LaunchedEffect(show?.id, online, refresh) {
        val id = show?.id ?: return@LaunchedEffect
        if (!online || store == null) return@LaunchedEffect
        loading = true; problem = null
        try { store.refresh(id) { ep -> c.episodes.positionOf(ep) > 0 || c.player.currentSong.value?.id == ep } }
        catch (e: CancellationException) { throw e }
        catch (e: Exception) { problem = e.friendlyMessage() }
        finally { loading = false }
    }
    LazyColumn(Modifier.fillMaxSize().testTag("$TAG/rss/detail"), contentPadding = PaddingValues(32.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)) {
        item { TvButton(pod("Back", "Wstecz"), onExit, Modifier.tvItem("$TAG/detail/back", entry = true)) }
        if (notice != null) item("notice") { Hint(notice) }
        if (show == null) {
            item("missing") { Hint(if (store == null) tr(R.string.one_moment) else pod("Podcast not found", "Nie znaleziono podcastu")) }
            return@LazyColumn
        }
        item("header") { DetailHeading(show.title, show.author, show.image, show.description) }
        item("actions") {
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                TvButton(if (loading) tr(R.string.one_moment) else pod("Refresh feed", "Odśwież kanał"), { if (!loading) refresh++ }, Modifier.tvItem("$TAG/rss/refresh"))
                if (!removing) TvButton(pod("Unfollow", "Przestań obserwować"), { removing = true }, Modifier.tvItem("$TAG/rss/remove"))
                else {
                    TvButton(if (busy) tr(R.string.one_moment) else pod("Confirm unfollow", "Potwierdź usunięcie"), { onRemove(show.id) }, Modifier.tvItem("$TAG/rss/confirm"))
                    TvButton(tr(R.string.cancel), { removing = false }, Modifier.tvItem("$TAG/rss/cancel"))
                }
            }
        }
        if (problem != null) item("error") { Hint(problem!!) }
        item("filter") { PodcastInput(query, tr(R.string.search_this_show_s_episodes), "rss_filter", { query = it }) }
        val q = query.trim()
        val songs = show.episodes.filter { it.title.contains(q, true) || it.description.orEmpty().contains(q, true) }.map { it.song(show) }
        episodes(tr(R.string.episodes), "rss-list", songs, played, progress, play)
        if (songs.isEmpty()) item("empty") { Hint(tr(R.string.no_results)) }
    }
}

@Composable
private fun YoutubeDetail(c: AppContainer, id: String, online: Boolean, signedIn: Boolean, played: Set<String>,
    progress: Map<String, Long>, play: (Song) -> Unit, onExit: () -> Unit) {
    var refresh by remember { mutableIntStateOf(0) }
    val result = fetch(id to refresh, online) { c.ytm.podcast(id) }
    val page = result.value
    val scope = rememberCoroutineScope()
    val extra = remember(id, refresh) { mutableStateListOf<Episode>() }
    var more by remember(id, refresh) { mutableStateOf<String?>(null) }
    var ready by remember(id, refresh) { mutableStateOf(false) }
    var query by rememberSaveable(id) { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var saved by remember(id, refresh) { mutableStateOf<Boolean?>(null) }
    var problem by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(page) {
        if (page != null && !ready) { more = page.continuation; saved = page.savedToLibrary; ready = true }
    }
    LazyColumn(Modifier.fillMaxSize().testTag("$TAG/ytm/detail"), contentPadding = PaddingValues(32.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)) {
        item { TvButton(pod("Back", "Wstecz"), onExit, Modifier.tvItem("$TAG/detail/back", entry = true)) }
        status("status", result)
        if (result.error != null) item("retry") { TvButton(pod("Try again", "Spróbuj ponownie"), { refresh++ }, Modifier.tvItem("$TAG/ytm/retry")) }
        if (page == null) return@LazyColumn
        item("header") { DetailHeading(page.title, page.author?.name, page.thumbnail, page.description) }
        if (signedIn && saved != null) item("follow") {
            TvButton(if (saved == true) tr(R.string.remove_from_library) else tr(R.string.save_to_library), {
                if (!busy) {
                    val next = saved != true
                    busy = true
                    scope.launch {
                        try { c.ytm.setLibrarySaved(page.playlistId, next); saved = next }
                        catch (e: CancellationException) { throw e }
                        catch (e: Exception) { problem = e.friendlyMessage() }
                        finally { busy = false }
                    }
                }
            }, Modifier.tvItem("$TAG/ytm/follow"))
        }
        item("filter") { PodcastInput(query, tr(R.string.search_this_show_s_episodes), "ytm_filter", { query = it }) }
        val q = query.trim()
        val shown = (page.episodes + extra).filter { it.song.title.contains(q, true) || it.description.orEmpty().contains(q, true) }
        episodes(tr(R.string.episodes), "ytm-list", shown.map { it.song }, played + shown.filter { it.played }.map { it.song.id }, progress, play)
        if (shown.isEmpty()) item("empty") { Hint(tr(R.string.no_results)) }
        if (more != null) item("more") {
            TvButton(if (busy) tr(R.string.one_moment) else tr(R.string.more_episodes), {
                val token = more
                if (token != null && !busy) {
                    busy = true
                    scope.launch {
                        try {
                            val (episodes, next) = c.ytm.podcastEpisodes(token, PodcastItem(page.id, page.title, page.author?.name.orEmpty(), page.thumbnail))
                            extra.addAll(episodes)
                            more = next?.takeIf { it != token && episodes.isNotEmpty() }
                        } catch (e: CancellationException) { throw e }
                        catch (e: Exception) { problem = e.friendlyMessage() }
                        finally { busy = false }
                    }
                }
            }, Modifier.tvItem("$TAG/ytm/more"))
        }
        if (problem != null) item("problem") { Hint(problem!!) }
    }
}
