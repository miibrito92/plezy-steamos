package com.edde746.plezy.iptv

import com.edde746.plezy.backend.MediaBackend
import com.edde746.plezy.data.livetv.LiveTvFavoriteRepository
import com.edde746.plezy.log.Log
import com.edde746.plezy.model.ServerId
import com.edde746.plezy.secrets.SecretStore
import com.edde746.plezy.servers.ExtraLiveTvSources
import com.edde746.plezy.servers.LiveTvServerEntry
import io.ktor.client.HttpClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.io.files.Path

/**
 * steamos fork: the configured IPTV sources ([IptvSourceStore]) as Live TV sources beside the servers: one Live TV entry
 * per shown playlist group, each source's backend resolving its `iptv-{id}` server id.
 */
class IptvRegistry(
    filesDirectory: String,
    secrets: SecretStore,
    private val http: HttpClient,
    private val favorites: LiveTvFavoriteRepository,
) : ExtraLiveTvSources {
    val store = IptvSourceStore(filesDirectory, secrets)
    private val lock = Mutex()

    @kotlin.concurrent.Volatile
    private var backends: Map<ServerId, IptvBackend> = emptyMap()
    private var loaded = false

    override fun client(serverId: ServerId): MediaBackend? = backends[serverId]

    /** The sources' backends, reading the configuration the first time (and after [reload]). */
    suspend fun backends(): List<IptvBackend> = lock.withLock {
        if (!loaded) {
            val configs = store.load()
            backends = configs.associate { config ->
                val backend = IptvBackend(config, http, Path(store.directory, "cache-${config.id}"), favorites)
                backend.serverId to backend
            }
            loaded = true
            if (configs.isNotEmpty()) Log.i(TAG) { "IPTV sources: ${configs.joinToString { it.id }}" }
        }
        backends.values.toList()
    }

    /** Reads the configuration again at the next use. */
    suspend fun reload() = lock.withLock { loaded = false }

    override suspend fun entries(): List<LiveTvServerEntry> = backends().flatMap { backend ->
        try {
            backend.shownGroups().map { group -> LiveTvServerEntry(serverId = backend.serverId, dvrKey = group, lineup = group) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, e) { "IPTV ${backend.config.id} has no channels: ${redactIptvUrl(e.message.orEmpty())}" }
            emptyList()
        }
    }

    private companion object {
        const val TAG = "Iptv"
    }
}
