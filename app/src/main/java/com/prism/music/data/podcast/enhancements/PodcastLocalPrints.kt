package com.prism.music.data.podcast.enhancements

import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.offline.Download
import com.prism.music.AppContainer
import com.prism.music.data.model.Song
import com.prism.music.download.DownloadInfo
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import java.nio.ByteOrder
import java.security.MessageDigest
import kotlin.math.abs
import kotlin.math.ceil

/**
 * Never downloads audio. Adds a small ephemeral fingerprint only for a whole, already downloaded
 * episode. Processing is cancellable, sequential, and triggered by the controller only while paused.
 * Short recordings are scanned whole; longer ones only at both edges (intro/outro, not interior ads).
 *
 * Signal processing adapted from GlassCast (GPL-3.0, f34c218f85e509e7bef74173492bb5c73aea30b9)
 * in PodcastAudioPrintMath.kt. The decoder is not an audio player or output.
 */
@OptIn(UnstableApi::class)
internal class PodcastLocalPrints(private val c: AppContainer) {
    private val root = File(c.app.noBackupFilesDir, "tv-podcast-prints")
    data class Result(val ranges: List<PodcastSkipRange>, val compared: Int, val available: Boolean, val edgesOnly: Boolean = false)

    private val maxBytes = 96L * 1024 * 1024
    private val wholeMs = 18 * 60_000L
    private val edgeMs = 180_000L
    private val maxDuration = 6 * 60 * 60_000L

    /** A new download is a new identity even when Apple/YouTube gives the same episode a changed file. */
    private fun signature(song: Song, info: DownloadInfo): String {
        val key = "v2|${song.id}|${info.addedAt}|${info.bytes}"
        return MessageDigest.getInstance("SHA-256").digest(key.toByteArray()).joinToString("") { "%02x".format(it.toInt() and 0xff) }
    }
    private fun eligible(info: DownloadInfo) = info.state == Download.STATE_COMPLETED &&
        info.song?.let { it.isEpisode && !it.isRss } == true && info.bytes in 1..maxBytes

    suspend fun analyze(song: Song, wantAds: Boolean): Result = withContext(Dispatchers.IO) {
        if (song.isRss || !song.isEpisode || song.podcastId.isNullOrBlank()) return@withContext Result(emptyList(), 0, false)
        val completed = c.downloads.downloads.value
        val info = completed[song.id]?.takeIf(::eligible) ?: return@withContext Result(emptyList(), 0, false)
        if (!c.downloadedWhole(song.id)) return@withContext Result(emptyList(), 0, false)
        val mine = print(song, info, wantAds) ?: return@withContext Result(emptyList(), 0, false)
        val duration = mine.frames * AudioPrint.FRAME_MS
        val candidates = completed.values.filter(::eligible)
            .filter { it.song?.id != song.id && !it.song?.podcastId.isNullOrBlank() }
            .sortedByDescending { it.addedAt }
        // Two from the same programme (learned edge clips), and up to two distinct others (ad evidence).
        val same = candidates.filter { it.song?.podcastId == song.podcastId }.take(2)
        val others = candidates.filter { it.song?.podcastId != song.podcastId }.distinctBy { it.song?.podcastId }.take(2)
        val evidence = ArrayList<LearnedClip>()
        var compared = 0
        for (candidate in same + others) {
            currentCoroutineContext().ensureActive()
            val otherSong = candidate.song ?: continue
            val other = print(otherSong, candidate, wantAds) ?: continue
            compared++
            val otherDuration = other.frames * AudioPrint.FRAME_MS
            for (match in PrintMatcher.runs(PrintMatcher.pairs(mine, other)).take(100)) {
                val start = match.startFrame * AudioPrint.FRAME_MS
                val end = (match.endFrame + 2) * AudioPrint.FRAME_MS
                val offset = PrintMatcher.offsetOf(match.group) * AudioPrint.FRAME_MS
                val otherStart = start + offset
                val otherEnd = end + offset
                if (start < 0 || end > duration || otherStart < 0 || otherEnd > otherDuration) continue
                val sameShow = song.podcastId == otherSong.podcastId
                val kind = when {
                    sameShow && start < 120_000L && otherStart < 120_000L -> PodcastSkipKind.INTRO
                    sameShow && end > duration - 120_000L && otherEnd > otherDuration - 120_000L -> PodcastSkipKind.OUTRO
                    wantAds && !sameShow && start > 120_000L && end < duration - 120_000L &&
                        otherStart > 120_000L && otherEnd < otherDuration - 120_000L -> PodcastSkipKind.AD
                    else -> null
                } ?: continue
                if (end - start !in 12_000L..150_000L) continue
                evidence += LearnedClip(start, end, kind, otherSong.podcastId.orEmpty())
            }
        }
        Result(learnedPodcastRanges(evidence, duration), compared, true, !wantAds || duration > wholeMs)
    }

    private suspend fun print(song: Song, info: DownloadInfo, wantAds: Boolean): AudioPrint? {
        currentCoroutineContext().ensureActive()
        if (!c.downloadedWhole(song.id)) return null
        root.mkdirs()
        val stem = signature(song, info)
        val whole = File(root, stem + ".full.print")
        val saved = if (wantAds) whole else File(root, stem + ".edges.print")
        for (existing in listOf(whole, saved).distinct()) {
            if (existing.isFile && existing.length() in 16..4_000_000) {
                AudioPrint.read(existing)?.let { existing.setLastModified(System.currentTimeMillis()); return it }
            }
        }
        // Existing cache is copied only into one temporary file; no extra network requests.
        if (root.usableSpace < info.bytes + 24L * 1024 * 1024) return null
        val scratch = File.createTempFile("episode-", ".audio", root)
        try {
            val uri = c.audioOnPhone(song.id, scratch) ?: return null
            if (uri.scheme != "file" || uri.path != scratch.absolutePath || scratch.length() !in 1..maxBytes) return null
            val print = decode(scratch, wantAds) ?: return null
            print.write(saved)
            prune()
            return print
        } finally { scratch.delete() }
    }

    private fun prune() {
        var total = 0L
        root.listFiles()?.filter { it.extension == "print" }?.sortedByDescending { it.lastModified() }
            ?.forEachIndexed { i, file ->
                total += file.length()
                if (i >= 8 || total > 12L * 1024 * 1024) file.delete()
            }
    }

    private suspend fun decode(file: File, wantAds: Boolean): AudioPrint? {
        val probe = MediaExtractor()
        val duration = try {
            probe.setDataSource(file.absolutePath)
            val track = (0 until probe.trackCount).firstOrNull {
                probe.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true
            } ?: return null
            val f = probe.getTrackFormat(track)
            if (!f.containsKey(MediaFormat.KEY_DURATION)) return null
            f.getLong(MediaFormat.KEY_DURATION) / 1000L
        } catch (_: Exception) { return null } finally { probe.release() }
        if (duration !in 30_000L..maxDuration) return null
        val windows = if (duration <= edgeMs * 2 || (wantAds && duration <= wholeMs)) listOf(0L to duration) else listOf(0L to edgeMs, duration - edgeMs to duration)
        val parts = ArrayList<Pair<AudioPrint, Long>>()
        for ((from, until) in windows) {
            currentCoroutineContext().ensureActive()
            decodeWindow(file, from, until)?.let(parts::add)
        }
        if (parts.isEmpty()) return null
        val count = parts.sumOf { it.first.size }
        if (count !in 1..400_000) return null
        val hashes = IntArray(count); val times = IntArray(count)
        var at = 0
        parts.forEach { (p, firstMs) ->
            p.hashes.copyInto(hashes, at)
            val shift = (firstMs / AudioPrint.FRAME_MS).toInt()
            for (i in p.times.indices) times[at + i] = p.times[i] + shift
            at += p.size
        }
        return AudioPrint.sorted(hashes, times, count, (duration / AudioPrint.FRAME_MS).toInt())
    }

    private suspend fun decodeWindow(file: File, from: Long, until: Long): Pair<AudioPrint, Long>? {
        val extractor = MediaExtractor()
        var codec: MediaCodec? = null
        try {
            extractor.setDataSource(file.absolutePath)
            val track = (0 until extractor.trackCount).firstOrNull {
                extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true
            } ?: return null
            extractor.selectTrack(track)
            if (from > 0) extractor.seekTo(from * 1000L, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
            val format = extractor.getTrackFormat(track)
            val mime = format.getString(MediaFormat.KEY_MIME) ?: return null
            val decoder = MediaCodec.createDecoderByType(mime)
            codec = decoder
            decoder.configure(format, null, null, 0)
            decoder.start()
            var channels = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
            var rate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            if (channels !in 1..8 || rate !in 8_000..192_000) return null
            var floatPcm = false
            val builder = PrintBuilder()
            var resample = MonoResampler(rate) { b, n -> builder.feed(b, n) }
            var shorts = ShortArray(0); var floats = FloatArray(0)
            val bufferInfo = MediaCodec.BufferInfo()
            var inputDone = false; var outputDone = false; var idle = 0; var firstAt = -1L
            val fromUs = from * 1000L; val untilUs = until * 1000L
            while (!outputDone) {
                currentCoroutineContext().ensureActive()
                if (!inputDone) {
                    val input = decoder.dequeueInputBuffer(10_000)
                    if (input >= 0) {
                        val b = decoder.getInputBuffer(input) ?: return null
                        val pts = extractor.sampleTime
                        val size = if (pts >= untilUs + 1_000_000L) -1 else extractor.readSampleData(b, 0)
                        if (size < 0) {
                            decoder.queueInputBuffer(input, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM); inputDone = true
                        } else {
                            decoder.queueInputBuffer(input, 0, size, pts, 0); extractor.advance()
                        }
                    }
                }
                val output = decoder.dequeueOutputBuffer(bufferInfo, 10_000)
                when {
                    output >= 0 -> {
                        idle = 0
                        val b = decoder.getOutputBuffer(output)
                        val pts = bufferInfo.presentationTimeUs
                        if (b != null && bufferInfo.size > 0 && pts < untilUs) {
                            val bytesPerSample = if (floatPcm) 4 else 2
                            val frames = bufferInfo.size / (bytesPerSample * channels)
                            val firstFrame = ceil((fromUs - pts).coerceAtLeast(0L) * rate / 1_000_000.0).toInt().coerceIn(0, frames)
                            val endFrame = ((untilUs - pts).coerceAtLeast(0L) * rate / 1_000_000L).coerceIn(firstFrame.toLong(), frames.toLong()).toInt()
                            val n = (endFrame - firstFrame) * channels
                            if (n > 0 && n <= 500_000) {
                                if (firstAt < 0) firstAt = (pts + firstFrame * 1_000_000L / rate) / 1000L
                                b.position(bufferInfo.offset + firstFrame * bytesPerSample * channels)
                                b.limit(bufferInfo.offset + endFrame * bytesPerSample * channels)
                                b.order(ByteOrder.nativeOrder())
                                if (floatPcm) {
                                    if (floats.size < n) floats = FloatArray(n)
                                    b.asFloatBuffer().get(floats, 0, n); resample.feedFloats(floats, n, channels)
                                } else {
                                    if (shorts.size < n) shorts = ShortArray(n)
                                    b.asShortBuffer().get(shorts, 0, n); resample.feedShorts(shorts, n, channels)
                                }
                            }
                        }
                        decoder.releaseOutputBuffer(output, false)
                        if (pts >= untilUs || bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) outputDone = true
                    }
                    output == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        val f = decoder.outputFormat
                        channels = f.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                        rate = f.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                        if (channels !in 1..8 || rate !in 8_000..192_000) return null
                        val e = if (f.containsKey(MediaFormat.KEY_PCM_ENCODING)) f.getInteger(MediaFormat.KEY_PCM_ENCODING) else AudioFormat.ENCODING_PCM_16BIT
                        if (e != AudioFormat.ENCODING_PCM_16BIT && e != AudioFormat.ENCODING_PCM_FLOAT) return null
                        floatPcm = e == AudioFormat.ENCODING_PCM_FLOAT
                        resample.flush(); resample = MonoResampler(rate) { b, n -> builder.feed(b, n) }
                    }
                    output == MediaCodec.INFO_TRY_AGAIN_LATER -> if (++idle > 150) return null
                }
            }
            resample.flush()
            val p = builder.finish()
            return if (firstAt >= 0 && p.frames > PrintMatcher.MIN_FRAMES) p to firstAt else null
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { return null }
        finally { runCatching { codec?.stop() }; runCatching { codec?.release() }; extractor.release() }
    }
}

/** A repeated clip at matching edges is evidence of a theme; an interior ad needs two distinct other shows. */
internal data class LearnedClip(val start: Long, val end: Long, val kind: PodcastSkipKind, val otherShow: String)
internal fun learnedPodcastRanges(evidence: List<LearnedClip>, length: Long): List<PodcastSkipRange> {
    fun overlap(a: LearnedClip, b: LearnedClip) =
        (minOf(a.end, b.end) - maxOf(a.start, b.start)).coerceAtLeast(0)
    val ads = evidence.filter { a ->
        a.kind == PodcastSkipKind.AD && evidence.filter { b ->
            b.kind == PodcastSkipKind.AD && overlap(a, b) >= minOf(a.end - a.start, b.end - b.start) * .75
        }.map { it.otherShow }.filter { it.isNotBlank() }.distinct().size >= 2
    }
    val intro = evidence.filter { it.kind == PodcastSkipKind.INTRO }.minByOrNull { it.start }
    val outro = evidence.filter { it.kind == PodcastSkipKind.OUTRO }.maxByOrNull { it.end }
    // Conservative half-second trimming avoids swallowing unverified speech at match boundaries.
    return (ads + listOfNotNull(intro, outro)).map {
        PodcastSkipRange(it.start + 500L, it.end - 500L, it.kind, "downloaded audio", length)
    }.filter { it.validFor(length) }.distinctBy { listOf(it.start / 1000, it.end / 1000, it.kind) }.take(64)
}
