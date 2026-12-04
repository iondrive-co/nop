package iondrive.nop

import iondrive.nop.ipc.Restart
import iondrive.nop.terminal.Posix

/**
 * Software rendering on Linux goes through Skiko's direct X11 renderer, with its refresh-rate
 * query kept off the EDT's per-second path.
 *
 * Skiko's compatible renderer reads every frame back into a new byte array that Java2D then
 * converts pixel by pixel: for a full-screen window about 100 ms of EDT time and 16 MiB of garbage
 * per frame, against about 14 ms and a tenth of a MiB for the direct one, which hands Skia's pixels
 * to XPutImage. Either renderer's frame-limit fallback asks XRandR for the display's refresh rate on
 * the EDT once a second while frames are drawn, a round trip that waits as long as the X server is
 * busy. With the fallback off the direct renderer asks once per window and draws unthrottled.
 */
internal object LinuxSoftwareRendering {
    private const val RENDERER_ENV = "SKIKO_RENDER_API"
    private const val RENDERER_PROPERTY = "skiko.renderApi"
    private const val FRAME_LIMIT = "skiko.vsync.framelimit.fallback.enabled"
    private const val COMPAT = "SOFTWARE_COMPAT"
    private const val DIRECT = "SOFTWARE_FAST"
    private val SOFTWARE = setOf("SOFTWARE", DIRECT, "DIRECT_SOFTWARE", COMPAT)

    private fun compat(value: String?) = value.equals(COMPAT, ignoreCase = true)

    fun prepareEnvironment(env: MutableMap<String, String>, linux: Boolean = isLinux()) {
        if (linux && compat(env[RENDERER_ENV])) env[RENDERER_ENV] = DIRECT
    }

    fun start(args: Array<String>, adopting: Boolean) {
        if (!isLinux()) return
        // Only software renderers read this, and Skiko falls back to one when a GPU renderer fails.
        if (System.getProperty(FRAME_LIMIT) == null) System.setProperty(FRAME_LIMIT, "false")
        val fromEnvironment = System.getenv(RENDERER_ENV)
        if (compat(fromEnvironment)) {
            // Skiko reads its environment before the Java property, so only an exec changes it. A
            // launcher carries the direct renderer across, retaining any inherited PTYs.
            Restart.launcher()?.let { launcher ->
                val keep = if (adopting) Posix.openMasters() else emptyList()
                val errno = Restart.execNow(launcher, args.toList(), keep)
                Log.warn("could not start the direct software renderer (errno $errno)")
            }
            Log.info("Linux software renderer: compatibility mode")
            return
        }
        if (fromEnvironment == null && compat(System.getProperty(RENDERER_PROPERTY))) {
            System.setProperty(RENDERER_PROPERTY, DIRECT)
        }
        val requested = fromEnvironment ?: System.getProperty(RENDERER_PROPERTY)
        if (requested?.uppercase() in SOFTWARE) Log.info("Linux software renderer: direct X11")
    }

    private fun isLinux() = System.getProperty("os.name").startsWith("Linux")
}
