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

    private val mutableChanges = kotlinx.coroutines.flow.MutableStateFlow(0)

    /** Bumped on every change of the sources ([save], [remove]): pages that list them read them again. */
    val changes: kotlinx.coroutines.flow.StateFlow<Int> get() = mutableChanges
    private val lock = Mutex()

    @kotlin.concurrent.Volatile
    private var backends: Map<ServerId, IptvBackend> = emptyMap()
    private var loaded = false

    override fun client(serverId: ServerId): MediaBackend? = backends[serverId]

    /** The sources' backends, reading the configuration the first time (and after [reload]). */
    suspend fun backends(): List<IptvBackend> = lock.withLock {
        if (!loaded) {
            val configs = store.load().filter { it.complete }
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

    /** The configured sources, incomplete ones included (Settings → IPTV). */
    suspend fun sources(): List<IptvSourceConfig> = store.load()

    /** Stores [sources] (passwords to the secret store) and loads them afresh. */
    suspend fun save(sources: List<IptvSourceConfig>) {
        store.save(sources)
        reload()
        mutableChanges.value++
    }

    /** Removes the source [id], its password and its cached playlist and guide. */
    suspend fun remove(id: String) {
        store.save(store.load().filter { it.id != id })
        store.forgetPassword(id)
        dropCache(id)
        reload()
        mutableChanges.value++
    }

    /** The groups of source [id]'s playlist, in its order, fetched when not cached; throws when it can't be read. */
    suspend fun groups(id: String): List<String> {
        val backend = backends().firstOrNull { it.config.id == id } ?: error("not loaded")
        return backend.lineup().groups
    }

    /** Fetches source [id] again (its cache dropped): the number of channels it now shows; throws when it can't load. */
    suspend fun refresh(id: String): Int {
        dropCache(id)
        reload()
        val backend = backends().firstOrNull { it.config.id == id } ?: error("not loaded")
        return backend.liveTv.fetchChannels().size
    }

    private fun dropCache(id: String) {
        val dir = Path(store.directory, "cache-$id")
        runCatching {
            if (kotlinx.io.files.SystemFileSystem.exists(dir)) {
                kotlinx.io.files.SystemFileSystem.list(dir).forEach { kotlinx.io.files.SystemFileSystem.delete(it, mustExist = false) }
                kotlinx.io.files.SystemFileSystem.delete(dir, mustExist = false)
            }
        }
    }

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
