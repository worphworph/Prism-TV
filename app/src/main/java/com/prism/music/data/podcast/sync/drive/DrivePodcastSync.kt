package com.prism.music.data.podcast.sync.drive

import android.content.Context
import android.net.Uri
import android.os.SystemClock
import android.util.AtomicFile
import com.prism.music.data.EpisodeProgress
import com.prism.music.data.podcast.RssPodcasts
import com.prism.music.data.podcast.RssShow
import com.prism.music.data.podcast.song
import com.prism.music.data.podcast.sync.SyncPosition
import com.prism.music.data.podcast.sync.compatibleDurations
import com.prism.music.data.podcast.sync.planSyncSubscriptions
import com.prism.music.data.podcast.sync.preferSyncPosition
import com.prism.music.data.podcast.sync.syncFeedKey
import com.prism.music.data.podcast.sync.syncMediaKey
import com.prism.music.data.spotify.KeystoreBox
import com.prism.music.data.spotify.TokenBox
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileNotFoundException
import java.io.InputStream
import java.util.UUID

@Serializable
internal data class DriveLocalState(
    val client: DriveClient,
    val writer: String,
    val refresh: String? = null,
    val pendingFileId: String? = null,
    val seenRemote: Set<String> = emptySet(),
    val lastSyncAt: Long = 0,
) {
    override fun toString() = "DriveLocalState(redacted)"
}

/** Uses Prism's existing AES-GCM Android Keystore helper with a separate key. No backups or plaintext tokens. */
internal class DriveAuthStore(
    context: Context,
    private val box: TokenBox = KeystoreBox("prism_tv_podcast_drive"),
) {
    private val file = AtomicFile(File(context.noBackupFilesDir, "prism-tv-podcast-drive.enc"))
    fun read(): DriveLocalState? {
        val sealed = try { file.openRead().use { readBounded(it, 4 * 1024 * 1024).decodeToString() } }
        catch (_: FileNotFoundException) { return null }
        catch (_: Exception) { throw DriveFailure(DriveProblem.STORAGE) }
        return try {
            val clear = box.open(sealed) ?: throw DriveFailure(DriveProblem.STORAGE)
            driveJson.decodeFromString<DriveLocalState>(clear).also {
                if (!validDriveWriter(it.writer) || it.seenRemote.size > MAX_SNAPSHOT_FEEDS)
                    throw DriveFailure(DriveProblem.STORAGE)
            }
        } catch (_: Exception) { throw DriveFailure(DriveProblem.STORAGE) }
    }

    fun write(state: DriveLocalState) {
        val encrypted = try { box.seal(driveJson.encodeToString(state)).encodeToByteArray() }
            catch (_: Exception) { throw DriveFailure(DriveProblem.STORAGE) }
        if (encrypted.size > 4 * 1024 * 1024) throw DriveFailure(DriveProblem.FILE_LIMIT)
        val stream = try { file.startWrite() } catch (_: Exception) { throw DriveFailure(DriveProblem.STORAGE) }
        try { stream.write(encrypted); file.finishWrite(stream) }
        catch (_: Exception) { file.failWrite(stream); throw DriveFailure(DriveProblem.STORAGE) }
    }
    fun clear() {
        file.delete()
        (box as? KeystoreBox)?.forget()
    }
}

/** Bounded import; URI grants are used only to read a file deliberately selected by this user. */
internal fun readBounded(input: InputStream, max: Int): ByteArray {
    val out = ByteArrayOutputStream()
    val buf = ByteArray(8192)
    while (true) {
        val count = input.read(buf)
        if (count < 0) break
        if (count == 0) throw DriveFailure(DriveProblem.INVALID_CONFIG)
        if (count > 0) {
            if (out.size() + count > max) throw DriveFailure(DriveProblem.FILE_LIMIT)
            out.write(buf, 0, count)
        }
    }
    return out.toByteArray()
}

internal data class DriveSyncStatus(val configured: Boolean = false, val signedIn: Boolean = false, val lastSyncAt: Long = 0)
internal data class DriveSyncReport(
    val files: Int, val importedFeeds: Int, val sentFeeds: Int, val importedProgress: Int,
    val sentProgress: Int, val unavailableFeeds: Int, val unappliedProgress: Int, val written: Boolean,
)

/** No worker, no periodic sync, no background sign-in. Call only in response to a TV panel button. */
internal class DrivePodcastSync(
    context: Context,
    private val library: () -> RssPodcasts,
    private val progress: EpisodeProgress,
    private val activeEpisode: () -> String?,
    private val onlineAllowed: () -> Boolean,
) {
    private val app = context.applicationContext
    private val store = DriveAuthStore(app)

    suspend fun status(): DriveSyncStatus = withContext(Dispatchers.IO) {
        store.read()?.let { DriveSyncStatus(true, it.refresh != null, it.lastSyncAt) } ?: DriveSyncStatus()
    }

    suspend fun importConfig(uri: Uri) = gate.withLock {
        withContext(Dispatchers.IO) {
            val client = try {
                app.contentResolver.openInputStream(uri)?.use { parseDriveClient(readBounded(it, MAX_CONFIG_BYTES)) }
                    ?: throw DriveFailure(DriveProblem.INVALID_CONFIG)
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { throw DriveFailure(DriveProblem.INVALID_CONFIG) }
            val existing = store.read()
            // A signed-in account must explicitly disconnect before replacing its OAuth client.
            if (existing?.refresh != null && existing.client != client) throw DriveFailure(DriveProblem.FILE_CONFLICT)
            if (existing?.client != client) store.write(DriveLocalState(client, UUID.randomUUID().toString().replace("-", "")))
        }
    }

    suspend fun signIn(onCode: (DriveCodeDisplay) -> Unit) = gate.withLock {
        withContext(Dispatchers.IO) {
            requireOnline()
            val state = store.read() ?: throw DriveFailure(DriveProblem.NO_CONFIG)
            if (state.refresh != null) return@withContext
            GoogleDriveHttp().use { http ->
                val t = DriveOAuth(http, SystemClock::elapsedRealtime).authorize(state.client) { code ->
                    withContext(Dispatchers.Main) { onCode(code) }
                }
                currentCoroutineContext().ensureActive()
                // A new authorization might be a deliberately different Google account. Never
                // reuse a pending file identity or previous-account import state across sign-ins.
                store.write(state.copy(refresh = t.refresh ?: throw DriveFailure(DriveProblem.INVALID_RESPONSE),
                    pendingFileId = null, seenRemote = emptySet(), lastSyncAt = 0))
            }
        }
    }

    /** Disconnecting is local only; revoking a Google project would also disconnect other devices. */
    suspend fun disconnect() = gate.withLock {
        withContext(Dispatchers.IO) {
            store.read()?.let { store.write(it.copy(refresh = null, pendingFileId = null, seenRemote = emptySet(), lastSyncAt = 0)) }
        }
    }

    suspend fun forgetConfig() = gate.withLock { withContext(Dispatchers.IO) { store.clear() } }

    suspend fun sync(): DriveSyncReport = gate.withLock {
        withContext(Dispatchers.IO) {
            requireOnline()
            var state = store.read() ?: throw DriveFailure(DriveProblem.NO_CONFIG)
            val refresh = state.refresh ?: throw DriveFailure(DriveProblem.NOT_AUTHORIZED)
            GoogleDriveHttp().use { http ->
                try {
                    val token = DriveOAuth(http, SystemClock::elapsedRealtime).refresh(state.client, refresh)
                    token.refresh?.takeIf { it != refresh }?.let { state = state.copy(refresh = it); store.write(state) }
                    val api = DriveFiles(http, token.access)
                    val rss = library()
                    var attempt = 0
                    while (++attempt <= 3) {
                        currentCoroutineContext().ensureActive()
                        requireOnline()
                        try {
                            val metas = api.list().toMutableList()
                            val pending = state.pendingFileId
                            // A create may have succeeded even when its response was lost. Recover
                            // the exact generated ID instead of making a duplicate.
                            if (pending != null && metas.none { it.writer() == state.writer }) {
                                api.metadata(pending)?.let { meta ->
                                    if (meta.writer() != state.writer) throw DriveFailure(DriveProblem.FILE_CONFLICT)
                                    metas += meta
                                }
                            }
                            if (metas.size > 16 || metas.sumOf { it.sizeBytes() } > 8 * 1024 * 1024)
                                throw DriveFailure(DriveProblem.FILE_LIMIT)
                            val snapshots = metas.map { api.read(it) }
                            val own = snapshots.singleOrNull { it.snapshot.writer == state.writer }
                            val remote = mergeDriveSnapshots(state.writer, snapshots.map { it.snapshot })
                            val local = localSnapshot(state.writer, rss.shows.value, remote)
                            val merged = mergeDriveSnapshots(state.writer, listOf(remote, local))
                            val written = own == null || own.snapshot != merged
                            if (written && own == null) {
                                val id = pending ?: api.generateId().also {
                                    state = state.copy(pendingFileId = it); store.write(state)
                                }
                                api.create(id, merged)
                            } else if (written && own != null) {
                                api.update(own, merged)
                            }
                            if (own != null && state.pendingFileId != own.meta.id) {
                                state = state.copy(pendingFileId = own.meta.id); store.write(state)
                            }
                            // Only import after the remote write succeeded. The same additive rules
                            // as gPodder preserve existing progress, removals and the current episode.
                            val localFeeds = local.feeds.toSet()
                            val plan = planSyncSubscriptions(localFeeds, remote.feeds.toSet(), emptySet(), state.seenRemote)
                            val imported = mutableSetOf<String>()
                            var unavailable = 0
                            for (feed in plan.import.sorted()) {
                                currentCoroutineContext().ensureActive()
                                if (rss.shows.value.size >= RssPodcasts.MAX_SHOWS) { unavailable++; continue }
                                try { rss.add(feed); imported += feed }
                                catch (e: CancellationException) { throw e }
                                catch (_: Exception) { unavailable++ }
                            }
                            val importedProgress = importProgress(rss.shows.value, remote.progress)
                            val remoteByEpisode = remote.progress.groupBy { it.feed to it.id }
                            val report = DriveSyncReport(metas.size + if (own == null) 1 else 0,
                                imported.size, plan.upload.size, importedProgress.first,
                                local.progress.count { lp -> remoteByEpisode[lp.feed to lp.id].orEmpty().none { rp ->
                                    compatibleDurations(rp.durationMs, lp.durationMs) &&
                                        preferSyncPosition(rp.position(), lp.position()) == rp.position()
                                } }, unavailable, importedProgress.second, written)
                            store.write(state.copy(seenRemote = (state.seenRemote intersect remote.feeds.toSet()) + imported + (localFeeds intersect remote.feeds.toSet()),
                                lastSyncAt = System.currentTimeMillis()))
                            return@withContext report
                        } catch (e: DriveFailure) {
                            // A server precondition failure or a generated-ID conflict needs a fresh
                            // read-and-merge, never an unconditional overwrite or another file ID.
                            if (e.problem == DriveProblem.FILE_CONFLICT && e.http in listOf(409, 412) && attempt < 3) continue
                            throw e
                        }
                    }
                    throw DriveFailure(DriveProblem.FILE_CONFLICT)
                } catch (e: DriveFailure) {
                    if (e.problem == DriveProblem.NOT_AUTHORIZED)
                        store.write(state.copy(refresh = null, pendingFileId = null, seenRemote = emptySet(), lastSyncAt = 0))
                    throw e
                }
            }
        }
    }

    private fun requireOnline() {
        if (!onlineAllowed()) throw DriveFailure(DriveProblem.OFFLINE)
    }

    private fun localSnapshot(writer: String, shows: List<RssShow>, remote: DriveSnapshot): DriveSnapshot {
        val localProgress = progress.syncSnapshot()
        val remoteById = remote.progress.groupBy { it.id }
        val feeds = mutableSetOf<String>()
        val positions = mutableListOf<DrivePosition>()
        for (show in shows) {
            val feed = syncFeedKey(show.feedUrl) ?: continue
            feeds += feed
            for (episode in show.episodes) {
                val p = localProgress[episode.id] ?: continue
                if (episode.id == activeEpisode()) continue
                val media = syncMediaKey(episode.audioUrl)?.takeIf { it.length <= 2048 } ?: continue
                val duration = p.durationMs.takeIf { it > 0 } ?: (episode.durationSec.toLong() * 1000).takeIf { it > 0 }
                    ?: remoteById[episode.id]?.map { it.durationMs }?.distinct()?.singleOrNull()?.takeIf { it > 0 } ?: continue
                val point = SyncPosition(if (p.played) duration else p.positionMs.coerceAtMost(duration),
                    duration, p.updatedAt, p.played)
                if (!point.valid()) continue
                positions += DrivePosition(feed, episode.id, media, point.positionMs, point.durationMs, point.updatedAt, point.completed())
            }
        }
        return DriveSnapshot(DRIVE_SCHEMA, writer, feeds.sorted(), positions).validated(writer)
    }

    private suspend fun importProgress(shows: List<RssShow>, remote: List<DrivePosition>): Pair<Int, Int> {
        val byShow = shows.mapNotNull { s -> syncFeedKey(s.feedUrl)?.let { it to s } }.toMap()
        val before = progress.syncSnapshot()
        var imported = 0
        var unavailable = 0
        for ((key, candidates) in remote.groupBy { it.feed to it.id }) {
            currentCoroutineContext().ensureActive()
            val show = byShow[key.first] ?: continue
            val episode = show.episodes.firstOrNull { it.id == key.second }
                ?: show.episodes.singleOrNull { item -> candidates.any { it.media == syncMediaKey(item.audioUrl) } }
            if (episode == null || episode.id == activeEpisode()) { unavailable++; continue }
            val existing = before[episode.id]
            if (existing?.played == true) continue
            val duration = existing?.durationMs?.takeIf { it > 0 } ?: (episode.durationSec.toLong() * 1000)
            val matching = candidates.filter { compatibleDurations(duration, it.durationMs) }
            // Unknown local duration + multiple different cuts = no safe mapping.
            if (matching.isEmpty() || (duration <= 0 && matching.size > 1)) { unavailable++; continue }
            val best = matching.map { it.position() }.reduce { a, b -> preferSyncPosition(a, b) }
            if (existing != null && !best.completed() && best.positionMs <= existing.positionMs) continue
            if (episode.id == activeEpisode()) { unavailable++; continue }
            if (progress.mergeFromSync(episode.song(show), best.positionMs, best.durationMs, best.updatedAt, best.completed())) imported++
            else if (best.positionMs >= 30_000) unavailable++
        }
        return imported to unavailable
    }

    private companion object { val gate = Mutex() }
}
