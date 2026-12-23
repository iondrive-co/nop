package iondrive.nop.ui

import org.jetbrains.jewel.foundation.theme.JewelTheme
import org.jetbrains.jewel.intui.standalone.theme.createDefaultTextStyle
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.awt.Font
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** nop's windows still get their theme when the JVM's temporary directory cannot be written. */
class ThemeFontsTest {
    private val ownDir = ThemeFonts.fontDir
    private val throughTemp = ThemeFonts.loadThroughTemp
    private var tempLoads = 0

    @BeforeEach
    fun forget() {
        ThemeFonts.reset()
        // As when the volume mounted at java.io.tmpdir is owned by root.
        ThemeFonts.loadThroughTemp = {
            tempLoads++
            throw IOException("Problem reading font data.")
        }
    }

    @AfterEach
    fun restore() {
        ThemeFonts.fontDir = ownDir
        ThemeFonts.loadThroughTemp = throughTemp
        ThemeFonts.reset()
    }

    @Test
    fun `text is measured as Jewel measures it, without the temporary directory`(@TempDir config: Path) {
        ThemeFonts.fontDir = { config.resolve("nop/fonts") }
        // Jewel's own measurement, which can use this test machine's temporary directory.
        val jewel = JewelTheme.createDefaultTextStyle()
        val ours = ThemeFonts.defaultTextStyle()

        assertEquals(jewel.fontSize, ours.fontSize)
        assertEquals(jewel.lineHeight, ours.lineHeight)
        ThemeFonts.theme(dark = true)
        ThemeFonts.theme(dark = false)
        assertEquals(0, tempLoads, "the font is read from nop's own copy, never through a temporary file")
        assertTrue(Files.size(config.resolve("nop/fonts/Inter-Regular.ttf")) > 0)
    }

    @Test
    fun `a damaged copy of the font is written again`(@TempDir config: Path) {
        val file = config.resolve("nop/fonts/Inter-Regular.ttf")
        Files.createDirectories(file.parent)
        Files.writeString(file, "not a font")
        ThemeFonts.fontDir = { file.parent }

        ThemeFonts.interLineHeightPx(ThemeFonts.DEFAULT_FONT_SIZE)
        Font.createFont(Font.TRUETYPE_FONT, file.toFile())
        assertEquals(0, tempLoads)
    }

    @Test
    fun `with nowhere to put the font, the theme is still made from an estimate`(@TempDir config: Path) {
        val blocked = config.resolve("not-a-directory")
        Files.writeString(blocked, "")
        ThemeFonts.fontDir = { blocked.resolve("fonts") }

        val height = ThemeFonts.interLineHeightPx(13f)
        ThemeFonts.theme(dark = false)
        assertTrue(height in 15..17, "13 px Inter is about 16 px a line, got $height")
        assertEquals(1, tempLoads, "the temporary-file route is tried once, not on every recomposition")
    }
}
