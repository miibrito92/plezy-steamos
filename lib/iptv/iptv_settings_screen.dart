// Settings → IPTV: add, edit and remove IPTV sources (Xtream Codes logins or
// M3U playlists). Text is chosen by app language here instead of through the
// app's translation files, which keeps this addition self-contained.
import 'package:flutter/material.dart';
import 'package:material_symbols_icons/symbols.dart';
import 'package:provider/provider.dart';

import '../focus/focusable_button.dart';
import '../focus/focusable_text_field.dart';
import '../i18n/strings.g.dart';
import '../mixins/controller_disposer_mixin.dart';
import '../providers/multi_server_provider.dart';
import '../screens/settings/async_form_state_mixin.dart';
import '../widgets/app_icon.dart';
import '../widgets/focused_scroll_scaffold.dart';
import '../widgets/loading_indicator_box.dart';
import '../widgets/setting_tile.dart';
import '../widgets/settings_section.dart';
import 'iptv_client.dart';

String _l(String en, String pt) => LocaleSettings.currentLocale.languageCode == 'pt' ? pt : en;

/// Subtitle for the Settings entry.
String iptvSettingsSubtitle() => _l('Xtream Codes accounts and M3U playlists', 'Contas Xtream Codes e listas M3U');

void _refreshLiveTv(BuildContext context) {
  try {
    context.read<MultiServerProvider>().checkLiveTvAvailability();
  } catch (_) {
    // Live TV picks the change up on its next check.
  }
}

class IptvSettingsScreen extends StatefulWidget {
  const IptvSettingsScreen({super.key});

  @override
  State<IptvSettingsScreen> createState() => _IptvSettingsScreenState();
}

class _IptvSettingsScreenState extends State<IptvSettingsScreen> {
  List<IptvSourceConfig> _sources = const [];
  bool _loaded = false;

  @override
  void initState() {
    super.initState();
    _reload();
  }

  Future<void> _reload() async {
    final clients = await IptvRegistry.instance.clients();
    if (!mounted) return;
    setState(() {
      _sources = [for (final c in clients) c.config];
      _loaded = true;
    });
  }

  Future<void> _open(IptvSourceConfig? existing, IptvSourceType type) async {
    final changed = await Navigator.of(context).push<bool>(
      MaterialPageRoute(
        builder: (_) => IptvSourceEditScreen(existing: existing, type: type),
      ),
    );
    if (changed == true) await _reload();
  }

  String _describe(IptvSourceConfig s) {
    final kind = s.type == IptvSourceType.xtream ? 'Xtream Codes' : 'M3U';
    final where = s.type == IptvSourceType.xtream ? Uri.tryParse(s.playlist)?.host ?? s.playlist : s.playlist;
    final origin = s.stored ? '' : ' · iptv.json';
    return '$kind · $where$origin';
  }

  @override
  Widget build(BuildContext context) {
    final theme = Theme.of(context);
    return FocusedScrollScaffold(
      title: const Text('IPTV'),
      slivers: [
        SliverToBoxAdapter(
          child: Padding(
            padding: const EdgeInsets.fromLTRB(16, 8, 16, 8),
            child: Text(
              _l(
                'IPTV channels appear in Live TV, one section per group. Use the folder button there to pick a group.',
                'Os canais IPTV aparecem em TV ao Vivo, uma secção por grupo. Use o botão da pasta para escolher um grupo.',
              ),
              style: theme.textTheme.bodyMedium,
            ),
          ),
        ),
        SliverToBoxAdapter(
          child: SettingsGroup(
            title: _l('Your playlists', 'As suas listas'),
            children: [
              if (_loaded && _sources.isEmpty)
                Padding(
                  padding: const EdgeInsets.all(16),
                  child: Text(_l('No IPTV playlists yet.', 'Ainda não há listas IPTV.')),
                ),
              for (final s in _sources)
                SettingNavigationTile(
                  icon: s.type == IptvSourceType.xtream ? Symbols.live_tv_rounded : Symbols.playlist_play_rounded,
                  title: s.name,
                  subtitle: _describe(s),
                  onTap: s.stored ? () => _open(s, s.type) : null,
                ),
            ],
          ),
        ),
        SliverToBoxAdapter(
          child: SettingsGroup(
            title: _l('Add', 'Adicionar'),
            children: [
              SettingNavigationTile(
                icon: Symbols.add_link_rounded,
                title: _l('Add Xtream Codes account', 'Adicionar conta Xtream Codes'),
                subtitle: _l(
                  'Server address, username and password',
                  'Endereço do servidor, utilizador e palavra-passe',
                ),
                onTap: () => _open(null, IptvSourceType.xtream),
              ),
              SettingNavigationTile(
                icon: Symbols.playlist_add_rounded,
                title: _l('Add M3U playlist', 'Adicionar lista M3U'),
                subtitle: _l('Playlist link and optional guide (XMLTV)', 'Link da lista e guia opcional (XMLTV)'),
                onTap: () => _open(null, IptvSourceType.m3u),
              ),
            ],
          ),
        ),
      ],
    );
  }
}

class IptvSourceEditScreen extends StatefulWidget {
  final IptvSourceConfig? existing;
  final IptvSourceType type;

  const IptvSourceEditScreen({super.key, this.existing, required this.type});

  @override
  State<IptvSourceEditScreen> createState() => _IptvSourceEditScreenState();
}

class _IptvSourceEditScreenState extends State<IptvSourceEditScreen> with AsyncFormStateMixin, ControllerDisposerMixin {
  late final _name = createTextEditingController(text: widget.existing?.name ?? '');
  late final _address = createTextEditingController(text: widget.existing?.playlist ?? '');
  late final _username = createTextEditingController(text: widget.existing?.username ?? '');
  late final _password = createTextEditingController(text: widget.existing?.password ?? '');
  late final _guide = createTextEditingController(text: widget.existing?.guide ?? '');
  late bool _merge = widget.existing?.mergeQualities ?? true;
  final _formKey = GlobalKey<FormState>();
  final _focus = List.generate(8, (i) => FocusNode(debugLabel: 'IptvEdit:$i'));
  String? _result;

  bool get _xtream => widget.type == IptvSourceType.xtream;

  @override
  void dispose() {
    for (final f in _focus) {
      f.dispose();
    }
    super.dispose();
  }

  String? _required(String? v) => (v == null || v.trim().isEmpty) ? t.addServer.required : null;

  String? _validateAddress(String? v) {
    final value = v?.trim() ?? '';
    if (value.isEmpty) return t.addServer.required;
    if (_xtream && !value.startsWith('http://') && !value.startsWith('https://')) {
      return _l('Start with http:// or https://', 'Comece por http:// ou https://');
    }
    return null;
  }

  IptvSourceConfig _config() {
    var address = _address.text.trim();
    if (_xtream) {
      // Accept a pasted get.php / player_api.php link and keep the server part.
      final uri = Uri.tryParse(address);
      if (uri != null && uri.hasAuthority) {
        address = uri.replace(path: '', query: null, fragment: null).toString();
        if (address.endsWith('?')) address = address.substring(0, address.length - 1);
        if (_username.text.trim().isEmpty && uri.queryParameters['username'] != null) {
          _username.text = uri.queryParameters['username']!;
          _password.text = uri.queryParameters['password'] ?? '';
        }
      }
    }
    final name = _name.text.trim();
    return IptvSourceConfig(
      id: widget.existing?.id ?? 'src${DateTime.now().millisecondsSinceEpoch}',
      name: name.isEmpty ? (_xtream ? (Uri.tryParse(address)?.host ?? 'IPTV') : 'IPTV') : name,
      type: widget.type,
      playlist: address,
      username: _xtream ? _username.text.trim() : null,
      password: _xtream ? _password.text : null,
      guide: _guide.text.trim().isEmpty ? null : _guide.text.trim(),
      mergeQualities: _merge,
      stored: true,
    );
  }

  Future<void> _save() async {
    if (!(_formKey.currentState?.validate() ?? false)) return;
    final config = _config();
    final ok = await runAsync<bool>(
      () async {
        final found = await IptvRegistry.test(config);
        if (found.channels == 0) {
          throw IptvSourceException(_l('No channels found', 'Nenhum canal encontrado'));
        }
        await IptvRegistry.instance.saveSource(config);
        if (mounted) {
          setState(
            () => _result = _l(
              '${found.channels} channels in ${found.groups} groups',
              '${found.channels} canais em ${found.groups} grupos',
            ),
          );
        }
        return true;
      },
      errorMapper: (e) {
        // Only our own messages are shown verbatim; anything else could quote
        // a URL that carries the login.
        final detail = e is IptvSourceException ? e.message : e.runtimeType.toString();
        return _l('Could not load the playlist: $detail', 'Não foi possível carregar a lista: $detail');
      },
    );
    if (ok == true && mounted) {
      _refreshLiveTv(context);
      Navigator.of(context).pop(true);
    }
  }

  Future<void> _delete() async {
    final existing = widget.existing;
    if (existing == null) return;
    await IptvRegistry.instance.removeSource(existing.id);
    if (!mounted) return;
    _refreshLiveTv(context);
    Navigator.of(context).pop(true);
  }

  Widget _field(
    int i,
    TextEditingController c,
    String label,
    IconData icon, {
    String? Function(String?)? validator,
    bool obscure = false,
    TextInputType? keyboard,
  }) {
    return Padding(
      padding: const EdgeInsets.only(bottom: 16),
      child: FocusableTextFormField(
        controller: c,
        focusNode: _focus[i],
        tvTextInputPresentation: TvTextInputPresentation.flutterOverlay,
        autofocus: i == 0,
        keyboardType: keyboard,
        obscureText: obscure,
        autocorrect: false,
        enableSuggestions: false,
        enabled: !busy,
        onNavigateDown: () => _focus[i + 1].requestFocus(),
        onNavigateUp: i == 0 ? null : () => _focus[i - 1].requestFocus(),
        decoration: InputDecoration(labelText: label, prefixIcon: AppIcon(icon, fill: 1)),
        validator: validator,
      ),
    );
  }

  @override
  Widget build(BuildContext context) {
    final theme = Theme.of(context);
    final title = widget.existing != null
        ? widget.existing!.name
        : _xtream
        ? _l('Xtream Codes account', 'Conta Xtream Codes')
        : _l('M3U playlist', 'Lista M3U');
    final fields = <Widget>[
      _field(0, _name, _l('Name (optional)', 'Nome (opcional)'), Symbols.label_rounded),
      if (_xtream) ...[
        _field(
          1,
          _address,
          _l('Server address (http://host:port)', 'Endereço do servidor (http://host:porta)'),
          Symbols.dns_rounded,
          validator: _validateAddress,
          keyboard: TextInputType.url,
        ),
        _field(2, _username, _l('Username', 'Utilizador'), Symbols.person_rounded, validator: _required),
        _field(3, _password, _l('Password', 'Palavra-passe'), Symbols.key_rounded, validator: _required, obscure: true),
      ] else ...[
        _field(
          1,
          _address,
          _l('Playlist link or file path', 'Link ou caminho da lista'),
          Symbols.link_rounded,
          validator: _validateAddress,
          keyboard: TextInputType.url,
        ),
        // Keep focus indexes contiguous: 2 and 3 are unused for M3U.
      ],
      _field(
        _xtream ? 4 : 2,
        _guide,
        _xtream
            ? _l(
                'Guide link (optional, default: the provider\'s)',
                'Link do guia (opcional, por omissão o do fornecedor)',
              )
            : _l('Guide link (XMLTV, optional)', 'Link do guia (XMLTV, opcional)'),
        Symbols.calendar_month_rounded,
        keyboard: TextInputType.url,
      ),
    ];
    final next = _xtream ? 5 : 3;
    return FocusedScrollScaffold(
      title: Text(title),
      slivers: [
        SliverPadding(
          padding: const EdgeInsets.all(16),
          sliver: SliverToBoxAdapter(
            child: Form(
              key: _formKey,
              child: Column(
                crossAxisAlignment: CrossAxisAlignment.stretch,
                children: [
                  ...fields,
                  FocusableButton(
                    focusNode: _focus[next],
                    useBackgroundFocus: true,
                    onPressed: busy ? null : () => setState(() => _merge = !_merge),
                    child: CheckboxListTile(
                      value: _merge,
                      onChanged: busy ? null : (v) => setState(() => _merge = v ?? true),
                      title: Text(_l('Merge HD/FHD versions of a channel', 'Juntar versões HD/FHD do mesmo canal')),
                      subtitle: Text(
                        _l(
                          'Plays the best one and falls back to the others if it fails',
                          'Reproduz a melhor e recorre às outras se falhar',
                        ),
                      ),
                    ),
                  ),
                  const SizedBox(height: 16),
                  FocusableButton(
                    focusNode: _focus[next + 1],
                    useBackgroundFocus: true,
                    onPressed: busy ? null : _save,
                    child: FilledButton.icon(
                      onPressed: busy ? null : _save,
                      icon: busy ? const LoadingIndicatorBox() : const AppIcon(Symbols.save_rounded, fill: 1),
                      label: Text(t.common.save),
                    ),
                  ),
                  if (widget.existing != null) ...[
                    const SizedBox(height: 12),
                    FocusableButton(
                      focusNode: _focus[next + 2],
                      useBackgroundFocus: true,
                      onPressed: busy ? null : _delete,
                      child: OutlinedButton.icon(
                        onPressed: busy ? null : _delete,
                        icon: const AppIcon(Symbols.delete_rounded),
                        label: Text(t.common.delete),
                      ),
                    ),
                  ],
                  if (_result != null) ...[const SizedBox(height: 12), Text(_result!)],
                  ...buildInlineError(theme),
                ],
              ),
            ),
          ),
        ),
      ],
    );
  }
}
