Unofficial build of [Plezy {upstream}](https://github.com/edde746/plezy/releases/tag/{upstream}) for Linux HTPCs and Steam Game Mode. Not affiliated with the Plezy project: please report problems here, not upstream.

**Added on top of Plezy {upstream}**
- **Video in Steam Game Mode**: an X11/XWayland video fallback (upstream needs a native Wayland plane, which gamescope doesn't provide).
- **IPTV in Live TV**: Xtream Codes accounts and M3U/XMLTV playlists, under Settings → Connections → IPTV. Includes channel groups, Up/Down zapping and a TiviMate-style channel banner.
- A fix for the sidebar opening at launch under gamescope.

## Install (no terminal needed)

1. Install **Gear Lever** from Discover (Flathub: `it.mijorus.gearlever`).
2. Download **`plezy-linux-x64.AppImage`** below and open it with Gear Lever, then click **Move to the app menu**.
3. Gear Lever adds Plezy to your app menu and offers updates whenever a new release appears here.

**For Steam Game Mode:** in Desktop Mode, open Steam → *Add a Game* → *Add a Non-Steam Game…* and pick Plezy. If the interface looks too small on a 4K TV, set the launch options to `GDK_SCALE=2 %command%`.

**IPTV:** Settings → Connections → IPTV → *Add Xtream Codes account*. Enter the server address, username and password from your provider; you can also paste the full `get.php` link.

Linux x64 only. The `.tar.gz` holds the same app as a plain folder (run `Plezy/plezy.sh`). The bundled libraries are the official Plezy {upstream} ones; only the app binary and `libapp.so` are rebuilt with the patches from the [`steamos` branch](https://github.com/miibrito92/plezy-steamos/tree/steamos).
