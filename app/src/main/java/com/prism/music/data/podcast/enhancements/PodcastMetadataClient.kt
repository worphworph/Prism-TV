package com.prism.music.data.podcast.enhancements

import com.prism.music.data.podcast.RssEpisode
import com.prism.music.data.podcast.RssGuard
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Request
import okhttp3.Response
import java.io.IOException
import java.util.concurrent.TimeUnit

internal class PodcastMetadataClient {
    private val http = RssGuard.feedClient().newBuilder().callTimeout(18, TimeUnit.SECONDS).build()

    private suspend fun get(address: String): String = suspendCancellableCoroutine { c ->
        val url = RssGuard.feedAddress(address)
        val call = http.newCall(Request.Builder().url(url).header("User-Agent", RssGuard.userAgent).build())
        c.invokeOnCancellation { call.cancel() }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                if (c.isActive) c.resumeWith(Result.failure(e))
            }
            override fun onResponse(call: Call, response: Response) {
                val value = runCatching {
                    response.use { r ->
                        if (!r.isSuccessful) throw IOException("Podcast metadata HTTP ${r.code}")
                        val b = r.body ?: throw IOException("No podcast metadata")
                        val limit = 2L * 1024 * 1024
                        if (b.contentLength() > limit) throw IOException("Podcast metadata too large")
                        val source = b.source()
                        if (source.request(limit + 1)) throw IOException("Podcast metadata too large")
                        source.readUtf8()
                    }
                }
                if (c.isActive) c.resumeWith(value)
            }
        })
    }

    /** Only RSS-declared chapter and timed-transcript documents, never an arbitrary URL or uploaded audio. */
    suspend fun ranges(episode: RssEpisode, wantAds: Boolean, wantEdges: Boolean): List<PodcastSkipRange> {
        val length = episode.durationSec * 1000L
        if (length <= 0) return emptyList()
        val out = ArrayList<PodcastSkipRange>()
        if (wantAds || wantEdges) episode.chaptersUrl?.let { address ->
            try { out += PodcastSkipMetadata.chapters(PodcastSkipMetadata.parseChapters(get(address)), length) }
            catch (e: CancellationException) { throw e }
            catch (_: Exception) { /* no evidence means play it */ }
        }
        if (wantAds) episode.transcriptUrl?.let { address ->
            try { out += PodcastSkipMetadata.transcript(PodcastSkipMetadata.parseTranscript(get(address)), length) }
            catch (e: CancellationException) { throw e }
            catch (_: Exception) { /* no evidence means play it */ }
        }
        return out.distinctBy { listOf(it.start, it.end, it.kind) }.take(128)
    }
}
