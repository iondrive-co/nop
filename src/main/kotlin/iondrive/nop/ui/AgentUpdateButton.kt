package iondrive.nop.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path as ComposePath
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import iondrive.nop.agent.CliUpdates
import org.jetbrains.jewel.foundation.ExperimentalJewelApi
import org.jetbrains.jewel.foundation.theme.JewelTheme
import org.jetbrains.jewel.ui.component.IconButton
import org.jetbrains.jewel.ui.component.Text
import org.jetbrains.jewel.ui.component.Tooltip

/**
 * Checks for and applies updates to installed vendor agent CLIs via [CliUpdates]. Sits beside
 * [ThemeToggleButton] in the project bar.
 */
@OptIn(ExperimentalJewelApi::class, androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
internal fun AgentUpdateButton(
    status: CliUpdates.Status = CliUpdates.status,
    onUpdate: () -> Unit = { CliUpdates.updateNow() },
    modifier: Modifier = Modifier,
) {
    val isDark = JewelTheme.isDark
    val updating = status is CliUpdates.Status.Updating
    val failed = status is CliUpdates.Status.Done && status.results.any { !it.outcome.success }
    val tint = when {
        updating -> AgentStatusColors(isDark).working
        failed -> ChangeColors.REMOVED
        isDark -> ProjectIconTintDark
        else -> ProjectIconTintLight
    }
    Box(modifier = modifier.padding(vertical = 8.dp)) {
        Tooltip(tooltip = { Text(agentUpdateTooltip(status)) }) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                IconButton(
                    onClick = { if (!updating) onUpdate() },
                ) {
                    Box(Modifier.size(16.dp), contentAlignment = Alignment.Center) {
                        if (updating) WorkingArc(14.dp, tint)
                        else Canvas(Modifier.size(16.dp)) { drawAgentUpdateIcon(tint) }
                    }
                }
                // In words as well: the arc stands still where turning it would cost too much.
                if (updating) Text(agentUpdateTooltip(status), color = tint, fontSize = 10.sp, maxLines = 1)
            }
        }
    }
}

/**
 * The button's tooltip: what a click does, or what one is doing now. What the updaters printed is in
 * nop's log; only a failure is worth a word here, because it is what turned the icon red.
 */
internal fun agentUpdateTooltip(status: CliUpdates.Status): String = when (status) {
    CliUpdates.Status.Idle -> UPDATE_AGENTS
    is CliUpdates.Status.Updating -> when {
        status.refreshingModels -> "Refreshing model lists…"
        status.provider != null -> "Updating ${status.provider.label}…"
        else -> "Updating agents…"
    }
    is CliUpdates.Status.Done -> {
        val failed = status.results.filter { !it.outcome.success }.joinToString(" and ") { it.provider.label }
        if (failed.isEmpty()) UPDATE_AGENTS else "$UPDATE_AGENTS ($failed failed last time)"
    }
}

private const val UPDATE_AGENTS = "Update agents"

/** A downward arrow into an open tray, scaled from a 16-unit grid. */
internal fun DrawScope.drawAgentUpdateIcon(tint: Color) {
    scale(size.minDimension / 16f, pivot = Offset.Zero) {
        val stroke = Stroke(width = 1.3f, cap = StrokeCap.Round, join = StrokeJoin.Round)
        drawLine(tint, Offset(8f, 2.2f), Offset(8f, 10.2f), strokeWidth = 1.3f, cap = StrokeCap.Round)
        drawPath(
            ComposePath().apply {
                moveTo(5.2f, 7.4f)
                lineTo(8f, 10.2f)
                lineTo(10.8f, 7.4f)
            },
            color = tint,
            style = stroke,
        )
        drawPath(
            ComposePath().apply {
                moveTo(2.6f, 10.8f)
                lineTo(2.6f, 13.4f)
                lineTo(13.4f, 13.4f)
                lineTo(13.4f, 10.8f)
            },
            color = tint,
            style = stroke,
        )
    }
}
