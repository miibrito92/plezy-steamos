# steamos fork: known issues

## "Delayed frames" climb during playback in Steam Game Mode

In Game Mode the player's info panel shows "Delayed frames" ("Fotogramas atrasados") going up by about 3–4 a second
on a 120 Hz output. The desktop session shows 0, but only because mpv doesn't sync to the display there (the libmpv
render API), so it never counts these.

What is known (2026-12-16, RX 7900 GRE, 4K 120 Hz HDR TV, gamescope 3.17.1):

- It is not Plezy's: plain mpv in Game Mode does the same (test kit `~/.local/share/plezy-hdr-test`, round 3/4):
  mpv measures ~117 presented frames a second against the 119.916 Hz it syncs to.
- In a nested gamescope on the desktop at 120 Hz, plain mpv measures ~119.9 and counts almost none.
- Not changed by: the player UI overlay (on or off, GPU or CPU replay), interpolation on or off, Steam background
  recording, VRR on or off, `--vulkan-swap-mode=fifo-relaxed`, `--swapchain-depth=1`. Mailbox is worse.
- Without presentation feedback under gamescope (XPresent off, the WSI layer's present timing off) mpv infers vsyncs
  from when presents return, so the count is partly an estimate; each real one holds a film frame one extra refresh
  (~8 ms).
- Not visibly noticeable so far, but not proven harmless. Left as is for someone to look into on gamescope's side.

The engine logs mpv's view every 5 s (`X11VideoHost: mpv: delayed …, display … fps, jitter …`) in the launcher's
logs (`~/.local/share/plezy-steamos3/logs`).
