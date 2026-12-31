package com.prism.music.data.podcast.sync.drive

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.Call
import okhttp3.Callback
import okhttp3.FormBody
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
internal const val MAX_SNAPSHOT_BYTES = 2 * 1024 * 1024
internal val driveJson = Json { ignoreUnknownKeys = true; encodeDefaults = true; explicitNulls = false }

internal enum class DriveProblem {
    INVALID_CONFIG, NO_CONFIG, STORAGE, OFFLINE, NOT_AUTHORIZED, DENIED, EXPIRED, WRONG_CLIENT, WRONG_SCOPE,
    QUOTA, INVALID_RESPONSE, NETWORK, FILE_CONFLICT, FILE_LIMIT,
}

internal class DriveFailure(val problem: DriveProblem, val http: Int? = null) : IOException(problem.name)

/** Only the installed client ID and secret are imported. Endpoints and scopes cannot be configured by the file. */
@Serializable
internal data class DriveClient(val id: String, val secret: String) {
    override fun toString() = "DriveClient(redacted)"
    init {
        if (!id.matches(Regex("[A-Za-z0-9_-]{1,200}\\.apps\\.googleusercontent\\.com")) ||
            secret.length !in 1..1024 || secret.any { it.isWhitespace() || it.isISOControl() })
            throw DriveFailure(DriveProblem.INVALID_CONFIG)
    }
}

internal fun parseDriveClient(raw: ByteArray): DriveClient {
    if (raw.isEmpty() || raw.size > MAX_CONFIG_BYTES) throw DriveFailure(DriveProblem.INVALID_CONFIG)
    return try {
        val installed = driveJson.parseToJsonElement(raw.decodeToString()).jsonObject["installed"]?.jsonObject
            ?: throw DriveFailure(DriveProblem.INVALID_CONFIG)
        DriveClient(installed.text("client_id") ?: "", installed.text("client_secret") ?: "")
    } catch (e: DriveFailure) { throw e }
    catch (_: Exception) { throw DriveFailure(DriveProblem.INVALID_CONFIG) }
}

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

internal data class DriveCodeDisplay(val url: String, val code: String) {
    override fun toString() = "DriveCodeDisplay(redacted)"
}
private class DriveDeviceCode(val deviceCode: String, val display: DriveCodeDisplay, val expiresAt: Long, val intervalMs: Long)
internal class DriveToken(val access: String, val refresh: String?) {
    override fun toString() = "DriveToken(redacted)"
}

internal fun officialVerificationUrl(raw: String): Boolean {
    val url = raw.toHttpUrlOrNull() ?: return false
    return raw.length <= 200 && url.isHttps && url.username.isEmpty() && url.password.isEmpty() &&
        (url.host == "google.com" || url.host.endsWith(".google.com"))
}

/** Google TV OAuth device authorization. The only requested (and accepted) scope is drive.file. */
internal class DriveOAuth(
    private val http: DriveHttp,
    private val monotonicMs: () -> Long,
    private val wait: suspend (Long) -> Unit = { delay(it) },
) {
    private suspend fun post(path: String, fields: Map<String, String>): DriveHttpResult {
        val form = FormBody.Builder().apply { fields.forEach { (k, v) -> add(k, v) } }.build()
        val request = Request.Builder().url("https://oauth2.googleapis.com/$path")
            .header("Accept", "application/json").post(form).build()
        return http.send(request, MAX_CONFIG_BYTES)
    }

    private fun error(result: DriveHttpResult): DriveFailure {
        val e = runCatching { result.json().text("error") }.getOrNull()
        return DriveFailure(when {
            e == "invalid_client" || e == "unsupported_grant_type" -> DriveProblem.WRONG_CLIENT
            e == "invalid_grant" -> DriveProblem.NOT_AUTHORIZED
            e == "expired_token" -> DriveProblem.EXPIRED
            e == "access_denied" || e == "admin_policy_enforced" || e == "org_internal" -> DriveProblem.DENIED
            result.status == 429 || runCatching { result.json().text("error_code") }.getOrNull() == "rate_limit_exceeded" -> DriveProblem.QUOTA
            else -> DriveProblem.INVALID_RESPONSE
        }, result.status)
    }

    private suspend fun requestCode(client: DriveClient): DriveDeviceCode {
        val result = post("device/code", mapOf("client_id" to client.id, "scope" to DRIVE_SCOPE))
        if (!result.success()) throw error(result)
        val j = result.json()
        val code = j.text("device_code")?.takeIf { it.length in 1..4096 && it.none(Char::isISOControl) }
            ?: throw DriveFailure(DriveProblem.INVALID_RESPONSE)
        val user = j.text("user_code")?.takeIf { it.length in 1..40 && it.all { c -> c.code in 32..126 } }
            ?: throw DriveFailure(DriveProblem.INVALID_RESPONSE)
        val url = (j.text("verification_url") ?: j.text("verification_uri"))?.takeIf(::officialVerificationUrl)
            ?: throw DriveFailure(DriveProblem.INVALID_RESPONSE)
        val expiry = j.number("expires_in")?.takeIf { it in 1..3600 }
            ?: throw DriveFailure(DriveProblem.INVALID_RESPONSE)
        val interval = j.number("interval")?.takeIf { it in 1..600 }
            ?: throw DriveFailure(DriveProblem.INVALID_RESPONSE)
        return DriveDeviceCode(code, DriveCodeDisplay(url, user), monotonicMs() + expiry * 1000L, interval * 1000L)
    }

    suspend fun authorize(client: DriveClient, onCode: suspend (DriveCodeDisplay) -> Unit): DriveToken {
        val grant = requestCode(client)
        currentCoroutineContext().ensureActive()
        onCode(grant.display)
        var interval = grant.intervalMs
        // Every request is separated by at least the server's interval. A slow_down increases it.
        while (true) {
            currentCoroutineContext().ensureActive()
            val left = grant.expiresAt - monotonicMs()
            if (left <= 0L) throw DriveFailure(DriveProblem.EXPIRED)
            wait(minOf(left, interval))
            currentCoroutineContext().ensureActive()
            if (monotonicMs() >= grant.expiresAt) throw DriveFailure(DriveProblem.EXPIRED)
            val response = post("token", mapOf(
                "client_id" to client.id, "client_secret" to client.secret,
                "device_code" to grant.deviceCode, "grant_type" to "urn:ietf:params:oauth:grant-type:device_code"))
            currentCoroutineContext().ensureActive()
            if (response.success()) return token(response, requireRefresh = true)
            when (runCatching { response.json().text("error") }.getOrNull()) {
                "authorization_pending" -> Unit
                "slow_down" -> interval += 5000L
                else -> throw error(response)
            }
        }
    }

    suspend fun refresh(client: DriveClient, refresh: String): DriveToken {
        val response = post("token", mapOf("client_id" to client.id, "client_secret" to client.secret,
            "refresh_token" to refresh, "grant_type" to "refresh_token"))
        if (!response.success()) throw error(response)
        return token(response, requireRefresh = false)
    }

    private fun token(response: DriveHttpResult, requireRefresh: Boolean): DriveToken {
        val j = response.json()
        if (!j.text("token_type").equals("Bearer", ignoreCase = true)) throw DriveFailure(DriveProblem.INVALID_RESPONSE)
        val scope = j.text("scope")
        if ((requireRefresh && scope == null) ||
            (scope != null && scope.split(' ').filter(String::isNotBlank).toSet() != setOf(DRIVE_SCOPE)))
            throw DriveFailure(DriveProblem.WRONG_SCOPE)
        val access = j.text("access_token")?.takeIf { it.length in 1..4096 && it.none(Char::isWhitespace) }
            ?: throw DriveFailure(DriveProblem.INVALID_RESPONSE)
        val refresh = j.text("refresh_token")?.takeIf { it.length in 1..4096 && it.none(Char::isWhitespace) }
        if (requireRefresh && refresh == null) throw DriveFailure(DriveProblem.INVALID_RESPONSE)
        return DriveToken(access, refresh)
    }
}
