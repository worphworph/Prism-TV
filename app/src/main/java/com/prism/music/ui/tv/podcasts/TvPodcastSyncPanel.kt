package com.prism.music.ui.tv.podcasts

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import com.prism.music.R
import com.prism.music.data.podcast.sync.PodcastSyncEndpoint
import com.prism.music.data.podcast.sync.PodcastSyncFailure
import com.prism.music.data.podcast.sync.PodcastSyncKind
import com.prism.music.data.podcast.sync.PodcastSyncManager
import com.prism.music.tr
import com.prism.music.ui.theme.LocalContainer
import com.prism.music.ui.tv.HoldsAmbient
import com.prism.music.ui.tv.LocalTvFocusMemory
import com.prism.music.ui.tv.LocalTvScreen
import com.prism.music.ui.tv.TvButton
import com.prism.music.ui.tv.tvHoldsFocus
import com.prism.music.ui.tv.tvItem
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

private const val TAG = "tv_podcast_sync"

/** Enter only after the podcast module is enabled; no work runs on opening the panel. */
@Composable
internal fun TvPodcastSyncPanel(onDismiss: () -> Unit) {
    val c = LocalContainer.current
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val manager = remember(c) {
        PodcastSyncManager(context, { c.rssPodcasts }, c.episodes,
            { c.player.currentSong.value?.id }, { !c.settings.current.behavior.offlineMode })
    }
    var saved by remember(manager) { mutableStateOf(manager.saved()) }
    var kind by remember { mutableStateOf(saved?.endpoint?.kind ?: PodcastSyncKind.GPODDER) }
    var server by remember { mutableStateOf(saved?.endpoint?.server ?: "https://gpodder.net") }
    var user by remember { mutableStateOf(saved?.endpoint?.username.orEmpty()) }
    var device by remember { mutableStateOf(saved?.endpoint?.device ?: manager.newDeviceId()) }
    // Not rememberSaveable: passwords do not enter instance-state or a backup.
    var password by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var status by remember { mutableStateOf<String?>(null) }

    val screen = LocalTvScreen.current + "/podcast-sync"
    val memory = LocalTvFocusMemory.current
    remember(screen) { memory.opening(screen); true }
    BackHandler { if (!busy) onDismiss() }
    HoldsAmbient()
    CompositionLocalProvider(LocalTvScreen provides screen) {
        Box(Modifier.fillMaxSize().background(Color.Black.copy(alpha = .65f)).tvHoldsFocus(),
            contentAlignment = Alignment.Center) {
            val scheme = MaterialTheme.colorScheme
            Column(Modifier.widthIn(max = 720.dp).heightIn(max = 500.dp)
                .background(scheme.surface, RoundedCornerShape(24.dp))
                .verticalScroll(rememberScrollState()).padding(24.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(tr(R.string.podcast_sync_title), style = MaterialTheme.typography.headlineSmall)
                Text(tr(R.string.podcast_sync_privacy), style = MaterialTheme.typography.bodySmall)
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    TvButton("gPodder", {
                        if (!busy && kind != PodcastSyncKind.GPODDER) {
                            kind = PodcastSyncKind.GPODDER; server = "https://gpodder.net"; password = ""; status = null
                        }
                    }, Modifier.tvItem("$TAG/gpodder", entry = true), primary = kind == PodcastSyncKind.GPODDER)
                    TvButton("Nextcloud", {
                        if (!busy && kind != PodcastSyncKind.NEXTCLOUD) {
                            kind = PodcastSyncKind.NEXTCLOUD; server = ""; password = ""; status = null
                        }
                    }, Modifier.tvItem("$TAG/nextcloud"), primary = kind == PodcastSyncKind.NEXTCLOUD)
                }
                SyncField(server, tr(R.string.podcast_sync_server), "server", busy) { server = it; password = ""; status = null }
                SyncField(user, tr(R.string.podcast_sync_user), "user", busy) { user = it; password = ""; status = null }
                if (kind == PodcastSyncKind.GPODDER) {
                    SyncField(device, tr(R.string.podcast_sync_device), "device", busy) { device = it; password = ""; status = null }
                    Text(tr(R.string.podcast_sync_gpodder_help), style = MaterialTheme.typography.bodySmall)
                } else Text(tr(R.string.podcast_sync_nextcloud_help), style = MaterialTheme.typography.bodySmall)
                val sameAccount = saved?.endpoint?.let { old ->
                    runCatching { PodcastSyncEndpoint(kind, server, user, device).validated() == old }.getOrDefault(false)
                } == true
                SyncField(password, tr(if (sameAccount) R.string.podcast_sync_password_saved else R.string.podcast_sync_password),
                    "password", busy, secret = true) { password = it }
                saved?.lastSyncAt?.takeIf { sameAccount && it > 0 }?.let { at ->
                    Text(tr(R.string.podcast_sync_last, java.text.DateFormat.getDateTimeInstance().format(java.util.Date(at))),
                        style = MaterialTheme.typography.bodySmall)
                }
                status?.let { Text(it, color = scheme.onSurface, style = MaterialTheme.typography.bodyMedium) }
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    TvButton(tr(if (busy) R.string.podcast_sync_running else R.string.podcast_sync_now), {
                        if (!busy) {
                            if (c.settings.current.behavior.offlineMode) status = tr(R.string.podcast_sync_offline)
                            else {
                                busy = true
                                status = null
                                scope.launch {
                                    try {
                                        val r = manager.sync(PodcastSyncEndpoint(kind, server, user, device), password)
                                        status = tr(R.string.podcast_sync_result, r.importedFeeds, r.sentFeeds,
                                            r.importedProgress, r.sentProgress, r.unavailableFeeds, r.unappliedProgress)
                                    } catch (e: CancellationException) { throw e }
                                    catch (e: Throwable) {
                                        status = when (e) {
                                            PodcastSyncFailure.Invalid -> tr(R.string.podcast_sync_invalid)
                                            PodcastSyncFailure.SecretUnavailable -> tr(R.string.podcast_sync_secret_error)
                                            PodcastSyncFailure.TooLarge -> tr(R.string.podcast_sync_large)
                                            PodcastSyncFailure.InvalidResponse -> tr(R.string.podcast_sync_response)
                                            is PodcastSyncFailure.Http -> tr(R.string.podcast_sync_http, e.code)
                                            else -> tr(R.string.podcast_sync_error)
                                        }
                                    } finally {
                                        saved = manager.saved()
                                        password = ""; busy = false
                                    }
                                }
                            }
                        }
                    }, Modifier.tvItem("$TAG/sync"), primary = true)
                    if (saved != null) TvButton(tr(R.string.podcast_sync_disconnect), {
                        if (!busy) scope.launch {
                            busy = true
                            try {
                                manager.disconnect(); saved = null; password = ""
                                status = tr(R.string.podcast_sync_disconnected)
                            } catch (e: CancellationException) { throw e }
                            catch (_: Throwable) { status = tr(R.string.podcast_sync_error) }
                            finally { busy = false }
                        }
                    }, Modifier.tvItem("$TAG/disconnect"))
                    TvButton(tr(R.string.podcast_sync_close), { if (!busy) onDismiss() }, Modifier.tvItem("$TAG/close"))
                }
                Text(tr(R.string.podcast_sync_google_unavailable), style = MaterialTheme.typography.bodySmall)
            }
        }
    }
}

/** TV-safe form: OK enters the field, Done/Back leaves it, password is never echoed in the button. */
@Composable
private fun SyncField(
    value: String, label: String, id: String, busy: Boolean, secret: Boolean = false, onChange: (String) -> Unit,
) {
    var typing by remember { mutableStateOf(false) }
    val focus = remember { FocusRequester() }
    val keyboard = LocalSoftwareKeyboardController.current
    val close = { keyboard?.hide(); typing = false }
    val scheme = MaterialTheme.colorScheme
    if (typing) {
        BackHandler { close() }
        LaunchedEffect(Unit) { runCatching { focus.requestFocus() }; keyboard?.show() }
        BasicTextField(value, { onChange(it.take(if (secret) 1024 else 600)) },
            textStyle = MaterialTheme.typography.titleMedium.copy(color = scheme.onSurface),
            cursorBrush = SolidColor(scheme.primary), singleLine = true,
            visualTransformation = if (secret) PasswordVisualTransformation() else VisualTransformation.None,
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done,
                keyboardType = if (secret) KeyboardType.Password else KeyboardType.Text),
            keyboardActions = KeyboardActions(onDone = { close() }),
            modifier = Modifier.fillMaxWidth().background(scheme.surfaceVariant, RoundedCornerShape(14.dp))
                .padding(12.dp).focusRequester(focus),
            decorationBox = { inner ->
                Box(Modifier.fillMaxWidth()) {
                    if (value.isBlank()) Text(label, style = MaterialTheme.typography.titleMedium, color = scheme.onSurfaceVariant)
                    inner()
                }
            })
    } else {
        val shown = if (secret) label + if (value.isNotEmpty()) " ••••••••" else ""
            else if (value.isBlank()) label else "$label: ${value.take(80)}"
        TvButton(shown, { if (!busy) typing = true }, Modifier.fillMaxWidth().tvItem("$TAG/$id"))
    }
}
