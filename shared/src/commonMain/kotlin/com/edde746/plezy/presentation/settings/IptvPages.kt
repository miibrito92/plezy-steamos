package com.edde746.plezy.presentation.settings

import com.edde746.plezy.data.settings.DeviceSettingsRepository
import com.edde746.plezy.iptv.IptvRegistry
import com.edde746.plezy.iptv.IptvSourceConfig
import com.edde746.plezy.iptv.IptvSourceType
import com.edde746.plezy.iptv.redactIptvUrl
import com.edde746.plezy.log.Log
import com.edde746.plezy.strings.T
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/*
 * steamos fork: Settings → IPTV, the IPTV sources Live TV shows beside the servers (IptvRegistry): M3U playlists and
 * Xtream Codes accounts, each with its own page to edit, pick its groups, reload or remove it. Not translated yet: the
 * texts are in Portuguese where the interface is, else English.
 */

internal fun iptvText(en: String, pt: String): String = if (T.locale.startsWith("pt")) pt else en

private fun hostOf(address: String): String = address.substringAfter("://").substringBefore('/').substringBefore('?')

/** What a source's row says under its name. */
internal fun iptvSourceCaption(source: IptvSourceConfig): String = when {
    !source.complete -> iptvText("Not set up yet", "Por configurar")
    source.type == IptvSourceType.XTREAM -> "Xtream · ${hostOf(source.playlist)}"
    source.playlist.startsWith("http") -> "M3U · ${hostOf(source.playlist)}"
    else -> "M3U · ${source.playlist.substringAfterLast('/')}"
}

/** The list of sources, and adding one. */
internal class IptvPage(
    settings: DeviceSettingsRepository,
    session: SettingsSession,
    parentScope: CoroutineScope,
) : RowPageStore(settings, parentScope, { "IPTV" }) {
    private val registry: IptvRegistry? = session.iptv
    private var sources: List<IptvSourceConfig>? = null

    override val loading: Boolean get() = sources == null

    init {
        val registry = registry
        if (registry == null) sources = emptyList() else follow(registry.changes) { sources = null; load() }
        start(emptyList())
    }

    private fun load() {
        val registry = registry ?: return
        scope.launch {
            sources = try {
                registry.sources()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, e) { "IPTV sources unreadable" }
                emptyList()
            }
            publish()
        }
    }

    override fun header(): String = iptvText(
        "Live TV shows the channels of these playlists and accounts beside your servers'.",
        "A TV em direto mostra os canais destas listas e contas ao lado dos dos servidores.",
    )

    override fun build(rows: Rows): List<SettingsGroup> {
        val list = sources ?: return emptyList()
        return listOf(
            SettingsGroup(
                "sources",
                iptvText("Sources", "Fontes"),
                list.map { rows.page("source:${it.id}", it.name, iptvSourceCaption(it), SettingIcon.LIVE_TV, SettingsPageId.IPTV_SOURCE, it.id) },
            ),
            SettingsGroup(
                "add",
                null,
                listOf(
                    rows.link(ADD_XTREAM, iptvText("Add an Xtream Codes account", "Adicionar conta Xtream Codes"), iptvText("Server, username and password", "Servidor, utilizador e palavra-passe"), SettingIcon.ADD) {
                        add(IptvSourceType.XTREAM)
                    },
                    rows.link(ADD_M3U, iptvText("Add an M3U playlist", "Adicionar lista M3U"), iptvText("A playlist's address or file, and its guide", "O endereço ou ficheiro de uma lista, e o seu guia"), SettingIcon.ADD) {
                        add(IptvSourceType.M3U)
                    },
                ),
            ),
        )
    }

    private fun add(type: IptvSourceType) {
        val registry = registry ?: return
        scope.launch {
            val existing = registry.sources()
            val base = if (type == IptvSourceType.XTREAM) "xtream" else "playlist"
            var id = base
            var n = 2
            while (existing.any { it.id == id }) id = "$base-${n++}"
            val name = if (type == IptvSourceType.XTREAM) "IPTV" else iptvText("Playlist", "Lista")
            if (guarded("adding an IPTV source") { registry.save(existing + IptvSourceConfig(id, name, type, "")) }) {
                emit(SettingsEvent.Open(SettingsPageId.IPTV_SOURCE, id))
            }
        }
    }

    private companion object {
        const val TAG = "IptvSettings"
        const val ADD_XTREAM = "add_xtream"
        const val ADD_M3U = "add_m3u"
    }
}

/** One source: its address and login, its groups, reload and remove. */
internal class IptvSourcePage(
    settings: DeviceSettingsRepository,
    private val session: SettingsSession,
    private val id: String,
    parentScope: CoroutineScope,
) : RowPageStore(settings, parentScope, { "IPTV" }) {
    private val registry: IptvRegistry? = session.iptv
    private var loaded = false
    private var source: IptvSourceConfig? = null

    /** The playlist's groups once read; [groupsError] when that failed. */
    private var groups: List<String>? = null
    private var groupsError: String? = null
    private var groupsFor: String? = null
    private var refreshing = false

    override val loading: Boolean get() = !loaded

    init {
        val registry = registry
        if (registry == null) loaded = true else follow(registry.changes) { load() }
        start(emptyList())
    }

    override fun title(): String = source?.name ?: "IPTV"

    private fun load() {
        val registry = registry ?: return
        scope.launch {
            source = runCatching { registry.sources().firstOrNull { it.id == id } }.getOrNull()
            loaded = true
            publish()
            loadGroups()
        }
    }

    /** Reads the groups when the source's address or login changed since they were read. */
    private fun loadGroups(force: Boolean = false) {
        val registry = registry ?: return
        val current = source ?: return
        if (!current.complete) {
            groups = null
            groupsError = null
            groupsFor = null
            publish()
            return
        }
        val signature = "${current.type}|${current.playlist}|${current.username}|${current.password}|${current.mergeQualities}"
        if (!force && signature == groupsFor) return
        groupsFor = signature
        groups = null
        groupsError = null
        publish()
        scope.launch {
            try {
                groups = registry.groups(id)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, e) { "IPTV $id groups failed" }
                groupsError = redactIptvUrl(e.message ?: e.toString())
            }
            publish()
        }
    }

    override fun empty(): SettingsEmptyState? = if (loaded && source == null) {
        SettingsEmptyState(iptvText("Source removed", "Fonte removida"), null, SettingIcon.LIVE_TV)
    } else {
        null
    }

    override fun build(rows: Rows): List<SettingsGroup> {
        val s = source ?: return emptyList()
        val xtream = s.type == IptvSourceType.XTREAM
        val setup = buildList {
            add(
                rows.text(NAME, iptvText("Name", "Nome"), iptvText("As Live TV names it", "Como a TV em direto lhe chama"), s.name, iptvText("Name", "Nome"), "IPTV", null, SettingIcon.LABEL,
                    check = { if (it.isBlank()) iptvText("Give it a name", "Dê-lhe um nome") else null },
                ) { typed -> save(s.copy(name = typed.trim())) },
            )
            if (xtream) {
                add(
                    rows.text(SERVER, iptvText("Server", "Servidor"), null, s.playlist, iptvText("Address", "Endereço"), "http://example.com:8080", null, SettingIcon.DNS,
                        check = { if (it.isBlank()) iptvText("The provider's address", "O endereço do fornecedor") else null },
                    ) { typed -> save(s.copy(playlist = normalizeServer(typed))) },
                )
                add(
                    rows.text(USERNAME, iptvText("Username", "Utilizador"), null, s.username.orEmpty(), iptvText("Username", "Utilizador"), "", null, SettingIcon.PERSON,
                        check = { if (it.isBlank()) iptvText("The account's username", "O utilizador da conta") else null },
                    ) { typed -> save(s.copy(username = typed.trim())) },
                )
                // The field opens empty: the stored password never shows; leaving it empty keeps it.
                add(
                    rows.text(
                        PASSWORD, iptvText("Password", "Palavra-passe"),
                        if (s.password.isNullOrBlank()) iptvText("Not set", "Por definir") else iptvText("Set (hidden)", "Definida (oculta)"),
                        "", iptvText("New password", "Nova palavra-passe"), "", null, SettingIcon.LOCK,
                    ) { typed -> if (typed.isBlank()) null else save(s.copy(password = typed.trim())) },
                )
            } else {
                add(
                    rows.text(PLAYLIST, iptvText("Playlist", "Lista"), iptvText("An http(s) address or a file's path", "Um endereço http(s) ou o caminho de um ficheiro"), s.playlist, iptvText("Address or path", "Endereço ou caminho"), "https://…/playlist.m3u", null, SettingIcon.VIEW_LIST,
                        check = { if (it.isBlank()) iptvText("The playlist's address", "O endereço da lista") else null },
                    ) { typed -> save(s.copy(playlist = typed.trim())) },
                )
                add(
                    rows.text(GUIDE, iptvText("Guide", "Guia"), iptvText("XMLTV address or path; empty: the one the playlist names", "Endereço ou caminho XMLTV; vazio: o que a lista indica"), s.guide.orEmpty(), iptvText("Address or path", "Endereço ou caminho"), "https://…/epg.xml", iptvText("Use the playlist's", "Usar o da lista"), SettingIcon.ARTICLE,
                        reset = { save(s.copy(guide = null)); null },
                    ) { typed -> save(s.copy(guide = typed.trim().ifEmpty { null })) },
                )
            }
            add(
                rows.toggle(MERGE, s.mergeQualities, iptvText("Merge quality copies", "Juntar cópias de qualidade"), iptvText("'X FHD', 'X HD' and 'X' become one channel, the others tried when a stream fails", "'X FHD', 'X HD' e 'X' ficam um só canal; as outras são tentadas quando uma falha"), SettingIcon.HD) {
                    save(s.copy(mergeQualities = it))
                },
            )
        }
        val channels = buildList {
            val list = groups
            when {
                !s.complete -> Unit
                list != null -> {
                    val chosen = s.groups?.map { it.lowercase() }?.toSet()
                    val options = list.map { SettingCheckOption(it, it, chosen == null || it.lowercase() in chosen) }
                    val shown = options.count { it.checked }
                    val label = if (shown == list.size) iptvText("All", "Todos") else "$shown / ${list.size}"
                    add(
                        rows.checklist(GROUPS, iptvText("Groups", "Grupos"), label, iptvText("The provider's groups Live TV shows", "Os grupos do fornecedor que a TV em direto mostra"), options, SettingIcon.LAYERS) { checked ->
                            save(s.copy(groups = if (checked.size == list.size) null else checked))
                        },
                    )
                }
                groupsError != null -> add(
                    rows.link(GROUPS, iptvText("Groups", "Grupos"), iptvText("Couldn't read the playlist: ", "Não foi possível ler a lista: ") + groupsError, SettingIcon.SYNC_PROBLEM, subtitleLines = 3) {
                        loadGroups(force = true)
                    },
                )
                else -> add(rows.link(GROUPS, iptvText("Groups", "Grupos"), iptvText("Reading the playlist…", "A ler a lista…"), SettingIcon.LAYERS, busy = true) {})
            }
            if (s.complete) {
                add(
                    rows.link(REFRESH, iptvText("Reload channels", "Recarregar canais"), iptvText("Fetch the playlist and guide again", "Voltar a obter a lista e o guia"), SettingIcon.SYNC, busy = refreshing) {
                        refresh()
                    },
                )
            }
        }
        val danger = listOf(
            rows.link(REMOVE, iptvText("Remove source", "Remover fonte"), null, SettingIcon.DELETE_SWEEP, trailing = LinkTrailing.NONE, destructive = true) {
                confirmFirst(
                    REMOVE, iptvText("Remove ${s.name}?", "Remover ${s.name}?"),
                    iptvText("Its channels leave Live TV, and its login is forgotten.", "Os seus canais saem da TV em direto e a conta é esquecida."),
                    iptvText("Remove", "Remover"), destructive = true,
                ) { remove() }
            },
        )
        return listOf(
            SettingsGroup("setup", if (xtream) "Xtream Codes" else "M3U", setup),
            SettingsGroup("channels", iptvText("Channels", "Canais"), channels),
            SettingsGroup("danger", null, danger),
        )
    }

    /** Stores [changed] in place of this source; Live TV follows. Null: no error for a text dialog. */
    private fun save(changed: IptvSourceConfig): String? {
        val registry = registry ?: return null
        source = changed
        publish()
        scope.launch {
            val ok = guarded("saving IPTV source $id") {
                registry.save(registry.sources().map { if (it.id == id) changed else it })
            }
            if (ok) {
                loadGroups()
                session.refreshLiveTv()
            }
        }
        return null
    }

    private fun refresh() {
        val registry = registry ?: return
        refreshing = true
        publish()
        scope.launch {
            try {
                val count = registry.refresh(id)
                message(iptvText("$count channels", "$count canais"))
                groupsFor = null
                loadGroups()
                session.refreshLiveTv()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, e) { "IPTV $id reload failed" }
                message(iptvText("Couldn't load it: ", "Não foi possível carregar: ") + redactIptvUrl(e.message ?: e.toString()), error = true)
            } finally {
                refreshing = false
                publish()
            }
        }
    }

    private fun remove() {
        val registry = registry ?: return
        scope.launch {
            if (guarded("removing IPTV source $id") { registry.remove(id) }) {
                session.refreshLiveTv()
                message(iptvText("Source removed", "Fonte removida"))
            }
        }
    }

    private companion object {
        const val TAG = "IptvSettings"
        const val NAME = "name"
        const val SERVER = "server"
        const val USERNAME = "username"
        const val PASSWORD = "password"
        const val PLAYLIST = "playlist"
        const val GUIDE = "guide"
        const val MERGE = "merge"
        const val GROUPS = "groups"
        const val REFRESH = "refresh"
        const val REMOVE = "remove"

        /** `example.com:8080/` → `http://example.com:8080`. */
        fun normalizeServer(typed: String): String {
            val s = typed.trim().trimEnd('/')
            return if ("://" in s) s else "http://$s"
        }
    }
}
