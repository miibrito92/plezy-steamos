import 'dart:convert';
import 'dart:io';

import 'package:flutter_test/flutter_test.dart';
import 'package:plezy/iptv/iptv_client.dart';
import 'package:plezy/iptv/iptv_parsers.dart';
import 'package:plezy/models/livetv_channel.dart';
import 'package:plezy/services/favorite_channels_repository.dart';

const _playlist = '''
#EXTM3U url-tvg="http://example.com/epg.xml"
#EXTINF:-1 tvg-id="sport-tv-1" tvg-chno="29" tvg-name="Sport TV 1" tvg-logo="LOGO" group-title="Desporto",Sport TV 1
http://provider/live/u/p/1.ts
#EXTINF:-1 tvg-id="rtp-1" tvg-chno="1" group-title="Generalistas",RTP 1, a name with a comma
http://provider/live/u/p/2.ts
#EXTINF:-1,No Attributes
http://provider/live/u/p/3.ts
''';

const _guide = '''<?xml version="1.0" encoding="UTF-8"?>
<tv>
  <channel id="sport-tv-1"><display-name>Sport TV 1</display-name></channel>
  <programme start="20261127200000 +0000" stop="20261127220000 +0000" channel="sport-tv-1">
    <title lang="pt">Futebol &amp; Companhia</title><desc>Liga dos Campeões</desc>
  </programme>
  <programme start="20261127210000 +0100" stop="20261127230000 +0100" channel="rtp-1">
    <title>Telejornal</title><sub-title>Edição da noite</sub-title>
  </programme>
  <programme start="20261127200000 +0000" stop="20261127210000 +0000" channel="other">
    <title>Not ours</title>
  </programme>
</tv>
''';

class _MemoryFavorites implements FavoriteChannelsRepository {
  final Map<String, List<FavoriteChannel>> store = {};

  @override
  Future<List<FavoriteChannel>> read({
    required String key,
    required String legacyKey,
    bool migrate = true,
    void Function()? checkCurrent,
  }) async => store[key] ?? const [];

  @override
  Future<void> write(String key, List<FavoriteChannel> channels, {void Function()? checkCurrent}) async =>
      store[key] = channels;
}

void main() {
  group('parseM3u', () {
    test('reads attributes, names with commas and the guide header', () {
      final p = parseM3u(_playlist);
      expect(p.guideUrl, 'http://example.com/epg.xml');
      expect(p.entries, hasLength(3));
      expect(p.entries[0].tvgId, 'sport-tv-1');
      expect(p.entries[0].number, '29');
      expect(p.entries[0].group, 'Desporto');
      expect(p.entries[0].url, 'http://provider/live/u/p/1.ts');
      expect(p.entries[1].name, 'RTP 1, a name with a comma');
      expect(p.entries[2].name, 'No Attributes');
      expect(p.entries[2].group, isNull);
    });
  });

  group('parseXmltv', () {
    test('converts times to UTC, unescapes text and filters channels', () {
      final all = parseXmltv(_guide);
      expect(all, hasLength(3));
      expect(all[0].title, 'Futebol & Companhia');
      expect(all[0].start, DateTime.utc(2026, 11, 27, 20).millisecondsSinceEpoch ~/ 1000);
      // +0100 means 21:00 local is 20:00 UTC.
      expect(all[1].start, DateTime.utc(2026, 11, 27, 20).millisecondsSinceEpoch ~/ 1000);
      expect(all[1].subtitle, 'Edição da noite');
      expect(parseXmltv(_guide, channels: {'sport-tv-1', 'rtp-1'}), hasLength(2));
    });

    test('keeps only programmes overlapping the window', () {
      final from = DateTime.utc(2026, 11, 27, 21, 30).millisecondsSinceEpoch ~/ 1000;
      final got = parseXmltv(_guide, from: from);
      expect(got.map((p) => p.channel), ['sport-tv-1', 'rtp-1']);
    });
  });

  group('IptvClient', () {
    late Directory dir;
    late IptvClient client;

    setUp(() async {
      dir = await Directory.systemTemp.createTemp('iptv_test');
      final logo = File('${dir.path}/logo.png')..writeAsBytesSync([0x89, 0x50, 0x4e, 0x47]);
      File('${dir.path}/playlist.m3u').writeAsStringSync(_playlist.replaceAll('LOGO', logo.path));
      File('${dir.path}/epg.xml').writeAsStringSync(_guide);
      client = IptvClient(
        IptvSourceConfig(id: 'test', name: 'TV', playlist: '${dir.path}/playlist.m3u', guide: '${dir.path}/epg.xml'),
        favorites: _MemoryFavorites(),
      );
    });

    tearDown(() async {
      client.close();
      await dir.delete(recursive: true);
    });

    test('groups channels and filters by lineup', () async {
      expect(await client.groups(), ['Desporto', 'Generalistas', 'Canais']);
      final sport = await client.liveTv.fetchChannels(lineup: 'Desporto');
      expect(sport.single.title, 'Sport TV 1');
      expect(sport.single.serverId, 'iptv-test');
      expect((await client.liveTv.fetchChannels()).length, 3);
    });

    test('serves local logos over loopback', () async {
      final ch = (await client.liveTv.fetchChannels(lineup: 'Desporto')).single;
      expect(ch.thumb, startsWith('http://127.0.0.1:'));
      final http = HttpClient();
      final res = await (await http.getUrl(Uri.parse(ch.thumb!))).close();
      expect(res.statusCode, 200);
      expect(await res.fold<List<int>>([], (a, b) => a..addAll(b)), [0x89, 0x50, 0x4e, 0x47]);
      http.close();
    });

    test('schedules match channel identifiers and the playback URL is the stream', () async {
      final programs = await client.liveTv.fetchSchedule(
        from: DateTime.utc(2026, 11, 27),
        to: DateTime.utc(2026, 11, 28),
      );
      expect(programs.map((p) => p.channelIdentifier).toSet(), {'sport-tv-1', 'rtp-1'});
      final session = await client.liveTv.startPlayback('sport-tv-1');
      expect(await session!.streamUrlAt(), 'http://provider/live/u/p/1.ts');
      expect(await session.streamUrlAt(offsetSeconds: 10), isNull);
      expect(session.canTimeShift, isFalse);
    });

    test('favorites round-trip', () async {
      final fav = FavoriteChannel(source: 'iptv://test/Desporto', id: 'sport-tv-1', title: 'Sport TV 1');
      await client.liveTv.setFavoriteChannels([fav]);
      expect((await client.liveTv.fetchFavoriteChannels()).single.id, 'sport-tv-1');
    });

    test('other server calls are reported as unsupported', () {
      expect(() => client.fetchLibraries(), throwsUnsupportedError);
    });
  });

  group('Xtream and quality merging', () {
    final categories = [
      {'category_id': '2', 'category_name': '⚽️ DESPORTO ⚽️'},
      {'category_id': '1', 'category_name': '✨ PORTUGAL ✨'},
    ];
    final streams = [
      {'stream_id': 11, 'num': 3, 'name': 'SPORT TV 1', 'category_id': '2', 'epg_channel_id': 'SPORT TV1 HD'},
      {'stream_id': 10, 'num': 1, 'name': 'SPORT TV 1 ᶠᴴᴰ', 'category_id': '2', 'epg_channel_id': 'SPORT TV1 HD'},
      {'stream_id': 12, 'num': 2, 'name': 'SPORT TV 1 ᴴᴰ', 'category_id': '2', 'epg_channel_id': 'SPORT TV1 HD'},
      {'stream_id': 20, 'num': 1, 'name': '▶️ INFORMACAO ◀️', 'category_id': '1', 'epg_channel_id': null},
      {
        'stream_id': 21,
        'num': 2,
        'name': 'RTP 1',
        'category_id': '1',
        'epg_channel_id': 'RTP 1 HD',
        'stream_icon': 'http://i/r.png',
      },
    ];

    test('builds a playlist in category order with stream URLs and the guide', () {
      final p = xtreamPlaylist(
        categories: categories,
        streams: streams,
        server: 'http://h:80/',
        username: 'u s',
        password: 'p&w',
      );
      expect(p.entries.first.group, 'DESPORTO');
      expect(p.entries.first.url, 'http://h:80/live/u%20s/p%26w/10.ts');
      expect(p.entries.last.logo, 'http://i/r.png');
      expect(p.guideUrl, 'http://h:80/xmltv.php?username=u%20s&password=p%26w');
    });

    test('quality names and section headers', () {
      expect(splitQuality('SPORT TV 1 ᶠᴴᴰ'), ('SPORT TV 1', 3));
      expect(splitQuality('SPORT TV 1 ᴴᴰ'), ('SPORT TV 1', 2));
      expect(splitQuality('RTP 3 HD'), ('RTP 3', 2));
      expect(splitQuality('SIC'), ('SIC', 1));
      expect(isSectionHeader(const IptvPlaylistEntry(name: '▶️ INFORMACAO ◀️', url: 'x')), isTrue);
      expect(isSectionHeader(const IptvPlaylistEntry(name: 'E! ENTERTAINMENT', url: 'x')), isFalse);
    });

    test('a client merges variants, skips dividers and falls back through qualities', () async {
      final dir = await Directory.systemTemp.createTemp('iptv_merge');
      final p = xtreamPlaylist(
        categories: categories,
        streams: streams,
        server: 'http://h',
        username: 'u',
        password: 'p',
      );
      final m3u = StringBuffer('#EXTM3U\n');
      for (final e in p.entries) {
        m3u.writeln('#EXTINF:-1 tvg-id="${e.tvgId ?? ''}" group-title="${e.group}",${e.name}');
        m3u.writeln(e.url);
      }
      File('${dir.path}/x.m3u').writeAsStringSync(m3u.toString());
      final client = IptvClient(
        IptvSourceConfig(id: 'm', name: 'M', playlist: '${dir.path}/x.m3u'),
        favorites: _MemoryFavorites(),
      );
      final channels = await client.liveTv.fetchChannels();
      expect(channels.map((c) => c.title), ['SPORT TV 1', 'RTP 1']);
      final session = (await client.liveTv.startPlayback(channels.first.key))!;
      expect(await session.streamUrlAt(), 'http://h/live/u/p/10.ts');
      final second = (await session.recover(directStream: true, directStreamAudio: true))!;
      expect(await second.streamUrlAt(), 'http://h/live/u/p/12.ts');
      final third = (await second.recover(directStream: true, directStreamAudio: true))!;
      expect(await third.streamUrlAt(), 'http://h/live/u/p/11.ts');
      client.close();
      await dir.delete(recursive: true);
    });

    test('stored config round-trips through JSON', () {
      const c = IptvSourceConfig(
        id: 's1',
        name: 'Mine',
        type: IptvSourceType.xtream,
        playlist: 'http://h:8080',
        username: 'u',
        password: 'p',
        mergeQualities: false,
        stored: true,
      );
      final back = IptvSourceConfig.fromJson(jsonDecode(jsonEncode(c.toJson())), stored: true)!;
      expect(back, c);
      expect(
        IptvSourceConfig.fromJson({'type': 'xtream', 'playlist': 'http://h'}),
        isNull,
        reason: 'username required',
      );
    });
  });

  test('config parsing accepts a list or an object', () {
    final c = IptvSourceConfig.fromJson(jsonDecode('{"playlist": "/x.m3u"}'));
    expect(c!.id, 'iptv');
    expect(c.name, 'IPTV');
    expect(IptvSourceConfig.fromJson(jsonDecode('{"name": "no playlist"}')), isNull);
  });
}
