package com.prism.music.data.podcast.enhancements

import android.content.SharedPreferences
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import com.prism.music.AppContainer
import com.prism.music.data.model.Song
import com.prism.music.playback.toSong
import com.prism.music.playback.videoModeId
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

internal enum class PodcastSkipPhase { OFF, CHECKING, NO_DATA, AVAILABLE, NEED_DOWNLOAD, VIDEO_UNSUPPORTED, PAUSE_TO_ANALYZE, PAUSED_REMOTE }
internal data class PodcastSkipSnapshot(
    val episode: String? = null,
    val phase: PodcastSkipPhase = PodcastSkipPhase.OFF,
    val ads: Int = 0,
    val edges: Int = 0,
    val undo: PodcastSkipKind? = null,
    val compared: Int = 0,
    val edgesOnly: Boolean = false,
)

/** Same-process bridge to the podcast player, tied exclusively to the one service and current episode. */
internal object PodcastSkipState {
    internal val mutable = MutableStateFlow(PodcastSkipSnapshot())
    val state: StateFlow<PodcastSkipSnapshot> = mutable
    internal var undoAction: (() -> Unit)? = null
    fun undo() { undoAction?.invoke() }
}

/** No work during music or while both skip switches are disabled; metadata for the playing RSS episode only. */
@OptIn(UnstableApi::class)
internal class PodcastSkipController(
    private val c: AppContainer,
    private val player: ExoPlayer,
    private val scope: CoroutineScope,
    private val blocked: () -> Boolean,
    private val voiceChanged: () -> Unit,
) : AutoCloseable {
    private val prefs = PodcastEnhancementPrefs.prefs(c.app)
    private val metadata by lazy { PodcastMetadataClient() }
    private val printStore by lazy { PodcastLocalPrints(c) }
    private val ledger = PodcastSkipLedger()
    private var load: Job? = null
    private var scan: Job? = null
    private var tick: Job? = null
    private var song: Song? = null
    private var ranges = emptyList<PodcastSkipRange>()
    private var generation = 0
    private var attempted = false
    private var voice = false
    private var doingSeek = false
    private var binding: Pair<Long, Long>? = null
    private var closed = false
    private var requestKey: Triple<String?, Boolean, Boolean>? = null
    private val undoCallback: () -> Unit = ::undo
    private val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == null || key in listOf(PodcastEnhancementPrefs.MODULE, PodcastEnhancementPrefs.VOICE, PodcastEnhancementPrefs.ADS, PodcastEnhancementPrefs.EDGES)) {
            scope.launch { refresh() }
        }
    }

    fun start() {
        prefs.registerOnSharedPreferenceChangeListener(listener)
        PodcastSkipState.undoAction = undoCallback
        refresh()
    }
    private fun ads() = PodcastEnhancementPrefs.enabled(c.app, PodcastEnhancementPrefs.ADS)
    private fun edges() = PodcastEnhancementPrefs.enabled(c.app, PodcastEnhancementPrefs.EDGES)
    private fun eligible(item: Song?) = item?.isEpisode == true && !item.isLive && (ads() || edges())

    fun refresh() {
        if (closed) return
        val item = player.currentMediaItem?.toSong()
        val voiceOn = PodcastEnhancementPrefs.enabled(c.app, PodcastEnhancementPrefs.VOICE)
        if (voice != voiceOn) { voice = voiceOn; voiceChanged() }
        if (song?.id != item?.id) {
            generation++; ledger.episode(item?.id); song = item
            requestKey = null; binding = null; attempted = false
        }
        if (!eligible(item)) {
            stopJobs()
            requestKey = null
            ranges = emptyList()
            PodcastSkipState.mutable.value = PodcastSkipSnapshot()
            return
        }
        if (blocked() || player.currentMediaItem?.videoModeId != null) {
            stopJobs()
            requestKey = null
            PodcastSkipState.mutable.value = PodcastSkipSnapshot(item?.id, if (blocked()) PodcastSkipPhase.PAUSED_REMOTE else PodcastSkipPhase.VIDEO_UNSUPPORTED)
            return
        }
        val active = item ?: return
        val key = Triple(active.id, ads(), edges())
        if (key != requestKey) {
            generation++; stopJobs(); ranges = emptyList(); binding = null; attempted = false; requestKey = key
            publish(PodcastSkipPhase.CHECKING, undo = null, compared = 0, edgesOnly = false)
            if (active.isRss) loadMetadata(active)
            else publish(PodcastSkipPhase.PAUSE_TO_ANALYZE, undo = null)
        }
        if (ranges.isNotEmpty()) publish(PodcastSkipPhase.AVAILABLE)
        if (player.playWhenReady) { scan?.cancel(); scan = null }
        if (player.isPlaying) {
            if (ranges.isNotEmpty()) startTicker()
        } else {
            tick?.cancel(); tick = null
            // Only a genuinely paused current episode (not buffering). Stop immediately as Play is pressed.
            if (!active.isRss && !player.playWhenReady && player.playbackState == Player.STATE_READY) scanDownloaded(active)
        }
    }

    private fun stopJobs() {
        load?.cancel(); load = null; scan?.cancel(); scan = null; tick?.cancel(); tick = null
    }

    private fun loadMetadata(item: Song) {
        val g = generation
        val wantAds = ads(); val wantEdges = edges()
        load = scope.launch {
            val data = try {
                withContext(Dispatchers.IO) {
                    val ep = item.podcastId?.let { c.rssPodcasts.show(it) }?.episodes?.firstOrNull { it.id == item.id }
                    if (ep == null) emptyList() else metadata.ranges(ep, wantAds, wantEdges)
                }
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { emptyList() }
            if (closed || g != generation || player.currentMediaItem?.mediaId != item.id) return@launch
            ranges = data
            publish(if (data.isEmpty()) PodcastSkipPhase.NO_DATA else PodcastSkipPhase.AVAILABLE, undo = null)
            if (data.isNotEmpty() && player.isPlaying) startTicker()
        }
    }

    private fun scanDownloaded(item: Song) {
        if (scan?.isActive == true || attempted || player.isPlaying || player.playWhenReady) return
        val g = generation
        scan = scope.launch {
            val info = withContext(Dispatchers.IO) { c.downloads.downloads.value[item.id] }
            val mark = info?.let { it.addedAt to it.bytes }
            if (closed || g != generation || player.playWhenReady) return@launch
            if (mark == null) {
                attempted = true
                publish(PodcastSkipPhase.NEED_DOWNLOAD, undo = null)
                return@launch
            }
            publish(PodcastSkipPhase.CHECKING, undo = null)
            val found = try {
                withTimeoutOrNull(40_000) { printStore.analyze(item, ads()) }
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { null }
            if (closed || g != generation || player.currentMediaItem?.mediaId != item.id) return@launch
            if (found == null) {
                // The partially-completed fingerprint cache helps on the next pause; never block playback.
                attempted = false
                publish(PodcastSkipPhase.NO_DATA, undo = null)
                return@launch
            }
            attempted = true; binding = mark
            ranges = found.ranges
            publish(when {
                !found.available -> PodcastSkipPhase.NEED_DOWNLOAD
                ranges.isEmpty() -> PodcastSkipPhase.NO_DATA
                else -> PodcastSkipPhase.AVAILABLE
            }, undo = null, compared = found.compared, edgesOnly = found.edgesOnly)
        }
    }

    private fun sameCopy(): Boolean {
        val s = song ?: return false
        if (s.isRss) return true
        val mark = binding ?: return false
        val current = c.downloads.downloads.value[s.id] ?: return false
        return current.state == androidx.media3.exoplayer.offline.Download.STATE_COMPLETED && (current.addedAt to current.bytes) == mark
    }

    private fun startTicker() {
        if (tick?.isActive == true) return
        tick = scope.launch {
            while (!closed && player.isPlaying && eligible(song) && !blocked() &&
                player.currentMediaItem?.videoModeId == null && player.currentMediaItem?.mediaId == song?.id &&
                player.isCurrentMediaItemSeekable && sameCopy()) {
                val range = ledger.next(player.currentPosition, player.duration, ranges, ads(), edges())
                if (range != null) {
                    ledger.skipped(range, ranges)
                    doingSeek = true
                    try { player.seekTo(minOf(range.end, player.duration - 1_000L)) } finally { doingSeek = false }
                    publish(PodcastSkipPhase.AVAILABLE, undo = range.kind)
                }
                delay(450)
            }
        }
    }

    /** For external seek/remote scrubbing: a break the user deliberately seeks into plays. */
    fun discontinuity(new: Player.PositionInfo, reason: Int) {
        if (!closed && !doingSeek && reason == Player.DISCONTINUITY_REASON_SEEK &&
            player.currentMediaItem?.mediaId == song?.id) ledger.manualSeek(new.positionMs, ranges)
    }

    private fun undo() {
        if (closed || player.currentMediaItem?.mediaId != song?.id || blocked() || !player.isCurrentMediaItemSeekable) return
        val time = ledger.undo() ?: return
        doingSeek = true
        try { player.seekTo(time) } finally { doingSeek = false }
        publish(PodcastSkipPhase.AVAILABLE, undo = null)
    }
    private fun publish(phase: PodcastSkipPhase, undo: PodcastSkipKind? = PodcastSkipState.mutable.value.undo,
        compared: Int = PodcastSkipState.mutable.value.compared, edgesOnly: Boolean = PodcastSkipState.mutable.value.edgesOnly) {
        val duration = player.duration
        val applicable = if (duration > 0) ranges.filter { it.validFor(duration) } else ranges
        val shownPhase = if (phase == PodcastSkipPhase.AVAILABLE && applicable.isEmpty()) PodcastSkipPhase.NO_DATA else phase
        PodcastSkipState.mutable.value = PodcastSkipSnapshot(song?.id, shownPhase,
            applicable.count { it.kind == PodcastSkipKind.AD }, applicable.count { it.kind != PodcastSkipKind.AD },
            undo, compared, edgesOnly)
    }
    override fun close() {
        closed = true; stopJobs()
        prefs.unregisterOnSharedPreferenceChangeListener(listener)
        if (PodcastSkipState.undoAction === undoCallback) {
            PodcastSkipState.undoAction = null
            PodcastSkipState.mutable.value = PodcastSkipSnapshot()
        }
    }
}
