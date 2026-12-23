package iondrive.nop.ui

import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.sp
import iondrive.nop.Log
import iondrive.nop.Settings
import org.jetbrains.jewel.foundation.theme.JewelTheme
import org.jetbrains.jewel.intui.standalone.theme.createDefaultTextStyle
import org.jetbrains.jewel.intui.standalone.theme.darkThemeDefinition
import org.jetbrains.jewel.intui.standalone.theme.lightThemeDefinition
import org.jetbrains.jewel.ui.Typography
import org.jetbrains.jewel.ui.component.computeLineHeightPx
import java.awt.Font
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.ceil

/**
 * nop's theme definitions, made without Jewel's need for a writable temporary directory.
 *
 * Jewel's defaults size the UI text by measuring the Inter font, and they load it with
 * `Font.createFont(InputStream)`, which first copies the font to a file under `java.io.tmpdir`. It
 * does this again every time a theme definition is made, which is on each recomposition of a window.
 * When that directory cannot be written, every window fails to draw and nop cannot start. That
 * happens when a freshly formatted volume is mounted over /tmp and is still owned by root. The JVM
 * reads `java.io.tmpdir` once at startup, so nop cannot point it elsewhere afterwards. Instead nop
 * measures the font once, from a copy in its own config directory, and gives Jewel the result.
 */
object ThemeFonts {
    private const val INTER = "fonts/inter/Inter-Regular.ttf"

    /** Jewel's `DefaultFontSize`, which it keeps internal. */
    internal const val DEFAULT_FONT_SIZE = 13f

    private val lineHeights = ConcurrentHashMap<Float, Int>()

    @Volatile
    private var inter: Font? = null

    @Volatile
    private var interMissing = false

    /** Overridable for tests: where nop keeps its own copy of the font. */
    internal var fontDir: () -> Path = { Settings.configRoot.resolve("nop").resolve("fonts") }

    /** Overridable for tests: Jewel's way in, through a temporary file. */
    internal var loadThroughTemp: () -> Font = {
        Typography::class.java.classLoader.getResourceAsStream(INTER)!!.use { Font.createFont(Font.TRUETYPE_FONT, it) }
    }

    fun theme(dark: Boolean) = if (dark) {
        JewelTheme.darkThemeDefinition(defaultTextStyle = defaultTextStyle())
    } else {
        JewelTheme.lightThemeDefinition(defaultTextStyle = defaultTextStyle())
    }

    /** Jewel's default text style, with the line height it would have measured. */
    fun defaultTextStyle(): TextStyle =
        JewelTheme.createDefaultTextStyle(fontSize = DEFAULT_FONT_SIZE.sp, lineHeight = interLineHeightPx(DEFAULT_FONT_SIZE).sp)

    /** What Jewel's own `computeInterLineHeightPx` returns for [size], measured once per size. */
    internal fun interLineHeightPx(size: Float): Int = lineHeights.getOrPut(size) {
        val font = inter()
        if (font != null) font.deriveFont(size).computeLineHeightPx() else estimate(size)
    }

    private fun inter(): Font? {
        inter?.let { return it }
        if (interMissing) return null
        return synchronized(this) {
            inter ?: load().also { if (it == null) interMissing = true else inter = it }
        }
    }

    private fun load(): Font? {
        val own = runCatching { fromOwnCopy() }
        own.getOrNull()?.let { return it }
        val temp = runCatching { loadThroughTemp() }
        temp.getOrNull()?.let { return it }
        Log.warn(
            "could not load the Inter font to size UI text, so its line height is estimated " +
                "(own copy: ${own.exceptionOrNull()}; through java.io.tmpdir: ${temp.exceptionOrNull()})",
        )
        return null
    }

    /** Inter from a file nop writes itself, which `Font.createFont(File)` reads in place. */
    private fun fromOwnCopy(): Font {
        val bytes = Typography::class.java.classLoader.getResourceAsStream(INTER)!!.use { it.readAllBytes() }
        val dir = fontDir()
        val file = dir.resolve("Inter-Regular.ttf")
        if (!Files.isRegularFile(file) || Files.size(file) != bytes.size.toLong() || !Files.readAllBytes(file).contentEquals(bytes)) {
            Files.createDirectories(dir)
            val part = Files.createTempFile(dir, "Inter-Regular", ".part")
            try {
                Files.write(part, bytes)
                Files.move(part, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
            } finally {
                Files.deleteIfExists(part)
            }
        }
        return Font.createFont(Font.TRUETYPE_FONT, file.toFile())
    }

    /** Inter's ascent, descent and line gap come to about 1.21 em. */
    private fun estimate(size: Float): Int = ceil(size * 1.21f).toInt()

    /** Forgets what was loaded and measured, so a test starts as nop does. */
    internal fun reset() {
        synchronized(this) {
            inter = null
            interMissing = false
            lineHeights.clear()
        }
    }
}
