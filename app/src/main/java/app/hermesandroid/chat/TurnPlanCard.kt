package app.hermesandroid.chat

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.Icon
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.hermesandroid.R
import app.hermesandroid.ui.icons.AF
import app.hermesandroid.ui.theme.C
import app.hermesandroid.ui.theme.CType
import app.hermesandroid.ui.theme.Radii
import app.hermesandroid.ui.theme.reducedMotion

@Composable
internal fun TurnPlanCard(plan: SessionPlan, loaded: LoadedPlan, view: TaskPlanView, change: (TaskPlanView) -> Unit) {
    val historical = view.scope == TaskPlanScope.Loaded
    val entries = if (historical) loaded.entries else plan.entries
    val partial = historical && loaded.partial
    if (entries.isEmpty() && !partial) return
    val projected = remember(entries, view.effectiveOrder, view.statuses) {
        projectTaskPlan(entries, view.effectiveOrder, view.statuses)
    }
    val filtered = entries.isNotEmpty() && projected.total == 0
    val c = C.colors
    val expanded = plan.expanded
    val action = stringResource(if (expanded) R.string.task_plan_collapse else R.string.task_plan_expand)
    val state = stringResource(if (expanded) R.string.task_plan_expanded else R.string.task_plan_collapsed)
    Surface(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp), shape = Radii.md) {
        Column {
            Row(
                Modifier.fillMaxWidth().clickable(onClickLabel = action, role = Role.Button, onClick = plan::toggle)
                    .semantics { stateDescription = state }
                    .heightIn(min = 48.dp).padding(horizontal = 12.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(stringResource(R.string.task_plan_title), style = CType.subheadline, color = c.text)
                Text(stringResource(R.string.task_plan_count, projected.completed, projected.total),
                    style = CType.caption, color = c.secondary)
                Box(Modifier.weight(1f, fill = true)) {
                    if (!expanded) projected.rows.firstOrNull { !it.contextOnly && it.step.status == "in_progress" }?.let {
                        Text(it.step.content, style = CType.caption, color = c.secondary, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
                Text(if (expanded) "▴" else "▾", color = c.secondary, modifier = Modifier.clearAndSetSemantics {})
            }
            if (partial) Text(stringResource(R.string.task_plan_partial), style = CType.caption, color = c.secondary,
                modifier = Modifier.padding(start = 12.dp, end = 12.dp, bottom = 6.dp))
            if (filtered) {
                Text(stringResource(R.string.task_plan_filtered), style = CType.caption, color = c.secondary,
                    modifier = Modifier.padding(horizontal = 12.dp))
                TextButton(onClick = { change(view.copy(statuses = TaskPlanStatus.all)) }) {
                    Text(stringResource(R.string.task_plan_show_all))
                }
            }
            if (expanded && projected.rows.isNotEmpty()) {
                val list = rememberLazyListState()
                val reduceMotion = reducedMotion()
                LazyColumn(
                    Modifier.fillMaxWidth().heightIn(max = 164.dp),
                    state = list,
                    contentPadding = PaddingValues(start = 12.dp, end = 12.dp, bottom = 10.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    items(projected.rows, key = { it.step.id }) { row ->
                        val visible by remember(list, row.step.id) {
                            derivedStateOf {
                                val layout = list.layoutInfo
                                layout.visibleItemsInfo.any {
                                    it.key == row.step.id && it.offset < layout.viewportEndOffset &&
                                        it.offset + it.size > layout.viewportStartOffset
                                }
                            }
                        }
                        TaskPlanRow(row, !row.contextOnly && row.step.status == "in_progress" && !reduceMotion && visible)
                    }
                }
            }
        }
    }
}

@Composable
private fun TaskPlanRow(row: PlanDisplayRow, animateActive: Boolean) {
    val c = C.colors
    val step = row.step
    val done = step.status == "completed"
    val state = stringResource(TaskPlanStatus.forStep(step).statusLabel())
    val label = if (row.contextOnly) stringResource(R.string.task_plan_context_status, state) else state
    Row(
        Modifier.fillMaxWidth().padding(start = (row.depth.coerceAtMost(4) * 12).dp)
            .semantics(mergeDescendants = true) { stateDescription = label },
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        when (if (row.contextOnly) "context" else step.status) {
            "completed" -> Box(Modifier.size(18.dp), contentAlignment = Alignment.Center) {
                Icon(AF.Circle, null, tint = c.success, modifier = Modifier.matchParentSize())
                Icon(AF.Check, null, tint = c.canvas, modifier = Modifier.size(12.dp))
            }
            "in_progress" -> {
                val rotation = if (animateActive) rememberInfiniteTransition(label = "active task").animateFloat(
                    0f, 360f, infiniteRepeatable(tween(4200, easing = LinearEasing)), label = "task spin",
                ) else null
                Icon(AF.Sync, null, tint = c.accent, modifier = Modifier.size(18.dp).graphicsLayer {
                    rotationZ = rotation?.value ?: 0f
                })
            }
            "cancelled" -> Icon(AF.Cancel, null, tint = c.orange, modifier = Modifier.size(18.dp))
            "removed" -> Icon(AF.Cancel, null, tint = c.secondary, modifier = Modifier.size(18.dp))
            "context" -> Box(Modifier.size(18.dp))
            else -> Icon(AF.RadioButtonUnchecked, null, tint = c.secondary, modifier = Modifier.size(18.dp))
        }
        Text(step.content,
            style = CType.subheadline.copy(textDecoration = if (done) TextDecoration.LineThrough else TextDecoration.None),
            color = if (done || row.contextOnly) c.secondary else c.text,
            modifier = Modifier.weight(1f),
        )
    }
}

internal fun TaskPlanStatus.statusLabel() = when (this) {
    TaskPlanStatus.Active -> R.string.task_plan_active
    TaskPlanStatus.Pending -> R.string.task_plan_pending
    TaskPlanStatus.Completed -> R.string.task_plan_done
    TaskPlanStatus.Cancelled -> R.string.task_plan_cancelled
    TaskPlanStatus.Removed -> R.string.task_plan_removed
}
