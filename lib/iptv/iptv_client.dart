// IPTV (M3U + XMLTV) as a Live TV source.
//
// An IPTV source is a [MediaServerClient] that only does Live TV. It is never
// registered with the server manager, so libraries, search and home never see
// it; [MultiServerProvider] adds it to the Live TV server list (one entry per
// playlist group, which makes the guide show the groups as sections) and
// resolves its id for playback. Every other server method is unsupported and
// logs its name if something calls it anyway.
//
// Sources are added in Settings → IPTV (stored in the app's preferences) or,
// on Linux, in $XDG_CONFIG_HOME/plezy-plus/iptv.json:
//
//   {"sources": [{"id": "tvprep", "name": "TV",
//                 "playlist": "/path/playlist.m3u", "guide": "/path/epg.xml"},
//                {"id": "x", "type": "xtream", "name": "My IPTV",
//                 "playlist": "http://host:port", "username": "u", "password": "p"}]}
//
// For M3U, playlist/guide may be local paths or http(s) URLs; the guide
// defaults to the playlist's url-tvg header. For Xtream Codes, playlist is the
// server address and the guide defaults to the provider's xmltv.php.
import 'dart:async';
import 'dart:convert';
import 'dart:io';
import 'dart:isolate';

import '../media/ids.dart';
import '../media/live_tv_support.dart';
import '../media/media_backend.dart';
import '../media/media_server_client.dart';
import '../media/media_source_info.dart';
import '../media/server_capabilities.dart';
import '../models/livetv_capture_buffer.dart';
import '../models/livetv_channel.dart';
import '../models/livetv_program.dart';
import '../models/transcode_quality_preset.dart';
import '../services/base_shared_preferences_service.dart';
import '../services/favorite_channels_repository.dart';
import '../utils/app_logger.dart';
import 'iptv_parsers.dart';

/// Group label for playlist entries without a group-title.
const _ungrouped = 'Canais';

enum IptvSourceType { m3u, xtream }

class IptvSourceConfig {
  final String id;
  final String name;
  final IptvSourceType type;

  /// M3U: playlist path or URL. Xtream: server address (http://host:port).
  final String playlist;
  final String? guide;
  final String? username;
  final String? password;

  /// Merge 'X FHD' / 'X HD' / 'X' into one channel (best first, the others
  /// tried in turn if a stream fails).
  final bool mergeQualities;

  /// True for sources added in Settings (editable there); false for iptv.json.
  final bool stored;

  const IptvSourceConfig({
    required this.id,
    required this.name,
    required this.playlist,
    this.type = IptvSourceType.m3u,
    this.guide,
    this.username,
    this.password,
    this.mergeQualities = true,
    this.stored = false,
  });

  static IptvSourceConfig? fromJson(Object? json, {bool stored = false}) {
    if (json is! Map) return null;
    final playlist = (json['playlist'] ?? json['server']) as String?;
    if (playlist == null || playlist.trim().isEmpty) return null;
    final type = json['type'] == 'xtream' ? IptvSourceType.xtream : IptvSourceType.m3u;
    if (type == IptvSourceType.xtream && ((json['username'] as String?)?.isEmpty ?? true)) return null;
    final id = (json['id'] as String?)?.trim();
    final guide = (json['guide'] as String?)?.trim();
    return IptvSourceConfig(
      id: (id == null || id.isEmpty) ? 'iptv' : id,
      name: (json['name'] as String?)?.trim().isNotEmpty == true ? (json['name'] as String).trim() : 'IPTV',
      type: type,
      playlist: playlist.trim(),
      guide: guide == null || guide.isEmpty ? null : guide,
      username: (json['username'] as String?)?.trim(),
      password: json['password'] as String?,
      mergeQualities: json['mergeQualities'] as bool? ?? true,
      stored: stored,
    );
  }

  Map<String, Object?> toJson() => {
    'id': id,
    'name': name,
    if (type == IptvSourceType.xtream) 'type': 'xtream',
    'playlist': playlist,
    if (guide != null) 'guide': guide,
    if (username != null) 'username': username,
    if (password != null) 'password': password,
    'mergeQualities': mergeQualities,
  };

  @override
  bool operator ==(Object other) =>
      other is IptvSourceConfig && jsonEncode(other.toJson()) == jsonEncode(toJson()) && other.stored == stored;

  @override
  int get hashCode => jsonEncode(toJson()).hashCode;
}

// Top-level so the isolate closure captures only its arguments, never a client.
Future<IptvPlaylist> _parseM3uInBackground(String text) => Isolate.run(() => parseM3u(text));

Future<List<IptvProgramme>> _parseXmltvInBackground(String text, Set<String> channels) =>
    Isolate.run(() => parseXmltv(text, channels: channels));

class IptvSourceException implements Exception {
  final String message;
  const IptvSourceException(this.message);
  @override
  String toString() => message;
}

class IptvSourceHttpException extends IptvSourceException {
  final int statusCode;
  const IptvSourceHttpException(this.statusCode, super.message);
}

bool _isRemote(String location) => location.startsWith('http://') || location.startsWith('https://');

/// Reads a local file or downloads a URL as text.
Future<String> _readText(String location) async {
  if (!_isRemote(location)) return File(location).readAsString();
  final client = HttpClient()..connectionTimeout = const Duration(seconds: 20);
  try {
    final uri = Uri.parse(location);
    // Errors name the server only: Xtream URLs carry the login in the query.
    final HttpClientResponse response;
    try {
      final request = await client.getUrl(uri);
      request.headers.set(HttpHeaders.userAgentHeader, 'Plezy');
      response = await request.close().timeout(const Duration(minutes: 2));
    } on SocketException catch (e) {
      throw IptvSourceException('Could not reach ${uri.host} (${e.osError?.message ?? e.message})');
    } on TimeoutException {
      throw IptvSourceException('${uri.host} did not answer in time');
    } on HandshakeException {
      throw IptvSourceException('Secure connection to ${uri.host} failed');
    }
    if (response.statusCode != 200) {
      throw IptvSourceHttpException(response.statusCode, 'HTTP ${response.statusCode} from ${uri.host}');
    }
    final bytes = await response.fold<List<int>>(<int>[], (a, b) => a..addAll(b));
    final isGzip = bytes.length > 2 && bytes[0] == 0x1f && bytes[1] == 0x8b;
    return utf8.decode(isGzip ? gzip.decode(bytes) : bytes, allowMalformed: true);
  } finally {
    client.close(force: true);
  }
}

/// A cheap change marker: modification time for files, a clock for URLs
/// (re-downloaded at most hourly).
Future<String> _versionOf(String location) async {
  if (_isRemote(location)) return 'hour:${DateTime.now().millisecondsSinceEpoch ~/ 3600000}';
  try {
    final stat = await File(location).stat();
    return '${stat.modified.millisecondsSinceEpoch}:${stat.size}';
  } catch (_) {
    return 'missing';
  }
}

/// Serves local logo files to the image loader over loopback. Only files the
/// playlist names are reachable, by index.
class _LogoServer {
  HttpServer? _server;
  final List<String> _paths = [];
  final Map<String, int> _index = {};

  Future<String?> urlFor(String path) async {
    if (!File(path).existsSync()) return null;
    final server = await _ensure();
    if (server == null) return null;
    final i = _index.putIfAbsent(path, () {
      _paths.add(path);
      return _paths.length - 1;
    });
    final ext = path.contains('.') ? path.substring(path.lastIndexOf('.')) : '';
    return 'http://127.0.0.1:${server.port}/logo/$i$ext';
  }

  Future<HttpServer?> _ensure() async {
    if (_server != null) return _server;
    try {
      final server = await HttpServer.bind(InternetAddress.loopbackIPv4, 0);
      server.listen(_handle);
      _server = server;
      return server;
    } catch (e) {
      appLogger.w('IPTV: could not start the local logo server', error: e);
      return null;
    }
  }

  Future<void> _handle(HttpRequest request) async {
    final match = RegExp(r'^/logo/(\d+)').firstMatch(request.uri.path);
    final i = match == null ? null : int.tryParse(match.group(1)!);
    final response = request.response;
    if (i == null || i >= _paths.length) {
      response.statusCode = HttpStatus.notFound;
      await response.close();
      return;
    }
    final path = _paths[i];
    final lower = path.toLowerCase();
    response.headers.contentType = lower.endsWith('.svg')
        ? ContentType('image', 'svg+xml')
        : lower.endsWith('.jpg') || lower.endsWith('.jpeg')
        ? ContentType('image', 'jpeg')
        : ContentType('image', 'png');
    response.headers.set(HttpHeaders.cacheControlHeader, 'max-age=3600');
    try {
      await response.addStream(File(path).openRead());
    } catch (_) {
      response.statusCode = HttpStatus.notFound;
    }
    await response.close();
  }

  Future<void> close() async {
    await _server?.close(force: true);
    _server = null;
  }
}

class _IptvChannel {
  final LiveTvChannel channel;

  /// Stream URLs, best quality first.
  final List<String> urls;
  final String group;

  const _IptvChannel(this.channel, this.urls, this.group);
}

class IptvClient implements MediaServerClient {
  IptvClient(this.config, {FavoriteChannelsRepository? favorites})
    : _favorites = favorites ?? const SharedPreferencesFavoriteChannelsRepository();

  final IptvSourceConfig config;
  final FavoriteChannelsRepository _favorites;
  final _LogoServer _logos = _LogoServer();

  List<_IptvChannel> _channels = const [];
  List<String> _groups = const [];
  String? _playlistVersion;
  String? _guideLocation;
  Future<void>? _loadingChannels;

  List<IptvProgramme> _programmes = const [];
  String? _guideVersion;
  Future<void>? _loadingGuide;

  // ---------------------------------------------------------------- identity

  @override
  ServerId get serverId => ServerId('iptv-${config.id}');

  @override
  String? get serverName => config.name;

  /// Reported as a MediaBrowser backend so placeholder items take the generic
  /// path; this client is never a JellyfinClient, so no Jellyfin API is used.
  @override
  MediaBackend get backend => MediaBackend.jellyfin;

  @override
  ServerCapabilities get capabilities => const ServerCapabilities(liveTv: true, videoTranscoding: false);

  @override
  Object get authenticationSessionId => this;

  @override
  late final LiveTvSupport liveTv = _IptvLiveTv(this);

  @override
  Future<HealthStatus> checkHealth() async => HealthStatus.online;

  @override
  bool get isOfflineMode => false;

  @override
  void setOfflineMode(bool offline) {}

  @override
  String thumbnailUrl(String? path, {int? width, int? height, bool cover = true}) => path ?? '';

  @override
  String externalImageUrl(String url, {int? width, int? height, bool cover = true}) => url;

  @override
  Map<String, String> get streamHeaders => const {};

  @override
  void close() => unawaited(_logos.close());

  @override
  dynamic noSuchMethod(Invocation invocation) {
    appLogger.w('IPTV: unsupported server call ${invocation.memberName} on ${config.name}');
    throw UnsupportedError('IPTV sources only provide Live TV (${invocation.memberName})');
  }

  // ---------------------------------------------------------------- data

  /// Playlist groups in playlist order.
  Future<List<String>> groups() async {
    await _ensureChannels();
    return _groups;
  }

  Future<void> _ensureChannels() async {
    final version = config.type == IptvSourceType.xtream
        ? 'hour:${DateTime.now().millisecondsSinceEpoch ~/ 3600000}'
        : await _versionOf(config.playlist);
    if (version == _playlistVersion && _channels.isNotEmpty) return;
    final inFlight = _loadingChannels;
    if (inFlight != null) return inFlight;
    final load = _loadChannels(version);
    _loadingChannels = load;
    try {
      await load;
    } finally {
      _loadingChannels = null;
    }
  }

  Future<IptvPlaylist> _fetchPlaylist() async {
    if (config.type == IptvSourceType.m3u) return _parseM3uInBackground(await _readText(config.playlist));
    final base = config.playlist.endsWith('/')
        ? config.playlist.substring(0, config.playlist.length - 1)
        : config.playlist;
    final auth =
        'username=${Uri.encodeQueryComponent(config.username ?? '')}&password=${Uri.encodeQueryComponent(config.password ?? '')}';
    final Object? info;
    try {
      info = jsonDecode(await _readText('$base/player_api.php?$auth'));
    } on IptvSourceHttpException catch (e) {
      // Panels answer a bad login with 401/403/404 instead of auth=0.
      if (e.statusCode == 401 || e.statusCode == 403 || e.statusCode == 404) {
        throw const IptvSourceException(
          'The server rejected the username or password (or this is not an Xtream Codes address)',
        );
      }
      rethrow;
    } on FormatException {
      throw const IptvSourceException('This address does not look like an Xtream Codes server');
    }
    final user = info is Map ? info['user_info'] : null;
    if (user is! Map || user['auth'] == 0 || user['auth'] == '0') {
      throw const IptvSourceException('The server rejected the username or password');
    }
    final categories = jsonDecode(await _readText('$base/player_api.php?$auth&action=get_live_categories'));
    final streams = jsonDecode(await _readText('$base/player_api.php?$auth&action=get_live_streams'));
    return xtreamPlaylist(
      categories: categories,
      streams: streams,
      server: base,
      username: config.username ?? '',
      password: config.password ?? '',
    );
  }

  Future<void> _loadChannels(String version) async {
    final playlist = await _fetchPlaylist();
    final channels = <_IptvChannel>[];
    final groups = <String>[];
    final usedKeys = <String>{};

    // Drop section dividers; optionally merge quality variants of one channel.
    final merged = <String, List<IptvPlaylistEntry>>{};
    for (final e in playlist.entries) {
      if (isSectionHeader(e)) continue;
      final (base, _) = splitQuality(e.name);
      final mergeKey = config.mergeQualities ? '${e.group}\u0000${base.toLowerCase()}' : '${merged.length}';
      merged.putIfAbsent(mergeKey, () => []).add(e);
    }

    var position = 0;
    for (final variants in merged.values) {
      variants.sort((a, b) => splitQuality(b.name).$2.compareTo(splitQuality(a.name).$2));
      final e = variants.first;
      position++;
      final title = config.mergeQualities && variants.length > 1 ? splitQuality(e.name).$1 : e.name;
      final group = e.group ?? _ungrouped;
      if (!groups.contains(group)) groups.add(group);
      var key = e.tvgId ?? title;
      if (!usedKeys.add(key)) {
        var n = 2;
        while (!usedKeys.add('$key#$n')) {
          n++;
        }
        key = '$key#$n';
      }
      String? thumb = e.logo;
      if (thumb != null && !_isRemote(thumb)) {
        thumb = await _logos.urlFor(thumb.startsWith('file://') ? Uri.parse(thumb).toFilePath() : thumb);
      }
      channels.add(
        _IptvChannel(
          LiveTvChannel(
            key: key,
            identifier: e.tvgId ?? key,
            title: title,
            callSign: title,
            thumb: thumb,
            number: e.number ?? '$position',
            lineup: group,
            serverId: serverId,
            serverName: config.name,
          ),
          [for (final v in variants) v.url],
          group,
        ),
      );
    }
    _channels = channels;
    _groups = groups;
    _playlistVersion = version;
    _guideLocation = (config.guide?.isNotEmpty ?? false) ? config.guide : playlist.guideUrl;
    appLogger.i('IPTV: ${config.name}: ${channels.length} channels in ${groups.length} groups');
  }

  Future<void> _ensureGuide() async {
    await _ensureChannels();
    final location = _guideLocation;
    if (location == null) return;
    final version = '$location@${await _versionOf(location)}';
    if (version == _guideVersion) return;
    final inFlight = _loadingGuide;
    if (inFlight != null) return inFlight;
    final load = () async {
      final text = await _readText(location);
      final wanted = {for (final c in _channels) c.channel.identifier ?? c.channel.key};
      _programmes = await _parseXmltvInBackground(text, wanted);
      _guideVersion = version;
      appLogger.i('IPTV: ${config.name}: ${_programmes.length} guide programmes');
    }();
    _loadingGuide = load;
    try {
      await load;
    } catch (e) {
      appLogger.w('IPTV: could not load the guide for ${config.name}', error: e);
    } finally {
      _loadingGuide = null;
    }
  }

  _IptvChannel? _channelByKey(String key) {
    for (final c in _channels) {
      if (c.channel.key == key) return c;
    }
    return null;
  }

  LiveTvProgram _toProgram(IptvProgramme p) => LiveTvProgram(
    key: 'iptv:${p.channel}:${p.start}',
    title: p.title.isEmpty ? (p.subtitle ?? '') : p.title,
    summary: p.subtitle == null ? p.description : [p.subtitle, p.description].whereType<String>().join(' — '),
    beginsAt: p.start,
    endsAt: p.stop,
    channelIdentifier: p.channel,
    serverId: serverId,
    serverName: config.name,
  );
}

class _IptvLiveTv implements LiveTvSupport {
  _IptvLiveTv(this._client);

  final IptvClient _client;

  String get _favoritesKey => 'iptv_fav_channels:${_client.config.id}';

  @override
  LiveTvDvrSupport? get dvr => null;

  @override
  Future<bool> isAvailable() async {
    try {
      await _client._ensureChannels();
      return _client._channels.isNotEmpty;
    } catch (e) {
      appLogger.w('IPTV: ${_client.config.name} is unavailable', error: e);
      return false;
    }
  }

  @override
  Future<List<LiveTvChannel>> fetchChannels({String? lineup}) async {
    await _client._ensureChannels();
    return [
      for (final c in _client._channels)
        if (lineup == null || c.group == lineup) c.channel,
    ];
  }

  @override
  Future<List<LiveTvProgram>> fetchSchedule({DateTime? from, DateTime? to}) async {
    await _client._ensureGuide();
    final fromS = from == null ? null : from.millisecondsSinceEpoch ~/ 1000;
    final toS = to == null ? null : to.millisecondsSinceEpoch ~/ 1000;
    return [
      for (final p in _client._programmes)
        if ((fromS == null || p.stop > fromS) && (toS == null || p.start < toS)) _client._toProgram(p),
    ];
  }

  @override
  Future<LiveTvPlaybackSession?> startPlayback(
    String channelKey, {
    String? dvrKey,
    TranscodeQualityPreset quality = TranscodeQualityPreset.original,
  }) async {
    await _client._ensureChannels();
    final c = _client._channelByKey(channelKey);
    if (c == null) {
      appLogger.w('IPTV: unknown channel $channelKey');
      return null;
    }
    return _IptvPlaybackSession(c.urls, 0);
  }

  @override
  Future<String> buildFavoriteChannelSource({String? lineup}) async =>
      'iptv://${_client.config.id}/${Uri.encodeComponent(lineup ?? '')}';

  @override
  String get favoriteStoreKey => 'iptv:${_client.config.id}';

  @override
  FavoriteChannelPersistenceMode get favoritePersistenceMode => FavoriteChannelPersistenceMode.sharedFullList;

  @override
  Future<List<FavoriteChannel>> fetchFavoriteChannels({bool migrate = true, void Function()? checkCurrent}) =>
      _client._favorites.read(key: _favoritesKey, legacyKey: _favoritesKey, migrate: false, checkCurrent: checkCurrent);

  @override
  Future<void> setFavoriteChannels(List<FavoriteChannel> channels, {void Function()? checkCurrent}) =>
      _client._favorites.write(_favoritesKey, channels, checkCurrent: checkCurrent);
}

/// The stream is the provider's URL itself: nothing to negotiate, release or
/// report. mpv opens it directly, and replacing the file on a zap closes the
/// old connection, which single-connection subscriptions rely on.
class _IptvPlaybackSession implements LiveTvPlaybackSession {
  _IptvPlaybackSession(this.urls, this.index);

  final List<String> urls;
  final int index;

  String get url => urls[index];

  @override
  LiveProgramInfo get program => LiveProgramInfo.none;

  @override
  LiveTvBackgroundPolicy get backgroundPolicy => LiveTvBackgroundPolicy.stopAndExit;

  @override
  CaptureBuffer? get captureBuffer => null;

  @override
  List<MediaSubtitleTrack> get subtitleTracks => const [];

  @override
  bool get canTimeShift => false;

  @override
  Future<String?> streamUrlAt({int? offsetSeconds, MediaSubtitleTrack? subtitleTrack}) async =>
      offsetSeconds == null && subtitleTrack == null ? url : null;

  @override
  Future<LiveTimelineUpdate?> reportTimeline({
    required String state,
    required int positionMs,
    required int durationMs,
  }) async => null;

  @override
  Future<void> discard() async {}

  @override
  Future<LiveTvPlaybackSession?> recover({required bool directStream, required bool directStreamAudio}) async {
    // A failed stream moves on to the next quality of the same channel, then
    // wraps back to the best one.
    if (urls.length < 2) return this;
    final next = (index + 1) % urls.length;
    appLogger.i('IPTV: stream failed, trying quality ${next + 1} of ${urls.length}');
    return _IptvPlaybackSession(urls, next);
  }
}

/// The configured IPTV sources, reloaded when the config file changes.
class IptvRegistry {
  IptvRegistry._();

  static final IptvRegistry instance = IptvRegistry._();

  final Map<String, IptvClient> _clients = {};
  String? _configVersion;
  int _storedGeneration = 0;

  static const _prefsKey = 'plezy_plus_iptv_sources';

  /// Sources added in Settings.
  Future<List<IptvSourceConfig>> storedSources() async {
    final prefs = await BaseSharedPreferencesService.sharedCache();
    final raw = prefs.getString(_prefsKey);
    if (raw == null) return const [];
    try {
      final list = jsonDecode(raw);
      if (list is! List) return const [];
      return list.map((j) => IptvSourceConfig.fromJson(j, stored: true)).whereType<IptvSourceConfig>().toList();
    } catch (e) {
      appLogger.w('IPTV: stored sources are unreadable', error: e);
      return const [];
    }
  }

  /// Adds or replaces (by id) a source in Settings.
  Future<void> saveSource(IptvSourceConfig source) async {
    final all = [...await storedSources()];
    final i = all.indexWhere((s) => s.id == source.id);
    if (i >= 0) {
      all[i] = source;
    } else {
      all.add(source);
    }
    await _writeStored(all);
  }

  Future<void> removeSource(String id) async => _writeStored([
    for (final s in await storedSources())
      if (s.id != id) s,
  ]);

  Future<void> _writeStored(List<IptvSourceConfig> sources) async {
    final prefs = await BaseSharedPreferencesService.sharedCache();
    await prefs.setString(_prefsKey, jsonEncode([for (final s in sources) s.toJson()]));
    _storedGeneration++;
  }

  /// Checks a source before it is saved: loads its channel list once.
  static Future<({int channels, int groups})> test(IptvSourceConfig source) async {
    final client = IptvClient(source);
    try {
      final groups = await client.groups();
      return (channels: client._channels.length, groups: groups.length);
    } finally {
      client.close();
    }
  }

  static String get configPath {
    final env = Platform.environment;
    final base = env['XDG_CONFIG_HOME']?.isNotEmpty == true ? env['XDG_CONFIG_HOME']! : '${env['HOME']}/.config';
    return '$base/plezy-plus/iptv.json';
  }

  IptvClient? clientFor(String serverId) => _clients[serverId];

  Future<List<IptvClient>> clients() async {
    final path = Platform.isLinux ? configPath : null;
    final fileVersion = path == null ? 'missing' : await _versionOf(path);
    final version = '$fileVersion/$_storedGeneration';
    if (version != _configVersion) {
      _configVersion = version;
      final configs = <IptvSourceConfig>[...await storedSources()];
      if (path != null && fileVersion != 'missing') {
        try {
          final json = jsonDecode(await File(path).readAsString());
          final sources = json is Map ? json['sources'] : json;
          if (sources is List) configs.addAll(sources.map(IptvSourceConfig.fromJson).whereType<IptvSourceConfig>());
        } catch (e) {
          appLogger.w('IPTV: could not read $path', error: e);
        }
      }
      final next = <String, IptvClient>{};
      for (final c in configs) {
        final id = 'iptv-${c.id}';
        final existing = _clients[id];
        next[id] = existing != null && existing.config == c ? existing : IptvClient(c);
      }
      for (final entry in _clients.entries) {
        if (!identical(next[entry.key], entry.value)) entry.value.close();
      }
      _clients
        ..clear()
        ..addAll(next);
    }
    return _clients.values.toList();
  }

  /// One Live TV entry per playlist group: (serverId, dvrKey, lineup).
  Future<List<({String serverId, String dvrKey, String lineup})>> liveTvEntries() async {
    final out = <({String serverId, String dvrKey, String lineup})>[];
    for (final client in await clients()) {
      if (!await client.liveTv.isAvailable()) continue;
      for (final group in await client.groups()) {
        out.add((serverId: client.serverId, dvrKey: 'iptv:$group', lineup: group));
      }
    }
    return out;
  }
}
