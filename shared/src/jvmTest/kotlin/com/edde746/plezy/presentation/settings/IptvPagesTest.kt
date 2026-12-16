package com.edde746.plezy.presentation.settings

import com.edde746.plezy.iptv.IptvRegistry
import com.edde746.plezy.iptv.IptvSourceConfig
import com.edde746.plezy.iptv.IptvSourceType
import com.edde746.plezy.secrets.MemorySecretStore
import io.ktor.client.HttpClient
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import java.nio.file.Files
import kotlin.io.path.writeText
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** steamos fork: Settings → IPTV. */
class IptvPagesTest {
    private val dir = Files.createTempDirectory("iptv-settings")
    private val http = HttpClient()
    private val secrets = MemorySecretStore()

    @AfterTest
    fun close() {
        http.close()
        dir.toFile().deleteRecursively()
    }

    private val playlist = dir.resolve("list.m3u").apply {
        writeText(
            """
            #EXTM3U
            #EXTINF:-1 tvg-id="a" group-title="Desporto",Sport 1
            http://p/1.ts
            #EXTINF:-1 tvg-id="b" group-title="Generalistas",RTP 1
            http://p/2.ts
            """.trimIndent(),
        )
    }

    private fun TestScope.fixture(): Pair<SettingsFixture, IptvRegistry> {
        val session = FakeSettingsSession()
        val f = settingsFixture(session = session)
        val registry = IptvRegistry(dir.toString(), secrets, http, f.data.liveTvFavorites)
        session.iptvRegistry = registry
        return f to registry
    }

    /** Runs the test's coroutines until [done], giving file and network work on other threads time to finish. */
    private fun TestScope.until(done: () -> Boolean) {
        repeat(200) {
            runCurrent()
            if (done()) return
            Thread.sleep(20)
        }
        runCurrent()
    }

    @Test
    fun addingAnXtreamAccountOpensItsPageAndItsLoginIsStored() = runTest {
        val (f, registry) = fixture()
        val list = f.page(SettingsPageId.IPTV)
        until { !list.state.loading }
        list.store.activate("add_xtream")
        until { list.events.any { it is SettingsEvent.Open } }
        val open = list.events.filterIsInstance<SettingsEvent.Open>().single()
        assertEquals(SettingsPageId.IPTV_SOURCE, open.page)
        val id = assertNotNull(open.arg)

        val page = f.page(SettingsPageId.IPTV_SOURCE, id)
        until { !page.state.loading }
        assertNull(page.submit("server", "provider.example:8080/"))
        assertNull(page.submit("username", "me"))
        assertNull(page.submit("password", "secret"))
        until { runCatching { kotlinx.coroutines.runBlocking { registry.sources() }.single().complete }.getOrDefault(false) }
        val saved = kotlinx.coroutines.runBlocking { registry.sources() }.single()
        assertEquals(IptvSourceType.XTREAM, saved.type)
        assertEquals("http://provider.example:8080", saved.playlist)
        assertEquals("me", saved.username)
        assertEquals("secret", saved.password)
        assertTrue(dir.resolve("iptv/sources.json").toFile().readText().let { "secret" !in it }, "the password stays out of the file")
        // An empty password field keeps the stored one.
        assertNull(page.submit("password", ""))
        until { false }
        assertEquals("secret", kotlinx.coroutines.runBlocking { registry.sources() }.single().password)
        assertTrue(f.session.liveTvRefreshes > 0, "Live TV looked again")
    }

    @Test
    fun aPlaylistsGroupsArePickedAndTheSourceRemoved() = runTest {
        val (f, registry) = fixture()
        registry.save(listOf(IptvSourceConfig("tv", "TV", IptvSourceType.M3U, playlist.toString())))
        val page = f.page(SettingsPageId.IPTV_SOURCE, "tv")
        until { page.state.groups.flatMap { it.rows }.any { it is SettingChecklistRow } }
        val groups = page.rowOf<SettingChecklistRow>("groups")
        assertEquals(listOf("Desporto", "Generalistas"), groups.options.map { it.id })
        assertTrue(groups.options.all { it.checked })

        page.store.setChecked("groups", listOf("Generalistas"))
        until { kotlinx.coroutines.runBlocking { registry.sources() }.single().groups != null }
        assertEquals(listOf("Generalistas"), kotlinx.coroutines.runBlocking { registry.sources() }.single().groups)
        until { kotlinx.coroutines.runBlocking { registry.entries() }.size == 1 }
        assertEquals(listOf("Generalistas"), kotlinx.coroutines.runBlocking { registry.entries() }.map { it.lineup })

        page.store.activate("remove")
        val confirm = page.events.filterIsInstance<SettingsEvent.Confirm>().single()
        page.store.confirm(confirm.id)
        until { kotlinx.coroutines.runBlocking { registry.sources() }.isEmpty() }
        until { page.state.empty != null }
        assertNotNull(page.state.empty, "the page says the source is gone")
    }

    private fun SettingsFixture.Page.submit(id: String, text: String): String? = store.submitText(id, text)
}
