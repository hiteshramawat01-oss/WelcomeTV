package com.guestexperience.shared.cloud

import com.guestexperience.shared.model.ContentJson
import com.guestexperience.shared.model.PropertyContent
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject

/** Reply of `tv_register`. */
@Serializable
data class TvRegistration(
    val tvId: String,
    val claimCode: String,
    val claimExpiresAt: String? = null,
)

/** Reply of `tv_sync`. See [TvSyncReply.status]. */
@Serializable
data class TvSyncReply(
    /** "unknown", "unclaimed" or "claimed". */
    val status: String,
    val claimCode: String? = null,
    val claimExpiresAt: String? = null,
    val name: String = "",
    val version: Long = 0,
    /** Claimed, but the cloud has no content yet: the TV should upload what it shows. */
    val needsSeed: Boolean = false,
    /** Present only when newer than the version the TV already has. */
    val content: JsonObject? = null,
) {
    val isUnknown: Boolean get() = status == "unknown"
    val isClaimed: Boolean get() = status == "claimed"

    fun decodedContent(): PropertyContent? = content?.let { runCatching { ContentJson.decode(it.toString()) }.getOrNull() }
}

/** A TV as the Host app sees it. */
@Serializable
data class CloudTv(
    val id: String,
    val name: String = "",
    val content: JsonObject? = null,
    val version: Long = 0,
    val updatedAt: String? = null,
    val lastSeenAt: String? = null,
    val appVersion: String? = null,
) {
    fun decodedContent(): PropertyContent? = content?.let { runCatching { ContentJson.decode(it.toString()) }.getOrNull() }
}

/** A signed-in host. Stored on the phone (tokens encrypted); refreshed before it expires. */
@Serializable
data class AuthSession(
    val accessToken: String,
    val refreshToken: String,
    /** Epoch millis when [accessToken] stops working. */
    val expiresAt: Long,
    val userId: String,
    val email: String = "",
)
