package iondrive.nop.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.wrapContentHeight
import androidx.compose.foundation.text.LocalTextContextMenu
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.type
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.isSpecified
import androidx.compose.ui.window.DialogWindow
import androidx.compose.ui.window.WindowPosition
import androidx.compose.ui.window.rememberDialogState
import org.jetbrains.jewel.foundation.theme.JewelTheme
import org.jetbrains.jewel.intui.standalone.theme.IntUiTheme
import org.jetbrains.jewel.intui.standalone.theme.default
import org.jetbrains.jewel.ui.ComponentStyling
import java.awt.event.WindowAdapter
import java.awt.event.WindowEvent
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * The window a dialog that may open over a terminal is drawn in: the agent dialogs, adding a
 * launcher, the window picker, and the single-field prompts that name files, tabs and windows.
 *
 * A real one — an AWT dialog of its own — and not a centred `Popup`, which is the whole reason this
 * exists separately. What is often on screen behind these dialogs is the tool region, and in it a
 * running vendor TUI or a shell: a heavyweight AWT component that Compose Desktop composites
 * *above* everything it draws itself. A popup there is not merely hard to read, it is not on screen
 * at all — including its close button, which is how a settings dialog became something that could
 * be opened and not shut. A centred popup is only safe when the window's middle is sure to be
 * Compose, and with the tool region open beside the editor it is not. The same reason the login
 * flow is sent to a terminal tab rather than run in here, and the same reason the usage strip makes
 * the terminal give a strip of height back.
 *
 * Being a window buys the rest for free: the platform's own title bar and close button, somewhere
 * to move it to, and a place above the terminal to stay.
 *
 * A [size] whose height is [Dp.Unspecified][androidx.compose.ui.unit.Dp.Unspecified] fits the window
 * to its content, for a dialog whose length depends on what it lists; its width is then the width of
 * the content, inside the window's frame.
 */
@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
fun DialogFrame(
    title: String,
    onClose: () -> Unit,
    size: DpSize,
    onSubmit: (() -> Unit)? = null,
    content: @Composable androidx.compose.foundation.layout.ColumnScope.() -> Unit,
) {
    // Read out here, in the composition that opens the dialog, because the theme is re-applied
    // inside a window that hosts its own: see below.
    val isDark = JewelTheme.isDark
    // The key handler is handed to the AWT dialog once, when it is created, and never replaced — so
    // without these, Enter would run the first composition's onSubmit for as long as the dialog is
    // open, and a form that could only be submitted once filled in could never be from the keyboard.
    val currentOnClose by rememberUpdatedState(onClose)
    val currentOnSubmit by rememberUpdatedState(onSubmit)
    // A fitted dialog is sized and placed while it is still hidden, and only then shown: Compose
    // packs a window of unspecified size to its content before it is mapped. Resizing a window just
    // after it is mapped is a race with the window manager — Xpra keeps the size it first saw, or
    // shows the old frame around the new content — and a lost race leaves the dialog cut off.
    val fitsContent = !size.height.isSpecified
    // Over the window it was opened from, rather than in the middle of the whole desktop: across
    // several monitors, or a remote session whose one screen spans them all, the middle of the
    // desktop can be a monitor nobody is looking at.
    val owner = LocalWindow.current
    val state = rememberDialogState(
        position = if (fitsContent || owner == null) WindowPosition(Alignment.Center) else centredOver(owner, size),
        size = if (fitsContent) DpSize.Unspecified else size,
    )
    var placed by remember { mutableStateOf(!fitsContent) }
    DialogWindow(
        onCloseRequest = onClose,
        state = state,
        visible = placed,
        title = title,
        onPreviewKeyEvent = { event ->
            if (event.type != KeyEventType.KeyDown) return@DialogWindow false
            when (event.key) {
                Key.Escape -> { currentOnClose(); true }
                Key.Enter, Key.NumPadEnter -> currentOnSubmit?.let { it(); true } ?: false
                else -> false
            }
        },
    ) {
        var contentHeight by remember { mutableStateOf<Dp?>(null) }
        if (fitsContent) {
            // By the time this runs Compose has packed the hidden window, so its size is final. The
            // window itself is moved, not [state]: the move Compose made when it created the window
            // is still queued as an event, and delivering it copies the window's location back into
            // the state — a position put in the state now would be overwritten before it was applied,
            // leaving the dialog in the middle of the desktop. Moved here, that event reports this.
            LaunchedEffect(Unit) {
                if (owner != null) {
                    val at = centredOver(owner, DpSize(window.width.dp, window.height.dp))
                    window.setLocation(at.x.value.roundToInt(), at.y.value.roundToInt())
                }
                placed = true
            }
            // The pack allowed for frame insets the toolkit guessed; the real ones are known once the
            // window is up. Fitted again then, and whenever the content changes after that (a list
            // that loads, an error under a field) — usually by nothing, or a few pixels.
            var opened by remember { mutableStateOf(window.isShowing) }
            DisposableEffect(window) {
                val listener = object : WindowAdapter() {
                    override fun windowOpened(e: WindowEvent) {
                        opened = true
                    }
                }
                window.addWindowListener(listener)
                onDispose { window.removeWindowListener(listener) }
            }
            LaunchedEffect(contentHeight, opened) {
                val height = contentHeight ?: return@LaunchedEffect
                if (!opened) return@LaunchedEffect
                val insets = window.insets
                val fitted = height + (insets.top + insets.bottom).dp
                if (abs((fitted - window.height.dp).value) < 1f) return@LaunchedEffect
                state.size = DpSize(window.width.dp, fitted)
            }
        }
        val density = LocalDensity.current
        // Applied again rather than inherited. A window composes its content in a sub-composition of
        // its own, and Jewel's components take their colours, metrics and typography from the theme
        // in scope where they are drawn — so a dialog that leaned on the main window's would be one
        // upstream change away from opening unstyled. Cheap insurance for something the user cannot
        // work around from inside.
        IntUiTheme(
            theme = ThemeFonts.theme(isDark),
            styling = ComponentStyling.default(),
        ) {
            // nop's own text-field context menu, the same one the main window provides — see
            // [NopTextContextMenu]. And this dialog as the window, so that whatever it opens in turn
            // (a folder chooser, another dialog) goes over it rather than over the main window.
            CompositionLocalProvider(
                LocalTextContextMenu provides NopTextContextMenu,
                LocalWindow provides window,
            ) {
                // Not filling the window until it is placed: Compose packs to the size content takes
                // at a vast (not unbounded) size, which a filling Box would take all of.
                Box((if (placed) Modifier.fillMaxSize() else Modifier).background(JewelTheme.globalColors.panelBackground)) {
                    Column(
                        modifier = if (fitsContent) {
                            // A set width rather than the window's: Compose measures content for
                            // packing at a vast width, where nothing would wrap and the height would
                            // come out short. And its whole height, even while the window is still
                            // shorter than that.
                            Modifier
                                .width(size.width)
                                .wrapContentHeight(Alignment.Top, unbounded = true)
                                .onSizeChanged { contentHeight = with(density) { it.height.toDp() } }
                        } else {
                            Modifier.fillMaxSize()
                        }.padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                        content = content,
                    )
                }
            }
        }
    }
}

/** Where a dialog of [size] sits centred over [owner], whose bounds are in the same units as dp here. */
private fun centredOver(owner: java.awt.Window, size: DpSize): WindowPosition =
    WindowPosition(
        x = (owner.x + (owner.width - size.width.value) / 2).dp,
        y = (owner.y + (owner.height - size.height.value) / 2).dp,
    )
