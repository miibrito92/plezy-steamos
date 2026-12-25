#!/bin/sh
# Launcher for the steamos-3 fork build (Plezy 3.0 + game-mode video). libmpv is Ubuntu-built and needs three
# libraries CachyOS names differently; they live in lib/ next to this script. Logs go to logs/ (last 5 kept).
D="$(dirname "$(readlink -f "$0")")"
# The version plezy3 installed (current → versions/<label>), else the fork's last build.
APP="$D/current"
[ -x "$APP/bin/Plezy" ] || APP="$HOME/Projects/plezy-steamos-3/desktop/app/build/compose/binaries/main/app/Plezy"
# Steam preloads its overlay (gameoverlayrenderer.so) into everything a shortcut starts; its X11 hooks crash AWT's
# event thread (a null call inside XGetWindowProperty when mpv's video window appears). Plezy needs none of it:
# gamescope draws Steam's overlay itself.
unset LD_PRELOAD
# Mesa's GPU for the app's own OpenGL (Skiko, and the overlay the video host draws offscreen): the boot GPU (the one
# driving the display), not whichever render node comes first (here the CPU's integrated Radeon, twice as slow).
if [ -z "${DRI_PRIME:-}" ]; then
  for n in /sys/class/drm/renderD*; do
    if [ "$(cat "$n/device/boot_vga" 2>/dev/null)" = 1 ]; then
      slot="$(basename "$(readlink -f "$n/device")")"
      export DRI_PRIME="pci-$(echo "$slot" | tr ':.' '__')"
      break
    fi
  done
fi
export LD_LIBRARY_PATH="$D/lib${LD_LIBRARY_PATH:+:$LD_LIBRARY_PATH}"
mkdir -p "$D/logs"
ls -1t "$D"/logs/plezy-*.log 2>/dev/null | tail -n +6 | xargs -r rm -f
ls -1t "$D"/logs/mpv-*.log* 2>/dev/null | tail -n +11 | xargs -r rm -f
STAMP="$(date +%Y%m%d-%H%M%S)"
# Game Mode, from 3.0.0-beta.13 (Wayland only): through gamescope-bridge (steamos/gamescope-bridge in the fork). Earlier
# versions have no bridge and run as an X11 app there; the desktop needs neither.
set -- "$APP/bin/Plezy" "$@"
if [ -n "${GAMESCOPE_WAYLAND_DISPLAY:-}" ] && [ -x "$APP/bin/gamescope-bridge" ]; then
  set -- "$APP/bin/gamescope-bridge" --layers --fullscreen --tv-scale --steam-window -- "$@"
fi
case " $* " in
  *" --mpv-log "*) exec "$@" ;;
  *) exec "$@" --mpv-log "$D/logs/mpv-$STAMP.log" > "$D/logs/plezy-$STAMP.log" 2>&1 ;;
esac
