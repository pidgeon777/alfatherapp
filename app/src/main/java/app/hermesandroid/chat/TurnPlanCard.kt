package app.hermesandroid.chat

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.hermesandroid.R
import app.hermesandroid.ui.theme.C
import app.hermesandroid.ui.theme.CType
import app.hermesandroid.ui.theme.Radii

@Composable
internal fun TurnPlanCard(plan: SessionPlan) {
    val steps = plan.steps
    if (steps.isEmpty()) return
    val c = C.colors
    val byId = steps.associateBy(PlanStep::id)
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
                Text(stringResource(R.string.task_plan_count, steps.count { it.status == "completed" }, steps.size),
                    style = CType.caption, color = c.secondary)
                Box(Modifier.weight(1f, fill = true)) {
                    if (!expanded) steps.firstOrNull { it.status == "in_progress" }?.let {
                        Text(it.content, style = CType.caption, color = c.secondary, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
                Text(if (expanded) "▴" else "▾", color = c.secondary, modifier = Modifier.clearAndSetSemantics {})
            }
            if (expanded) Column(
                Modifier.fillMaxWidth().heightIn(max = 164.dp).verticalScroll(rememberScrollState()).padding(start = 12.dp, end = 12.dp, bottom = 10.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                steps.forEach { step ->
                    var depth = 0
                    var parent = step.parent
                    while (parent != null && depth < 4) {
                        val node = byId[parent] ?: break
                        depth++
                        parent = node.parent
                    }
                    Row(Modifier.fillMaxWidth().padding(start = (depth * 12).dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        val status = when (step.status) {
                            "in_progress" -> R.string.task_plan_active
                            "completed" -> R.string.task_plan_done
                            "cancelled" -> R.string.task_plan_cancelled
                            else -> R.string.task_plan_pending
                        }
                        Text(stringResource(status), style = CType.caption, color = c.secondary)
                        Text(step.content, style = CType.subheadline, color = c.text, modifier = Modifier.weight(1f))
                    }
                }
            }
        }
    }
}
