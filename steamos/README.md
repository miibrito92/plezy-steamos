# plezy-plus (the updater)

Keeps a patched [Plezy](https://github.com/edde746/plezy) installed in `~/AppImages/Plezy`
(where the Steam shortcut launches it) and rebuilds it for every upstream release.

## Patches (`patches/`, applied in order with `git am -3`)

| Patch | Why |
|---|---|
| `0001` X11/XWayland video fallback | Since 2.14.0 Plezy only shows video on a native Wayland plane. Steam Game Mode (gamescope) gives apps XWayland only, so video never started. This brings back upstream's own Flutter-texture renderer (`9cdfe759`) as an automatic fallback. SDR only on that path; desktop Wayland keeps the plane and HDR. |
| `0002` Sidebar and resting pointer | gamescope parks its hidden cursor at the left edge, which opened the sidebar at launch. The rail now opens on pointer movement only. |
| `0003` IPTV playlists | M3U + XMLTV as a Live TV source, configured in `~/.config/plezy-plus/iptv.json`. One Live TV entry per playlist group, so the guide shows the groups as sections. Streams play the provider URL directly. Code in `lib/iptv/`. |
| `0004` Groups and zapping | Live TV group picker (folder button) narrows the guide to one group; Up/Down zap channels while watching with the controls hidden, inside the chosen group. |
| `0005` Xtream Codes + Settings → IPTV | Add/edit/remove Xtream logins and M3U playlists in the app (Settings → Connections → IPTV); HD/FHD variants merge into one channel with fallback. |
| `0006` Channel banner | TiviMate-style info banner (logo, number, group, now/next with progress) for 7 s on channel open and zap. |

## How a build is made

1. Upstream release tag + patches, in a separate build clone at `~/.local/share/plezy-plus/src`
   (branch `build-<version>`; override with `PLEZY_PLUS_SRC`). Your working copy is never touched.
2. Flutter version from the release's CI (`FLUTTER_VERSION`), cached in `~/.local/share/plezy-plus/flutter-<ver>`.
3. Plezy's pinned, checksum-verified libmpv (`scripts/fetch_linux_libmpv.py`).
4. `flutter build linux --release`.
5. The **official** `plezy-linux-x64.tar.gz` for that release, with only `plezy` (native runner)
   and `lib/libapp.so` (Dart app) replaced. All bundled libraries stay official.
6. Checks: version matches, the fallback is present, every library resolves.
7. Install with the previous build kept in `.plezy-previous`. Skipped while Plezy is open.

Failures (a patch that no longer applies, a build error) leave the installed version alone
and raise a desktop notification. Logs: `~/.local/share/plezy-plus/logs/`.

## Commands

```bash
~/Projects/plezy-steamos/steamos/plezy-plus status
~/Projects/plezy-steamos/steamos/plezy-plus update            # latest release, if not installed yet
~/Projects/plezy-steamos/steamos/plezy-plus update --force    # rebuild anyway (e.g. after editing patches)
~/Projects/plezy-steamos/steamos/plezy-plus rollback          # swap back to the previous build
~/Projects/plezy-steamos/steamos/plezy-plus package           # .tar.gz of the installed build, to share
```

Daily timer: `systemctl --user list-timers plezy-plus.timer`.

## Where the patches come from

The patches are the commits on this repo's `steamos` branch on top of the upstream tag
(currently `2.26.0`), exported as files so the updater can apply them to any newer release.
After changing a commit on the branch, re-export:

```bash
cd ~/Projects/plezy-steamos
rm steamos/patches/*.patch
git format-patch 2.26.0..steamos -o steamos/patches -- . ':(exclude)steamos' ':(exclude)README.md' ':(exclude).gitignore'
steamos/plezy-plus update --force
```

## Moving to a new upstream release (when a patch stops applying)

```bash
cd ~/Projects/plezy-steamos
git fetch upstream --tags
git rebase --onto <new-tag> 2.26.0 steamos     # resolve conflicts, git rebase --continue
# then re-export as above with <new-tag> in place of 2.26.0,
# echo <new-tag> > steamos/BASE, and push
```

## IPTV configuration

```json
{"sources": [{"id": "tvprep", "name": "TV",
              "playlist": "~/.local/share/tvprep/playlist.m3u (absolute path or URL)",
              "guide": "~/.local/share/tvprep/epg.xml (optional: defaults to the playlist's url-tvg)"}]}
```

Changes are picked up the next time Live TV checks its sources (app start or a server reconnect).

## Releases (for everyone else)

`.github/workflows/steamos-release.yml` runs every 6 hours, whenever the patches change, and on demand
(Actions → steamos release → Run workflow). When upstream has a release that isn't built yet,
or the patches changed, it runs `plezy-plus build`, wraps the result with upstream's own
AppImage script (update information pointing at this repo), and publishes
`<upstream>-steamos.<n>` with the AppImage, its `.zsync`, a tarball and `SHA256SUMS`.
Release notes come from `steamos/release-notes.md`. Gear Lever and AppImageUpdate see each new release.

When upstream releases a version newer than `steamos/BASE`, the workflow opens an issue
"Plezy <version> is out" that @mentions the repo owner, saying whether the patches still applied
(and the release went out) or the branch needs fixing.

GitHub pauses scheduled workflows after 60 days with no commits. If that happens, re-enable it
from the Actions tab.

## Sharing a local build

`plezy-plus package` writes `~/.local/share/plezy-plus/dist/plezy-plus-<version>-linux-x64.tar.gz`
(the app folder only: no settings, logins or IPTV sources). They unpack it, run `Plezy/plezy.sh`
(add it to Steam as a non-Steam game for Game Mode), then Settings → Connections → IPTV →
Add Xtream Codes account. They get updates only from a new package (or by running plezy-plus themselves).
