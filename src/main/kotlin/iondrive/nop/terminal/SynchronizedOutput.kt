package iondrive.nop.terminal

import com.jediterm.terminal.TerminalDataStream
import com.jediterm.terminal.ArrayTerminalDataStream
import java.util.ArrayDeque

/**
 * Whether a program's synchronized update (DEC mode 2026) is still on its way to the emulator, so the
 * terminal can go on showing the last finished frame instead of the update half drawn.
 *
 * [changed] is called on the thread that made the change, before any of the update's output is
 * emulated when it becomes active, and after the last of it when it ends.
 */
internal class SynchronizedOutput(
    private val changed: (Boolean) -> Unit = {},
    private val clock: () -> Long = { System.nanoTime() / 1_000_000 },
) {
    @Volatile var active: Boolean = false
        private set
    @Volatile private var startedAt = 0L
    @Volatile private var lastOutputAt = 0L
    private var modeEnabled = false
    @Volatile private var replaying = false

    /** Antigravity emits its erase commands before the synchronized frame that repaints them. */
    var clearsStartUpdates: Boolean = false
    /** Full-screen and scrollback erases (`2J`/`3J`) precede Codex's synchronized redraw frame. */
    var screenClearsStartUpdates: Boolean = false
    /** Scrollback erases (`3J`) start a held update so destructive clears can preserve history. */
    var historyClearsStartUpdates: Boolean = false
    var beforeScreenClear: (() -> Unit)? = null
    var beforeHistoryClear: (() -> Unit)? = null
    var beforeViewportWipe: (() -> Unit)? = null
    var onViewportWipeRow: ((Int) -> Unit)? = null

    fun eraseInDisplay(mode: Int) {
        // A replay already holds painting. Only a live clear can open a new update.
        if (!replaying && (clearsStartUpdates || (screenClearsStartUpdates && (mode == 2 || mode == 3)) ||
            (historyClearsStartUpdates && mode == 3))
        ) {
            begin()
        }
        if (active && (mode == 2 || mode == 3)) beforeScreenClear?.invoke()
        if (mode == 3) beforeHistoryClear?.invoke()
    }

    fun viewportWipeStart() { beforeViewportWipe?.invoke() }

    fun viewportWipeRow(erasedRows: Int) { onViewportWipeRow?.invoke(erasedRows) }

    /** Milliseconds since the update now in progress began. */
    val age: Long get() = clock() - startedAt

    @Synchronized fun begin() {
        modeEnabled = true
        update()
    }

    fun touch() { if (active) lastOutputAt = clock() }

    @Synchronized fun end() {
        modeEnabled = false
        update()
    }

    /** DECRQM reports the program's mode, independently of a terminal restoration. */
    @Synchronized fun modeStatus(): Int = if (modeEnabled) 1 else 2

    @Synchronized fun replay(enabled: Boolean) { replaying = enabled; update() }
    @Synchronized fun reset() { modeEnabled = false; replaying = false; update() }

    /**
     * A crashed program or a lost reset sequence must not leave the terminal held: an update ends
     * once its program has written nothing for [SILENCE_MS], or after [LONGEST_MS] whatever it writes,
     * as a shell carries on writing after a program that died part way through an update.
     */
    @Synchronized fun expire() {
        val now = clock()
        if (active && (now - lastOutputAt >= SILENCE_MS || now - startedAt >= LONGEST_MS)) reset()
    }

    private fun update() {
        val enabled = modeEnabled || replaying
        if (enabled) lastOutputAt = clock()
        if (enabled == active) return
        if (enabled) startedAt = clock()
        active = enabled
        changed(enabled)
    }

    private companion object {
        const val SILENCE_MS = 2_000L

        /** Well past the few seconds a slow machine takes over a CLI printing its 20,000-row scrollback again. */
        const val LONGEST_MS = 30_000L
    }
}

/**
 * Applies DEC mode 2026 to painting rather than JediTerm's size-limited input buffer. All text and
 * other controls reach the emulator normally, so a long redraw can populate history incrementally.
 */
internal class SynchronizedOutputStream(
    private val source: TerminalDataStream,
    private val output: SynchronizedOutput,
    private val reply: (String) -> Unit = {},
) : TerminalDataStream {
    private val pending = ArrayDeque<Char>()
    private var state = 0
    private var endPending = false
    private var wipeState = 0
    private var wipeRows = 0

    override fun getChar(): Char {
        finishPending()
        if (pending.isNotEmpty()) return pending.removeFirst()
        while (true) {
            val ch = read()
            if (state != 0) {
                state = when (state) {
                    1 -> when (ch) { '\u0007', '\u009c' -> 0; '\u001b' -> 3; else -> 1 }
                    2 -> when (ch) { '\u009c' -> 0; '\u001b' -> 4; else -> 2 }
                    else -> when (ch) { '\\', '\u009c' -> 0; '\u001b' -> state; else -> state - 2 }
                }
                resetWipe()
                return ch
            }
            if (ch != '\u001b' && ch != '\u009b') {
                resetWipe()
                return ch
            }
            val next = if (ch == '\u001b') read() else '['
            if (next == '[') {
                val control = StringBuilder()
                while (control.length < 64) {
                    val part = read()
                    control.append(part)
                    if (part in '@'..'~' || part == '\u001b' || part == '\u0018' || part == '\u001a') break
                }
                val last = control.last()
                val parameters = control.dropLast(1).toString()
                trackViewportWipe(last, parameters)
                if (last == 'J') {
                    val mode = if (parameters.isEmpty()) 0 else parameters.toIntOrNull()
                    if (mode != null && mode in 0..3) output.eraseInDisplay(mode)
                }
                // Programs that negotiate synchronized updates need the capability report before
                // they will bracket redraws. The mode is handled here rather than by JediTerm.
                if (last == 'p' && parameters == "?2026$") {
                    reply("\u001b[?2026;${output.modeStatus()}\$y")
                    continue
                }
                if ((last == 'h' || last == 'l') && parameters.startsWith('?')) {
                    val modes = parameters.substring(1).split(';')
                    if ("2026" in modes) {
                        val remaining = modes.filter { it != "2026" }
                        if (last == 'h') output.begin()
                        else if (remaining.isEmpty()) output.end() else endPending = true
                        if (remaining.isEmpty()) continue
                        control.setLength(0)
                        control.append('?').append(remaining.joinToString(";")).append(last)
                    }
                }
                if (ch == '\u001b') pending.addLast('[')
                control.forEach(pending::addLast)
            } else {
                resetWipe()
                pending.addLast(next)
                state = when (next) { ']' -> 1; 'P', 'X', '^', '_' -> 2; else -> 0 }
            }
            return ch
        }
    }

    override fun readNonControlCharacters(maxChars: Int): String {
        finishPending()
        output.touch()
        if (pending.isEmpty()) {
            val text = source.readNonControlCharacters(maxChars)
            if (text.isNotEmpty()) resetWipe()
            return text
        }
        val text = ArrayTerminalDataStream(pending.toList().toCharArray()).readNonControlCharacters(maxChars)
        repeat(text.length) { pending.removeFirst() }
        return text
    }

    /**
     * Recognises in-place full-viewport wipes (`ESC[H` followed by repeated `ESC[2K ESC[1B]`, or
     * `ESC[H ESC[2K` + repeated `ESC[K ESC[1B]`) before the first `ESC[2K` erases row 0.
     */
    private fun trackViewportWipe(finalByte: Char, parameters: String) {
        val isHome = (finalByte == 'H' || finalByte == 'f') &&
            (parameters.isEmpty() || parameters == ";" || parameters == "1" || parameters == "1;1" || parameters == "1;" || parameters == ";1")
        val isLineErase = finalByte == 'K' && (parameters.isEmpty() || parameters == "0" || parameters == "2")
        val isDownOne = finalByte == 'B' && (parameters.isEmpty() || parameters == "1")
        when {
            isHome -> {
                wipeState = 1
                wipeRows = 0
            }
            wipeState == 1 && finalByte == 'K' && parameters == "2" -> {
                output.viewportWipeStart()
                wipeRows = 1
                wipeState = 2
                output.viewportWipeRow(wipeRows)
            }
            wipeState == 2 && finalByte == 'K' && (parameters.isEmpty() || parameters == "0") -> {
                // `j4r` emits `ESC[2K` then `ESC[K ESC[1B]` on row 0 before advancing down the viewport.
            }
            wipeState == 2 && isDownOne -> {
                wipeState = 3
            }
            wipeState == 3 && isLineErase -> {
                wipeRows++
                wipeState = 2
                output.viewportWipeRow(wipeRows)
            }
            else -> resetWipe()
        }
    }

    private fun resetWipe() {
        wipeState = 0
        wipeRows = 0
    }

    override fun pushChar(ch: Char) { pending.addFirst(ch) }
    override fun pushBackBuffer(chars: CharArray, length: Int) {
        for (i in length - 1 downTo 0) pending.addFirst(chars[i])
    }
    override fun isEmpty(): Boolean = pending.isEmpty() && source.isEmpty

    private fun read(): Char = source.getChar().also { output.touch() }
    private fun finishPending() {
        if (endPending && pending.isEmpty()) {
            endPending = false
            output.end()
        }
    }
}
