package iondrive.nop.ui

import com.sun.jna.Memory
import com.sun.jna.Native
import com.sun.jna.Pointer
import iondrive.nop.terminal.X11ScreenCapture
import java.awt.GraphicsEnvironment
import java.awt.Toolkit
import java.awt.Window
import java.lang.reflect.Method

/**
 * Hands a window drag to the X11 window manager through `_NET_WM_MOVERESIZE`, the way GTK's
 * `begin_move_drag` does.
 *
 * Moving the window ourselves with `setLocation` breaks under Xpra seamless mode: Xpra shows the
 * client's monitors as one large virtual screen with dead areas, and the pointer position it
 * reports during the drag is derived from where the client window currently is, so it runs away
 * and the window lands on another monitor. Xpra forwards `_NET_WM_MOVERESIZE` to the client, whose
 * own window manager then does the move on the real desktop and knows the real monitors.
 *
 * Everything goes through AWT's own X connection under the AWT lock: the button press that started
 * the drag gave AWT's connection an implicit pointer grab, which only that connection can release,
 * and a native window manager cannot take the pointer until it is released.
 */
internal object X11WindowMove {
    private const val CLIENT_MESSAGE = 33
    private const val SUBSTRUCTURE_NOTIFY_MASK = 1L shl 19
    private const val SUBSTRUCTURE_REDIRECT_MASK = 1L shl 20
    private const val MOVERESIZE_MOVE = 8L
    private const val SOURCE_APPLICATION = 1L
    private const val XEVENT_SIZE = 192L

    private class Awt(
        val getDisplay: Method,
        val getRoot: Method,
        val awtLock: Method,
        val awtUnlock: Method,
        val internAtom: Method,
        val ungrabPointer: Method,
        val sendEvent: Method,
        val sync: Method,
    )

    private val awt: Awt? by lazy {
        if (GraphicsEnvironment.isHeadless()) return@lazy null
        runCatching {
            val toolkit = Toolkit.getDefaultToolkit().javaClass
            if (toolkit.name != "sun.awt.X11.XToolkit") return@runCatching null
            val xlib = Class.forName("sun.awt.X11.XlibWrapper")
            fun Method.open() = apply { isAccessible = true }
            Awt(
                getDisplay = toolkit.getMethod("getDisplay").open(),
                getRoot = toolkit.getMethod("getDefaultRootWindow").open(),
                awtLock = toolkit.getMethod("awtLock").open(),
                awtUnlock = toolkit.getMethod("awtUnlock").open(),
                internAtom = xlib.getDeclaredMethod(
                    "InternAtom", Long::class.java, String::class.java, Int::class.java,
                ).open(),
                ungrabPointer = xlib.getDeclaredMethod("XUngrabPointer", Long::class.java, Long::class.java).open(),
                sendEvent = xlib.getDeclaredMethod(
                    "XSendEvent", Long::class.java, Long::class.java, Boolean::class.java,
                    Long::class.java, Long::class.java,
                ).open(),
                sync = xlib.getDeclaredMethod("XSync", Long::class.java, Int::class.java).open(),
            )
        }.getOrNull()
    }

    /** Whether the running window manager advertises `_NET_WM_MOVERESIZE`; read once. */
    private val supported: Boolean by lazy {
        awt != null && "_NET_WM_MOVERESIZE" in netSupportedAtomNames()
    }

    private fun netSupportedAtomNames(): Set<String> =
        X11ScreenCapture.rootAtomListNames("_NET_SUPPORTED")

    /**
     * Asks the window manager to start moving [window] with mouse button 1, from root pointer
     * position ([rootX], [rootY]). Returns false, having done nothing, when it cannot; the caller
     * then moves the window itself.
     */
    fun beginMove(window: Window, rootX: Int, rootY: Int): Boolean {
        val awt = awt ?: return false
        if (!supported || !window.isDisplayable) return false
        val xid = runCatching { Native.getWindowID(window) }.getOrNull()?.takeIf { it != 0L } ?: return false
        return runCatching {
            awt.awtLock.invoke(null)
            try {
                val display = awt.getDisplay.invoke(null) as Long
                val root = awt.getRoot.invoke(null) as Long
                val atom = awt.internAtom.invoke(null, display, "_NET_WM_MOVERESIZE", 0) as Long
                if (atom == 0L) return@runCatching false
                awt.ungrabPointer.invoke(null, display, 0L)
                val event = clientMessage(xid, atom, longArrayOf(
                    rootX.toLong(), rootY.toLong(), MOVERESIZE_MOVE, 1L, SOURCE_APPLICATION,
                ))
                awt.sendEvent.invoke(
                    null, display, root, false,
                    SUBSTRUCTURE_REDIRECT_MASK or SUBSTRUCTURE_NOTIFY_MASK, Pointer.nativeValue(event),
                )
                awt.sync.invoke(null, display, 0)
                true
            } finally {
                awt.awtUnlock.invoke(null)
            }
        }.getOrDefault(false)
    }

    /** An LP64 `XClientMessageEvent` with format 32 and [data] as `data.l`. */
    internal fun clientMessage(window: Long, messageType: Long, data: LongArray): Memory {
        require(data.size == 5)
        val event = Memory(XEVENT_SIZE).apply { clear() }
        event.setInt(0, CLIENT_MESSAGE) // type
        event.setInt(16, 1) // send_event
        event.setLong(32, window)
        event.setLong(40, messageType)
        event.setInt(48, 32) // format
        data.forEachIndexed { i, v -> event.setLong(56L + 8L * i, v) }
        return event
    }
}
