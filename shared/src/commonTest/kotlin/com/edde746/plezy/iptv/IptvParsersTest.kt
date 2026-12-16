package com.edde746.plezy.iptv

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class IptvParsersTest {
    private val playlist = """
        #EXTM3U url-tvg="http://example.com/epg.xml"
        #EXTINF:-1 tvg-id="sport-tv-1" tvg-chno="29" tvg-name="Sport TV 1" tvg-logo="LOGO" group-title="Desporto",Sport TV 1
        http://provider/live/u/p/1.ts
        #EXTINF:-1 tvg-id="rtp-1" tvg-chno="1" group-title="Generalistas",RTP 1, a name with a comma
        http://provider/live/u/p/2.ts
        #EXTINF:-1,No Attributes
        http://provider/live/u/p/3.ts
    """.trimIndent()

    private val guide = """
        <?xml version="1.0" encoding="UTF-8"?>
        <tv>
          <channel id="sport-tv-1"><display-name>Sport TV 1</display-name><icon src="http://logo/sport.png"/></channel>
          <programme start="20261127200000 +0000" stop="20261127220000 +0000" channel="sport-tv-1">
            <title lang="pt">Futebol &amp; Companhia</title><desc>Liga dos Campeões</desc>
          </programme>
          <programme start="20261127210000 +0100" stop="20261127230000 +0100" channel="rtp-1">
            <title>Telejornal</title><sub-title>Edição da noite</sub-title>
          </programme>
          <programme start="20261127200000 +0000" stop="20261127210000 +0000" channel="other">
            <title><![CDATA[Not ours]]></title>
          </programme>
        </tv>
    """.trimIndent()

    /** 2026-11-27 20:00 UTC. */
    private val eight = 1_795_809_600L

    @Test
    fun m3uReadsAttributesNamesWithCommasAndTheGuideHeader() {
        val p = parseM3u(playlist)
        assertEquals("http://example.com/epg.xml", p.guideUrl)
        assertEquals(3, p.entries.size)
        assertEquals("sport-tv-1", p.entries[0].tvgId)
        assertEquals("29", p.entries[0].number)
        assertEquals("Desporto", p.entries[0].group)
        assertEquals("http://provider/live/u/p/1.ts", p.entries[0].url)
        assertEquals("RTP 1, a name with a comma", p.entries[1].name)
        assertEquals("No Attributes", p.entries[2].name)
        assertNull(p.entries[2].group)
    }

    @Test
    fun xmltvTimesAreUtcAndTextIsUnescaped() {
        val all = parseXmltv(guide)
        assertEquals(3, all.size)
        assertEquals("Futebol & Companhia", all[0].title)
        assertEquals(eight, all[0].start)
        // +0100 means 21:00 local is 20:00 UTC.
        assertEquals(eight, all[1].start)
        assertEquals("Edição da noite", all[1].subtitle)
        assertEquals("Not ours", all[2].title)
        assertEquals(2, parseXmltv(guide, channels = setOf("sport-tv-1", "rtp-1")).size)
    }

    @Test
    fun xmltvKeepsOnlyProgrammesOverlappingTheWindow() {
        val got = parseXmltv(guide, from = eight + 90 * 60)
        assertEquals(listOf("sport-tv-1", "rtp-1"), got.map { it.channel })
    }

    @Test
    fun xmltvReadsTheSameInChunksOfAnySize() {
        val whole = parseXmltv(guide)
        for (size in listOf(1, 7, 64)) {
            val out = ArrayList<IptvProgramme>()
            val channels = ArrayList<IptvGuideChannel>()
            val reader = XmltvReader(onChannel = { channels += it }) { out += it }
            guide.chunked(size).forEach(reader::feed)
            reader.finish()
            assertEquals(whole, out, "chunks of $size")
            assertEquals(listOf(IptvGuideChannel("sport-tv-1", listOf("Sport TV 1"), "http://logo/sport.png")), channels)
        }
    }

    @Test
    fun xtreamBuildsThePlaylistInCategoryOrder() {
        val categories: JsonElement = Json.parseToJsonElement(
            """[{"category_id":"2","category_name":"⚽️ DESPORTO ⚽️"},{"category_id":"1","category_name":"✨ PORTUGAL ✨"}]""",
        )
        val streams: JsonElement = Json.parseToJsonElement(
            """[
              {"num":5,"name":"RTP 1","stream_id":11,"category_id":"1","epg_channel_id":"rtp1.pt","stream_icon":""},
              {"num":2,"name":"SPORT TV 1 ᶠᴴᴰ","stream_id":12,"category_id":"2","epg_channel_id":null,"stream_icon":"http://l/s.png"},
              {"num":1,"name":"SIC","stream_id":13,"category_id":"1"}
            ]""",
        )
        val p = xtreamPlaylist(categories, streams, "provider.example:8080/", "us er", "p@ss")
        assertEquals(listOf("SPORT TV 1 ᶠᴴᴰ", "SIC", "RTP 1"), p.entries.map { it.name })
        assertEquals(listOf("DESPORTO", "PORTUGAL", "PORTUGAL"), p.entries.map { it.group })
        assertEquals("http://provider.example:8080/live/us%20er/p%40ss/12.ts", p.entries[0].url)
        assertEquals("rtp1.pt", p.entries[2].tvgId)
        assertNull(p.entries[2].logo)
        assertEquals("http://provider.example:8080/xmltv.php?username=us%20er&password=p%40ss", p.guideUrl)
    }

    @Test
    fun qualitySuffixesSplitOff() {
        assertEquals("SPORT TV 1" to 3, splitQuality("SPORT TV 1 ᶠᴴᴰ"))
        assertEquals("RTP 1" to 2, splitQuality("RTP 1 HD"))
        assertEquals("SIC" to 1, splitQuality("SIC"))
        assertEquals("CNN" to 4, splitQuality("CNN  4K"))
        assertEquals(NameQuality("RTP 1", 2, "HEVC"), qualityOf("RTP 1 HEVC"))
        assertEquals(NameQuality("SIC", 1, ""), qualityOf("SIC"))
    }

    @Test
    fun sectionDividersAreRecognised() {
        assertTrue(isSectionHeader(IptvEntry("▶️ INFORMACAO ◀️", "x")))
        assertFalse(isSectionHeader(IptvEntry("RTP 1", "x")))
        assertFalse(isSectionHeader(IptvEntry("★ RTP ★", "x", tvgId = "rtp")))
    }

    @Test
    fun urlsAreRedactedForLogs() {
        assertEquals("http://h:80/live/<user>/<pass>/1.ts", redactIptvUrl("http://h:80/live/me/secret/1.ts"))
        assertEquals("http://h/xmltv.php?username=<redacted>&password=<redacted>", redactIptvUrl("http://h/xmltv.php?username=me&password=secret"))
    }
}
