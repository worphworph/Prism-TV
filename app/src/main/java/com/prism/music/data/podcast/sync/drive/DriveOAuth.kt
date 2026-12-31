package com.prism.music.data.podcast.sync.drive

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.Closeable
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

internal const val DRIVE_SCOPE = "https://www.googleapis.com/auth/drive.file"
internal const val MAX_CONFIG_BYTES = 16_384
internal const val DRIVE_AUTH_ORIGIN = "https://prism-tv-auth.mariusz-pucek.workers.dev"
internal const val MAX_SNAPSHOT_BYTES = 2 * 1024 * 1024
internal val driveJson = Json { ignoreUnknownKeys = true; encodeDefaults = true; explicitNulls = false }

internal enum class DriveProblem {
    STORAGE, OFFLINE, NOT_AUTHORIZED, DENIED, EXPIRED, WRONG_CLIENT, WRONG_SCOPE, BROWSER,
    QUOTA, INVALID_RESPONSE, NETWORK, FILE_CONFLICT, FILE_LIMIT,
}

internal class DriveFailure(val problem: DriveProblem, val http: Int? = null) : IOException(problem.name)

internal data class DriveHttpResult(val status: Int, val body: String, val etag: String? = null) {
    override fun toString() = "DriveHttpResult(status=$status, body=redacted)"
    fun success(): Boolean = status in 200..299
    fun json(): JsonObject = try { driveJson.parseToJsonElement(body).jsonObject }
        catch (_: Exception) { throw DriveFailure(DriveProblem.INVALID_RESPONSE) }
}

internal fun interface DriveHttp {
    suspend fun send(request: Request, maxBytes: Int): DriveHttpResult
}

/** A dedicated redirect-free client. Cancellation cancels in-flight requests, including device polling when a panel closes. */
internal class GoogleDriveHttp : DriveHttp, Closeable {
    private val client = OkHttpClient.Builder()
        .followRedirects(false).followSslRedirects(false).retryOnConnectionFailure(false)
        .connectTimeout(15, TimeUnit.SECONDS).readTimeout(25, TimeUnit.SECONDS).callTimeout(35, TimeUnit.SECONDS)
        .build()

    override suspend fun send(request: Request, maxBytes: Int): DriveHttpResult = suspendCancellableCoroutine { cont ->
        val call = client.newCall(request)
        cont.invokeOnCancellation { call.cancel() }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                if (cont.isActive) cont.resumeWithException(DriveFailure(DriveProblem.NETWORK))
            }
            override fun onResponse(call: Call, response: Response) {
                try {
                    val result = response.use { r ->
                        val source = r.body.source()
                        if (r.body.contentLength() > maxBytes || source.request(maxBytes.toLong() + 1L))
                            throw DriveFailure(DriveProblem.FILE_LIMIT)
                        DriveHttpResult(r.code, source.readUtf8(), r.header("ETag"))
                    }
                    if (cont.isActive) cont.resume(result)
                } catch (e: Exception) {
                    if (cont.isActive) cont.resumeWithException(
                        if (e is DriveFailure) e else DriveFailure(DriveProblem.NETWORK))
                }
            }
        })
    }

    override fun close() {
        client.dispatcher.cancelAll()
        client.connectionPool.evictAll()
        client.dispatcher.executorService.shutdown()
    }
}

private fun JsonObject.text(key: String): String? = try {
    this[key]?.jsonPrimitive?.takeIf { it.isString }?.contentOrNull
} catch (_: Exception) { null }

private fun JsonObject.number(key: String): Int? =
    try { this[key]?.jsonPrimitive?.intOrNull } catch (_: Exception) { null }

private val sessionPattern = Regex("[A-Za-z0-9_-]{43}")
internal class DriveToken(val access: String, val refresh: String?) {
    override fun toString() = "DriveToken(redacted)"
}

/** The relay only returns its dedicated browser entry point, never an arbitrary URI. */
internal fun officialBrowserUrl(raw: String, session: String): Boolean {
    if (!sessionPattern.matches(session)) return false
    return raw == "$DRIVE_AUTH_ORIGIN/oauth/authorize?session=$session" && raw.toHttpUrlOrNull()?.isHttps == true
}

internal fun validWrappedRefresh(value: String): Boolean =
    value.length <= 8192 && Regex("v1\\.[A-Za-z0-9_-]{16}\\.[A-Za-z0-9_-]{22,}").matches(value)

/** Web OAuth callback and Google client credentials are handled only by the isolated relay.
 *  The app holds an in-memory poll capability and opens the browser, then consumes the result once.
 */
internal class DriveOAuth(
    private val http: DriveHttp,
    private val monotonicMs: () -> Long,
    private val wait: suspend (Long) -> Unit = { delay(it) },
) {
    private suspend fun post(path: String, fields: Map<String, String> = emptyMap()): DriveHttpResult {
        val body = buildJsonObject { fields.forEach { (k, v) -> put(k, v) } }.toString()
            .toRequestBody("application/json".toMediaType())
        val request = Request.Builder().url("$DRIVE_AUTH_ORIGIN/oauth/$path")
            .header("Accept", "application/json").post(body).build()
        return http.send(request, MAX_CONFIG_BYTES)
    }

    private fun error(result: DriveHttpResult): DriveFailure {
        val e = runCatching { result.json().text("error") }.getOrNull()
        return DriveFailure(when {
            e == "invalid_client" || e == "not_configured" -> DriveProblem.WRONG_CLIENT
            e == "invalid_grant" -> DriveProblem.NOT_AUTHORIZED
            e == "expired_token" || result.status == 410 -> DriveProblem.EXPIRED
            e == "access_denied" -> DriveProblem.DENIED
            e == "wrong_scope" -> DriveProblem.WRONG_SCOPE
            result.status == 429 || e == "quota" -> DriveProblem.QUOTA
            e == "network" || result.status == 503 -> DriveProblem.NETWORK
            else -> DriveProblem.INVALID_RESPONSE
        }, result.status)
    }

    suspend fun authorize(openBrowser: suspend (String) -> Unit): DriveToken {
        val result = post("start")
        if (result.status != 200) throw error(result)
        val j = result.json()
        val session = j.text("session")?.takeIf(sessionPattern::matches)
            ?: throw DriveFailure(DriveProblem.INVALID_RESPONSE)
        val proof = j.text("proof")?.takeIf(sessionPattern::matches)
            ?: throw DriveFailure(DriveProblem.INVALID_RESPONSE)
        val url = j.text("authorization_url")?.takeIf { officialBrowserUrl(it, session) }
            ?: throw DriveFailure(DriveProblem.INVALID_RESPONSE)
        val expiry = j.number("expires_in")?.takeIf { it in 1..600 }
            ?: throw DriveFailure(DriveProblem.INVALID_RESPONSE)
        val interval = j.number("interval")?.takeIf { it in 2..60 }
            ?: throw DriveFailure(DriveProblem.INVALID_RESPONSE)
        val expiresAt = monotonicMs() + expiry * 1_000L
        val credentials = mapOf("session" to session, "proof" to proof)
        var redeemed = false
        try {
            currentCoroutineContext().ensureActive()
            openBrowser(url)
            while (true) {
                currentCoroutineContext().ensureActive()
                val left = expiresAt - monotonicMs()
                if (left <= 0L) throw DriveFailure(DriveProblem.EXPIRED)
                wait(minOf(left, interval * 1_000L))
                currentCoroutineContext().ensureActive()
                if (monotonicMs() >= expiresAt) throw DriveFailure(DriveProblem.EXPIRED)
                val response = post("poll", credentials)
                currentCoroutineContext().ensureActive()
                if (response.status == 202 &&
                    runCatching { response.json().text("error") }.getOrNull() == "authorization_pending") continue
                if (response.status != 200) throw error(response)
                val token = token(response, requireRefresh = true)
                redeemed = true
                return token
            }
        } finally {
            // A panel can be closed while the browser is open. Best-effort cancellation promptly
            // removes the pending session; a server TTL independently expires abandoned sessions.
            if (!redeemed) withContext(NonCancellable) {
                withTimeoutOrNull(3_000L) { runCatching { post("cancel", credentials) } }
            }
        }
    }

    suspend fun refresh(refresh: String): DriveToken {
        if (!validWrappedRefresh(refresh)) throw DriveFailure(DriveProblem.NOT_AUTHORIZED)
        val response = post("refresh", mapOf("refresh_token" to refresh))
        if (response.status != 200) throw error(response)
        return token(response, requireRefresh = false)
    }

    private fun token(response: DriveHttpResult, requireRefresh: Boolean): DriveToken {
        val j = response.json()
        if (!j.text("token_type").equals("Bearer", ignoreCase = true)) throw DriveFailure(DriveProblem.INVALID_RESPONSE)
        if (j.text("scope")?.split(' ')?.filter(String::isNotBlank)?.toSet() != setOf(DRIVE_SCOPE))
            throw DriveFailure(DriveProblem.WRONG_SCOPE)
        val access = j.text("access_token")?.takeIf { it.length in 1..4096 && it.none { c -> c.isWhitespace() || c.isISOControl() } }
            ?: throw DriveFailure(DriveProblem.INVALID_RESPONSE)
        val refresh = j.text("refresh_token")
        if ((requireRefresh || refresh != null) && (refresh == null || !validWrappedRefresh(refresh)))
            throw DriveFailure(DriveProblem.INVALID_RESPONSE)
        return DriveToken(access, refresh)
    }
}
