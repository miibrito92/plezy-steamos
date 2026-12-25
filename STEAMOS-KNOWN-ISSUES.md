# steamos fork: known issues

## Steam Game Mode

Plezy 3.0.0-beta.13 and later run in Game Mode as a Wayland app through `steamos/gamescope-bridge`, with upstream's own
window, player and libmpv.

- HLG video (some broadcasts) plays as SDR: gamescope takes only PQ (HDR10) and scRGB.
- "Delayed frames" ("Fotogramas atrasados") climbed by 3-4 a second up to beta.12, whose player synced mpv to
  gamescope's X11 presentation. The Wayland player doesn't, and shows 0.
- With variable refresh (VRR) on, gamescope doesn't pace Wayland apps and lets the display follow a film's 24 frames a
  second, below most displays' range. The bridge paces the UI and keeps the display refreshing during playback. It logs
  the video's timing every 10 s in the launcher's log (`[gamescope-bridge] video: ...`): "shown every" should be nearly
  all 41-42 ms for a film.
