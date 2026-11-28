package com.guestexperience.shared.cloud

import com.guestexperience.shared.model.PropertyContent
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

/** Where the phone keeps the signed-in session. The Android app encrypts the tokens. */
interface SessionStore {
    suspend fun load(): AuthSession?
    suspend fun save(session: AuthSession?)
}

/**
 * The Host app side of cloud sync: email-code sign-in, then the TVs that belong to this host.
 * Access tokens are refreshed automatically; if that fails the session is cleared and calls return
 * [CloudError.SIGNED_OUT].
 */
class HostCloudClient(
    private val api: SupabaseApi,
    private val sessions: SessionStore,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private val refreshLock = Mutex()

    val isConfigured: Boolean get() = api.config.isConfigured

    // --- Sign-in -----------------------------------------------------------------------------

    /** Emails a one-time code. Creates the account on first use. */
    suspend fun requestCode(email: String): CloudResult<Unit> =
        api.auth("otp", buildJsonObject {
            put("email", email.trim())
            put("create_user", true)
        }) { code, body ->
            if (code == 400 || code == 422) CloudResult.Failed(CloudError.INVALID_CONTENT, body.take(200)) else authError(code, body)
        }.map { }

    suspend fun verifyCode(email: String, code: String): CloudResult<AuthSession> {
        val result = api.auth("verify", buildJsonObject {
            put("type", "email")
            put("email", email.trim())
            put("token", code.trim())
        }) { status, body ->
            if (status in 400..403) CloudResult.Failed(CloudError.WRONG_CODE, body.take(200)) else authError(status, body)
        }
        return when (result) {
            is CloudResult.Failed -> result
            is CloudResult.Ok -> parseSession(result.value)?.let { session ->
                sessions.save(session)
                CloudResult.Ok(session)
            } ?: CloudResult.Failed(CloudError.SERVER, "No session in reply")
        }
    }

    suspend fun currentSession(): AuthSession? = sessions.load()

    suspend fun signOut() {
        val session = sessions.load()
        sessions.save(null)
        if (session != null) {
            // Best effort: revokes the refresh token on the server too.
            api.auth("logout", JsonObject(emptyMap()), session.accessToken) { code, _ -> CloudResult.Failed(CloudError.SERVER, "HTTP $code") }
        }
    }

    // --- TVs ---------------------------------------------------------------------------------

    suspend fun listTvs(): CloudResult<List<CloudTv>> =
        authed("host_list_tvs", JsonObject(emptyMap())).map {
            api.json.decodeFromJsonElement(ListSerializer(CloudTv.serializer()), it)
        }

    suspend fun claimTv(code: String, name: String): CloudResult<CloudTv> =
        authed("host_claim_tv", buildJsonObject {
            put("p_code", code.trim())
            put("p_name", name.trim())
        }).map(::toTv)

    /**
     * Saves content for one TV. With [baseVersion] (the version the phone last loaded) the save is
     * refused with [CloudError.CONFLICT] if the content was changed elsewhere in the meantime.
     */
    suspend fun saveContent(tvId: String, content: PropertyContent, baseVersion: Long?): CloudResult<CloudTv> =
        authed("host_save_content", buildJsonObject {
            put("p_tv_id", tvId)
            put("p_content", content.toJsonObject())
            put("p_base_version", baseVersion)
        }).map(::toTv)

    suspend fun renameTv(tvId: String, name: String): CloudResult<CloudTv> =
        authed("host_rename_tv", buildJsonObject {
            put("p_tv_id", tvId)
            put("p_name", name.trim())
        }).map(::toTv)

    suspend fun removeTv(tvId: String): CloudResult<Unit> =
        authed("host_remove_tv", buildJsonObject { put("p_tv_id", tvId) }).map { }

    /** Deletes the account and releases all its TVs. Signs out locally on success. */
    suspend fun deleteAccount(): CloudResult<Unit> {
        val result = authed("delete_my_account", JsonObject(emptyMap()))
        if (result is CloudResult.Ok) sessions.save(null)
        return result.map { }
    }

    // --- Plumbing ----------------------------------------------------------------------------

    private fun toTv(element: JsonElement): CloudTv = api.json.decodeFromJsonElement(CloudTv.serializer(), element)

    private suspend fun authed(function: String, args: JsonObject): CloudResult<JsonElement> {
        val session = validSession() ?: return CloudResult.Failed(CloudError.SIGNED_OUT)
        val first = api.rpc(function, args, session.accessToken)
        if (first !is CloudResult.Failed || first.error != CloudError.SIGNED_OUT) return first
        // The token may have been revoked or expired early: refresh once and retry.
        val refreshed = refresh(session) ?: return first
        return api.rpc(function, args, refreshed.accessToken)
    }

    /** The stored session, refreshed if it expires within a minute. Null when signed out. */
    private suspend fun validSession(): AuthSession? {
        val session = sessions.load() ?: return null
        return if (session.expiresAt - clock() > 60_000) session else refresh(session)
    }

    private suspend fun refresh(stale: AuthSession): AuthSession? = refreshLock.withLock {
        // Another call may already have refreshed while this one waited for the lock.
        val current = sessions.load() ?: return null
        if (current.accessToken != stale.accessToken && current.expiresAt - clock() > 60_000) return current

        val result = api.auth("token?grant_type=refresh_token", buildJsonObject {
            put("refresh_token", current.refreshToken)
        }) { code, body -> authError(code, body) }
        when (result) {
            is CloudResult.Ok -> parseSession(result.value, fallbackEmail = current.email)?.also { sessions.save(it) }
            is CloudResult.Failed -> {
                // Offline: keep the session and try later. Rejected: the session is over.
                if (result.error != CloudError.OFFLINE && result.error != CloudError.SERVER) sessions.save(null)
                null
            }
        }
    }

    private fun parseSession(element: JsonElement, fallbackEmail: String = ""): AuthSession? {
        val obj = element as? JsonObject ?: return null
        fun str(o: JsonObject?, key: String) = o?.get(key)?.let { runCatching { it.jsonPrimitive.contentOrNull }.getOrNull() }
        val access = str(obj, "access_token") ?: return null
        val refresh = str(obj, "refresh_token") ?: return null
        val user = obj["user"] as? JsonObject
        val userId = str(user, "id") ?: return null
        val expiresAtSec = obj["expires_at"]?.let { runCatching { it.jsonPrimitive.longOrNull }.getOrNull() }
        val expiresIn = obj["expires_in"]?.let { runCatching { it.jsonPrimitive.longOrNull }.getOrNull() } ?: 3600L
        val expiresAt = expiresAtSec?.times(1000) ?: (clock() + expiresIn * 1000)
        return AuthSession(access, refresh, expiresAt, userId, str(user, "email") ?: fallbackEmail)
    }

    private fun authError(code: Int, body: String): CloudResult.Failed = when (code) {
        429 -> CloudResult.Failed(CloudError.RATE_LIMITED, body.take(200))
        400, 401, 403 -> CloudResult.Failed(CloudError.SIGNED_OUT, body.take(200))
        in 500..599 -> CloudResult.Failed(CloudError.SERVER, body.take(200))
        else -> CloudResult.Failed(CloudError.SERVER, "HTTP $code ${body.take(200)}")
    }
}
