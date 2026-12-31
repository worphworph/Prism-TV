package com.prism.music.ui.tv.podcasts

import android.content.Intent
import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import com.prism.music.R
import com.prism.music.data.podcast.sync.drive.DriveFailure
import com.prism.music.data.podcast.sync.drive.DrivePodcastSync
import com.prism.music.data.podcast.sync.drive.DriveProblem
import com.prism.music.data.podcast.sync.drive.DriveSyncStatus
import com.prism.music.data.podcast.sync.drive.officialBrowserUrl
import com.prism.music.tr
import com.prism.music.ui.theme.LocalContainer
import com.prism.music.ui.tv.HoldsAmbient
import com.prism.music.ui.tv.LocalTvFocusMemory
import com.prism.music.ui.tv.LocalTvScreen
import com.prism.music.ui.tv.TvButton
import com.prism.music.ui.tv.entryFocus
import com.prism.music.ui.tv.tvHoldsFocus
import com.prism.music.ui.tv.tvItem
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

private const val TAG = "tv_podcast_drive"
private enum class ConfirmDrive { SYNC, DISCONNECT, RESET }

internal fun driveBrowserIntent(url: String): Intent {
    val uri = Uri.parse(url)
    require(officialBrowserUrl(url, uri.getQueryParameter("session").orEmpty()))
    return Intent(Intent.ACTION_VIEW, uri).addCategory(Intent.CATEGORY_BROWSABLE)
}

/** Independent, opt-in Drive sync. The composition-owned job is cancelled when the panel is dismissed. */
@Composable
internal fun TvPodcastDrivePanel(onDismiss: () -> Unit) {
    val c = LocalContainer.current
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val manager = remember(c) {
        DrivePodcastSync(context, { c.rssPodcasts }, c.episodes,
            { c.player.currentSong.value?.id }, { !c.settings.current.behavior.offlineMode })
    }
    var state by remember { mutableStateOf(DriveSyncStatus()) }
    var loading by remember { mutableStateOf(true) }
    var storageError by remember { mutableStateOf(false) }
    var job by remember { mutableStateOf<Job?>(null) }
    var auth by remember { mutableStateOf(false) }
    // The composition job remains active when the external browser pauses this Activity.
    var browserOpened by remember { mutableStateOf(false) }
    var status by remember { mutableStateOf<String?>(null) }
    var confirm by remember { mutableStateOf<ConfirmDrive?>(null) }

    suspend fun readStatus() {
        try { state = manager.status(); storageError = false }
        catch (e: CancellationException) { throw e }
        catch (_: Exception) {
            storageError = true
            status = tr(R.string.podcast_drive_storage)
        }
    }
    fun failure(e: Exception): String {
        val id = when ((e as? DriveFailure)?.problem) {
            DriveProblem.STORAGE -> R.string.podcast_drive_storage
            DriveProblem.OFFLINE -> R.string.podcast_drive_offline
            DriveProblem.NOT_AUTHORIZED -> R.string.podcast_drive_reauth
            DriveProblem.DENIED -> R.string.podcast_drive_denied
            DriveProblem.EXPIRED -> R.string.podcast_drive_expired
            DriveProblem.WRONG_CLIENT -> R.string.podcast_drive_wrong_client
            DriveProblem.BROWSER -> R.string.podcast_drive_browser_unavailable
            DriveProblem.WRONG_SCOPE -> R.string.podcast_drive_scope
            DriveProblem.QUOTA -> R.string.podcast_drive_quota
            DriveProblem.FILE_CONFLICT -> R.string.podcast_drive_conflict
            DriveProblem.FILE_LIMIT -> R.string.podcast_drive_limit
            DriveProblem.INVALID_RESPONSE -> R.string.podcast_drive_response
            else -> R.string.podcast_drive_network
        }
        val message = tr(id)
        return (e as? DriveFailure)?.http?.let { "$message (HTTP $it)" } ?: message
    }
    fun start(signingIn: Boolean = false, operation: suspend () -> Unit) {
        if (job != null || loading) return
        auth = signingIn; browserOpened = false; status = null
        val task = scope.launch(start = CoroutineStart.LAZY) {
            try { operation(); readStatus() }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                val problem = failure(e)
                readStatus()
                status = problem
            } finally {
                browserOpened = false; auth = false; job = null
            }
        }
        job = task
        task.start()
    }
    LaunchedEffect(manager) { try { readStatus() } finally { loading = false } }

    val screen = LocalTvScreen.current + "/podcast-drive"
    val memory = LocalTvFocusMemory.current
    remember(screen) { memory.opening(screen); true }
    BackHandler {
        when {
            confirm != null -> confirm = null
            job != null -> { job?.cancel(); onDismiss() }
            else -> onDismiss()
        }
    }
    HoldsAmbient()
    CompositionLocalProvider(LocalTvScreen provides screen) {
        val scheme = MaterialTheme.colorScheme
        Box(Modifier.fillMaxSize().background(Color.Black.copy(alpha = .65f)).tvHoldsFocus(), contentAlignment = Alignment.Center) {
            Column(Modifier.widthIn(max = 760.dp).heightIn(max = 500.dp)
                .background(scheme.surface, RoundedCornerShape(24.dp))
                .verticalScroll(rememberScrollState()).padding(24.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(tr(R.string.podcast_drive_title), style = MaterialTheme.typography.headlineSmall)
                Text(tr(R.string.podcast_drive_privacy), style = MaterialTheme.typography.bodySmall)
                status?.let { Text(it, color = scheme.onSurface, style = MaterialTheme.typography.bodyMedium) }
                when {
                    loading -> Text(tr(R.string.podcast_drive_loading), style = MaterialTheme.typography.bodyMedium)
                    job != null -> {
                        Text(tr(if (auth) {
                            if (browserOpened) R.string.podcast_drive_browser_wait else R.string.podcast_drive_opening
                        } else R.string.podcast_drive_running), style = MaterialTheme.typography.bodyMedium)
                        TvButton(tr(R.string.podcast_drive_cancel), { job?.cancel(); status = tr(R.string.podcast_drive_cancelled) },
                            Modifier.tvItem("$TAG/cancel").entryFocus("busy"))
                    }
                    confirm != null -> {
                        val action = confirm!!
                        val explanation = when (action) {
                            ConfirmDrive.SYNC -> R.string.podcast_drive_confirm_sync
                            ConfirmDrive.DISCONNECT -> R.string.podcast_drive_confirm_disconnect
                            ConfirmDrive.RESET -> R.string.podcast_drive_confirm_reset
                        }
                        Text(tr(explanation), style = MaterialTheme.typography.bodyMedium)
                        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            TvButton(tr(R.string.podcast_drive_cancel), { confirm = null },
                                Modifier.tvItem("$TAG/decline").entryFocus(action))
                            TvButton(tr(R.string.podcast_drive_confirm), {
                                confirm = null
                                when (action) {
                                    ConfirmDrive.SYNC -> start {
                                        val r = manager.sync()
                                        status = tr(R.string.podcast_drive_result, r.files, r.importedFeeds, r.sentFeeds,
                                            r.importedProgress, r.sentProgress, r.unavailableFeeds, r.unappliedProgress) +
                                            if (r.written) "" else "\n" + tr(R.string.podcast_drive_unchanged)
                                    }
                                    ConfirmDrive.DISCONNECT -> start { manager.disconnect(); status = tr(R.string.podcast_drive_disconnected) }
                                    ConfirmDrive.RESET -> start { manager.resetAuthorization(); status = tr(R.string.podcast_drive_disconnected) }
                                }
                            }, Modifier.tvItem("$TAG/confirm"), primary = true)
                        }
                    }
                    else -> {
                        Text(tr(when {
                            storageError -> R.string.podcast_drive_storage
                            state.signedIn -> R.string.podcast_drive_signed_in
                            else -> R.string.podcast_drive_ready
                        }), style = MaterialTheme.typography.bodyMedium)
                        if (state.lastSyncAt > 0) Text(tr(R.string.podcast_drive_last,
                            java.text.DateFormat.getDateTimeInstance().format(java.util.Date(state.lastSyncAt))),
                            style = MaterialTheme.typography.bodySmall)
                        if (!state.signedIn && !storageError) {
                            TvButton(tr(R.string.podcast_drive_sign_in), {
                                start(signingIn = true) {
                                    manager.signIn { url ->
                                        try {
                                            context.startActivity(driveBrowserIntent(url))
                                            browserOpened = true
                                        } catch (_: Exception) {
                                            throw DriveFailure(DriveProblem.BROWSER)
                                        }
                                    }
                                    status = tr(R.string.podcast_drive_signed_in)
                                }
                            }, Modifier.tvItem("$TAG/signin", entry = true), primary = true)
                        }
                        if (state.signedIn && !storageError) {
                            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                TvButton(tr(R.string.podcast_drive_sync_now), { confirm = ConfirmDrive.SYNC },
                                    Modifier.tvItem("$TAG/sync", entry = true), primary = true)
                                TvButton(tr(R.string.podcast_drive_disconnect), { confirm = ConfirmDrive.DISCONNECT },
                                    Modifier.tvItem("$TAG/disconnect"))
                            }
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            if (storageError) TvButton(tr(R.string.podcast_drive_reset_authorization),
                                { confirm = ConfirmDrive.RESET }, Modifier.tvItem("$TAG/reset", entry = true))
                            TvButton(tr(R.string.podcast_drive_close), onDismiss, Modifier.tvItem("$TAG/close"))
                        }
                    }
                }
            }
        }
    }
}
