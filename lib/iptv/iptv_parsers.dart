// Playlist (M3U) and guide (XMLTV) parsing for IPTV sources.
//
// Both parsers are plain functions over strings so they can run in a
// background isolate (see IptvSourceData.load) and be unit tested directly.

/// One channel line of an extended M3U playlist.
class IptvPlaylistEntry {
  final String name;
  final String url;
  final String? tvgId;
  final String? tvgName;
  final String? logo;
  final String? group;
  final String? number;

  const IptvPlaylistEntry({
    required this.name,
    required this.url,
    this.tvgId,
    this.tvgName,
    this.logo,
    this.group,
    this.number,
  });
}

class IptvPlaylist {
  final List<IptvPlaylistEntry> entries;

  /// The guide named in the `#EXTM3U url-tvg="..."` header, if any.
  final String? guideUrl;

  const IptvPlaylist(this.entries, {this.guideUrl});
}

/// One programme from an XMLTV guide, times in epoch seconds.
class IptvProgramme {
  final String channel;
  final int start;
  final int stop;
  final String title;
  final String? subtitle;
  final String? description;
  final String? category;

  const IptvProgramme({
    required this.channel,
    required this.start,
    required this.stop,
    required this.title,
    this.subtitle,
    this.description,
    this.category,
  });
}

final _attribute = RegExp(r'([A-Za-z0-9_-]+)="([^"]*)"');

String? _nonEmpty(String? s) {
  final t = s?.trim();
  return t == null || t.isEmpty ? null : t;
}

IptvPlaylist parseM3u(String text) {
  final entries = <IptvPlaylistEntry>[];
  String? guideUrl;
  Map<String, String>? pendingAttrs;
  String? pendingName;
  String? pendingGroup;

  for (final raw in text.split(RegExp(r'\r?\n'))) {
    final line = raw.trim();
    if (line.isEmpty) continue;
    if (line.startsWith('#EXTM3U')) {
      final attrs = {for (final m in _attribute.allMatches(line)) m.group(1)!: m.group(2)!};
      guideUrl = _nonEmpty(attrs['url-tvg'] ?? attrs['x-tvg-url']);
      continue;
    }
    if (line.startsWith('#EXTINF')) {
      // Attributes sit between "#EXTINF:-1" and the comma that starts the name;
      // quoted values may themselves contain commas.
      final header = line.substring(line.indexOf(':') + 1);
      var inQuotes = false;
      var split = -1;
      for (var i = 0; i < header.length; i++) {
        final c = header[i];
        if (c == '"') inQuotes = !inQuotes;
        if (c == ',' && !inQuotes) {
          split = i;
          break;
        }
      }
      final attrPart = split < 0 ? header : header.substring(0, split);
      pendingAttrs = {for (final m in _attribute.allMatches(attrPart)) m.group(1)!.toLowerCase(): m.group(2)!};
      pendingName = split < 0 ? null : header.substring(split + 1).trim();
      continue;
    }
    if (line.startsWith('#EXTGRP:')) {
      pendingGroup = _nonEmpty(line.substring('#EXTGRP:'.length));
      continue;
    }
    if (line.startsWith('#')) continue;

    // A URL line closes the pending entry.
    if (pendingAttrs != null) {
      final attrs = pendingAttrs;
      final name = _nonEmpty(pendingName) ?? _nonEmpty(attrs['tvg-name']) ?? line;
      entries.add(
        IptvPlaylistEntry(
          name: name,
          url: line,
          tvgId: _nonEmpty(attrs['tvg-id']),
          tvgName: _nonEmpty(attrs['tvg-name']),
          logo: _nonEmpty(attrs['tvg-logo']),
          group: _nonEmpty(attrs['group-title']) ?? pendingGroup,
          number: _nonEmpty(attrs['tvg-chno'] ?? attrs['channel-number']),
        ),
      );
    }
    pendingAttrs = null;
    pendingName = null;
    pendingGroup = null;
  }
  return IptvPlaylist(entries, guideUrl: guideUrl);
}

final _programme = RegExp(r'<programme\b([^>]*)>(.*?)</programme>', dotAll: true);
final _timeValue = RegExp(r'^(\d{4})(\d{2})(\d{2})(\d{2})(\d{2})(\d{2})?\s*([+-]\d{4})?');

/// XMLTV time ("20261127083000 +0000") to epoch seconds; null if unreadable.
int? parseXmltvTime(String? value) {
  if (value == null) return null;
  final m = _timeValue.firstMatch(value.trim());
  if (m == null) return null;
  final utc = DateTime.utc(
    int.parse(m.group(1)!),
    int.parse(m.group(2)!),
    int.parse(m.group(3)!),
    int.parse(m.group(4)!),
    int.parse(m.group(5)!),
    int.tryParse(m.group(6) ?? '0') ?? 0,
  );
  var seconds = utc.millisecondsSinceEpoch ~/ 1000;
  final offset = m.group(7);
  if (offset != null) {
    final sign = offset.startsWith('-') ? -1 : 1;
    final hours = int.parse(offset.substring(1, 3));
    final minutes = int.parse(offset.substring(3, 5));
    seconds -= sign * (hours * 3600 + minutes * 60);
  }
  return seconds;
}

String _unescapeXml(String s) {
  if (!s.contains('&')) return s;
  return s.replaceAllMapped(RegExp(r'&(#x[0-9a-fA-F]+|#[0-9]+|amp|lt|gt|quot|apos);'), (m) {
    final e = m.group(1)!;
    switch (e) {
      case 'amp':
        return '&';
      case 'lt':
        return '<';
      case 'gt':
        return '>';
      case 'quot':
        return '"';
      case 'apos':
        return "'";
    }
    final code = e.startsWith('#x') ? int.tryParse(e.substring(2), radix: 16) : int.tryParse(e.substring(1));
    return code == null ? m.group(0)! : String.fromCharCode(code);
  });
}

String? _childText(String body, String tag) {
  final m = RegExp('<$tag\\b[^>]*>(.*?)</$tag>', dotAll: true).firstMatch(body);
  if (m == null) return null;
  final text = m.group(1)!.replaceAll(RegExp(r'<!\[CDATA\[|\]\]>'), '');
  return _nonEmpty(_unescapeXml(text));
}

/// Programmes for the given channel ids (all when [channels] is null) that
/// overlap [from]..[to] (epoch seconds; open-ended when null).
List<IptvProgramme> parseXmltv(String text, {Set<String>? channels, int? from, int? to}) {
  final out = <IptvProgramme>[];
  for (final m in _programme.allMatches(text)) {
    final attrs = {for (final a in _attribute.allMatches(m.group(1)!)) a.group(1)!: a.group(2)!};
    final channel = attrs['channel'];
    if (channel == null || (channels != null && !channels.contains(_unescapeXml(channel)))) continue;
    final start = parseXmltvTime(attrs['start']);
    final stop = parseXmltvTime(attrs['stop']);
    if (start == null || stop == null || stop <= start) continue;
    if (from != null && stop <= from) continue;
    if (to != null && start >= to) continue;
    final body = m.group(2)!;
    out.add(
      IptvProgramme(
        channel: _unescapeXml(channel),
        start: start,
        stop: stop,
        title: _childText(body, 'title') ?? '',
        subtitle: _childText(body, 'sub-title'),
        description: _childText(body, 'desc'),
        category: _childText(body, 'category'),
      ),
    );
  }
  return out;
}
