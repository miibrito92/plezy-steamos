package com.edde746.plezy.iptv

import io.ktor.http.encodeURLParameter
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/*
 * steamos fork: reading IPTV playlists (M3U, Xtream Codes) and guides (XMLTV). Plain functions over text and JSON, so
 * they run anywhere and are tested directly; the guide reader takes its text in chunks, since a provider's guide can
 * run to hundreds of megabytes.
 */

/** One channel line of an extended M3U playlist (or one Xtream live stream). */
data class IptvEntry(
    val name: String,
    val url: String,
    val tvgId: String? = null,
    val tvgName: String? = null,
    val logo: String? = null,
    val group: String? = null,
    val number: String? = null,
)

data class IptvPlaylist(
    val entries: List<IptvEntry>,
    /** The guide named in the `#EXTM3U url-tvg="…"` header (or the Xtream provider's), if any. */
    val guideUrl: String? = null,
)

/** One programme of an XMLTV guide, times in epoch seconds. */
data class IptvProgramme(
    val channel: String,
    val start: Long,
    val stop: Long,
    val title: String,
    val subtitle: String? = null,
    val description: String? = null,
    val category: String? = null,
    val icon: String? = null,
)

/** One `<channel>` of an XMLTV guide: its id, names and logo. */
data class IptvGuideChannel(val id: String, val names: List<String>, val icon: String? = null)

private val attribute = Regex("""([A-Za-z0-9_-]+)="([^"]*)"""")

private fun String?.nonEmpty(): String? = this?.trim()?.takeIf { it.isNotEmpty() }

private fun attributes(text: String, lowercase: Boolean = false): Map<String, String> =
    attribute.findAll(text).associate { (if (lowercase) it.groupValues[1].lowercase() else it.groupValues[1]) to it.groupValues[2] }

fun parseM3u(text: String): IptvPlaylist {
    val entries = ArrayList<IptvEntry>()
    var guideUrl: String? = null
    var pending: Map<String, String>? = null
    var pendingName: String? = null
    var pendingGroup: String? = null
    for (raw in text.lineSequence()) {
        val line = raw.trim().removePrefix("﻿")
        if (line.isEmpty()) continue
        when {
            line.startsWith("#EXTM3U") -> {
                val attrs = attributes(line)
                guideUrl = (attrs["url-tvg"] ?: attrs["x-tvg-url"]).nonEmpty()?.substringBefore(',')
            }
            line.startsWith("#EXTINF") -> {
                // Attributes sit between "#EXTINF:-1" and the comma that starts the name; quoted values may hold commas.
                val header = line.substringAfter(':')
                var inQuotes = false
                var split = -1
                for (i in header.indices) {
                    val c = header[i]
                    if (c == '"') inQuotes = !inQuotes
                    if (c == ',' && !inQuotes) {
                        split = i
                        break
                    }
                }
                pending = attributes(if (split < 0) header else header.substring(0, split), lowercase = true)
                pendingName = if (split < 0) null else header.substring(split + 1).trim()
            }
            line.startsWith("#EXTGRP:") -> pendingGroup = line.removePrefix("#EXTGRP:").nonEmpty()
            line.startsWith("#") -> Unit
            else -> {
                // A URL line closes the pending entry.
                val attrs = pending
                if (attrs != null) {
                    entries += IptvEntry(
                        name = pendingName.nonEmpty() ?: attrs["tvg-name"].nonEmpty() ?: line,
                        url = line,
                        tvgId = attrs["tvg-id"].nonEmpty(),
                        tvgName = attrs["tvg-name"].nonEmpty(),
                        logo = attrs["tvg-logo"].nonEmpty(),
                        group = attrs["group-title"].nonEmpty() ?: pendingGroup,
                        number = (attrs["tvg-chno"] ?: attrs["channel-number"]).nonEmpty(),
                    )
                }
                pending = null
                pendingName = null
                pendingGroup = null
            }
        }
    }
    return IptvPlaylist(entries, guideUrl)
}

private val xmltvTime = Regex("""^(\d{4})(\d{2})(\d{2})(\d{2})(\d{2})(\d{2})?\s*([+-]\d{4})?""")

/** XMLTV time ("20261127083000 +0000") to epoch seconds; null if unreadable. */
fun parseXmltvTime(value: String?): Long? {
    val m = xmltvTime.find(value?.trim() ?: return null) ?: return null
    val g = m.groupValues
    val days = daysFromCivil(g[1].toLong(), g[2].toInt(), g[3].toInt())
    var seconds = days * 86_400 + g[4].toLong() * 3600 + g[5].toLong() * 60 + (g[6].toLongOrNull() ?: 0)
    val offset = g[7]
    if (offset.isNotEmpty()) {
        val sign = if (offset[0] == '-') -1 else 1
        seconds -= sign * (offset.substring(1, 3).toLong() * 3600 + offset.substring(3, 5).toLong() * 60)
    }
    return seconds
}

/** Days since 1970-01-01 of a proleptic Gregorian date (Howard Hinnant's days_from_civil). */
private fun daysFromCivil(year: Long, month: Int, day: Int): Long {
    val y = if (month <= 2) year - 1 else year
    val era = (if (y >= 0) y else y - 399) / 400
    val yoe = y - era * 400
    val mp = (month + 9) % 12
    val doy = (153 * mp + 2) / 5 + day - 1
    val doe = yoe * 365 + yoe / 4 - yoe / 100 + doy
    return era * 146_097 + doe - 719_468
}

private val entity = Regex("""&(#x[0-9a-fA-F]+|#[0-9]+|amp|lt|gt|quot|apos);""")

internal fun unescapeXml(s: String): String {
    if ('&' !in s) return s
    return entity.replace(s) { m ->
        when (val e = m.groupValues[1]) {
            "amp" -> "&"
            "lt" -> "<"
            "gt" -> ">"
            "quot" -> "\""
            "apos" -> "'"
            else -> {
                val code = if (e.startsWith("#x")) e.substring(2).toIntOrNull(16) else e.substring(1).toIntOrNull()
                if (code == null || code !in 0..0x10FFFF) m.value else codePointToString(code)
            }
        }
    }
}

private fun codePointToString(code: Int): String =
    if (code < 0x10000) {
        code.toChar().toString()
    } else {
        val v = code - 0x10000
        charArrayOf((0xD800 + (v shr 10)).toChar(), (0xDC00 + (v and 0x3FF)).toChar()).concatToString()
    }

private val cdata = Regex("""<!\[CDATA\[|]]>""")

private fun childText(body: String, tag: String): String? {
    val open = Regex("<$tag\\b[^>]*>")
    val m = open.find(body) ?: return null
    val end = body.indexOf("</$tag>", m.range.last + 1)
    if (end < 0) return null
    return unescapeXml(body.substring(m.range.last + 1, end).replace(cdata, "")).nonEmpty()
}

private fun childTexts(body: String, tag: String): List<String> {
    val out = ArrayList<String>()
    val open = Regex("<$tag\\b[^>]*>")
    var from = 0
    while (true) {
        val m = open.find(body, from) ?: break
        val end = body.indexOf("</$tag>", m.range.last + 1)
        if (end < 0) break
        unescapeXml(body.substring(m.range.last + 1, end).replace(cdata, "")).nonEmpty()?.let(out::add)
        from = end
    }
    return out
}

private val iconTag = Regex("""<icon\b([^>]*)/?>""")

private fun iconSrc(body: String): String? = iconTag.find(body)?.let { attributes(it.groupValues[1])["src"] }?.let(::unescapeXml).nonEmpty()

/**
 * Reads an XMLTV guide fed in chunks of any size ([feed], then [finish]): every `<channel>` to [onChannel] and every
 * `<programme>` for [channels] (all when null) overlapping [from]..[to] (epoch seconds, open-ended when null) to
 * [onProgramme], in document order.
 */
class XmltvReader(
    private val channels: Set<String>? = null,
    private val from: Long? = null,
    private val to: Long? = null,
    private val onChannel: (IptvGuideChannel) -> Unit = {},
    private val onProgramme: (IptvProgramme) -> Unit,
) {
    private val buffer = StringBuilder()

    fun feed(chunk: CharSequence) {
        buffer.append(chunk)
        drain()
    }

    fun finish() {
        drain()
        buffer.setLength(0)
    }

    private fun drain() {
        var pos = 0
        while (true) {
            val start = buffer.indexOf("<", pos)
            if (start < 0) {
                pos = buffer.length
                break
            }
            val element = when {
                buffer.startsWith("<programme", start) -> "programme"
                buffer.startsWith("<channel", start) -> "channel"
                else -> null
            }
            if (element == null) {
                // A chunk may end inside the tag name: keep that tail for the next one.
                val tail = buffer.length - start
                if (tail < "<programme".length && ("<programme".startsWith(buffer.substring(start)) || "<channel".startsWith(buffer.substring(start)))) {
                    pos = start
                    break
                }
                pos = start + 1
                continue
            }
            val close = "</$element>"
            val end = buffer.indexOf(close, start)
            if (end < 0) {
                // Self-closing elements carry nothing we read; wait for the rest of an open one.
                val tagEnd = buffer.indexOf(">", start)
                if (tagEnd >= 0 && buffer[tagEnd - 1] == '/') {
                    pos = tagEnd + 1
                    continue
                }
                pos = start
                break
            }
            val block = buffer.substring(start, end)
            val tagEnd = block.indexOf('>')
            if (tagEnd > 0) {
                val attrs = attributes(block.substring(0, tagEnd))
                val body = block.substring(tagEnd + 1)
                if (element == "programme") programme(attrs, body) else channel(attrs, body)
            }
            pos = end + close.length
        }
        buffer.deleteRange(0, pos)
    }

    private fun programme(attrs: Map<String, String>, body: String) {
        val channel = unescapeXml(attrs["channel"] ?: return)
        if (channels != null && channel !in channels) return
        val start = parseXmltvTime(attrs["start"]) ?: return
        val stop = parseXmltvTime(attrs["stop"]) ?: return
        if (stop <= start) return
        if (from != null && stop <= from) return
        if (to != null && start >= to) return
        onProgramme(
            IptvProgramme(
                channel = channel,
                start = start,
                stop = stop,
                title = childText(body, "title") ?: "",
                subtitle = childText(body, "sub-title"),
                description = childText(body, "desc"),
                category = childText(body, "category"),
                icon = iconSrc(body),
            ),
        )
    }

    private fun channel(attrs: Map<String, String>, body: String) {
        val id = unescapeXml(attrs["id"] ?: return).nonEmpty() ?: return
        onChannel(IptvGuideChannel(id, childTexts(body, "display-name"), iconSrc(body)))
    }
}

/** A whole XMLTV guide in one string (tests, small guides). */
fun parseXmltv(text: String, channels: Set<String>? = null, from: Long? = null, to: Long? = null): List<IptvProgramme> {
    val out = ArrayList<IptvProgramme>()
    XmltvReader(channels, from, to) { out += it }.apply { feed(text); finish() }
    return out
}

// Xtream Codes.

private fun JsonElement?.text(): String? = when (this) {
    null, JsonNull -> null
    is JsonPrimitive -> content
    else -> null
}

/** An Xtream address without the trailing slash; `http://` when it names no scheme. */
fun xtreamBase(server: String): String {
    val s = server.trim().trimEnd('/')
    return if ("://" in s) s else "http://$s"
}

/** The account's guide: the provider's `xmltv.php`. */
fun xtreamGuideUrl(server: String, username: String, password: String): String =
    "${xtreamBase(server)}/xmltv.php?username=${username.encodeURLParameter()}&password=${password.encodeURLParameter()}"

/** An Xtream `player_api.php` request ([action] null: the account's status). */
fun xtreamApiUrl(server: String, username: String, password: String, action: String? = null): String =
    "${xtreamBase(server)}/player_api.php?username=${username.encodeURLParameter()}&password=${password.encodeURLParameter()}" +
        (action?.let { "&action=$it" } ?: "")

/**
 * A playlist from Xtream Codes' `get_live_categories` and `get_live_streams` answers, in the provider's category order
 * and its numbering inside each.
 */
fun xtreamPlaylist(
    categories: JsonElement?,
    streams: JsonElement?,
    server: String,
    username: String,
    password: String,
    format: String = "ts",
): IptvPlaylist {
    val base = xtreamBase(server)
    val names = HashMap<String, String>()
    val order = HashMap<String, Int>()
    (categories as? JsonArray)?.forEach { c ->
        val obj = c as? JsonObject ?: return@forEach
        val id = obj["category_id"].text() ?: return@forEach
        names[id] = obj["category_name"].text()?.trim().orEmpty()
        order[id] = order.size
    }
    val rows = (streams as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }.filter { it["stream_id"].text() != null }
    val sorted = rows.sortedWith(
        compareBy<JsonObject>({ order[it["category_id"].text()] ?: Int.MAX_VALUE }, { it["num"].text()?.toLongOrNull() ?: 0L }),
    )
    val u = encodePathSegment(username)
    val p = encodePathSegment(password)
    return IptvPlaylist(
        sorted.map { s ->
            IptvEntry(
                name = s["name"].text()?.trim().orEmpty(),
                url = "$base/live/$u/$p/${s["stream_id"].text()}.$format",
                tvgId = s["epg_channel_id"].text().nonEmpty(),
                logo = s["stream_icon"].text().nonEmpty(),
                group = cleanGroup(names[s["category_id"].text()].orEmpty()).nonEmpty(),
                number = s["num"].text().nonEmpty(),
            )
        },
        guideUrl = xtreamGuideUrl(server, username, password),
    )
}

/** Percent-encodes everything but RFC 3986's unreserved characters, as one path segment. */
private fun encodePathSegment(s: String): String = buildString {
    for (b in s.encodeToByteArray()) {
        val c = b.toInt() and 0xFF
        if (c.toChar().isLetterOrDigit() && c < 0x80 || c.toChar() in "-._~") {
            append(c.toChar())
        } else {
            append('%').append("0123456789ABCDEF"[c shr 4]).append("0123456789ABCDEF"[c and 15])
        }
    }
}

/** `'✨ PORTUGAL ✨'` → `'PORTUGAL'`: decoration around a group's name. */
fun cleanGroup(s: String): String = s.trim { !it.isLetterOrDigit() }.trim()

/** Takes `live/<user>/<pass>/` and `username=`/`password=` values out of [url], for logs. */
fun redactIptvUrl(url: String): String = url
    .replace(Regex("""/(live|movie|series|timeshift)/[^/]+/[^/]+/"""), "/$1/<user>/<pass>/")
    .replace(Regex("""(username|password)=[^&]*"""), "$1=<redacted>")

// Channel names.

private val superscripts = mapOf('ᶠ' to "F", 'ᴴ' to "H", 'ᴰ' to "D", 'ᵁ' to "U", 'ˢ' to "S", '⁴' to "4", 'ᴷ' to "K")
private val qualitySuffix = Regex("""\s+(UHD|4K|FHD|HD|HEVC|RAW|SD)$""", RegexOption.IGNORE_CASE)

// HEVC and RAW copies rank with HD (as tvprep ranks them).
private val qualityRank = mapOf("UHD" to 4, "4K" to 4, "FHD" to 3, "HD" to 2, "HEVC" to 2, "RAW" to 2, "SD" to 1)
private val spaces = Regex("""\s+""")

/** `'SPORT TV 1 ᶠᴴᴰ'` → `('SPORT TV 1', 3)`. Unmarked names rank as SD (1). */
fun splitQuality(name: String): Pair<String, Int> = qualityOf(name).let { it.base to it.rank }

/** A channel name's quality marker: [base] the name without it, [rank] its rank, [label] it ("FHD"; "" unmarked). */
data class NameQuality(val base: String, val rank: Int, val label: String)

fun qualityOf(name: String): NameQuality {
    val s = buildString { name.forEach { c -> append(superscripts[c] ?: c.toString()) } }.replace(spaces, " ").trim()
    val m = qualitySuffix.find(s) ?: return NameQuality(s, 1, "")
    val label = m.groupValues[1].uppercase()
    return NameQuality(s.substring(0, m.range.first).trim(), qualityRank[label] ?: 1, label)
}

/** A provider's section divider such as `'▶️ INFORMACAO ◀️'` (a dummy stream): decoration at both ends, no guide id. */
fun isSectionHeader(entry: IptvEntry): Boolean {
    if (entry.tvgId != null) return false
    val n = entry.name.trim()
    if (n.isEmpty()) return false
    fun decoration(c: Char) = !c.isLetterOrDigit() && !c.isWhitespace()
    return decoration(n.first()) && decoration(n.last())
}
