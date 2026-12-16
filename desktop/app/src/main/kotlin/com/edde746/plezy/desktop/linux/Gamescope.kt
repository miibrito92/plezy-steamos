package com.edde746.plezy.desktop.linux

import dev.edde746.mpv.engine.jvm.WaylandSession

/**
 * steamos fork: whether Plezy runs as an X11 app inside gamescope (Steam Game Mode). mpv's Vulkan output reaches the
 * display there through gamescope's WSI layer, which offers HDR10 while gamescope's output is HDR (and mpv tone-maps
 * otherwise), so the display reads as HDR-capable.
 */
internal object Gamescope {
    val active: Boolean =
        System.getProperty("os.name").startsWith("Linux") && !WaylandSession.active &&
            !System.getenv("GAMESCOPE_WAYLAND_DISPLAY").isNullOrEmpty()
}
