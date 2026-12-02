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
~/Projects/plezy-steamos/steamos/plezy-plus package           # .tar.gz of the installed build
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

## Personal use only

There are no public releases: Plezy's `TRADEMARKS.md` requires a fork distributed beyond personal
use to have its own name, icons, link scheme and services.

`.github/workflows/steamos-check.yml` checks for new upstream versions (scheduled every 6 hours; GitHub
often runs it only once or twice a day). For a version other than `steamos/BASE` it test-builds the
patches and opens one issue that @mentions the owner. GitHub pauses scheduled workflows after 60 days
without commits; re-enable it from the Actions tab.

## Android APKs (phone and TV)

```bash
steamos/plezy-plus apk        # writes plezy-personal-<version>-<abi>.apk to ~/.local/share/plezy-plus/dist
```

`arm64-v8a` is for phones and newer TV boxes, `armeabi-v7a` for 32-bit TV devices. The app ID is
`com.edde746.plezy.personal`, so it installs next to the official app. Needs a JDK in
`~/.local/share/plezy-plus/jdk21` and the Android SDK in `~/.local/share/plezy-plus/android-sdk`.
Signed with `~/.config/plezy-plus/android.jks` (password in `android-key.properties`): back both up,
since updates only install over an app signed with the same key. Never commit them.

## Copying a local build to another of your machines

`plezy-plus package` writes `~/.local/share/plezy-plus/dist/plezy-plus-<version>-linux-x64.tar.gz`
(the app folder only: no settings, logins or IPTV sources). Unpack it, run `Plezy/plezy.sh`
(add it to Steam as a non-Steam game for Game Mode), then Settings → Connections → IPTV →
Add Xtream Codes account. It updates only from a new package (or by running plezy-plus there).
