package iondrive.nop.ui

import androidx.compose.foundation.VerticalScrollbar
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollbarAdapter
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import iondrive.nop.agent.AgentSession
import iondrive.nop.agent.SavePreview
import iondrive.nop.agent.SaveRequests
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.jetbrains.jewel.foundation.theme.JewelTheme
import org.jetbrains.jewel.ui.component.DefaultButton
import org.jetbrains.jewel.ui.component.OutlinedButton
import org.jetbrains.jewel.ui.component.Text

/**
 * The file a private session's agent has asked to have saved, for the user to allow or not. Nothing
 * such a session does reaches the disk except through the Save button here, see [SaveRequests].
 *
 * One at a time, oldest first, and above the terminal for the reason [AgentPanel] gives.
 */
@Composable
fun SaveRequestPanel(session: AgentSession, modifier: Modifier = Modifier) {
    val requests = session.saveRequests ?: return
    val request = requests.waiting.firstOrNull() ?: return
    // Keyed, so nothing of one request's buttons carries over to the next one's.
    key(request) { SaveRequestCard(requests, request, session.projectDir, modifier) }
}

/** What there is to show of a request: [preview] is null for a file that is not text. */
private class Shown(val preview: SavePreview?, val isInProject: Boolean)

@Composable
internal fun SaveRequestCard(
    requests: SaveRequests,
    request: SaveRequests.Request,
    projectDir: File,
    modifier: Modifier = Modifier,
    settleMs: Long = SETTLE_MS,
) {
    val isDark = JewelTheme.isDark
    val warn = AgentStatusColors(isDark).asking
    val scope = rememberCoroutineScope()
    val found = request.found
    var shown by remember(found) { mutableStateOf<Shown?>(null) }
    // Off until it has been on screen for a moment: it appears where the terminal was, or where the
    // last request's button was, and a click already on its way there is not an answer to this one.
    var settled by remember(found) { mutableStateOf(false) }
    var saving by remember { mutableStateOf(false) }
    LaunchedEffect(found) {
        shown = withContext(Dispatchers.IO) {
            val project = projectDir.toPath().let { runCatching { it.toRealPath() }.getOrDefault(it) }
            Shown(SavePreview.of(found.content, request.content), found.file.startsWith(project))
        }
        delay(settleMs)
        settled = true
    }

    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 10.dp, vertical = 6.dp)
            .clip(RoundedCornerShape(8.dp))
            .background(JewelTheme.globalColors.panelBackground)
            .border(1.dp, warn.copy(alpha = 0.6f), RoundedCornerShape(8.dp))
            .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                if (found.content == null) "The agent asks to save a new file" else "The agent asks to change a file",
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier.weight(1f),
            )
            val more = requests.waiting.size - 1
            if (more > 0) Text("$more more after this", color = AgentMuted)
        }
        SelectionContainer { Text(found.file.toString(), fontFamily = NopFonts.Mono) }
        if (shown?.isInProject == false) Text("This is outside ${projectDir.name}.", color = warn)
        request.problem?.let { Text(it, color = warn) }
        // Ahead of the content, so that however little room the tab has, these are in it.
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            DefaultButton(
                onClick = {
                    saving = true
                    scope.launch {
                        withContext(Dispatchers.IO) { requests.approve(request, found) }
                        saving = false
                    }
                },
                enabled = settled && !saving,
            ) { Text("Save") }
            OutlinedButton(onClick = { requests.decline(request) }, enabled = settled && !saving) { Text("Don't save") }
            shown?.preview?.let { Text("${it.added} added, ${it.removed} removed", color = AgentMuted) }
        }
        shown?.let { content ->
            if (content.preview == null) {
                val was = found.content?.let { ", in place of ${size(it.size)}" }.orEmpty()
                Text("It is not text, so what is in it cannot be shown: ${size(request.content.size)}$was.", color = warn)
            } else {
                Changes(content.preview)
            }
        }
    }
}

@Composable
private fun Changes(preview: SavePreview) {
    val colors = currentDiffColors()
    val state = rememberLazyListState()
    Box(
        Modifier.fillMaxWidth().heightIn(max = CHANGES_MAX_HEIGHT)
            .clip(RoundedCornerShape(4.dp))
            .border(1.dp, colors.gutterDivider, RoundedCornerShape(4.dp)),
    ) {
        SelectionContainer {
            LazyColumn(state = state, modifier = Modifier.fillMaxWidth()) {
                items(preview.lines) { line ->
                    val (mark, background) = when (line.kind) {
                        SavePreview.Kind.ADDED -> "+" to colors.insertBg
                        SavePreview.Kind.REMOVED -> "-" to colors.deleteBg
                        SavePreview.Kind.SAME -> " " to Color.Transparent
                        SavePreview.Kind.SKIPPED -> "…" to colors.emptyBg
                    }
                    Text(
                        "$mark ${line.text}",
                        fontFamily = NopFonts.Mono,
                        color = if (line.kind == SavePreview.Kind.SKIPPED) colors.gutterFg else Color.Unspecified,
                        modifier = Modifier.fillMaxWidth().background(background).padding(start = 6.dp, end = 12.dp),
                    )
                }
            }
        }
        // As tall as the lines are, where filling the height would make a short change as tall as a long one.
        Box(Modifier.matchParentSize()) {
            VerticalScrollbar(
                adapter = rememberScrollbarAdapter(state),
                style = NopScrollbarStyle,
                modifier = Modifier.align(Alignment.CenterEnd).width(8.dp).fillMaxHeight(),
            )
        }
    }
}

private fun size(bytes: Int): String = if (bytes < 1024) "$bytes bytes" else "${bytes / 1024} KB"

private const val SETTLE_MS = 700L

/** Enough to read a change in, while the terminal below keeps some of the tab. */
private val CHANGES_MAX_HEIGHT = 280.dp
