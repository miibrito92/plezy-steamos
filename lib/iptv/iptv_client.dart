// IPTV (M3U + XMLTV) as a Live TV source.
//
// An IPTV source is a [MediaServerClient] that only does Live TV. It is never
// registered with the server manager, so libraries, search and home never see
// it; [MultiServerProvider] adds it to the Live TV server list (one entry per
// playlist group, which makes the guide show the groups as sections) and
// resolves its id for playback. Every other server method is unsupported and
// logs its name if something calls it anyway.
//
// Sources are configured in $XDG_CONFIG_HOME/plezy-plus/iptv.json:
//
//   {"sources": [{"id": "tvprep", "name": "TV",
//                 "playlist": "/path/playlist.m3u", "guide": "/path/epg.xml"}]}
//
// playlist/guide may be local paths or http(s) URLs; guide defaults to the
// playlist's url-tvg header.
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
import '../services/favorite_channels_repository.dart';
import '../utils/app_logger.dart';
import 'iptv_parsers.dart';

/// Group label for playlist entries without a group-title.
const _ungrouped = 'Canais';

class IptvSourceConfig {
  final String id;
  final String name;
  final String playlist;
  final String? guide;

  const IptvSourceConfig({required this.id, required this.name, required this.playlist, this.guide});

  static IptvSourceConfig? fromJson(Object? json) {
    if (json is! Map) return null;
    final playlist = json['playlist'];
    if (playlist is! String || playlist.trim().isEmpty) return null;
    final id = (json['id'] as String?)?.trim();
    return IptvSourceConfig(
      id: (id == null || id.isEmpty) ? 'iptv' : id,
      name: (json['name'] as String?)?.trim().isNotEmpty == true ? (json['name'] as String).trim() : 'IPTV',
      playlist: playlist.trim(),
      guide: (json['guide'] as String?)?.trim(),
    );
  }

  @override
  bool operator ==(Object other) =>
      other is IptvSourceConfig &&
      other.id == id &&
      other.name == name &&
      other.playlist == playlist &&
      other.guide == guide;

  @override
  int get hashCode => Object.hash(id, name, playlist, guide);
}

// Top-level so the isolate closure captures only its arguments, never a client.
Future<IptvPlaylist> _parseM3uInBackground(String text) => Isolate.run(() => parseM3u(text));

Future<List<IptvProgramme>> _parseXmltvInBackground(String text, Set<String> channels) =>
    Isolate.run(() => parseXmltv(text, channels: channels));

bool _isRemote(String location) => location.startsWith('http://') || location.startsWith('https://');

/// Reads a local file or downloads a URL as text.
Future<String> _readText(String location) async {
  if (!_isRemote(location)) return File(location).readAsString();
  final client = HttpClient()..connectionTimeout = const Duration(seconds: 20);
  try {
    final request = await client.getUrl(Uri.parse(location));
    request.headers.set(HttpHeaders.userAgentHeader, 'Plezy');
    final response = await request.close().timeout(const Duration(minutes: 2));
    if (response.statusCode != 200) throw HttpException('HTTP ${response.statusCode}', uri: Uri.parse(location));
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
  final String url;
  final String group;

  const _IptvChannel(this.channel, this.url, this.group);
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
    final version = await _versionOf(config.playlist);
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

  Future<void> _loadChannels(String version) async {
    final text = await _readText(config.playlist);
    final playlist = await _parseM3uInBackground(text);
    final channels = <_IptvChannel>[];
    final groups = <String>[];
    final usedKeys = <String>{};
    var position = 0;
    for (final e in playlist.entries) {
      position++;
      final group = e.group ?? _ungrouped;
      if (!groups.contains(group)) groups.add(group);
      var key = e.tvgId ?? e.name;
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
            title: e.name,
            callSign: e.name,
            thumb: thumb,
            number: e.number ?? '$position',
            lineup: group,
            serverId: serverId,
            serverName: config.name,
          ),
          e.url,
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
    return _IptvPlaybackSession(c.url);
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
  _IptvPlaybackSession(this.url);

  final String url;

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
  Future<LiveTvPlaybackSession?> recover({required bool directStream, required bool directStreamAudio}) async => this;
}

/// The configured IPTV sources, reloaded when the config file changes.
class IptvRegistry {
  IptvRegistry._();

  static final IptvRegistry instance = IptvRegistry._();

  final Map<String, IptvClient> _clients = {};
  String? _configVersion;

  static String get configPath {
    final env = Platform.environment;
    final base = env['XDG_CONFIG_HOME']?.isNotEmpty == true ? env['XDG_CONFIG_HOME']! : '${env['HOME']}/.config';
    return '$base/plezy-plus/iptv.json';
  }

  IptvClient? clientFor(String serverId) => _clients[serverId];

  Future<List<IptvClient>> clients() async {
    if (!Platform.isLinux) return const [];
    final path = configPath;
    final version = await _versionOf(path);
    if (version != _configVersion) {
      _configVersion = version;
      final configs = <IptvSourceConfig>[];
      if (version != 'missing') {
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
