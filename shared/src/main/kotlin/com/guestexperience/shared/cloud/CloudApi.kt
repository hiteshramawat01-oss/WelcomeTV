package com.guestexperience.shared.cloud

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

/**
 * Where the cloud lives. Both values come from `local.properties` (or CI secrets) at build time.
 * The publishable key is meant to ship inside apps: the database only lets it call the functions in
 * `supabase/migrations`, never read tables directly. Never put the secret / service_role key here.
 */
data class CloudConfig(val url: String, val publishableKey: String) {
    val isConfigured: Boolean get() = url.startsWith("https://") && publishableKey.isNotBlank()

    companion object {
        fun of(url: String?, key: String?) = CloudConfig(url.orEmpty().trim().trimEnd('/'), key.orEmpty().trim())
    }
}

enum class CloudError {
    NOT_CONFIGURED,
    OFFLINE,
    SIGNED_OUT,
    WRONG_CODE,
    TOO_MANY_ATTEMPTS,
    RATE_LIMITED,
    CONFLICT,
    NOT_FOUND,
    INVALID_CONTENT,
    SERVER,
}

sealed interface CloudResult<out T> {
    data class Ok<T>(val value: T) : CloudResult<T>
    data class Failed(val error: CloudError, val detail: String? = null) : CloudResult<Nothing>
}

inline fun <T, R> CloudResult<T>.map(transform: (T) -> R): CloudResult<R> = when (this) {
    is CloudResult.Ok -> CloudResult.Ok(transform(value))
    is CloudResult.Failed -> this
}

/** One HTTPS POST. An interface so tests can answer without a network. */
fun interface CloudTransport {
    /** Returns the status code and body. Throws [IOException] when the server can't be reached. */
    fun post(url: String, headers: Map<String, String>, body: String): HttpReply
}

data class HttpReply(val code: Int, val body: String)

class UrlConnectionTransport(private val timeoutMs: Int = 15_000) : CloudTransport {
    override fun post(url: String, headers: Map<String, String>, body: String): HttpReply {
        val connection = URL(url).openConnection() as HttpURLConnection
        try {
            connection.requestMethod = "POST"
            connection.connectTimeout = timeoutMs
            connection.readTimeout = timeoutMs
            connection.doOutput = true
            connection.useCaches = false
            headers.forEach { (k, v) -> connection.setRequestProperty(k, v) }
            connection.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            val code = connection.responseCode
            val stream = if (code >= 400) connection.errorStream else connection.inputStream
            val text = stream?.use { it.readBytes().toString(Charsets.UTF_8) }.orEmpty()
            return HttpReply(code, text)
        } finally {
            connection.disconnect()
        }
    }
}

/**
 * Thin client for the two Supabase endpoints the apps use: database functions (`/rest/v1/rpc/…`)
 * and email-code sign-in (`/auth/v1/…`). No Supabase SDK, so the TV app needs no extra libraries
 * and no Google Play services.
 */
class SupabaseApi(
    val config: CloudConfig,
    private val transport: CloudTransport = UrlConnectionTransport(),
) {
    internal val json = Json { ignoreUnknownKeys = true; explicitNulls = false; encodeDefaults = true }

    /** Calls a database function. Function-level errors (`{"error": "…"}`) become [CloudResult.Failed]. */
    suspend fun rpc(function: String, args: JsonObject, accessToken: String? = null): CloudResult<JsonElement> =
        call("/rest/v1/rpc/$function", args, accessToken) { code, body ->
            when (code) {
                401, 403 -> CloudResult.Failed(if (accessToken != null) CloudError.SIGNED_OUT else CloudError.SERVER, body.take(200))
                404 -> CloudResult.Failed(CloudError.SERVER, "Function $function not found. Run the SQL setup in Supabase.")
                429 -> CloudResult.Failed(CloudError.RATE_LIMITED)
                else -> CloudResult.Failed(CloudError.SERVER, "HTTP $code ${body.take(200)}")
            }
        }.let { result ->
            if (result is CloudResult.Ok) functionError(result.value)?.let { return it }
            result
        }

    /** Calls Supabase Auth. [onError] maps the status code of a failed request. */
    suspend fun auth(
        path: String,
        body: JsonObject,
        accessToken: String? = null,
        onError: (Int, String) -> CloudResult.Failed,
    ): CloudResult<JsonElement> = call("/auth/v1/$path", body, accessToken, onError)

    private suspend fun call(
        path: String,
        body: JsonObject,
        accessToken: String?,
        onError: (Int, String) -> CloudResult.Failed,
    ): CloudResult<JsonElement> {
        if (!config.isConfigured) return CloudResult.Failed(CloudError.NOT_CONFIGURED)
        val headers = buildMap {
            put("apikey", config.publishableKey)
            put("Content-Type", "application/json")
            put("Accept", "application/json")
            // New-style keys (sb_publishable_…) are not JWTs and must not be sent as a bearer token;
            // legacy anon keys (eyJ…) are, and the gateway expects them there.
            val bearer = accessToken ?: config.publishableKey.takeIf { it.startsWith("eyJ") }
            if (bearer != null) put("Authorization", "Bearer $bearer")
        }
        val reply = try {
            withContext(Dispatchers.IO) { transport.post(config.url + path, headers, body.toString()) }
        } catch (e: IOException) {
            return CloudResult.Failed(CloudError.OFFLINE, e.message)
        }
        if (reply.code !in 200..299) return onError(reply.code, reply.body)
        val element = try {
            json.parseToJsonElement(reply.body.ifBlank { "{}" })
        } catch (e: Exception) {
            return CloudResult.Failed(CloudError.SERVER, "Unreadable reply")
        }
        return CloudResult.Ok(element)
    }

    private fun functionError(element: JsonElement): CloudResult.Failed? {
        val code = ((element as? JsonObject)?.get("error") as? JsonPrimitive)?.contentOrNull ?: return null
        val error = when (code) {
            "wrong_code" -> CloudError.WRONG_CODE
            "too_many_attempts" -> CloudError.TOO_MANY_ATTEMPTS
            "conflict" -> CloudError.CONFLICT
            "not_found", "unknown", "unclaimed" -> CloudError.NOT_FOUND
            "invalid_content", "bad_secret" -> CloudError.INVALID_CONTENT
            "not_signed_in" -> CloudError.SIGNED_OUT
            else -> CloudError.SERVER
        }
        return CloudResult.Failed(error, code)
    }
}
