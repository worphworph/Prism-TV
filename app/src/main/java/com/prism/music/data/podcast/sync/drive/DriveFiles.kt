package com.prism.music.data.podcast.sync.drive

import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody

private const val FILE_MARK = "prismPodcastSync"
private const val WRITER_MARK = "prismPodcastWriter"
private const val MIME = "application/json"
private const val FILE_FIELDS = "id,name,mimeType,appProperties,ownedByMe,trashed,size"
private const val MAX_FILES = 16
private const val MAX_TOTAL_BYTES = 8 * 1024 * 1024

internal fun driveSnapshotName(writer: String) = "Prism-TV-Podcasts-v1-$writer.json"
private fun validFileId(id: String): Boolean = id.matches(Regex("[A-Za-z0-9_-]{1,256}"))

@Serializable
internal data class DriveFileMeta(
    val id: String, val name: String, val mimeType: String,
    val appProperties: Map<String, String> = emptyMap(),
    val ownedByMe: Boolean = false, val trashed: Boolean = false, val size: String? = null,
) {
    fun writer(): String {
        val writer = appProperties[WRITER_MARK]?.takeIf(::validDriveWriter)
            ?: throw DriveFailure(DriveProblem.INVALID_RESPONSE)
        if (!validFileId(id) || !ownedByMe || trashed || mimeType != MIME ||
            appProperties[FILE_MARK] != DRIVE_SCHEMA.toString() || name != driveSnapshotName(writer))
            throw DriveFailure(DriveProblem.INVALID_RESPONSE)
        return writer
    }

    fun sizeBytes(): Long = size?.toLongOrNull()?.takeIf { it in 1..MAX_SNAPSHOT_BYTES.toLong() }
        ?: throw DriveFailure(DriveProblem.FILE_LIMIT)
}

@Serializable private data class DriveFileList(
    val files: List<DriveFileMeta> = emptyList(), val nextPageToken: String? = null, val incompleteSearch: Boolean = false,
)
@Serializable private data class DriveIds(val ids: List<String>)
@Serializable private data class CreateMeta(val id: String, val name: String, val mimeType: String, val appProperties: Map<String, String>)
internal data class DriveFileSnapshot(val meta: DriveFileMeta, val snapshot: DriveSnapshot, val etag: String?)

/** Only this application's explicitly tagged, versioned files in the user's Drive are considered. */
internal class DriveFiles(private val http: DriveHttp, private val bearer: String) {
    private val files = "https://www.googleapis.com/drive/v3/files".toHttpUrl()
    private val uploads = "https://www.googleapis.com/upload/drive/v3/files".toHttpUrl()

    private suspend fun send(
        method: String, url: HttpUrl, body: RequestBody? = null, etag: String? = null, max: Int = MAX_SNAPSHOT_BYTES,
    ): DriveHttpResult {
        val req = Request.Builder().url(url).header("Authorization", "Bearer $bearer")
            .header("Accept", "application/json").method(method, body).apply {
                if (etag != null) header("If-Match", etag)
            }.build()
        return http.send(req, max)
    }

    private fun check(result: DriveHttpResult): DriveHttpResult {
        if (!result.success()) throw DriveFailure(when (result.status) {
            401 -> DriveProblem.NOT_AUTHORIZED
            409, 412 -> DriveProblem.FILE_CONFLICT
            429 -> DriveProblem.QUOTA
            else -> DriveProblem.INVALID_RESPONSE
        }, result.status)
        return result
    }

    private inline fun <reified T> parse(result: DriveHttpResult): T = try {
        driveJson.decodeFromString<T>(check(result).body)
    } catch (e: DriveFailure) { throw e }
    catch (_: Exception) { throw DriveFailure(DriveProblem.INVALID_RESPONSE) }

    suspend fun generateId(): String {
        val url = files.newBuilder().addPathSegment("generateIds").addQueryParameter("count", "1")
            .addQueryParameter("space", "drive").build()
        return parse<DriveIds>(send("GET", url, max = MAX_CONFIG_BYTES)).ids.singleOrNull()?.takeIf(::validFileId)
            ?: throw DriveFailure(DriveProblem.INVALID_RESPONSE)
    }

    /** List all device files (bounded). Never treat a partial result as absence: that could create a duplicate. */
    suspend fun list(): List<DriveFileMeta> {
        val result = mutableListOf<DriveFileMeta>()
        var page: String? = null
        var pages = 0
        do {
            if (++pages > MAX_FILES + 1) throw DriveFailure(DriveProblem.FILE_LIMIT)
            val url = files.newBuilder()
                .addQueryParameter("q", "trashed = false and appProperties has { key='$FILE_MARK' and value='$DRIVE_SCHEMA' }")
                .addQueryParameter("spaces", "drive").addQueryParameter("pageSize", (MAX_FILES + 1).toString())
                .addQueryParameter("fields", "nextPageToken,incompleteSearch,files($FILE_FIELDS)").apply {
                    page?.let { addQueryParameter("pageToken", it) }
                }.build()
            val response = parse<DriveFileList>(send("GET", url, max = 64 * 1024))
            if (response.incompleteSearch) throw DriveFailure(DriveProblem.FILE_CONFLICT)
            result += response.files.filter { it.ownedByMe }
            if (result.size > MAX_FILES) throw DriveFailure(DriveProblem.FILE_LIMIT)
            page = response.nextPageToken?.takeIf { it.isNotBlank() }
        } while (page != null)
        if (result.map { it.id }.distinct().size != result.size || result.map { it.writer() }.distinct().size != result.size)
            throw DriveFailure(DriveProblem.FILE_CONFLICT)
        if (result.sumOf { it.sizeBytes() } > MAX_TOTAL_BYTES) throw DriveFailure(DriveProblem.FILE_LIMIT)
        return result
    }

    /** Existing generated-ID write recovery: 404 may mean not created, but a 409 must not create a second file. */
    suspend fun metadata(id: String): DriveFileMeta? {
        if (!validFileId(id)) throw DriveFailure(DriveProblem.INVALID_RESPONSE)
        val response = send("GET", files.newBuilder().addPathSegment(id)
            .addQueryParameter("fields", FILE_FIELDS).build(), max = MAX_CONFIG_BYTES)
        if (response.status == 404) return null
        return parse<DriveFileMeta>(response).also { if (it.id != id) throw DriveFailure(DriveProblem.INVALID_RESPONSE); it.writer() }
    }

    suspend fun read(meta: DriveFileMeta): DriveFileSnapshot {
        val writer = meta.writer()
        meta.sizeBytes()
        val response = check(send("GET", files.newBuilder().addPathSegment(meta.id).addQueryParameter("alt", "media").build()))
        val snapshot = DriveSnapshot.parse(response.body, writer)
        // A weak validator is not valid for If-Match. Other devices never update this writer's file.
        val strong = response.etag?.takeIf { it.length in 2..512 && it.startsWith('"') && it.endsWith('"') &&
            it.none { c -> c.isISOControl() } }
        return DriveFileSnapshot(meta, snapshot, strong)
    }

    suspend fun create(id: String, snapshot: DriveSnapshot): DriveFileMeta {
        if (!validFileId(id) || !validDriveWriter(snapshot.writer)) throw DriveFailure(DriveProblem.INVALID_RESPONSE)
        val meta = CreateMeta(id, driveSnapshotName(snapshot.writer), MIME,
            mapOf(FILE_MARK to DRIVE_SCHEMA.toString(), WRITER_MARK to snapshot.writer))
        val body = MultipartBody.Builder().setType("multipart/related".toMediaType())
            .addPart(driveJson.encodeToString(meta).toRequestBody(MIME.toMediaType()))
            .addPart(snapshot.encoded().toRequestBody(MIME.toMediaType())).build()
        val url = uploads.newBuilder().addQueryParameter("uploadType", "multipart")
            .addQueryParameter("fields", FILE_FIELDS).build()
        return parse<DriveFileMeta>(send("POST", url, body, max = MAX_CONFIG_BYTES)).also {
            if (it.id != id || it.writer() != snapshot.writer) throw DriveFailure(DriveProblem.INVALID_RESPONSE)
        }
    }

    /** When Drive returns a strong ETag, a 412 causes the caller to reread and merge before retrying. */
    suspend fun update(existing: DriveFileSnapshot, snapshot: DriveSnapshot): DriveFileMeta {
        if (existing.meta.writer() != snapshot.writer) throw DriveFailure(DriveProblem.INVALID_RESPONSE)
        val url = uploads.newBuilder().addPathSegment(existing.meta.id).addQueryParameter("uploadType", "media")
            .addQueryParameter("fields", FILE_FIELDS).build()
        return parse<DriveFileMeta>(send("PATCH", url, snapshot.encoded().toRequestBody(MIME.toMediaType()),
            existing.etag, max = MAX_CONFIG_BYTES)).also {
            if (it.id != existing.meta.id || it.writer() != snapshot.writer)
                throw DriveFailure(DriveProblem.INVALID_RESPONSE)
        }
    }
}
