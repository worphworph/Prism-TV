package com.prism.music.data.podcast.sync

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import android.util.Base64
import com.prism.music.data.EpisodeProgress
import com.prism.music.data.podcast.RssEpisode
import com.prism.music.data.podcast.RssPodcasts
import com.prism.music.data.podcast.RssShow
import com.prism.music.data.podcast.song
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.security.KeyStore
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

@Serializable
internal data class SavedPodcastSync(
    val endpoint: PodcastSyncEndpoint,
    val sealedPassword: String,
    val previousLocal: Set<String> = emptySet(),
    val seenRemote: Set<String> = emptySet(),
    val lastSyncAt: Long = 0,
)

/** Optional, locally configured connection. Keystore material and encrypted data never enter backups. */
internal class PodcastSyncStore(context: Context) {
    private val file = AtomicFile(File(context.noBackupFilesDir, "prism-tv-podcast-sync.json"))
    private val json = Json { ignoreUnknownKeys = true }

    fun read(): SavedPodcastSync? = runCatching {
        json.decodeFromString<SavedPodcastSync>(file.readFully().decodeToString())
    }.getOrNull()

    fun save(value: SavedPodcastSync) {
        val stream = file.startWrite()
        try {
            stream.write(json.encodeToString(value).encodeToByteArray())
            file.finishWrite(stream)
        } catch (t: Throwable) {
            file.failWrite(stream)
            throw t
        }
    }

    fun clear() = file.delete()

    fun configure(raw: PodcastSyncEndpoint, password: String): SavedPodcastSync {
        val endpoint = raw.validated()
        val existing = read()?.takeIf { it.endpoint == endpoint }
        // Blank only reuses credentials for the *same* complete host/account/device.
        // Never silently send an old password to a new server or username.
        if (password.isEmpty()) {
            if (existing != null) return existing
            throw PodcastSyncFailure.Invalid
        }
        val sealed = try { SyncPassword.seal(password) }
        catch (_: Exception) { throw PodcastSyncFailure.SecretUnavailable }
        val next = existing?.copy(sealedPassword = sealed) ?: SavedPodcastSync(endpoint, sealed)
        save(next)
        return next
    }

    fun password(state: SavedPodcastSync): String =
        try { SyncPassword.open(state.sealedPassword) }
        catch (_: Exception) { throw PodcastSyncFailure.SecretUnavailable }

    private object SyncPassword {
        private const val ALIAS = "prism_tv_podcast_sync_v1"

        @Synchronized
        private fun key(create: Boolean): SecretKey {
            val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
            (ks.getKey(ALIAS, null) as? SecretKey)?.let { return it }
            if (!create) error("No encryption key")
            return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply {
                init(KeyGenParameterSpec.Builder(ALIAS,
                    KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .build())
            }.generateKey()
        }

        fun seal(password: String): String {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, key(true))
            return Base64.encodeToString(cipher.iv, Base64.NO_WRAP) + ":" +
                Base64.encodeToString(cipher.doFinal(password.encodeToByteArray()), Base64.NO_WRAP)
        }

        fun open(sealed: String): String {
            val (iv, ciphertext) = sealed.split(':', limit = 2)
            return Cipher.getInstance("AES/GCM/NoPadding").run {
                init(Cipher.DECRYPT_MODE, key(false), GCMParameterSpec(128, Base64.decode(iv, Base64.NO_WRAP)))
                doFinal(Base64.decode(ciphertext, Base64.NO_WRAP)).decodeToString()
            }
        }
    }
}

internal data class PodcastSyncReport(
    val importedFeeds: Int, val sentFeeds: Int,
    val importedProgress: Int, val sentProgress: Int,
    val unavailableFeeds: Int, val unappliedProgress: Int,
)

/**
 * Manual merge of PUBLIC RSS subscriptions and progress. YouTube's private podcast library/queue
 * are not gPodder feeds; no cookies, audio, titles, or Google credentials are uploaded.
 *
 * Get a full snapshot on each explicitly requested sync. This avoids losing unmatched episode
 * actions after feed fetches fail, old episode metadata disappears, or a batch is interrupted.
 * HTTP responses are bounded; no periodic requests, work manager or extra player.
 */
internal class PodcastSyncManager(
    context: Context,
    private val library: () -> RssPodcasts,
    private val progress: EpisodeProgress,
    private val activeEpisode: () -> String?,
    private val onlineAllowed: () -> Boolean,
) {
    private val store = PodcastSyncStore(context.applicationContext)
    fun saved(): SavedPodcastSync? = store.read()
    fun newDeviceId() = "prism-tv-" + UUID.randomUUID().toString().take(12)

    suspend fun disconnect() = gate.withLock { withContext(Dispatchers.IO) { store.clear() } }

    suspend fun sync(endpoint: PodcastSyncEndpoint, typedPassword: String): PodcastSyncReport =
        gate.withLock {
            withContext(Dispatchers.IO) {
                if (!onlineAllowed()) throw IllegalStateException("Offline mode")
                var state = store.configure(endpoint, typedPassword)
                PodcastSyncApi.connect(state.endpoint, store.password(state)).use { api ->
                    api.register()

                    val remote = api.subscriptions()
                    val invalidFeeds = remote.added.count { syncFeedKey(it) == null }
                    val remoteSet = remote.added.mapNotNull(::syncFeedKey).toSet() -
                        remote.removed.mapNotNull(::syncFeedKey).toSet()
                    val rss = library()
                    val local = rss.shows.value.mapNotNull { syncFeedKey(it.feedUrl) }.toSet()
                    val plan = planSyncSubscriptions(local, remoteSet, state.previousLocal, state.seenRemote)
                    api.uploadSubscriptions(plan.upload.sorted())
                    // Save acknowledged local additions even if the following feed imports fail.
                    state = state.copy(previousLocal = local,
                        seenRemote = (state.seenRemote intersect remoteSet) + (local intersect remoteSet))
                    store.save(state)

                    val imported = mutableSetOf<String>()
                    var unavailable = invalidFeeds
                    for (feed in plan.import.sorted()) {
                        currentCoroutineContext().ensureActive()
                        // Never let a remote feed payload displace the library's own capacity.
                        if (rss.shows.value.size >= RssPodcasts.MAX_SHOWS) { unavailable++; continue }
                        // This API's own feed guard independently validates URLs and redirects. Sync
                        // credentials never touch it.
                        try { rss.add(feed); imported += feed }
                        catch (e: CancellationException) { throw e }
                        catch (_: Exception) { unavailable++ }
                    }
                    state = state.copy(previousLocal = state.previousLocal + imported, seenRemote = state.seenRemote + imported)
                    store.save(state)

                    val result = syncProgress(api, rss.shows.value, state.endpoint.device)
                    state = state.copy(lastSyncAt = System.currentTimeMillis())
                    store.save(state)
                    PodcastSyncReport(imported.size, plan.upload.size, result.first, result.second, unavailable, result.third)
                }
            }
        }

    private data class EpisodeRef(val show: RssShow, val episode: RssEpisode)

    private suspend fun syncProgress(api: PodcastSyncApi, shows: List<RssShow>, device: String): Triple<Int, Int, Int> {
        val feeds = shows.mapNotNull { show -> syncFeedKey(show.feedUrl)?.let { it to show } }.toMap()
        // Index once per show on demand; the 500-episode feed limit also bounds each index.
        val mediaIndexes = HashMap<String, Map<String, RssEpisode>>()
        val byId = HashMap<String, EpisodeRef>()
        val remote = HashMap<String, SyncPosition>()
        var unapplied = 0

        for (a in api.episodeActions()) {
            currentCoroutineContext().ensureActive()
            val p = SyncPosition.from(a) ?: continue
            val show = syncFeedKey(a.podcast)?.let { feeds[it] } ?: continue
            val media = syncMediaKey(a.episode)
            val exact = a.guid?.takeIf { it.isNotBlank() && it.length <= 2_048 }
                ?.let { guid ->
                    val id = RssPodcasts.episodeId(show.id, guid)
                    show.episodes.firstOrNull { it.id == id }
                }
                ?: media?.let { key -> mediaIndexes.getOrPut(show.id) {
                    show.episodes.mapNotNull { episode -> syncMediaKey(episode.audioUrl)?.let { it to episode } }
                        .groupBy({ it.first }, { it.second }).mapNotNull { (url, matches) ->
                            matches.singleOrNull()?.let { url to it }
                        }.toMap()
                }[key] }
            if (exact == null || !compatibleDurations(p.durationMs, exact.durationSec.toLong() * 1_000)) {
                unapplied++; continue
            }
            byId[exact.id] = EpisodeRef(show, exact)
            remote[exact.id] = preferSyncPosition(remote[exact.id], p)
        }

        // Current RSS playback is never moved or marked played by remote sync.
        var importedProgress = 0
        val before = progress.syncSnapshot()
        for ((id, p) in remote) {
            currentCoroutineContext().ensureActive()
            if (id == activeEpisode()) { unapplied++; continue }
            val local = before[id]
            val ep = byId[id] ?: continue
            val localDuration = local?.durationMs?.takeIf { it > 0 } ?: ep.episode.durationSec.toLong() * 1_000
            if (!compatibleDurations(localDuration, p.durationMs)) { unapplied++; continue }
            if (local?.played == true || (local != null && !p.completed() && p.positionMs <= local.positionMs)) continue
            if (progress.mergeFromSync(ep.episode.song(ep.show), p.positionMs, p.durationMs, p.updatedAt, p.completed()))
                importedProgress++
            else if (p.positionMs >= 30_000) unapplied++
        }

        // Re-read live progress after imports. Send only local progress that is ahead of the remote
        // copy (seconds precision), never a stale state or a replay of just-imported values.
        val after = progress.syncSnapshot()
        // Only episodes referenced by local progress need an outbound index entry.
        for (show in shows) for (episode in show.episodes) {
            if (episode.id in after) byId.putIfAbsent(episode.id, EpisodeRef(show, episode))
        }
        val outbound = after.mapNotNull { (id, local) ->
            if (id == activeEpisode()) return@mapNotNull null
            val ref = byId[id] ?: return@mapNotNull null
            val other = remote[id]
            val duration = local.durationMs.takeIf { it > 0 } ?: ref.episode.durationSec.toLong()
                .times(1_000).takeIf { it > 0 } ?: other?.durationMs ?: return@mapNotNull null
            val mine = SyncPosition(if (local.played) duration else local.positionMs.coerceAtMost(duration),
                duration, local.updatedAt, local.played)
            if (!mine.valid() || (other != null &&
                    (!compatibleDurations(mine.durationMs, other.durationMs) ||
                        other.completed() || (!mine.completed() && mine.positionMs / 1_000 <= other.positionMs / 1_000))))
                return@mapNotNull null
            val feed = syncFeedKey(ref.show.feedUrl) ?: return@mapNotNull null
            val media = syncMediaKey(ref.episode.audioUrl) ?: return@mapNotNull null
            SyncEpisodeAction(podcast = feed, episode = media, action = "play",
                timestamp = SyncEpisodeAction.timestampAt(local.updatedAt),
                position = mine.effectivePosition() / 1_000, total = duration / 1_000,
                started = 0, device = device)
        }
        api.uploadActions(outbound)
        return Triple(importedProgress, outbound.size, unapplied)
    }

    private companion object { val gate = Mutex() }
}
