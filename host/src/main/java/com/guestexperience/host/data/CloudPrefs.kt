package com.guestexperience.host.data

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import com.guestexperience.shared.cloud.AuthSession
import com.guestexperience.shared.cloud.SessionStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.serialization.json.Json

/**
 * Cloud settings on the phone: the signed-in session (encrypted with the Keystore key, like the
 * pairing key) and whether the host chose same-Wi-Fi mode instead of the cloud.
 */
class CloudPrefs(
    private val store: DataStore<Preferences>,
    private val cipher: SecretCipher,
) : SessionStore {
    private val sessionKey = stringPreferencesKey("cloud_session_enc")
    private val useLocalKey = booleanPreferencesKey("use_local_mode")
    private val json = Json { ignoreUnknownKeys = true }

    val useLocal: Flow<Boolean> = store.data.map { it[useLocalKey] == true }.distinctUntilChanged()

    suspend fun setUseLocal(value: Boolean) {
        store.edit { it[useLocalKey] = value }
    }

    override suspend fun load(): AuthSession? =
        store.data.first()[sessionKey]
            ?.let(cipher::decrypt)
            ?.let { runCatching { json.decodeFromString(AuthSession.serializer(), it) }.getOrNull() }

    override suspend fun save(session: AuthSession?) {
        store.edit { prefs ->
            if (session == null) prefs.remove(sessionKey)
            else prefs[sessionKey] = cipher.encrypt(json.encodeToString(AuthSession.serializer(), session))
        }
    }
}
