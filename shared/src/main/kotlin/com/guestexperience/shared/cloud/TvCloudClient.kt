package com.guestexperience.shared.cloud

import com.guestexperience.shared.model.ContentJson
import com.guestexperience.shared.model.PropertyContent
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.security.SecureRandom
import java.util.Base64

/** The TV side of cloud sync. The TV has no user account: it proves who it is with [secret]. */
class TvCloudClient(private val api: SupabaseApi) {

    val isConfigured: Boolean get() = api.config.isConfigured

    suspend fun register(secret: String, appVersion: String?): CloudResult<TvRegistration> =
        api.rpc("tv_register", buildJsonObject {
            put("p_secret", secret)
            put("p_app_version", appVersion)
        }).map { api.json.decodeFromJsonElement(TvRegistration.serializer(), it) }

    suspend fun sync(tvId: String, secret: String, haveVersion: Long, appVersion: String?): CloudResult<TvSyncReply> =
        api.rpc("tv_sync", buildJsonObject {
            put("p_tv_id", tvId)
            put("p_secret", secret)
            put("p_have_version", haveVersion)
            put("p_app_version", appVersion)
        }).map { api.json.decodeFromJsonElement(TvSyncReply.serializer(), it) }

    /**
     * Uploads content the TV changed itself (after a host claims it, or after an edit on the TV).
     * [baseVersion] is the cloud version the TV last had; [CloudError.CONFLICT] means the host saved
     * since, and the next [sync] brings the host's version. Returns the new version.
     */
    suspend fun push(tvId: String, secret: String, content: PropertyContent, baseVersion: Long): CloudResult<Long> =
        api.rpc("tv_push_content", buildJsonObject {
            put("p_tv_id", tvId)
            put("p_secret", secret)
            put("p_content", content.toJsonObject())
            put("p_base_version", baseVersion)
        }).map { it.jsonObject["version"]?.jsonPrimitive?.longOrNull ?: 0L }

    companion object {
        /** 32 random bytes, URL-safe Base64 (43 characters). */
        fun newSecret(): String = ByteArray(32).also(SecureRandom()::nextBytes)
            .let { Base64.getUrlEncoder().withoutPadding().encodeToString(it) }
    }
}

fun PropertyContent.toJsonObject(): JsonObject =
    ContentJson.json.encodeToJsonElement(PropertyContent.serializer(), this).jsonObject
