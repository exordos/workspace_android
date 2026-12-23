package com.exordos.workspace.data

import com.exordos.workspace.data.push.PushKeyStore
import com.exordos.workspace.data.push.WorkspacePushNotifications
import android.content.Context
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import kotlinx.serialization.json.Json
import com.exordos.workspace.data.crypto.ChatKeyOwner
import com.exordos.workspace.data.crypto.EncryptedChatKeyStore

class SecureTokenStore(context: Context) {
    private val appContext = context.applicationContext
    private val prefs = EncryptedSharedPreferences.create(
        context,
        "secure_tokens",
        MasterKey.Builder(context)
            .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
            .build(),
        EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
        EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM,
    )
    fun get(serverId: String): TokenPair? = synchronized(tokenLock) {
        val access = prefs.getString(accessKey(serverId), null)
            ?: return@synchronized null
        val refresh = prefs.getString(refreshKey(serverId), null)
            ?: return@synchronized null
        TokenPair(access, refresh)
    }
    fun save(serverId: String, tokens: TokenPair) = synchronized(tokenLock) {
        val changed = get(serverId) != tokens
        prefs.edit()
            .apply { if (changed) remove(catalogKey(serverId)) }
            .putString(accessKey(serverId), tokens.accessToken)
            .putString(refreshKey(serverId), tokens.refreshToken)
            .apply()
    }

    fun saveIfRefreshTokenMatches(
        serverId: String,
        expectedRefreshToken: String,
        tokens: TokenPair,
    ): Boolean = synchronized(tokenLock) {
        if (prefs.getString(refreshKey(serverId), null) != expectedRefreshToken) {
            return@synchronized false
        }
        prefs.edit()
            .putString(accessKey(serverId), tokens.accessToken)
            .putString(refreshKey(serverId), tokens.refreshToken)
            .apply()
        true
    }

    /** Unlike the offline catalog flag this survives an explicit login and exists on older installs. */
    internal fun ownsDatabase(server: ServerConfig, userUuid: String): Boolean = synchronized(tokenLock) {
        val project = server.projectUuid ?: return@synchronized false
        val owner = ChatKeyOwner(server.baseUrl, project, userUuid)
        prefs.getString(ownerKey(server.id), null) == Json.encodeToString(owner)
    }

    /** Written only by a validated /me; survives expiry/restart without trusting replacement credentials. */
    internal fun rememberConfirmedOwner(server: ServerConfig, userUuid: String) = synchronized(tokenLock) {
        val project = server.projectUuid ?: return@synchronized
        val owner = ChatKeyOwner(server.baseUrl, project, userUuid)
        check(prefs.edit().putString(ownerKey(server.id), Json.encodeToString(owner)).commit())
    }

    // A previous /me alone does not mean Room contains a usable snapshot. A new
    // login invalidates this binding, while rotating the same session preserves it.
    internal fun confirmCatalog(server: ServerConfig, userUuid: String) = synchronized(tokenLock) {
        val project = server.projectUuid ?: return@synchronized
        val owner = ChatKeyOwner(server.baseUrl, project, userUuid)
        val encoded = Json.encodeToString(owner)
        if (prefs.getString(ownerKey(server.id), null) == encoded) {
            check(prefs.edit().putString(catalogKey(server.id), encoded).commit())
        }
    }

    internal fun catalogUser(server: ServerConfig): String? = synchronized(tokenLock) {
        if (server.needsToRelogin || get(server.id) == null) return@synchronized null
        val encoded = prefs.getString(catalogKey(server.id), null) ?: return@synchronized null
        if (prefs.getString(ownerKey(server.id), null) != encoded) return@synchronized null
        val owner = Json.decodeFromString<ChatKeyOwner>(encoded)
        owner.userUuid.takeIf { owner.serverUrl == server.baseUrl && owner.projectUuid == server.projectUuid }
    }

    internal fun discardCatalog(serverId: String) = synchronized(tokenLock) {
        prefs.edit().remove(catalogKey(serverId)).apply()
    }

    internal fun outbox(server: ServerConfig, userUuid: String): List<QueuedText> = synchronized(tokenLock) {
        if (catalogUser(server) != userUuid) return@synchronized emptyList()
        val encoded = prefs.getString(outboxKey(server.id), null) ?: return@synchronized emptyList()
        Json.decodeFromString<List<QueuedText>>(encoded).filter {
            it.serverUrl == server.baseUrl && it.project == server.projectUuid && it.author == userUuid
        }
    }

    internal fun updateOutbox(server: ServerConfig, entry: QueuedText, remove: Boolean): Boolean = synchronized(tokenLock) {
        if (server.baseUrl != entry.serverUrl || server.projectUuid != entry.project ||
            catalogUser(server) != entry.author) return@synchronized false
        val key = outboxKey(server.id)
        val items = prefs.getString(key, null)?.let { Json.decodeFromString<List<QueuedText>>(it) }.orEmpty()
        val next = when {
            remove -> items.filterNot { it.id == entry.id }
            items.any { it.id == entry.id } -> items.map { if (it.id == entry.id) entry else it }
            else -> items + entry
        }
        prefs.edit().putString(key, Json.encodeToString(next)).commit()
    }

    internal fun clearPushState(serverId: String) {
        PushKeyStore(appContext).remove(serverId)
        WorkspacePushNotifications(appContext).cancelServer(serverId)
    }

    fun clear(serverId: String) {
        clearPushState(serverId)
        val record = synchronized(tokenLock) { prefs.getString(ownerKey(serverId), null) }
        record?.let { check(EncryptedChatKeyStore(appContext).purgeOwner(Json.decodeFromString<ChatKeyOwner>(it))) }
        synchronized(tokenLock) {
            check(prefs.getString(ownerKey(serverId), null) == record)
            check(prefs.edit()
                .remove(accessKey(serverId))
                .remove(refreshKey(serverId))
                .remove(ownerKey(serverId))
                .remove(catalogKey(serverId))
                .remove(outboxKey(serverId))
                .commit())
        }
    }

    fun clearAll() = synchronized(tokenLock) {
        prefs.edit().clear().apply()
    }

    private fun accessKey(serverId: String) = "access_$serverId"
    private fun refreshKey(serverId: String) = "refresh_$serverId"
    private fun outboxKey(serverId: String) = "outbox_$serverId"
    private fun catalogKey(serverId: String) = "catalog_owner_$serverId"
    private fun ownerKey(serverId: String) = "confirmed_chat_owner_$serverId"

    private companion object {
        private val tokenLock = Any()
    }
}
