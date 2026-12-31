package com.prism.music.data.podcast.sync.drive

import com.prism.music.data.podcast.RssPodcasts
import com.prism.music.data.podcast.sync.SyncPosition
import com.prism.music.data.podcast.sync.compatibleDurations
import com.prism.music.data.podcast.sync.preferSyncPosition
import com.prism.music.data.podcast.sync.syncFeedKey
import com.prism.music.data.podcast.sync.syncMediaKey
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

internal const val DRIVE_SCHEMA = 1
internal const val MAX_SNAPSHOT_FEEDS = 2_000
internal const val MAX_SNAPSHOT_POSITIONS = 10_000
private val WRITER = Regex("[a-f0-9]{32}")

internal fun validDriveWriter(value: String): Boolean = WRITER.matches(value)

@Serializable
internal data class DrivePosition(
    val feed: String, val id: String, val media: String,
    val positionMs: Long, val durationMs: Long, val updatedAt: Long, val played: Boolean,
) {
    fun position() = SyncPosition(positionMs, durationMs, updatedAt, played)
    fun validated(): DrivePosition {
        val canonicalFeed = syncFeedKey(feed) ?: throw DriveFailure(DriveProblem.INVALID_RESPONSE)
        val canonicalMedia = syncMediaKey(media)?.takeIf { it.length <= 2048 }
            ?: throw DriveFailure(DriveProblem.INVALID_RESPONSE)
        val show = canonicalFeed.toHttpUrlOrNull()?.let { RssPodcasts.showId(it) }
            ?: throw DriveFailure(DriveProblem.INVALID_RESPONSE)
        if (!id.matches(Regex(Regex.escape(show) + ":[a-f0-9]{16}")) || !position().valid())
            throw DriveFailure(DriveProblem.INVALID_RESPONSE)
        return copy(feed = canonicalFeed, media = canonicalMedia)
    }
}

/** Portable Prism-only format: public feed URLs and RSS episode IDs, never titles, audio or account tokens. */
@Serializable
internal data class DriveSnapshot(
    val schema: Int, val writer: String, val feeds: List<String>, val progress: List<DrivePosition>,
) {
    fun validated(expectedWriter: String): DriveSnapshot {
        if (schema != DRIVE_SCHEMA || writer != expectedWriter || !validDriveWriter(writer))
            throw DriveFailure(DriveProblem.INVALID_RESPONSE)
        if (feeds.size > MAX_SNAPSHOT_FEEDS || progress.size > MAX_SNAPSHOT_POSITIONS)
            throw DriveFailure(DriveProblem.FILE_LIMIT)
        val canonicalFeeds = feeds.map { syncFeedKey(it) ?: throw DriveFailure(DriveProblem.INVALID_RESPONSE) }.toSortedSet()
        val canonicalProgress = progress.map { it.validated() }
        if (canonicalProgress.any { it.feed !in canonicalFeeds }) throw DriveFailure(DriveProblem.INVALID_RESPONSE)
        return copy(feeds = canonicalFeeds.toList(), progress = mergeDrivePositions(canonicalProgress))
    }

    fun encoded(): String {
        val json = driveJson.encodeToString(validated(writer))
        if (json.encodeToByteArray().size > MAX_SNAPSHOT_BYTES) throw DriveFailure(DriveProblem.FILE_LIMIT)
        return json
    }

    companion object {
        fun empty(writer: String) = DriveSnapshot(DRIVE_SCHEMA, writer, emptyList(), emptyList())
        fun parse(text: String, writer: String): DriveSnapshot {
            if (text.encodeToByteArray().size > MAX_SNAPSHOT_BYTES) throw DriveFailure(DriveProblem.FILE_LIMIT)
            return try { driveJson.decodeFromString<DriveSnapshot>(text).validated(writer) }
            catch (e: DriveFailure) { throw e }
            catch (_: Exception) { throw DriveFailure(DriveProblem.INVALID_RESPONSE) }
        }
    }
}

/**
 * Keep the furthest progress and completed marks. The same episode with a substantially different
 * audio duration can be a different ad-insertion cut: preserve both instead of discarding history.
 */
internal fun mergeDrivePositions(all: List<DrivePosition>): List<DrivePosition> {
    val merged = mutableListOf<DrivePosition>()
    val groups = all.groupBy { it.feed to it.id }
    for (entries in groups.values) {
        val variants = mutableListOf<DrivePosition>()
        for (candidate in entries.sortedWith(compareBy({ it.durationMs }, { it.updatedAt }, { it.positionMs }, { it.media }))) {
            val i = variants.indexOfFirst { compatibleDurations(it.durationMs, candidate.durationMs) }
            if (i < 0) {
                if (variants.size >= 16) throw DriveFailure(DriveProblem.FILE_LIMIT)
                variants += candidate
            }
            else if (preferSyncPosition(variants[i].position(), candidate.position()) == candidate.position()) variants[i] = candidate
        }
        merged += variants
    }
    return merged.sortedWith(compareBy({ it.feed }, { it.id }, { it.durationMs }, { it.positionMs }, { it.updatedAt }, { it.media }))
}

internal fun mergeDriveSnapshots(writer: String, snapshots: List<DriveSnapshot>): DriveSnapshot {
    val validated = snapshots.map { it.validated(it.writer) }
    val feeds = validated.flatMap { it.feeds }.distinct().sorted()
    val progress = mergeDrivePositions(validated.flatMap { it.progress })
    return DriveSnapshot(DRIVE_SCHEMA, writer, feeds, progress).validated(writer)
}
