package iondrive.nop

import iondrive.nop.ipc.Restart
import iondrive.nop.terminal.Posix

/** Keep Skiko's synchronous XRandR refresh-rate query off the EDT of Linux software windows. */
internal object LinuxSoftwareRendering {
    private const val RENDERER_ENV = "SKIKO_RENDER_API"
    private const val RENDERER_PROPERTY = "skiko.renderApi"
    private const val FRAME_LIMIT = "skiko.vsync.framelimit.fallback.enabled"
    private const val COMPAT = "SOFTWARE_COMPAT"

    private fun legacySoftware(value: String?) = value.equals("SOFTWARE", ignoreCase = true)

    fun prepareEnvironment(env: MutableMap<String, String>, linux: Boolean = isLinux()) {
        if (linux && legacySoftware(env[RENDERER_ENV])) env[RENDERER_ENV] = COMPAT
    }

    fun start(args: Array<String>, adopting: Boolean) {
        if (!isLinux()) return
        val fromEnvironment = System.getenv(RENDERER_ENV)
        if (legacySoftware(fromEnvironment)) {
            // Skiko reads its environment before the Java property. A launcher carries the
            // normalized value across exec, retaining any inherited PTYs during an update.
            val launcher = Restart.launcher() ?: return
            val keep = if (adopting) Posix.openMasters() else emptyList()
            val errno = Restart.execNow(launcher, args.toList(), keep)
            Log.warn("could not start the compatible software renderer (errno $errno)")
            return
        }
        val requested = fromEnvironment ?: System.getProperty(RENDERER_PROPERTY)
        if (fromEnvironment == null && legacySoftware(requested)) {
            System.setProperty(RENDERER_PROPERTY, COMPAT)
        } else if (!requested.equals(COMPAT, ignoreCase = true)) {
            return
        }
        // Only the compatible renderer respects this switch when creating its frame limiter.
        if (System.getProperty(FRAME_LIMIT) == null) System.setProperty(FRAME_LIMIT, "false")
        Log.info("Linux software renderer: compatibility mode")
    }

    private fun isLinux() = System.getProperty("os.name").startsWith("Linux")
}
