package com.edde746.plezy.iptv

import com.edde746.plezy.data.livetv.FavoriteChannel
import com.edde746.plezy.data.testData
import io.ktor.client.HttpClient
import kotlinx.coroutines.test.runTest
import kotlinx.io.files.Path
import java.nio.file.Files
import kotlin.io.path.writeText
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Instant

class IptvBackendTest {
    private val data = testData()
    private val dir = Files.createTempDirectory("iptv-test")
    private val http = HttpClient()

    @AfterTest
    fun close() {
        http.close()
        data.close()
        dir.toFile().deleteRecursively()
    }

    private val playlist = """
        #EXTM3U
        #EXTINF:-1 tvg-id="sport1" tvg-chno="29" tvg-logo="http://logo/s.png" group-title="Desporto",SPORT TV 1 ᶠᴴᴰ
        http://provider/live/u/p/10.ts
        #EXTINF:-1 tvg-id="sport1" group-title="Desporto",SPORT TV 1
        http://provider/live/u/p/11.ts
        #EXTINF:-1 tvg-id="sport1" group-title="Desporto",SPORT TV 1 ᴴᴰ
        http://provider/live/u/p/12.ts
        #EXTINF:-1 group-title="Generalistas",▶️ INFORMACAO ◀️
        http://provider/live/u/p/20.ts
        #EXTINF:-1 tvg-id="rtp1" tvg-chno="1" group-title="Generalistas",RTP 1
        http://provider/live/u/p/21.ts
        #EXTINF:-1,No Group
        http://provider/live/u/p/30.ts
    """.trimIndent()

    private val guide = """
        <tv>
          <programme start="20261127200000 +0000" stop="20261127220000 +0000" channel="sport1"><title>Futebol</title><sub-title>Jornada 12</sub-title></programme>
          <programme start="20261127210000 +0000" stop="20261127213000 +0000" channel="rtp1"><title>Telejornal</title></programme>
          <programme start="20261127210000 +0000" stop="20261127213000 +0000" channel="other"><title>Not ours</title></programme>
        </tv>
    """.trimIndent()

    private fun backend(groups: List<String>? = null, merge: Boolean = true): IptvBackend {
        val m3u = dir.resolve("list.m3u").apply { writeText(playlist) }
        val xml = dir.resolve("guide.xml").apply { writeText(guide) }
        val config = IptvSourceConfig("t", "TV", IptvSourceType.M3U, m3u.toString(), xml.toString(), mergeQualities = merge, groups = groups)
        return IptvBackend(config, http, Path(dir.resolve("cache").toString()), data.liveTvFavorites)
    }

    @Test
    fun channelsAreGroupedMergedAndStripped() = runTest {
        val b = backend()
        assertEquals(listOf("Desporto", "Generalistas", "Canais"), b.shownGroups())
        val sport = b.liveTv.fetchChannels("Desporto")
        assertEquals(listOf("SPORT TV 1"), sport.map { it.title })
        assertEquals("iptv-t", sport.single().serverId)
        assertEquals("29", sport.single().number)
        assertEquals("http://logo/s.png", sport.single().thumb)
        assertEquals(listOf("RTP 1"), b.liveTv.fetchChannels("Generalistas").map { it.title })
        assertEquals(3, b.liveTv.fetchChannels().size)
        assertEquals(5, backend(merge = false).liveTv.fetchChannels().size)
    }

    @Test
    fun configuredGroupsPickAndOrder() = runTest {
        val b = backend(groups = listOf("generalistas", "Desporto", "Missing"))
        assertEquals(listOf("Generalistas", "Desporto"), b.shownGroups())
        assertEquals(listOf("RTP 1", "SPORT TV 1"), b.liveTv.fetchChannels().map { it.title })
    }

    @Test
    fun theGuideMatchesChannelKeys() = runTest {
        val b = backend()
        val programs = b.liveTv.fetchSchedule(Instant.parse("2026-11-27T19:00:00Z"), Instant.parse("2026-11-28T00:00:00Z"))
        val channels = b.liveTv.fetchChannels().associateBy { it.key }
        assertEquals(setOf("Futebol", "Telejornal"), programs.map { it.title }.toSet())
        val futebol = programs.single { it.title == "Futebol" }
        assertEquals("SPORT TV 1", channels.getValue(futebol.channelIdentifier!!).title)
        assertEquals("Jornada 12", futebol.summary)
        assertTrue(com.edde746.plezy.livetv.liveTvProgramMatchesChannel(futebol, channels.getValue(futebol.channelIdentifier!!)))
    }

    @Test
    fun playbackFallsBackThroughQualities() = runTest {
        val b = backend()
        val key = b.liveTv.fetchChannels("Desporto").single().key
        val first = b.liveTv.startPlayback(key)!!
        assertEquals("http://provider/live/u/p/10.ts", first.streamUrlAt())
        assertNull(first.streamUrlAt(offsetSeconds = 10))
        assertFalse(first.canTimeShift)
        val second = first.recover(directStream = true, directStreamAudio = true)!!
        assertEquals("http://provider/live/u/p/12.ts", second.streamUrlAt())
        val third = second.recover(directStream = true, directStreamAudio = true)!!
        assertEquals("http://provider/live/u/p/11.ts", third.streamUrlAt())
        assertEquals(third, third.recover(directStream = true, directStreamAudio = true), "every copy tried")
        assertNull(b.liveTv.startPlayback("nope"))
    }

    @Test
    fun aChannelsCopiesAreVersionsAndThePickedOneIsKept() = runTest {
        val b = backend()
        val key = b.liveTv.fetchChannels("Desporto").single().key
        val first = b.liveTv.startPlayback(key)!!
        assertEquals(listOf("FHD", "HD", "SD"), first.variants)
        assertEquals(0, first.variantIndex)
        val hd = first.withVariant(1)!!
        assertEquals("http://provider/live/u/p/12.ts", hd.streamUrlAt())
        assertEquals(1, hd.variantIndex)
        // The next tune, and the next app start (a backend over the same files), start on it.
        assertEquals(1, b.liveTv.startPlayback(key)!!.variantIndex)
        val again = backend()
        val tuned = again.liveTv.startPlayback(key)!!
        assertEquals("http://provider/live/u/p/12.ts", tuned.streamUrlAt())
        // A failing HD goes round the others, then gives up on none.
        val sd = tuned.recover(true, true)!!
        assertEquals("http://provider/live/u/p/11.ts", sd.streamUrlAt())
        val fhd = sd.recover(true, true)!!
        assertEquals("http://provider/live/u/p/10.ts", fhd.streamUrlAt())
        assertEquals(fhd, fhd.recover(true, true), "every copy tried: the same session again")
        // One stream: nothing to choose.
        assertEquals(emptyList(), again.liveTv.startPlayback(again.liveTv.fetchChannels("Generalistas").single().key)!!.variants)
    }

    @Test
    fun favoritesRoundTrip() = runTest {
        val b = backend()
        val fav = FavoriteChannel(source = "iptv://t/desporto", id = "desporto_sport-tv-1", title = "SPORT TV 1")
        b.liveTv.setFavoriteChannels(listOf(fav))
        assertEquals(listOf(fav), b.liveTv.fetchFavoriteChannels())
    }

    @Test
    fun otherServerCallsAreUnsupported() = runTest {
        val b = backend()
        assertFailsWith<UnsupportedOperationException> { b.fetchLibraries() }
        assertEquals("http://logo/s.png", b.thumbnailUrl("http://logo/s.png", 100, 100))
    }

    @Test
    fun utf8ChunksNeverSplitACharacter() {
        val text = "ação ✨ 𝄞 ".repeat(100_000)
        val sb = StringBuilder()
        val buffer = kotlinx.io.Buffer().apply { write(text.encodeToByteArray()) }
        readUtf8Chunks(buffer) { sb.append(it) }
        assertEquals(text, sb.toString())
    }
}
