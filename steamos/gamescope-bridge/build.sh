#!/usr/bin/env bash
# Builds gamescope-bridge (needs g++, wayland-scanner, wayland-protocols and libxcb): build.sh [output]
set -euo pipefail
here="$(cd "$(dirname "$0")" && pwd)"
out="${1:-$here/build/gamescope-bridge}"
gen="$(mktemp -d)"
trap 'rm -rf "$gen"' EXIT
wp=/usr/share/wayland-protocols
for xml in /usr/share/wayland/wayland.xml \
    $wp/stable/{xdg-shell/xdg-shell,linux-dmabuf/linux-dmabuf-v1,presentation-time/presentation-time,viewporter/viewporter}.xml \
    $wp/unstable/{relative-pointer/relative-pointer-unstable-v1,pointer-constraints/pointer-constraints-unstable-v1}.xml \
    $wp/staging/{color-management/color-management-v1,fractional-scale/fractional-scale-v1}.xml "$here"/protocol/*.xml; do
    wayland-scanner public-code "$xml" "$gen/$(basename "$xml" .xml).c"
done
mkdir -p "$(dirname "$out")"
for c in "$gen"/*.c; do cc -O2 -c "$c" -o "${c%.c}.o"; done
g++ -std=c++20 -O2 -Wall -Wextra -o "$out" "$here/bridge.cpp" "$gen"/*.o -lxcb
