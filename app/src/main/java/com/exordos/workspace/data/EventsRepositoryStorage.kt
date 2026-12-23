package com.exordos.workspace.data

import android.content.Context
import com.exordos.workspace.data.uio.TopicUIO

import io.ktor.client.HttpClient
import com.exordos.workspace.UserViewModel
import com.exordos.workspace.data.remote.WorkspaceAPIClient
import org.webrtc.ApplicationContextProvider

class EventsRepositoryStore(
    private val tokenStore: SecureTokenStore,
    var client: WorkspaceAPIClient,
    val context: Context
) {
    private val repos = mutableMapOf<String, EventsRepository>()
    var onPushTopicUpdated: (String, String?, TopicUIO, Long, String) -> Unit = { _, _, _, _, _ -> }
    var onPushRefreshNeeded: () -> Unit = {}

    @Synchronized
    fun getOrCreate(config: ServerConfig): EventsRepository {
        repos[config.id]?.let { existing ->
            if (existing.matchesServerConfiguration(config)) return existing
            existing.close()
        }
        return EventsRepository(config.id, config.copy(), tokenStore, client, context).also { repo ->
            repo.onPushTopicUpdated = { topic, epoch, generation -> onPushTopicUpdated(config.id, repo.currentUser.value?.uuid, topic, epoch, generation) }
            repo.onPushRefreshNeeded = { onPushRefreshNeeded() }
            repos[config.id] = repo
        }
    }

    @Synchronized
    fun getOrCreateForId(serverId: String, configs: List<ServerConfig>): EventsRepository? {
        val config = configs.find { it.id == serverId } ?: return null
        return getOrCreate(config)
    }

    @Synchronized
    fun startAllRepos() {
        repos.keys.forEach {
            repos[it]?.loadServerSettings()
        }
    }

    @Synchronized
    internal fun networkRestored() {
        repos.values.forEach { it.networkRestored() }
    }

    @Synchronized
    fun syncWith(servers: List<ServerConfig>) {
        val ids = servers.map { it.id }.toSet()

        servers.forEach {
            getOrCreate(it)
        }

        repos.keys
            .filter { it !in ids }
            .forEach { id -> repos.remove(id)?.close() }
    }
    @Synchronized
    fun get(serverId: String): EventsRepository? = repos[serverId]

    @Synchronized
    fun clear() {
        repos.values.forEach { it.close() }
        repos.clear()
    }
}
