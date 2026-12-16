package com.edde746.plezy.iptv

import com.edde746.plezy.log.Log
import com.edde746.plezy.secrets.SecretStore
import kotlinx.io.buffered
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem
import kotlinx.io.readString
import kotlinx.io.writeString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/*
 * steamos fork: the IPTV sources the app knows, kept in `iptv/sources.json` in the app's files folder:
 *
 *   {"sources": [
 *     {"id": "tv", "name": "TV", "type": "m3u", "playlist": "/path/or/url.m3u", "guide": "/path/or/url.xml"},
 *     {"id": "x", "name": "My IPTV", "type": "xtream", "server": "http://host:port", "username": "u",
 *      "groups": ["PORTUGAL", "DESPORTO"]}
 *   ]}
 *
 * An Xtream password is the secret `iptv/{id}/password` (the app's secret store), or "password" in the file, which is
 * kept readable by this user alone. "groups" picks the provider's groups to show, in that order (all when absent).
 */

enum class IptvSourceType(val id: String) { M3U("m3u"), XTREAM("xtream") }

data class IptvSourceConfig(
    /** Letters, digits, `-` and `_`: the source's server id is `iptv-{id}`. */
    val id: String,
    val name: String,
    val type: IptvSourceType,
    /** M3U: the playlist's path or URL. Xtream: the server address (`http://host:port`). */
    val playlist: String,
    /** The guide's path or URL; the M3U's `url-tvg`, or the Xtream provider's `xmltv.php`, when absent. */
    val guide: String? = null,
    val username: String? = null,
    val password: String? = null,
    /** Merges `X FHD` / `X HD` / `X` into one channel, best first, the others tried in turn when a stream fails. */
    val mergeQualities: Boolean = true,
    /** The groups shown, in order; null: all, in the playlist's order. */
    val groups: List<String>? = null,
) {
    override fun toString(): String = "IptvSourceConfig(id=$id, name=$name, type=$type)"

    /** Everything it needs to load: an address, and for Xtream a login. */
    val complete: Boolean
        get() = playlist.isNotBlank() && (type == IptvSourceType.M3U || (!username.isNullOrBlank() && !password.isNullOrBlank()))

    fun toJson(): JsonObject = buildJsonObject {
        put("id", id)
        put("name", name)
        put("type", type.id)
        put(if (type == IptvSourceType.XTREAM) "server" else "playlist", playlist)
        guide?.let { put("guide", it) }
        username?.let { put("username", it) }
        if (!mergeQualities) put("mergeQualities", false)
        groups?.let { list -> put("groups", buildJsonArray { list.forEach { add(JsonPrimitive(it)) } }) }
    }

    companion object {
        private val validId = Regex("^[A-Za-z0-9_-]{1,40}$")

        fun fromJson(json: JsonElement?): IptvSourceConfig? {
            val o = json as? JsonObject ?: return null
            fun str(name: String) = (o[name] as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
            val type = if (str("type") == IptvSourceType.XTREAM.id) IptvSourceType.XTREAM else IptvSourceType.M3U
            // A source being set up in Settings may lack its address or login: kept, but not loaded ([complete]).
            val playlist = str("playlist") ?: str("server") ?: ""
            val id = str("id")?.takeIf { validId.matches(it) } ?: "iptv"
            return IptvSourceConfig(
                id = id,
                name = str("name") ?: "IPTV",
                type = type,
                playlist = playlist,
                guide = str("guide"),
                username = str("username"),
                password = str("password"),
                mergeQualities = (o["mergeQualities"] as? JsonPrimitive)?.booleanOrNull ?: true,
                groups = (o["groups"] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf(String::isNotEmpty) },
            )
        }
    }
}

/** The configured sources: `iptv/sources.json` in [filesDirectory], passwords from [secrets]. */
class IptvSourceStore(private val filesDirectory: String, private val secrets: SecretStore) {
    val directory: Path get() = Path(filesDirectory, "iptv")
    private val file: Path get() = Path(directory, "sources.json")

    suspend fun load(): List<IptvSourceConfig> {
        val text = try {
            if (!SystemFileSystem.exists(file)) return emptyList()
            SystemFileSystem.source(file).buffered().use { it.readString() }
        } catch (e: Exception) {
            Log.w(TAG, e) { "IPTV sources unreadable" }
            return emptyList()
        }
        val root = runCatching { Json.parseToJsonElement(text) }.getOrNull()
        val list = when (root) {
            is JsonObject -> root["sources"] as? JsonArray ?: JsonArray(listOf(root))
            is JsonArray -> root
            else -> JsonArray(emptyList())
        }
        val seen = HashSet<String>()
        return list.mapNotNull(IptvSourceConfig::fromJson).filter { seen.add(it.id) }.map { config ->
            if (config.type != IptvSourceType.XTREAM || config.password != null) return@map config
            val stored = runCatching { secrets.get(passwordKey(config.id))?.decodeToString() }.getOrNull()
            config.copy(password = stored)
        }
    }

    /** Writes [sources], each password to the secret store (none in the file). */
    suspend fun save(sources: List<IptvSourceConfig>) {
        for (s in sources) s.password?.let { secrets.put(passwordKey(s.id), it.encodeToByteArray()) }
        SystemFileSystem.createDirectories(directory)
        val json = buildJsonObject { put("sources", JsonArray(sources.map { it.toJson() })) }
        SystemFileSystem.sink(file).buffered().use { it.writeString(Json { prettyPrint = true }.encodeToString(JsonObject.serializer(), json)) }
    }

    /** Deletes source [id]'s stored password. */
    suspend fun forgetPassword(id: String) {
        runCatching { secrets.delete(passwordKey(id)) }
    }

    private companion object {
        const val TAG = "IptvSources"

        fun passwordKey(id: String) = "iptv/$id/password"
    }
}

internal val JsonElement.textOrNull: String? get() = (this as? JsonPrimitive)?.jsonPrimitive?.contentOrNull
