package com.prism.music.data.podcast.sync

import com.prism.music.data.podcast.RssGuard
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import okhttp3.Credentials
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneOffset
import java.util.concurrent.TimeUnit

@Serializable
internal enum class PodcastSyncKind { GPODDER, NEXTCLOUD }

@Serializable
internal data class PodcastSyncEndpoint(
    val kind: PodcastSyncKind, val server: String, val username: String, val device: String,
) {
    /** Credentials are sent only to the explicitly configured HTTPS origin, never a redirect. */
    fun validated(): PodcastSyncEndpoint {
        val raw = server.trim()
        val url = (if ("://" in raw) raw else "https://$raw").toHttpUrlOrNull()
            ?: throw PodcastSyncFailure.Invalid
        if (!url.isHttps || url.username.isNotEmpty() || url.password.isNotEmpty() ||
            url.query != null || url.fragment != null || username.trim().isEmpty() ||
            username.length > 200 || ':' in username || username.any { it.isISOControl() } ||
            (kind == PodcastSyncKind.GPODDER && !device.matches(Regex("[A-Za-z0-9_-]{1,80}"))))
            throw PodcastSyncFailure.Invalid
        return copy(server = url.toString().trimEnd('/').removeSuffix("/index.php"), username = username.trim())
    }
}

internal sealed class PodcastSyncFailure : IOException() {
    data object Invalid : PodcastSyncFailure()
    data object SecretUnavailable : PodcastSyncFailure()
    data object TooLarge : PodcastSyncFailure()
    data object InvalidResponse : PodcastSyncFailure()
    class Http(val code: Int) : PodcastSyncFailure()
}

private val podcastSyncJson = Json { ignoreUnknownKeys = true; encodeDefaults = true; explicitNulls = false }

@Serializable
internal data class SyncSubscriptions(
    @SerialName("add") val added: List<String>,
    @SerialName("remove") val removed: List<String>,
    val timestamp: Long,
)

@Serializable
internal data class SyncEpisodeAction(
    val podcast: String = "",
    val episode: String = "",
    val action: String = "",
    val timestamp: String = "",
    val guid: String? = null,
    val position: Long? = null,
    val total: Long? = null,
    val started: Long? = null,
    val device: String? = null,
) {
    val timestampMs: Long? get() = runCatching {
        Instant.parse(timestamp).toEpochMilli()
    }.recoverCatching {
        LocalDateTime.parse(timestamp).toInstant(ZoneOffset.UTC).toEpochMilli()
    }.getOrNull()?.takeIf { it > 0 }

    companion object {
        fun timestampAt(ms: Long): String =
            LocalDateTime.ofEpochSecond(ms / 1_000L, 0, ZoneOffset.UTC)
                .format(java.time.format.DateTimeFormatter.ISO_LOCAL_DATE_TIME)
    }
}

@Serializable private data class SyncActions(val actions: List<SyncEpisodeAction>, val timestamp: Long)
@Serializable private data class SyncWriteSubscriptions(val add: List<String>, val remove: List<String> = emptyList())
@Serializable private data class SyncDevice(val caption: String = "Prism TV", val type: String = "other")

/** Actual protocol, with an injectable transport for deterministic tests (no account or network). */
internal class PodcastSyncApi(
    endpoint: PodcastSyncEndpoint,
    private val cleanup: () -> Unit = {},
    private val request: (String, HttpUrl, String?) -> String,
) : java.io.Closeable {
    override fun close() = cleanup()
    private val endpoint = endpoint.validated()
    private val base = this.endpoint.server.toHttpUrlOrNull()!!
    private val nextcloud = this.endpoint.kind == PodcastSyncKind.NEXTCLOUD
    private val u = this.endpoint.username
    private val d = this.endpoint.device

    private fun path(vararg parts: String) = base.newBuilder().apply {
        parts.forEach { addPathSegment(it) }
    }.build()
    private fun next(vararg parts: String) = path("index.php", "apps", "gpoddersync", *parts)
    private fun gpod(vararg parts: String) = path("api", "2", *parts)
    private fun since(url: HttpUrl) = url.newBuilder().addQueryParameter("since", "0").build()
    private fun subs() = if (nextcloud) next("subscriptions") else gpod("subscriptions", u, "$d.json")
    private fun actionsEndpoint() = if (nextcloud) next("episode_action") else gpod("episodes", "$u.json")

    fun register() {
        if (!nextcloud) {
            request("POST", gpod("auth", u, "login.json"), "")
            request("POST", gpod("devices", u, "$d.json"), podcastSyncJson.encodeToString(SyncDevice()))
            // A gPodder device belongs to a server-side sync group. Never change the user's other groups.
        }
    }

    fun subscriptions(): SyncSubscriptions = decode(request("GET", since(subs()), null))
    fun uploadSubscriptions(add: List<String>) {
        if (add.isEmpty()) return
        request("POST", if (nextcloud) next("subscription_change", "create") else subs(),
            podcastSyncJson.encodeToString(SyncWriteSubscriptions(add)))
    }

    fun episodeActions(): List<SyncEpisodeAction> =
        decode<SyncActions>(request("GET", since(actionsEndpoint()), null)).actions
    fun uploadActions(actions: List<SyncEpisodeAction>) {
        // No deletion actions, and no timestamps changed when retrying an interrupted batch.
        actions.chunked(30).forEach { batch ->
            request("POST", if (nextcloud) next("episode_action", "create") else actionsEndpoint(),
                podcastSyncJson.encodeToString(batch))
        }
    }

    private inline fun <reified T> decode(text: String): T =
        try { podcastSyncJson.decodeFromString<T>(text) }
        catch (_: IllegalArgumentException) { throw PodcastSyncFailure.InvalidResponse }

    companion object {
        private const val MAX_RESPONSE = 4L * 1024 * 1024
        /** Dedicated network client: cannot send YouTube cookies, OAuth, or credentials to an RSS publisher. */
        fun connect(endpoint: PodcastSyncEndpoint, password: String): PodcastSyncApi {
            val client = OkHttpClient.Builder()
                .followRedirects(false).followSslRedirects(false)
                .connectTimeout(15, TimeUnit.SECONDS).readTimeout(30, TimeUnit.SECONDS)
                .callTimeout(45, TimeUnit.SECONDS).build()
            val auth = Credentials.basic(endpoint.username, password, Charsets.UTF_8)
            return PodcastSyncApi(endpoint, cleanup = {
                client.connectionPool.evictAll()
                client.dispatcher.executorService.shutdown()
            }) { method, url, content ->
                val body = content?.toRequestBody("application/json; charset=utf-8".toMediaType())
                val req = Request.Builder().url(url).header("Authorization", auth)
                    .header("Accept", "application/json").header("User-Agent", "Prism TV Podcast Sync")
                    .method(method, body).build()
                client.newCall(req).execute().use { r ->
                    if (!r.isSuccessful) throw PodcastSyncFailure.Http(r.code)
                    val source = r.body.source()
                    if (r.body.contentLength() > MAX_RESPONSE || source.request(MAX_RESPONSE + 1))
                        throw PodcastSyncFailure.TooLarge
                    source.readUtf8()
                }
            }
        }
    }
}

/** Stable URL, including its query. Not removing tracking parameters avoids guessing at episode identity. */
internal fun syncMediaKey(value: String): String? = value.trim().toHttpUrlOrNull()
    ?.takeIf { it.username.isEmpty() && it.password.isEmpty() }
    ?.newBuilder()?.scheme("https")?.fragment(null)?.build()?.toString()

internal fun syncFeedKey(value: String): String? =
    runCatching { RssGuard.feedAddress(value).newBuilder().fragment(null).build().toString() }.getOrNull()

internal data class SyncSubscriptionPlan(val upload: Set<String>, val import: Set<String>)

/**
 * Additive sync: first sync joins both libraries. Next syncs only propagate new subscriptions.
 * No delete action is generated, even when another device or the local user removes a show.
 */
internal fun planSyncSubscriptions(
    local: Set<String>, remote: Set<String>, previousLocal: Set<String>, seenRemote: Set<String>,
) = SyncSubscriptionPlan(
    upload = local - previousLocal - remote,
    import = remote - seenRemote - local,
)

internal data class SyncPosition(val positionMs: Long, val durationMs: Long, val updatedAt: Long, val played: Boolean = false) {
    fun valid(): Boolean = positionMs >= 0 && durationMs > 0 && durationMs <= MAX_EPISODE_MS &&
        positionMs <= durationMs && updatedAt > 0
    fun completed(): Boolean = played || positionMs >= durationMs - minOf(60_000, durationMs / 10)
    fun effectivePosition(): Long = if (completed()) durationMs else positionMs

    companion object {
        private const val MAX_EPISODE_MS = 7 * 24 * 60 * 60 * 1_000L
        fun from(action: SyncEpisodeAction): SyncPosition? {
            if (action.action != "play") return null
            val position = action.position?.takeIf { it in 0..MAX_EPISODE_MS / 1_000 } ?: return null
            val duration = action.total?.takeIf { it in 1..MAX_EPISODE_MS / 1_000 } ?: return null
            return SyncPosition(position * 1_000, duration * 1_000, action.timestampMs ?: return null)
                .takeIf { it.valid() }
        }
    }
}

/** A different cut can have shifted adverts; don't map time to a substantially different audio file. */
internal fun compatibleDurations(a: Long, b: Long): Boolean =
    a <= 0 || b <= 0 || kotlin.math.abs(a - b) <= 3_000

/** Furthest progress wins; a completed episode cannot be accidentally reset. */
internal fun preferSyncPosition(a: SyncPosition?, b: SyncPosition): SyncPosition {
    if (a == null) return b
    if (!compatibleDurations(a.durationMs, b.durationMs)) return a
    if (a.completed() != b.completed()) return if (a.completed()) a else b
    return if (b.effectivePosition() > a.effectivePosition() ||
        b.effectivePosition() == a.effectivePosition() && b.updatedAt > a.updatedAt) b else a
}
