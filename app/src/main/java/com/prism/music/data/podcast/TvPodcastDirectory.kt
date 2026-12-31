/*
 * Prism TV's public podcast directory adapter. New code, inspired by GlassCast's
 * PodcastSearch.kt/DiscoverScreen.kt (GPL-3.0, theglassmaker/GlassCast-for-Android).
 * Attribution: https://github.com/theglassmaker/GlassCast-for-Android
 * Does not talk to YouTube or use account credentials; playback remains Prism RSS.
 */
package com.prism.music.data.podcast

import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import org.json.JSONObject
import java.io.IOException
import java.util.Locale
import java.util.concurrent.TimeUnit

internal data class TvDirectoryShow(
    val id: String, val title: String, val author: String, val feed: String,
    val art: String?, val genres: Set<Int>,
)
internal data class TvDirectoryEpisode(
    val id: String, val title: String, val show: String, val feed: String,
    val audio: String?, val art: String?, val durationMs: Long, val genre: Set<Int>,
)
internal data class TvPodcastGenre(val id: Int, val en: String, val pl: String)
internal val tvPodcastGenres = listOf(
    TvPodcastGenre(0, "Top podcasts", "Najpopularniejsze"),
    TvPodcastGenre(1489, "News", "Wiadomości"),
    TvPodcastGenre(1324, "Society", "Społeczeństwo"),
    TvPodcastGenre(1318, "Technology", "Technologia"),
    TvPodcastGenre(1304, "Education", "Edukacja"),
    TvPodcastGenre(1533, "Science", "Nauka"),
    TvPodcastGenre(1487, "History", "Historia"),
    TvPodcastGenre(1303, "Comedy", "Komedia"),
    TvPodcastGenre(1488, "True crime", "Prawdziwe zbrodnie"),
    TvPodcastGenre(1512, "Health", "Zdrowie"),
    TvPodcastGenre(1321, "Business", "Biznes"),
    TvPodcastGenre(1301, "Arts", "Sztuka"),
    TvPodcastGenre(1310, "Music", "Muzyka"),
    TvPodcastGenre(1545, "Sports", "Sport"),
    TvPodcastGenre(1320, "Fiction", "Fikcja"),
    TvPodcastGenre(1314, "Religion", "Religia"),
)
internal data class TvRegionalResults<T>(val items: List<T>, val failedRegions: List<String> = emptyList())

/** Round robin keeps the first store from drowning out the others. Duplicate feeds/episodes take one slot. */
internal fun <T, K> mergeTvPodcastRegions(rows: List<List<T>>, max: Int, key: (T) -> K): List<T> {
    if (max <= 0) return emptyList()
    val seen = HashSet<K>()
    val result = ArrayList<T>()
    for (i in 0 until (rows.maxOfOrNull { it.size } ?: 0)) {
        for (row in rows) {
            val item = row.getOrNull(i) ?: continue
            if (seen.add(key(item))) result.add(item)
            if (result.size >= max) return result
        }
    }
    return result
}

/** Short-lived, bounded metadata cache; never retain raw HTTP bodies or cache failures. */
private class TvDirectoryCache<T>(private val capacity: Int, ttlMinutes: Long) {
    private val ttl = TimeUnit.MINUTES.toNanos(ttlMinutes)
    private data class Entry<T>(val at: Long, val items: List<T>)
    private val entries = LinkedHashMap<String, Entry<T>>(capacity, 0.75f, true)
    private var generation = 0L

    suspend fun get(key: String, load: suspend () -> List<T>): List<T> {
        val started = synchronized(this) {
            val current = entries[key]
            if (current != null && System.nanoTime() - current.at < ttl) return current.items
            entries.remove(key)
            generation
        }
        val items = load()
        synchronized(this) {
            if (started == generation) {
                entries[key] = Entry(System.nanoTime(), items)
                while (entries.size > capacity) entries.remove(entries.keys.first())
            }
        }
        return items
    }

    @Synchronized fun clear() { generation++; entries.clear() }
}

private const val MAX_BODY_BYTES = 2L * 1024 * 1024

/** Bounded, cancellable public Apple requests, sharing Prism's network configuration and connection pool. */
internal class TvPodcastDirectory(client: OkHttpClient) {
    private val requests = Semaphore(3)
    private val http = client.newBuilder().followRedirects(false).followSslRedirects(false)
        .callTimeout(18, TimeUnit.SECONDS).build()
    private fun country(value: String) = value.uppercase(Locale.ROOT).also { require(it in tvPodcastCountries) }
    private val showCache = TvDirectoryCache<TvDirectoryShow>(24, 2)
    private val episodeCache = TvDirectoryCache<TvDirectoryEpisode>(24, 2)
    private val chartCache = TvDirectoryCache<TvDirectoryShow>(48, 5)
    fun clearCharts() = chartCache.clear()

    private suspend fun get(url: okhttp3.HttpUrl): JSONObject = suspendCancellableCoroutine { continuation ->
        val call = http.newCall(Request.Builder().url(url).header("Accept", "application/json").build())
        continuation.invokeOnCancellation { call.cancel() }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                if (continuation.isActive) continuation.resumeWith(Result.failure(e))
            }
            override fun onResponse(call: Call, response: Response) {
                val result = runCatching {
                    response.use { r ->
                        if (!r.isSuccessful) throw IOException("Podcast directory HTTP ${r.code}")
                        val body = r.body ?: throw IOException("Empty podcast directory response")
                        if (body.contentLength() > MAX_BODY_BYTES) throw IOException("Podcast directory response too large")
                        val source = body.source()
                        if (source.request(MAX_BODY_BYTES + 1)) throw IOException("Podcast directory response too large")
                        JSONObject(source.readUtf8())
                    }
                }
                if (continuation.isActive) continuation.resumeWith(result)
            }
        })
    }
    suspend fun searchShows(q: String, region: String): List<TvDirectoryShow> {
        if (q.trim().length < 2) return emptyList()
        val url = "https://itunes.apple.com/search".toHttpUrl().newBuilder()
            .addQueryParameter("media", "podcast").addQueryParameter("entity", "podcast")
            .addQueryParameter("limit", "40").addQueryParameter("country", country(region))
            .addQueryParameter("term", q.trim().take(200)).build()
        return showCache.get(url.toString()) { parseShows(get(url)) }
    }
    suspend fun searchEpisodes(q: String, region: String): List<TvDirectoryEpisode> {
        if (q.trim().length < 2) return emptyList()
        val url = "https://itunes.apple.com/search".toHttpUrl().newBuilder()
            .addQueryParameter("media", "podcast").addQueryParameter("entity", "podcastEpisode")
            .addQueryParameter("limit", "40").addQueryParameter("country", country(region))
            .addQueryParameter("term", q.trim().take(200)).build()
        return episodeCache.get(url.toString()) { parseEpisodes(get(url)) }
    }
    private suspend fun <T, K> across(
        regions: List<String>, limit: Int, identify: (T) -> K, request: suspend (String) -> List<T>,
    ): TvRegionalResults<T> = coroutineScope {
        val valid = validTvPodcastCountries(regions)
        val gathered = valid.map { region ->
            async {
                try {
                    region to requests.withPermit { request(region) }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    region to null
                }
            }
        }.awaitAll()
        val failed = gathered.filter { it.second == null }.map { it.first }
        // Still a bounded result, but let every selected store contribute its first
        // distinct item even when the selection is larger than the old 90-item shelf.
        TvRegionalResults(mergeTvPodcastRegions(gathered.mapNotNull { it.second }, maxOf(limit, valid.size), identify), failed)
    }

    suspend fun searchShows(q: String, regions: List<String>): TvRegionalResults<TvDirectoryShow> =
        across(regions, 90, { it.feed }) { searchShows(q, it) }

    suspend fun searchEpisodes(q: String, regions: List<String>): TvRegionalResults<TvDirectoryEpisode> =
        across(regions, 90, { ep -> ep.feed to ep.id }) { searchEpisodes(q, it) }

    suspend fun top(regions: List<String>, genre: Int = 0): TvRegionalResults<TvDirectoryShow> =
        across(regions, 90, { it.feed }) { top(it, genre, if (regions.size == 1) 30 else 20) }

    /** The chart's country is never silently replaced with another one. Lookup restores chart order. */
    suspend fun top(region: String, genre: Int = 0, limit: Int = 30): List<TvDirectoryShow> {
        require(tvPodcastGenres.any { it.id == genre })
        val c = country(region).lowercase(Locale.ROOT)
        val suffix = if (genre == 0) "" else "genre=$genre/"
        val chartUrl = "https://itunes.apple.com/$c/rss/toppodcasts/limit=${limit.coerceIn(1, 50)}/${suffix}json".toHttpUrl()
        return chartCache.get(chartUrl.toString()) {
            val ids = parseChart(get(chartUrl))
            if (ids.isEmpty()) emptyList()
            else {
                val url = "https://itunes.apple.com/lookup".toHttpUrl().newBuilder()
                    .addQueryParameter("country", c).addQueryParameter("id", ids.joinToString(",")).build()
                val byId = parseShows(get(url)).associateBy { it.id }
                ids.mapNotNull(byId::get)
            }
        }
    }

    companion object {
        private fun JSONObject.clean(name: String): String? = optString(name, "").takeIf { it.isNotBlank() && it != "null" }?.take(4096)
        private fun feed(s: String?): String? = s?.takeIf { it.startsWith("https://", true) || it.startsWith("http://", true) }
        private fun JSONObject.art(): String? = clean("artworkUrl600") ?: clean("artworkUrl160") ?: clean("artworkUrl100")
        private fun JSONObject.genres(): Set<Int> {
            val array = optJSONArray("genreIds")
            val known = tvPodcastGenres.map { it.id }.toSet()
            return buildSet {
                clean("primaryGenreId")?.toIntOrNull()?.takeIf { it != 0 && it in known }?.let(::add)
                if (array != null) for (i in 0 until minOf(array.length(), 20)) {
                    array.optString(i).toIntOrNull()?.takeIf { it != 0 && it in known }?.let(::add)
                }
            }
        }
        private fun rows(json: JSONObject): List<JSONObject> {
            val a = json.optJSONArray("results") ?: return emptyList()
            return (0 until minOf(a.length(), 50)).mapNotNull { a.optJSONObject(it) }
        }
        internal fun parseShows(json: JSONObject): List<TvDirectoryShow> =
            rows(json).mapNotNull { o ->
                val feed = feed(o.clean("feedUrl")) ?: return@mapNotNull null
                val title = o.clean("collectionName") ?: o.clean("trackName") ?: return@mapNotNull null
                TvDirectoryShow(o.clean("collectionId") ?: o.clean("trackId") ?: feed, title, o.clean("artistName").orEmpty(), feed, o.art(), o.genres())
            }.distinctBy { it.feed }
        internal fun parseEpisodes(json: JSONObject): List<TvDirectoryEpisode> =
            rows(json).mapNotNull { o ->
                val feed = feed(o.clean("feedUrl")) ?: return@mapNotNull null
                val title = o.clean("trackName") ?: return@mapNotNull null
                val id = o.clean("trackId") ?: o.clean("episodeGuid") ?: title
                TvDirectoryEpisode(id, title, o.clean("collectionName").orEmpty(), feed, o.clean("episodeUrl"), o.art(),
                    o.optLong("trackTimeMillis").coerceAtLeast(0), o.genres())
            }.distinctBy { it.feed to it.id }
        internal fun parseChart(json: JSONObject): List<String> {
            val a = json.optJSONObject("feed")?.optJSONArray("entry") ?: return emptyList()
            return (0 until minOf(a.length(), 50)).mapNotNull { i ->
                a.optJSONObject(i)?.optJSONObject("id")?.optJSONObject("attributes")?.clean("im:id")
                    ?.takeIf { id -> id.isNotEmpty() && id.all(Char::isDigit) }
            }.distinct()
        }
    }
}

/** Only play a unique episode in the verified feed. Never play an arbitrary directory media URL. */
internal fun matchTvPodcastEpisode(episodes: List<RssEpisode>, audio: String?, title: String): RssEpisode? {
    audio?.takeIf { it.isNotBlank() }?.let { address -> episodes.filter { it.audioUrl == address || it.videoUrl == address }.singleOrNull()?.let { return it } }
    fun norm(s: String) = s.trim().replace(Regex("\\s+"), " ").lowercase(Locale.ROOT)
    val wanted = norm(title)
    return episodes.filter { norm(it.title) == wanted }.singleOrNull()
}

/** Rank genres by actual followed shows; recently listened shows carry extra weight. */
internal fun tvPodcastPreferredGenres(followed: Map<String, Set<Int>>, recentIds: Set<String>): List<Int> =
    followed.flatMap { (id, genres) -> genres.map { it to if (id in recentIds) 3 else 1 } }
        .groupBy({ it.first }, { it.second })
        .mapValues { it.value.sum() }.entries.sortedWith(compareByDescending<Map.Entry<Int, Int>> { it.value }.thenBy { it.key })
        .map { it.key }.filter { it != 0 && tvPodcastGenres.any { g -> g.id == it } }.take(3)
