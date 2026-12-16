package com.edde746.plezy.desktop.linux

import com.edde746.plezy.log.Log
import dev.edde746.mpv.engine.jvm.WaylandSession
import java.awt.Component
import java.awt.Container
import javax.swing.JFrame
import javax.swing.SwingUtilities
import org.jetbrains.skia.Canvas
import org.jetbrains.skiko.SkiaLayer
import org.jetbrains.skiko.SkikoRenderDelegate

/**
 * steamos fork: whether Plezy runs as an X11 app inside gamescope (Steam Game Mode). mpv's Vulkan output reaches the
 * display there through gamescope's WSI layer, which offers HDR10 while gamescope's output is HDR (and mpv tone-maps
 * otherwise), so the display reads as HDR-capable.
 */
internal object Gamescope {
    private const val TAG = "Gamescope"

    val active: Boolean =
        System.getProperty("os.name").startsWith("Linux") && !WaylandSession.active &&
            !System.getenv("GAMESCOPE_WAYLAND_DISPLAY").isNullOrEmpty()

    /** The UI's frame rate in gamescope: PLEZY_UI_FPS, else 120 (the TV's rate; Compose only draws what changed). */
    private val uiFps: Int = System.getenv("PLEZY_UI_FPS")?.toIntOrNull()?.coerceIn(30, 360) ?: 120

    /**
     * Before any Skiko class initializes: no vsync. Xwayland paces an X11 window's GL swaps with its own ~17 ms timer,
     * which held Compose at 60 fps on a 120 Hz output (the Wayland window on the desktop runs at the display's rate);
     * [paceFrames] paces it instead.
     */
    fun configureRendering() {
        if (!active || System.getenv("PLEZY_UI_FPS") == "vsync") return
        System.setProperty("skiko.vsync.enabled", "false")
    }

    /** Paces [window]'s Compose frames at [uiFps] (UI thread, once its content is set). */
    fun paceFrames(window: JFrame) {
        if (!active || System.getProperty("skiko.vsync.enabled") != "false") return
        SwingUtilities.invokeLater {
            val layer = findLayer(window)
            val inner = layer?.renderDelegate
            if (layer == null || inner == null) {
                Log.log(Log.Level.WARN, TAG, null) { "no Skia layer to pace: Compose draws unpaced" }
                return@invokeLater
            }
            layer.renderDelegate = Pacer(inner, 1_000_000_000L / uiFps)
            Log.log(Log.Level.INFO, TAG, null) { "UI paced at $uiFps fps without vsync" }
        }
    }

    private fun findLayer(component: Component): SkiaLayer? {
        if (component is SkiaLayer) return component
        if (component is Container) for (child in component.components) findLayer(child)?.let { return it }
        return null
    }

    /** Waits out the rest of a frame's period before drawing the next. */
    private class Pacer(private val inner: SkikoRenderDelegate, private val period: Long) : SkikoRenderDelegate {
        private var next = 0L

        override fun onRender(canvas: Canvas, width: Int, height: Int, nanoTime: Long) {
            val now = System.nanoTime()
            val wait = next - now
            if (wait > 0) Thread.sleep(wait / 1_000_000, (wait % 1_000_000).toInt())
            // A frame on time keeps the cadence; a late one starts it again.
            next = maxOf(next, now) + period
            inner.onRender(canvas, width, height, nanoTime + (System.nanoTime() - now))
        }
    }
}
