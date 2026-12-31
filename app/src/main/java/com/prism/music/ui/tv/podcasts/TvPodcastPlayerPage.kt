package com.prism.music.ui.tv.podcasts

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.key
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import com.prism.music.R
import com.prism.music.tr
import com.prism.music.ui.components.Artwork
import com.prism.music.ui.theme.LocalContainer
import com.prism.music.ui.theme.PrismIcons
import com.prism.music.ui.tv.TvButton
import com.prism.music.ui.tv.TvIconButton
import com.prism.music.ui.tv.TvMeshBackdrop
import com.prism.music.ui.tv.TvNav
import com.prism.music.ui.tv.TvRoute
import com.prism.music.ui.tv.TvStarting
import com.prism.music.ui.tv.TvSeekLine
import com.prism.music.ui.tv.TvProgress
import com.prism.music.ui.tv.rememberTvNow
import com.prism.music.ui.tv.tvItem
import com.prism.music.ui.tv.LocalTvFocusMemory
import com.prism.music.ui.tv.LocalTvScreen
import com.prism.music.ui.tv.TvActionPanel
import com.prism.music.ui.tv.TvPanel
import com.prism.music.data.podcast.enhancements.PodcastSkipState

private const val PLAYER = "tv_podcast_player"
private val SPEEDS = listOf(0.75f, 1f, 1.25f, 1.5f, 1.75f, 2f)
internal fun nextTvPodcastSpeed(speed: Float): Float = SPEEDS.firstOrNull { it > speed + .001f } ?: SPEEDS.first()

/**
 * Episode controls use the original Prism player and resume mechanism. The cover mesh/blur is the same
 * as Now Playing, regardless of the OLED home-screen module. No additional player or ticker.
 */
@Composable
fun TvPodcastPlayerPage(nav: TvNav) {
    val c = LocalContainer.current
    val now = rememberTvNow(c)
    val speed by c.player.episodeSpeed.collectAsState()
    val song by c.player.currentSong.collectAsState()
    val skip by PodcastSkipState.state.collectAsState()
    val listening = rememberTvPodcastListeningRows(c)
    var menu by remember { mutableStateOf(false) }
    var returnCount by remember { mutableIntStateOf(0) }
    val memory = LocalTvFocusMemory.current
    val screen = LocalTvScreen.current
    val closeMenu: () -> Unit = { menu = false; memory.opening(screen); returnCount++ }
    com.prism.music.ui.player.TellsPlayerInSight(now != null)
    if (now == null) { TvStarting { nav.back() }; return }
    Box(Modifier.fillMaxSize().testTag(PLAYER)) {
        TvMeshBackdrop(now.art)
        key(returnCount) {
            PodcastPlayerLayout(
                onMenu = { menu = true },
                hint = if (skip.episode == song?.id) tvPodcastSkipHint(skip) else null,
                onUndo = if (skip.episode == song?.id && skip.undo != null) ({ PodcastSkipState.undo() }) else null,
            ) {
                Row(Modifier.fillMaxSize().padding(horizontal = 48.dp, vertical = 24.dp),
                horizontalArrangement = Arrangement.spacedBy(36.dp), verticalAlignment = Alignment.CenterVertically) {
                    Artwork(now.art, Modifier.sizeIn(maxWidth = 285.dp, maxHeight = 285.dp).aspectRatio(1f),
                        shape = RoundedCornerShape(18.dp), size = 720)
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(16.dp)) {
                        Text(now.title, style = MaterialTheme.typography.headlineLarge, maxLines = 3, overflow = TextOverflow.Ellipsis)
                        Text(now.artist, style = MaterialTheme.typography.titleLarge, maxLines = 2, overflow = TextOverflow.Ellipsis,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                        if (now.total.isNotBlank()) TvSeekLine(now, { c.player.seekBy(it) }, { c.player.togglePlay() },
                            Modifier.fillMaxWidth().testTag("$PLAYER/progress"))
                        else TvProgress(now.fraction, now.played, now.total, Modifier.fillMaxWidth())
                        Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
                            TvButton("−15 s", { c.player.seekBy(-15_000L) }, Modifier.tvItem("$PLAYER/back"))
                            TvIconButton(if (now.playing) PrismIcons.Pause else PrismIcons.Play,
                                tr(if (now.playing) R.string.widget_pause else R.string.widget_play),
                                { c.player.togglePlay() }, Modifier.tvItem("$PLAYER/play", entry = true), big = true)
                            TvButton("+30 s", { c.player.seekBy(30_000L) }, Modifier.tvItem("$PLAYER/forward"))
                            TvButton("${speed}×", { c.player.setEpisodeSpeed(nextTvPodcastSpeed(speed)) }, Modifier.tvItem("$PLAYER/speed"))
                        }
                        if (now.hasVideo) TvButton(tr(R.string.video), { nav.go(TvRoute.Video) }, Modifier.tvItem("$PLAYER/video"), icon = PrismIcons.Video)
                    }
                }
            }
        }
        if (menu) TvPanel("podcast-listening", closeMenu) {
            TvActionPanel(tr(R.string.podcasts), tvPodcastListeningActions(listening))
        }
    }
}

/** Overlay the menu and skip feedback on the unchanged TV1 player body; neither can remeasure the body. */
@Composable
internal fun PodcastPlayerLayout(
    onMenu: () -> Unit,
    hint: String?,
    onUndo: (() -> Unit)?,
    body: @Composable () -> Unit,
) {
    Box(Modifier.fillMaxSize().testTag("$PLAYER/layout")) {
        Box(Modifier.fillMaxSize().testTag("$PLAYER/body")) { body() }
        TvIconButton(
            PrismIcons.MoreVertical, tr(R.string.more), onMenu,
            Modifier.align(Alignment.TopEnd).padding(top = 20.dp, end = 32.dp).tvItem("$PLAYER/listening"),
        )
        if (hint != null || onUndo != null) {
            Column(Modifier.align(Alignment.BottomEnd).padding(end = 32.dp, bottom = 20.dp)
                .sizeIn(maxWidth = 420.dp).testTag("$PLAYER/skip_feedback"),
                horizontalAlignment = Alignment.End, verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (hint != null) Text(hint, style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 2, overflow = TextOverflow.Ellipsis)
                if (onUndo != null) TvButton(tvPodcastUndoLabel(), onUndo, Modifier.tvItem("$PLAYER/undo"))
            }
        }
    }
}
