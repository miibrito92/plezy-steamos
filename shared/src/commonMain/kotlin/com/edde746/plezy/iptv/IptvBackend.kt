package com.edde746.plezy.iptv

import com.edde746.plezy.backend.HealthStatus
import com.edde746.plezy.backend.MediaBackend
import com.edde746.plezy.backend.TranscodeQualityPreset
import com.edde746.plezy.data.livetv.FavoriteChannel
import com.edde746.plezy.data.livetv.LiveTvFavoriteRepository
import com.edde746.plezy.livetv.CaptureBuffer
import com.edde746.plezy.livetv.FavoriteChannelPersistenceMode
import com.edde746.plezy.livetv.LiveProgramInfo
import com.edde746.plezy.livetv.LiveTimelineState
import com.edde746.plezy.livetv.LiveTimelineUpdate
import com.edde746.plezy.livetv.LiveTvBackgroundPolicy
import com.edde746.plezy.livetv.LiveTvChannel
import com.edde746.plezy.livetv.LiveTvDvrSupport
import com.edde746.plezy.livetv.LiveTvPlaybackSession
import com.edde746.plezy.livetv.LiveTvProgram
import com.edde746.plezy.livetv.LiveTvSupport
import com.edde746.plezy.livetv.LiveTvWhatsOn
import com.edde746.plezy.log.Log
import com.edde746.plezy.model.BackendKind
import com.edde746.plezy.model.MediaSubtitleTrack
import com.edde746.plezy.model.ServerCapabilities
import com.edde746.plezy.model.ServerId
import io.ktor.client.HttpClient
import io.ktor.client.plugins.HttpTimeoutConfig
import io.ktor.client.plugins.timeout
import io.ktor.client.request.prepareGet
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.isSuccess
import io.ktor.utils.io.readAvailable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.io.Source
import kotlinx.io.buffered
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem
import kotlinx.io.readString
import kotlinx.serialization.json.Json
import kotlin.time.Clock
import kotlin.time.Instant

/*
 * steamos fork: an IPTV source (an M3U playlist with an XMLTV guide, or an Xtream Codes account) as a server that only
 * has Live TV. It is never registered with the server manager, so libraries, search and home never see it; the Live TV
 * screens find it through IptvRegistry, one Live TV entry per playlist group. Every other server member is unsupported
 * ([unsupportedMediaBackend]).
 */

/** One channel: a playlist entry, or the quality variants of one merged, best first. */
data class IptvChannel(
    val key: String,
    val name: String,
    val group: String,
    val number: String?,
    val logo: String?,
    val tvgId: String?,
    val urls: List<String>,
    /** Each stream's quality ("FHD", "HD", "SD"), as [urls]: what the player's versions sheet lists. */
    val labels: List<String> = urls.map { "" },
)

/** A loaded playlist: channels in order and the groups they fall in. */
class IptvLineup(val channels: List<IptvChannel>, val groups: List<String>, val guideUrl: String?) {
    val byKey: Map<String, IptvChannel> = channels.associateBy { it.key }
}

/** The ungrouped entries' group. */
private const val UNGROUPED = "Canais"

class IptvBackend internal constructor(
    val config: IptvSourceConfig,
    private val http: HttpClient,
    private val cacheDirectory: Path,
    private val favorites: LiveTvFavoriteRepository,
    private val clock: Clock = Clock.System,
) : MediaBackend by unsupportedMediaBackend("IPTV ${config.id}") {
    override val serverId: ServerId = ServerId("iptv-${config.id}")
    override val serverName: String get() = config.name

    /** Plex's shape where code asks: an IPTV channel is never an episode or a Plex item, so no Plex path runs for it. */
    override val backend: BackendKind get() = BackendKind.PLEX
    override val capabilities: ServerCapabilities = ServerCapabilities(liveTv = true, videoTranscoding = false)
    override val authenticationSessionId: Any = Any()
    override var isOfflineMode: Boolean = false
    override val streamHeaders: Map<String, String> = emptyMap()
    override val marksWatchedOnPlaybackStopped: Boolean get() = false

    override fun close() = Unit

    override suspend fun checkHealth(): HealthStatus = HealthStatus.ONLINE

    override suspend fun getMachineIdentifier(): String = serverId.value

    /** Logos are absolute addresses: drawn as they are. */
    override fun thumbnailUrl(path: String?, width: Int?, height: Int?, cover: Boolean): String = path.orEmpty()

    override fun externalImageUrl(url: String, width: Int?, height: Int?, cover: Boolean): String = url

    override val liveTv: LiveTvSupport = IptvLiveTv()

    // Loading.

    private val lineupLock = Mutex()
    private var lineup: IptvLineup? = null
    private var lineupLoadedAt: Long = 0

    private val guideLock = Mutex()
    private var guide: Map<String, List<IptvProgramme>> = emptyMap()
    private var guideWindow: LongRange = LongRange.EMPTY
    private var guideLoadedAt: Long = 0

    private fun now(): Long = clock.now().epochSeconds

    /** The playlist: memory, else the cached file while fresh, else the network (the cache when that fails). */
    suspend fun lineup(): IptvLineup = lineupLock.withLock {
        lineup?.takeIf { now() - lineupLoadedAt < PLAYLIST_MAX_AGE }?.let { return it }
        val loaded = withContext(Dispatchers.IO) { loadLineup() }
        lineup = loaded
        lineupLoadedAt = now()
        loaded
    }

    /** The groups to show: the configured ones present in the playlist, in their order, else all. */
    suspend fun shownGroups(): List<String> {
        val all = lineup().groups
        val pick = config.groups ?: return all
        val present = all.associateBy { it.lowercase() }
        return pick.mapNotNull { present[it.lowercase()] }
    }

    private suspend fun loadLineup(): IptvLineup {
        val playlist = when (config.type) {
            IptvSourceType.M3U -> parseM3u(fetchText(config.playlist, "playlist.m3u", PLAYLIST_MAX_AGE))
            IptvSourceType.XTREAM -> {
                val user = config.username.orEmpty()
                val pass = config.password.orEmpty()
                val categories = fetchText(xtreamApiUrl(config.playlist, user, pass, "get_live_categories"), "categories.json", PLAYLIST_MAX_AGE)
                val streams = fetchText(xtreamApiUrl(config.playlist, user, pass, "get_live_streams"), "streams.json", PLAYLIST_MAX_AGE)
                xtreamPlaylist(Json.parseToJsonElement(categories), Json.parseToJsonElement(streams), config.playlist, user, pass)
            }
        }
        val guideUrl = config.guide ?: playlist.guideUrl
        return buildLineup(playlist.entries, guideUrl)
    }

    internal fun buildLineup(entries: List<IptvEntry>, guideUrl: String?): IptvLineup {
        val groups = LinkedHashSet<String>()
        // Group → base name → variants (rank, entry), in playlist order.
        val merged = LinkedHashMap<Pair<String, String>, MutableList<Pair<Int, IptvEntry>>>()
        for (entry in entries) {
            if (isSectionHeader(entry)) continue
            val group = entry.group ?: UNGROUPED
            groups += group
            val (base, rank) = if (config.mergeQualities) splitQuality(entry.name) else entry.name.trim() to 1
            val id = if (config.mergeQualities) base.lowercase() else "${base.lowercase()}\u0000${entry.url}"
            merged.getOrPut(group to id) { mutableListOf() } += rank to entry
        }
        val usedKeys = HashSet<String>()
        val channels = merged.map { (groupAndId, variants) ->
            val group = groupAndId.first
            val best = variants.sortedByDescending { it.first }
            val first = best.first().second
            val name = if (config.mergeQualities) splitQuality(first.name).first else first.name.trim()
            var key = "${slug(group)}_${slug(name)}"
            if (!usedKeys.add(key)) {
                var n = 2
                while (!usedKeys.add("${key}_$n")) n++
                key = "${key}_$n"
            }
            val streams = best.distinctBy { it.second.url }
            IptvChannel(
                key = key,
                name = name,
                group = group,
                number = variants.firstNotNullOfOrNull { it.second.number },
                logo = best.firstNotNullOfOrNull { it.second.logo },
                tvgId = best.firstNotNullOfOrNull { it.second.tvgId },
                urls = streams.map { it.second.url },
                labels = streams.map { variantLabel(it) },
            )
        }
        return IptvLineup(channels, groups.toList(), guideUrl)
    }

    /** Programmes per guide channel id for [from]..[to], loading the guide when the window or its age asks for it. */
    private suspend fun programmes(from: Long, to: Long): Map<String, List<IptvProgramme>> = guideLock.withLock {
        val fresh = now() - guideLoadedAt < GUIDE_MAX_AGE
        if (fresh && from >= guideWindow.first && to <= guideWindow.last) return guide
        val lineup = lineup()
        val url = lineup.guideUrl ?: return emptyMap()
        val ids = lineup.channels.mapNotNullTo(HashSet()) { it.tvgId }
        if (ids.isEmpty()) return emptyMap()
        val windowFrom = minOf(from, now() - GUIDE_PAST)
        val windowTo = maxOf(to, now() + GUIDE_AHEAD)
        val out = HashMap<String, MutableList<IptvProgramme>>()
        try {
            withContext(Dispatchers.IO) {
                val file = fetchFile(url, "guide.xml", GUIDE_MAX_AGE)
                val reader = XmltvReader(ids, windowFrom, windowTo) { out.getOrPut(it.channel) { mutableListOf() } += it }
                SystemFileSystem.source(file).buffered().use { source -> readUtf8Chunks(source, reader::feed) }
                reader.finish()
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, e) { "Guide of ${config.id} failed: ${redactIptvUrl(e.message.orEmpty())}" }
            return guide
        }
        out.values.forEach { list -> list.sortBy { it.start } }
        guide = out
        guideWindow = windowFrom..windowTo
        guideLoadedAt = now()
        Log.i(TAG) { "Guide of ${config.id}: ${out.values.sumOf { it.size }} programmes for ${out.size} channels" }
        guide
    }

    // Files and the network.

    private suspend fun fetchText(location: String, cacheName: String, maxAge: Long): String =
        SystemFileSystem.source(fetchFile(location, cacheName, maxAge)).buffered().use { it.readString() }

    /**
     * [location] as a local file: a path as it is; a URL through the cache file [cacheName], downloaded again when older
     * than [maxAge] seconds (the stale copy kept when that fails).
     */
    private suspend fun fetchFile(location: String, cacheName: String, maxAge: Long): Path {
        if (!location.startsWith("http://") && !location.startsWith("https://")) return Path(location.removePrefix("file://"))
        SystemFileSystem.createDirectories(cacheDirectory)
        val cached = Path(cacheDirectory, cacheName)
        val stamp = Path(cacheDirectory, "$cacheName.time")
        val fetchedAt = runCatching { SystemFileSystem.source(stamp).buffered().use { it.readString().trim().toLong() } }.getOrNull()
        val exists = SystemFileSystem.exists(cached)
        if (exists && fetchedAt != null && now() - fetchedAt < maxAge) return cached
        val partial = Path(cacheDirectory, "$cacheName.part")
        try {
            http.prepareGet(location) {
                timeout {
                    requestTimeoutMillis = HttpTimeoutConfig.INFINITE_TIMEOUT_MS
                    socketTimeoutMillis = 60_000
                }
            }.execute { response ->
                if (!response.status.isSuccess()) error("HTTP ${response.status.value} for ${redactIptvUrl(location)}")
                val channel = response.bodyAsChannel()
                SystemFileSystem.sink(partial).buffered().use { sink ->
                    val chunk = ByteArray(64 * 1024)
                    while (true) {
                        val read = channel.readAvailable(chunk, 0, chunk.size)
                        if (read < 0) break
                        if (read > 0) sink.write(chunk, 0, read)
                    }
                }
            }
            SystemFileSystem.atomicMove(partial, cached)
            SystemFileSystem.sink(stamp).buffered().use { it.write(now().toString().encodeToByteArray()) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            runCatching { SystemFileSystem.delete(partial, mustExist = false) }
            if (!exists) throw IllegalStateException("IPTV ${config.id}: ${redactIptvUrl(e.message ?: e.toString())}")
            Log.w(TAG) { "IPTV ${config.id}: ${cacheName} refresh failed, using the cached copy: ${redactIptvUrl(e.message.orEmpty())}" }
        }
        return cached
    }

    // Live TV.

    private inner class IptvLiveTv : LiveTvSupport {
        override val dvr: LiveTvDvrSupport? get() = null
        override val whatsOn: LiveTvWhatsOn? get() = null

        override suspend fun isAvailable(): Boolean = true

        override suspend fun fetchChannels(lineup: String?): List<LiveTvChannel> {
            val all = lineup()
            val groups = if (lineup != null) listOf(lineup) else shownGroups()
            return groups.flatMap { group -> all.channels.filter { it.group == group } }.map { it.toLiveTvChannel() }
        }

        override suspend fun fetchSchedule(from: Instant?, to: Instant?): List<LiveTvProgram> {
            val start = from?.epochSeconds ?: (now() - 3600)
            val end = to?.epochSeconds ?: (now() + 24 * 3600)
            val byGuideId = programmes(start, end)
            if (byGuideId.isEmpty()) return emptyList()
            val shown = shownGroups().toSet()
            val out = ArrayList<LiveTvProgram>()
            for (channel in lineup().channels) {
                if (channel.group !in shown) continue
                val list = byGuideId[channel.tvgId ?: continue] ?: continue
                for (p in list) {
                    if (p.stop <= start || p.start >= end) continue
                    out += LiveTvProgram(
                        key = "${channel.key}@${p.start}",
                        title = p.title,
                        summary = listOfNotNull(p.subtitle, p.description).joinToString("\n").ifEmpty { null },
                        beginsAt = p.start,
                        endsAt = p.stop,
                        thumb = p.icon,
                        channelIdentifier = channel.key,
                        channelCallSign = channel.name,
                        serverId = serverId.value,
                        serverName = config.name,
                    )
                }
            }
            return out
        }

        override suspend fun startPlayback(channelKey: String, dvrKey: String?, quality: TranscodeQualityPreset): LiveTvPlaybackSession? {
            val channel = lineup().byKey[channelKey] ?: return null
            if (channel.urls.isEmpty()) return null
            Log.i(TAG) { "Tuning ${channel.name} (${channel.urls.size} stream(s)): ${redactIptvUrl(channel.urls.first())}" }
            // The stream picked for this channel last time, else the best.
            val preferred = preferredVariant(channel.key)?.let { label -> channel.labels.indexOf(label) }?.takeIf { it >= 0 } ?: 0
            return IptvPlaybackSession(channel, preferred, preferred)
        }

        override suspend fun buildFavoriteChannelSource(lineup: String?): String = "iptv://${config.id}/${slug(lineup ?: "all")}"

        override val favoriteStoreKey: String get() = "iptv:${config.id}"

        override val favoritePersistenceMode: FavoriteChannelPersistenceMode get() = FavoriteChannelPersistenceMode.SERVER_SLICE

        override suspend fun fetchFavoriteChannels(migrate: Boolean, checkCurrent: (() -> Unit)?): List<FavoriteChannel> =
            favorites.favorites(favoriteStoreKey)

        override suspend fun setFavoriteChannels(channels: List<FavoriteChannel>, checkCurrent: (() -> Unit)?) {
            checkCurrent?.invoke()
            favorites.replace(favoriteStoreKey, channels)
        }
    }

    private fun IptvChannel.toLiveTvChannel() = LiveTvChannel(
        key = key,
        identifier = key,
        title = name,
        // A local logo (tvprep's) is drawn from its file.
        thumb = logo?.let { if (it.startsWith("/")) "file://$it" else it },
        number = number,
        lineup = group,
        serverId = serverId.value,
        serverName = config.name,
        liveDvrKey = group,
        liveTvSourceTitle = group,
        favoriteSource = "iptv://${config.id}/${slug(group)}",
        favoriteStoreKey = "iptv:${config.id}",
    )

    /**
     * A tuned channel: its [index]th stream. A failure moves on to the next of its streams, round from [first] (the one
     * the tune started on) until every one was tried; [withVariant] picks one, kept as the channel's choice.
     */
    private inner class IptvPlaybackSession(
        private val channel: IptvChannel,
        private val index: Int,
        private val first: Int = index,
    ) : LiveTvPlaybackSession {
        override val program: LiveProgramInfo get() = LiveProgramInfo.NONE

        // One connection is all some providers allow: nothing is kept tuned in the background.
        override val backgroundPolicy: LiveTvBackgroundPolicy get() = LiveTvBackgroundPolicy.STOP_AND_EXIT
        override val captureBuffer: CaptureBuffer? get() = null
        override val subtitleTracks: List<MediaSubtitleTrack> get() = emptyList()
        override val canTimeShift: Boolean get() = false

        override val variants: List<String> get() = if (channel.urls.size < 2) emptyList() else channel.labels.mapIndexed { i, label -> label.ifEmpty { "${i + 1}" } }
        override val variantIndex: Int get() = index

        override suspend fun streamUrlAt(offsetSeconds: Long?, subtitleTrack: MediaSubtitleTrack?): String? =
            if (offsetSeconds != null || subtitleTrack != null) null else channel.urls[index]

        override suspend fun reportTimeline(state: LiveTimelineState, positionMs: Long, durationMs: Long): LiveTimelineUpdate? = null

        override suspend fun discard() = Unit

        override suspend fun recover(directStream: Boolean, directStreamAudio: Boolean): LiveTvPlaybackSession {
            val next = (index + 1) % channel.urls.size
            if (next == first) return this
            Log.i(TAG) { "${channel.name}: stream ${index + 1} failed, trying ${next + 1} of ${channel.urls.size}" }
            return IptvPlaybackSession(channel, next, first)
        }

        override suspend fun withVariant(index: Int): LiveTvPlaybackSession? {
            if (index !in channel.urls.indices) return null
            setPreferredVariant(channel.key, channel.labels[index].takeIf { it.isNotEmpty() && channel.labels.count { l -> l == it } == 1 })
            Log.i(TAG) { "${channel.name}: stream ${index + 1} of ${channel.urls.size} (${channel.labels[index]}) picked" }
            return IptvPlaybackSession(channel, index)
        }
    }

    // The stream picked per channel, by its quality label: iptv/variants-{id}.json.

    private val variantsFile: Path get() = Path(cacheDirectory.parent ?: cacheDirectory, "variants-${config.id}.json")
    private var variantChoices: MutableMap<String, String>? = null

    private fun choices(): MutableMap<String, String> = variantChoices ?: runCatching {
        val text = SystemFileSystem.source(variantsFile).buffered().use { it.readString() }
        (Json.parseToJsonElement(text) as kotlinx.serialization.json.JsonObject)
            .mapValues { (it.value as kotlinx.serialization.json.JsonPrimitive).content }.toMutableMap()
    }.getOrElse { mutableMapOf() }.also { variantChoices = it }

    internal fun preferredVariant(channelKey: String): String? = choices()[channelKey]

    /** Keeps [label] as [channelKey]'s stream ([label] null: the best again). */
    internal fun setPreferredVariant(channelKey: String, label: String?) {
        val map = choices()
        if (label == null) map.remove(channelKey) else map[channelKey] = label
        runCatching {
            variantsFile.parent?.let { SystemFileSystem.createDirectories(it) }
            val json = kotlinx.serialization.json.JsonObject(map.mapValues { kotlinx.serialization.json.JsonPrimitive(it.value) })
            SystemFileSystem.sink(variantsFile).buffered().use { it.write(json.toString().encodeToByteArray()) }
        }.onFailure { Log.w(TAG, it) { "Couldn't keep the stream picked for $channelKey" } }
    }

    /** A stream's quality as the versions sheet names it: its name's marker, else "SD" beside marked ones. */
    private fun variantLabel(variant: Pair<Int, IptvEntry>): String = qualityOf(variant.second.name).label.ifEmpty { "SD" }

    companion object {
        private const val TAG = "Iptv"
        const val PLAYLIST_MAX_AGE = 6 * 3600L
        const val GUIDE_MAX_AGE = 12 * 3600L
        const val GUIDE_PAST = 3 * 3600L
        const val GUIDE_AHEAD = 36 * 3600L

        /** Lowercase letters and digits, the rest folded into `-`: a stable piece of a channel key. */
        fun slug(s: String): String {
            val out = StringBuilder()
            for (c in s.lowercase()) {
                if (c in 'a'..'z' || c in '0'..'9') {
                    out.append(c)
                } else if (out.isNotEmpty() && out.last() != '-') {
                    out.append('-')
                }
            }
            return out.toString().trim('-').ifEmpty { "x" }
        }
    }
}

private const val UTF8_CHUNK = 256 * 1024L

/** Reads [source] as UTF-8 text in chunks, never splitting a character. */
internal fun readUtf8Chunks(source: Source, onChunk: (String) -> Unit) {
    var carry = ByteArray(0)
    while (!source.exhausted()) {
        val chunk = ByteArray(UTF8_CHUNK.toInt())
        val read = source.readAtMostTo(chunk, 0, chunk.size)
        if (read <= 0) continue
        val bytes = carry + chunk.copyOf(read)
        // Keep an incomplete trailing sequence for the next chunk.
        var cut = bytes.size
        var i = bytes.size - 1
        var back = 0
        while (i >= 0 && back < 4 && (bytes[i].toInt() and 0xC0) == 0x80) {
            i--
            back++
        }
        if (i >= 0) {
            val lead = bytes[i].toInt() and 0xFF
            val need = when {
                lead >= 0xF0 -> 4
                lead >= 0xE0 -> 3
                lead >= 0xC0 -> 2
                else -> 1
            }
            if (need > back + 1) cut = i
        }
        carry = bytes.copyOfRange(cut, bytes.size)
        if (cut > 0) onChunk(bytes.decodeToString(0, cut))
    }
    if (carry.isNotEmpty()) onChunk(carry.decodeToString())
}
