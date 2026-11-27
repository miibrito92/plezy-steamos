// TiviMate-style channel banner for the live player: logo, number, name and
// group, the programme on now with its progress, and what follows. It shows
// for a few seconds whenever a channel opens or a zap lands, once the
// player's own controls are out of the way. Works for any Live TV source
// (IPTV schedules are in memory; server sources answer one schedule query).
import 'dart:async';

import 'package:flutter/foundation.dart';
import 'package:flutter/material.dart';
import 'package:provider/provider.dart';

import '../i18n/strings.g.dart';
import '../media/ids.dart';
import '../media/media_server_client.dart';
import '../models/livetv_channel.dart';
import '../models/livetv_program.dart';
import '../providers/multi_server_provider.dart';
import '../utils/live_tv_matching.dart';
import '../widgets/optimized_media_image.dart';

String _l(String en, String pt) => LocaleSettings.currentLocale.languageCode == 'pt' ? pt : en;

String _hm(int epochSeconds) {
  final t = DateTime.fromMillisecondsSinceEpoch(epochSeconds * 1000);
  return '${t.hour.toString().padLeft(2, '0')}:${t.minute.toString().padLeft(2, '0')}';
}

class LiveChannelBanner extends StatefulWidget {
  final LiveTvChannel channel;

  /// The player's controls; the banner waits while they are on screen.
  final ValueListenable<bool> controlsVisible;

  final Duration showFor;

  /// Channels a zap is likely to land on next (the guide neighbours); their
  /// logos are loaded ahead so the banner never waits for them.
  final List<LiveTvChannel> neighbours;

  /// Tests: programmes to show instead of querying the channel's server.
  @visibleForTesting
  final List<LiveTvProgram>? programsOverride;

  const LiveChannelBanner({
    super.key,
    required this.channel,
    required this.controlsVisible,
    this.showFor = const Duration(seconds: 7),
    this.neighbours = const [],
    this.programsOverride,
  });

  @override
  State<LiveChannelBanner> createState() => _LiveChannelBannerState();
}

class _LiveChannelBannerState extends State<LiveChannelBanner> {
  bool _pending = true; // a channel arrived that has not been announced yet
  bool _shown = false;
  Timer? _hideTimer;
  Timer? _tick;
  List<LiveTvProgram> _programs = const [];
  MediaServerClient? _client;
  int _loadGeneration = 0;

  String _keyOf(LiveTvChannel c) => '${c.serverId}\u0000${c.liveDvrKey}\u0000${c.key}';

  @override
  void initState() {
    super.initState();
    widget.controlsVisible.addListener(_maybeShow);
    _load();
    WidgetsBinding.instance.addPostFrameCallback((_) {
      _maybeShow();
      if (mounted) _prefetchNeighbours();
    });
  }

  @override
  void didUpdateWidget(LiveChannelBanner old) {
    super.didUpdateWidget(old);
    if (!identical(old.controlsVisible, widget.controlsVisible)) {
      old.controlsVisible.removeListener(_maybeShow);
      widget.controlsVisible.addListener(_maybeShow);
    }
    if (_keyOf(old.channel) != _keyOf(widget.channel)) {
      _pending = true;
      _programs = const [];
      _load();
      WidgetsBinding.instance.addPostFrameCallback((_) {
        _maybeShow();
        if (mounted) _prefetchNeighbours();
      });
    }
  }

  @override
  void dispose() {
    widget.controlsVisible.removeListener(_maybeShow);
    _hideTimer?.cancel();
    _tick?.cancel();
    super.dispose();
  }

  void _maybeShow() {
    if (!mounted) return;
    if (widget.controlsVisible.value) {
      // The controls cover the same area; step aside while they are up.
      if (_shown) setState(() => _shown = false);
      return;
    }
    if (!_pending) return;
    _pending = false;
    setState(() => _shown = true);
    _hideTimer?.cancel();
    _hideTimer = Timer(widget.showFor, () {
      if (mounted) setState(() => _shown = false);
    });
    _tick?.cancel();
    _tick = Timer.periodic(const Duration(seconds: 15), (_) {
      if (mounted && _shown) setState(() {});
    });
  }

  Future<void> _load() async {
    final generation = ++_loadGeneration;
    final channel = widget.channel;
    final override = widget.programsOverride;
    if (override != null) {
      _programs = override;
      return;
    }
    final serverId = channel.serverId;
    if (serverId == null || serverId.isEmpty) return;
    MediaServerClient? client;
    try {
      client = context.read<MultiServerProvider>().getClientForServer(ServerId(serverId));
    } catch (_) {
      client = null;
    }
    if (client == null) return;
    final now = DateTime.now().toUtc();
    try {
      final all = await client.liveTv.fetchSchedule(
        from: now.subtract(const Duration(hours: 4)),
        to: now.add(const Duration(hours: 8)),
      );
      final mine = [
        for (final p in all)
          if (liveTvProgramMatchesChannel(p, channel)) p,
      ]..sort((a, b) => (a.beginsAt ?? 0).compareTo(b.beginsAt ?? 0));
      if (!mounted || generation != _loadGeneration) return;
      setState(() {
        _client = client;
        _programs = mine;
      });
    } catch (_) {
      if (mounted && generation == _loadGeneration) setState(() => _client = client);
    }
  }

  static bool _absolute(String? thumb) =>
      thumb != null && (thumb.startsWith('http://') || thumb.startsWith('https://'));

  /// Same provider for display and prefetch, so a prefetched logo is a cache hit.
  static ImageProvider _logoProvider(String url) => ResizeImage(NetworkImage(url), width: 480, allowUpscaling: false);

  void _prefetchNeighbours() {
    for (final c in widget.neighbours) {
      final thumb = c.thumb;
      if (_absolute(thumb)) unawaited(precacheImage(_logoProvider(thumb!), context, onError: (_, _) {}));
    }
  }

  Widget _logo(LiveTvChannel channel, String title, ThemeData theme) {
    final name = Center(
      child: Text(
        title,
        textAlign: TextAlign.center,
        style: theme.textTheme.titleLarge?.copyWith(color: Colors.white, fontWeight: FontWeight.w700),
      ),
    );
    final thumb = channel.thumb;
    if (thumb == null) return name;
    if (_absolute(thumb)) {
      // IPTV logos are plain URLs (often the local logo server): no generic
      // placeholder while loading, a short fade once the logo is decoded.
      return Image(
        key: ValueKey(thumb),
        image: _logoProvider(thumb),
        fit: BoxFit.contain,
        frameBuilder: (context, child, frame, sync) => sync
            ? child
            : AnimatedOpacity(
                opacity: frame == null ? 0 : 1,
                duration: const Duration(milliseconds: 120),
                child: child,
              ),
        errorBuilder: (context, _, _) => name,
      );
    }
    return OptimizedMediaImage.thumb(
      key: ValueKey(thumb),
      client: _client,
      imagePath: thumb,
      fit: BoxFit.contain,
      fadeInDuration: const Duration(milliseconds: 120),
      placeholder: (context, _) => const SizedBox.shrink(),
    );
  }

  (LiveTvProgram?, LiveTvProgram?) _nowAndNext() {
    final now = DateTime.now().millisecondsSinceEpoch ~/ 1000;
    LiveTvProgram? current;
    LiveTvProgram? next;
    for (final p in _programs) {
      final b = p.beginsAt, e = p.endsAt;
      if (b == null || e == null) continue;
      if (b <= now && now < e) {
        current = p;
      } else if (b >= now && next == null && (current == null || b >= (current.endsAt ?? 0))) {
        next = p;
      }
    }
    return (current, next);
  }

  @override
  Widget build(BuildContext context) {
    final theme = Theme.of(context);
    final channel = widget.channel;
    final (current, next) = _nowAndNext();
    final now = DateTime.now().millisecondsSinceEpoch ~/ 1000;
    final width = MediaQuery.sizeOf(context).width;
    final scale = (width / 1920).clamp(0.6, 1.6);

    double? progress;
    String? remaining;
    if (current?.beginsAt != null && current?.endsAt != null) {
      final total = current!.endsAt! - current.beginsAt!;
      if (total > 0) progress = ((now - current.beginsAt!) / total).clamp(0.0, 1.0);
      final left = ((current.endsAt! - now) / 60).ceil();
      remaining = _l('$left min left', 'faltam $left min');
    }

    final title = channel.title ?? channel.callSign ?? channel.key;
    final group = channel.liveTvSourceTitle ?? channel.lineup;
    final white70 = Colors.white.withValues(alpha: 0.72);

    final banner = Container(
      padding: EdgeInsets.all(20 * scale),
      decoration: BoxDecoration(
        borderRadius: BorderRadius.circular(18 * scale),
        gradient: LinearGradient(
          begin: Alignment.topCenter,
          end: Alignment.bottomCenter,
          colors: [Colors.black.withValues(alpha: 0.78), Colors.black.withValues(alpha: 0.9)],
        ),
        border: Border.all(color: Colors.white.withValues(alpha: 0.08)),
      ),
      child: Row(
        crossAxisAlignment: CrossAxisAlignment.center,
        children: [
          // Logo
          Container(
            width: 200 * scale,
            height: 112 * scale,
            padding: EdgeInsets.all(10 * scale),
            decoration: BoxDecoration(
              color: Colors.white.withValues(alpha: 0.06),
              borderRadius: BorderRadius.circular(12 * scale),
            ),
            child: channel.thumb == null
                ? Center(
                    child: Text(
                      title,
                      textAlign: TextAlign.center,
                      style: theme.textTheme.titleLarge?.copyWith(color: Colors.white, fontWeight: FontWeight.w700),
                    ),
                  )
                : _logo(channel, title, theme),
          ),
          SizedBox(width: 24 * scale),
          Expanded(
            child: Column(
              mainAxisSize: MainAxisSize.min,
              crossAxisAlignment: CrossAxisAlignment.start,
              children: [
                Row(
                  children: [
                    Expanded(
                      child: Row(
                        children: [
                          if (channel.number != null) ...[
                            Text(
                              channel.number!,
                              style: theme.textTheme.titleMedium?.copyWith(
                                color: theme.colorScheme.primary,
                                fontWeight: FontWeight.w800,
                                fontSize: 20 * scale,
                              ),
                            ),
                            SizedBox(width: 12 * scale),
                          ],
                          Flexible(
                            child: Text(
                              title,
                              maxLines: 1,
                              overflow: TextOverflow.ellipsis,
                              style: theme.textTheme.titleMedium?.copyWith(
                                color: Colors.white,
                                fontWeight: FontWeight.w700,
                                fontSize: 20 * scale,
                              ),
                            ),
                          ),
                          if (group != null && group.isNotEmpty) ...[
                            Text(
                              '  ·  ',
                              style: TextStyle(color: white70, fontSize: 18 * scale),
                            ),
                            Text(
                              group,
                              style: TextStyle(color: white70, fontSize: 18 * scale),
                            ),
                          ],
                        ],
                      ),
                    ),
                    Text(
                      _hm(now),
                      style: TextStyle(color: Colors.white, fontSize: 20 * scale, fontWeight: FontWeight.w600),
                    ),
                  ],
                ),
                SizedBox(height: 10 * scale),
                Text(
                  current?.title ?? _l('No guide information', 'Sem informação do guia'),
                  maxLines: 1,
                  overflow: TextOverflow.ellipsis,
                  style: TextStyle(color: Colors.white, fontSize: 30 * scale, fontWeight: FontWeight.w700),
                ),
                if (current != null) ...[
                  SizedBox(height: 8 * scale),
                  Row(
                    children: [
                      Text(
                        '${_hm(current.beginsAt!)} – ${_hm(current.endsAt!)}',
                        style: TextStyle(color: white70, fontSize: 17 * scale),
                      ),
                      SizedBox(width: 14 * scale),
                      Expanded(
                        child: ClipRRect(
                          borderRadius: BorderRadius.circular(4),
                          child: LinearProgressIndicator(
                            value: progress,
                            minHeight: 5 * scale,
                            backgroundColor: Colors.white.withValues(alpha: 0.18),
                            color: theme.colorScheme.primary,
                          ),
                        ),
                      ),
                      if (remaining != null) ...[
                        SizedBox(width: 14 * scale),
                        Text(
                          remaining,
                          style: TextStyle(color: white70, fontSize: 17 * scale),
                        ),
                      ],
                    ],
                  ),
                  if (current.summary != null && current.summary!.trim().isNotEmpty) ...[
                    SizedBox(height: 8 * scale),
                    Text(
                      current.summary!.trim(),
                      maxLines: 2,
                      overflow: TextOverflow.ellipsis,
                      style: TextStyle(color: white70, fontSize: 16 * scale, height: 1.3),
                    ),
                  ],
                ],
                if (next != null) ...[
                  SizedBox(height: 10 * scale),
                  Text.rich(
                    TextSpan(
                      children: [
                        TextSpan(
                          text: '${_l('Next', 'A seguir')}  ',
                          style: TextStyle(color: theme.colorScheme.primary, fontWeight: FontWeight.w700),
                        ),
                        TextSpan(
                          text: '${_hm(next.beginsAt!)}  ',
                          style: TextStyle(color: white70),
                        ),
                        TextSpan(
                          text: next.title,
                          style: const TextStyle(color: Colors.white),
                        ),
                      ],
                    ),
                    maxLines: 1,
                    overflow: TextOverflow.ellipsis,
                    style: TextStyle(fontSize: 17 * scale),
                  ),
                ],
              ],
            ),
          ),
        ],
      ),
    );

    return Positioned(
      left: 48 * scale,
      right: 48 * scale,
      bottom: 40 * scale,
      child: IgnorePointer(
        child: AnimatedSlide(
          offset: _shown ? Offset.zero : const Offset(0, 0.25),
          duration: const Duration(milliseconds: 220),
          curve: Curves.easeOutCubic,
          child: AnimatedOpacity(opacity: _shown ? 1 : 0, duration: const Duration(milliseconds: 220), child: banner),
        ),
      ),
    );
  }
}
