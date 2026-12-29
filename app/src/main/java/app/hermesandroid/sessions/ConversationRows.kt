package app.hermesandroid.sessions

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.hermesandroid.R
import app.hermesandroid.ui.icons.AF
import app.hermesandroid.ui.theme.C
import androidx.compose.animation.core.*
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalContext
import app.hermesandroid.ui.theme.reducedMotion

internal val mint: Color @Composable get() = if (C.colors.dark) Color(0xff8be3c8) else Color(0xff00684f)
private val sky: Color @Composable get() = if (C.colors.dark) Color(0xffb4d7fa) else Color(0xff205690)
private val gold: Color @Composable get() = if (C.colors.dark) Color(0xffffcc86) else Color(0xff915900)

internal class ReceiptDisplay(val clock: ReceiptClock, val now: State<Long>)
internal val LocalActivityMotion = compositionLocalOf { false }
internal val LocalReceiptDisplay = staticCompositionLocalOf<ReceiptDisplay> { error("No drawer clock") }

@Composable internal fun Caption(value: String, modifier: Modifier = Modifier, color: Color = C.colors.secondary,
                                size: Int = 13, lines: Int = 1, bold: Boolean = false) {
    Text(value, modifier, color, fontSize = size.sp, lineHeight = (size + 4).sp,
        fontWeight = if (bold) FontWeight.SemiBold else FontWeight.Medium,
        maxLines = lines, overflow = TextOverflow.Ellipsis)
}

@Composable private fun Receipt(item: ConversationItem, options: ConversationOptions, modifier: Modifier = Modifier) {
    if (!options.time) return
    val display = LocalReceiptDisplay.current
    val context = LocalContext.current
    val time = item.time
    val value = if (time == null) stringResource(if (item.row.messageCount == 0) R.string.v3_never else R.string.v3_missing)
    else {
        val now = if (options.format == ReceiptFormat.Relative) display.now.value else 0L
        val result = display.clock.format(time, now, options.format) { id, n -> context.getString(id, n) }
        if (item.received != null) result else stringResource(R.string.v3_activity, result)
    }
    Caption(value, modifier, lines = 2)
}

@Composable private fun Model(item: ConversationItem, options: ConversationOptions, modifier: Modifier = Modifier) {
    if (options.model) Caption(item.model ?: "–", modifier, sky, bold = true)
}

@Composable private fun Total(item: ConversationItem, options: ConversationOptions, modifier: Modifier = Modifier) {
    if (!options.messages) return
    Row(modifier, verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(3.dp)) {
        Icon(AF.ChatBubbleOutline, stringResource(R.string.v3_total), Modifier.size(15.dp), tint = C.colors.text)
        Caption(item.row.messageCount?.toString() ?: "–", color = C.colors.text, bold = true)
    }
}

@Composable internal fun UnreadDot() {
    Icon(AF.Circle, stringResource(R.string.v3_unread_row), Modifier.size(11.dp), tint = sky)
}

@Composable internal fun RowMarks(item: ConversationItem) {
    if (item.row.pinned) Icon(AF.PushPin, stringResource(R.string.v3_pinned_row), Modifier.size(14.dp), tint = mint)
    if (item.star) Icon(AF.Star, stringResource(R.string.v3_star_row), Modifier.size(14.dp), tint = gold)
    if (item.approval) Icon(AF.VerifiedUser, stringResource(R.string.v3_approve), Modifier.size(16.dp), tint = gold)
    if (item.showUncertainty) Phase(Stage.Lost, size = 16, animate = false)
    item.delivery?.let { Phase(it, size = 16, animate = false) }
}

@Composable private fun Name(item: ConversationItem, modifier: Modifier, bot: String? = null) {
    Row(modifier, verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        if (item.unread) UnreadDot()
        Column(Modifier.weight(1f)) {
            Caption(item.row.title, color = C.colors.text, size = 15, lines = 2, bold = true)
            if (bot != null) Caption(bot, color = sky, size = 12)
            if (item.hasMarks) Wrap { RowMarks(item) }
        }
    }
}

@Composable private fun Mark(icon: ImageVector, id: Int, tint: Color, verbose: Boolean, count: Int? = null) {
    val label = stringResource(id)
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(3.dp)) {
        Icon(icon, if (verbose) null else label, Modifier.size(16.dp), tint = tint)
        if (count != null || verbose) Caption(listOfNotNull(label.takeIf { verbose }, count).joinToString(" "), color = tint)
    }
}

@Composable private fun DraftMark(local: LocalSignals, verbose: Boolean) {
    if (local.draft == null) return
    if (local.draft.isBlank()) Mark(AF.Description, R.string.v3_empty, gold, verbose)
    else Mark(AF.Edit, R.string.v3_draft, gold, verbose)
}

@Composable private fun Voice(local: LocalSignals, verbose: Boolean) {
    if (local.recording) Mark(AF.Mic, R.string.v3_mic, C.colors.red, verbose)
    if (local.transcribing > 0) Mark(AF.GraphicEq, R.string.v3_stt, sky, verbose, local.transcribing)
}

@Composable private fun Preparation(local: LocalSignals, verbose: Boolean = false, draft: Boolean = true) {
    if (draft) DraftMark(local, verbose)
    if (local.files > 0) Mark(AF.AttachFile, R.string.v3_files, sky, verbose, local.files)
    Voice(local, verbose)
    if (local.compressions > 0) Mark(AF.CloseFullscreen, R.string.v3_zip, C.colors.voice, verbose)
}

@Composable private fun stageColor(stage: Stage) = when (stage) {
    Stage.Waiting -> gold
    Stage.Lost, Stage.Failed -> C.colors.red
    Stage.Ack -> sky
    Stage.Stream, Stage.Busy, Stage.Done -> mint
    else -> C.colors.secondary
}

internal val ConversationItem.hasMarks get() = row.pinned || star || approval || showUncertainty || delivery != null

@Composable internal fun Phase(item: ConversationItem, verbose: Boolean = false, always: Boolean = false, size: Int = 19, animate: Boolean = true) {
    Phase(item.primary, verbose, always, size, animate, item.toolRunning)
}

@Composable internal fun Phase(stage: Stage, verbose: Boolean = false, always: Boolean = false, size: Int = 19,
    animate: Boolean = true, toolRunning: Boolean = false) {
    if (!always && stage == Stage.Ready) return
    val tint = stageColor(stage)
    val icon = when (stage) {
        Stage.Waiting -> AF.Schedule
        Stage.Lost -> AF.Warning
        Stage.Failed -> AF.Error
        Stage.Ack -> AF.Check
        Stage.Stream -> AF.Sync
        Stage.Busy -> if (toolRunning) AF.Wrench else AF.MoreHoriz
        Stage.Done -> AF.CheckCircle
        Stage.Stopped -> AF.Stop
        Stage.Ready -> AF.ChatBubbleOutline
    }
    val label = stringResource(if (toolRunning) R.string.v3_tool_running else stage.label)
    var modifier = Modifier.size(size.dp)
    val writing = stage == Stage.Stream
    if (animate && (writing || stage == Stage.Busy) && LocalActivityMotion.current && !reducedMotion()) {
        var visible by remember { mutableStateOf(false) }
        modifier = modifier.onGloballyPositioned { visible = !it.boundsInWindow().isEmpty }
        if (visible) {
            val progress = rememberInfiniteTransition(label = "activity").animateFloat(0f, 1f,
                infiniteRepeatable(tween(1100, easing = LinearEasing)), label = "turn")
            modifier = modifier.semantics { testTag = if (writing) "reply-rotation" else "work-pulse" }
                .graphicsLayer {
                    // Read animation state only in the layer, never while projecting rows.
                    if (writing) rotationZ = 360f * progress.value
                    else alpha = .5f + kotlin.math.abs(progress.value - .5f)
                }
        }
    }
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        Icon(icon, label, modifier, tint = tint)
        if (verbose) Caption(label, Modifier.clearAndSetSemantics {}, color = tint, lines = 2)
    }
}

@Composable private fun Wrap(content: @Composable FlowRowScope.() -> Unit) {
    FlowRow(horizontalArrangement = Arrangement.spacedBy(9.dp), verticalArrangement = Arrangement.spacedBy(5.dp),
        itemVerticalAlignment = Alignment.CenterVertically, content = content)
}

@Composable private fun Preview(local: LocalSignals, hide: Boolean) {
    val draft = local.draft
    when {
        draft == null -> Caption(stringResource(R.string.v3_none))
        hide || draft.isBlank() -> DraftMark(local, true)
        else -> Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            DraftMark(local, false)
            Caption(draft.take(320), color = C.colors.text, size = 14, lines = 2)
        }
    }
}

@Composable private fun Path(item: ConversationItem) {
    val stage = item.primary
    val step = when (stage) {
        Stage.Ready -> -1
        Stage.Waiting -> 0
        Stage.Lost, Stage.Ack -> 1
        Stage.Stream, Stage.Busy -> 2
        else -> 3
    }
    Row(verticalAlignment = Alignment.CenterVertically) {
        repeat(4) { i ->
            Box(Modifier.weight(1f), contentAlignment = Alignment.Center) {
                Row {
                    repeat(2) { half ->
                        val edge = i + half - 1
                        Spacer(Modifier.weight(1f).height(2.dp).background(when {
                            edge !in 0..2 -> Color.Transparent
                            edge < step -> mint
                            else -> C.colors.tertiary.copy(alpha = .4f)
                        }))
                    }
                }
                if (step == i) Phase(item) else Box(Modifier.size(7.dp).background(if (i < step) mint else C.colors.tertiary, CircleShape))
            }
        }
        Caption(stringResource(item.primaryLabel), Modifier.weight(1.9f).clearAndSetSemantics {}, stageColor(stage), 12, 3)
    }
}

@Composable private fun Register(item: ConversationItem, o: ConversationOptions) {
    val local = item.local
    Row(verticalAlignment = Alignment.CenterVertically) {
        Receipt(item, o, Modifier.weight(1.25f))
        Model(item, o, Modifier.weight(1f))
        Total(item, o, Modifier.weight(.9f))
    }
    Row(verticalAlignment = Alignment.CenterVertically) {
        for (field in Field.entries.drop(3)) {
            if (field != Field.Draft) VerticalDivider(Modifier.height(20.dp))
            Box(Modifier.weight(1f), contentAlignment = Alignment.Center) {
                when {
                    field == Field.Draft && local.draft != null -> DraftMark(local, false)
                    field == Field.Files && local.draft != null -> Caption(local.files.toString(), color = sky)
                    field == Field.Voice && (local.recording || local.transcribing > 0) -> Wrap { Voice(local, false) }
                    field == Field.Context && local.compressions > 0 -> Mark(AF.CloseFullscreen, R.string.v3_zip, C.colors.voice, false)
                    field == Field.Send -> Phase(item, always = !item.approval)
                    else -> Caption("–")
                }
            }
        }
    }
}

@Composable internal fun ConversationBody(item: ConversationItem, o: ConversationOptions, signals: DrawerSignals,
    expanded: Boolean, toggle: () -> Unit, gestures: Modifier, branch: @Composable () -> Unit) {
    val view = o.view
    val local = item.local
    val stage = item.primary
    val c = C.colors
    val compact = view == ConversationView.Detail || view == ConversationView.Compact
    val shade = if (signals.selected) (if (c.dark) Color(0xff192c28) else Color(0xffdbf4eb)) else c.canvas
    Column(Modifier.fillMaxWidth().background(shade)) {
        FullHeightGutterRow(modifier = gestures.padding(start = 12.dp, end = if (view == ConversationView.Detail) 2.dp else 12.dp),
            leading = branch, spacing = 5.dp) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(7.dp)) {
                when (view) {
                    ConversationView.Avatar -> Box(Modifier.size(44.dp).background(stageColor(stage).copy(alpha = .14f), CircleShape),
                        contentAlignment = Alignment.Center) { Phase(item, always = !item.approval, size = 24) }
                    ConversationView.Groups -> Phase(item, always = !item.approval, size = 21)
                    ConversationView.Lane -> if (o.time || o.messages) Column(Modifier.width(88.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                        Receipt(item, o); Total(item, o)
                    }
                    else -> Unit
                }
                Column(Modifier.weight(1f).padding(vertical = if (compact) 9.dp else 11.dp),
                    verticalArrangement = Arrangement.spacedBy(if (compact) 4.dp else 6.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                        Name(item, Modifier.weight(1f), signals.bot)
                        when (view) {
                            ConversationView.Compact -> Box(Modifier.widthIn(max = 132.dp)) { Wrap { Preparation(local); Phase(item) } }
                            ConversationView.DoubleRow, ConversationView.Draft, ConversationView.Groups -> Receipt(item, o, Modifier.widthIn(max = 128.dp))
                            ConversationView.Avatar, ConversationView.Path, ConversationView.Quick -> Total(item, o, Modifier.widthIn(max = 102.dp))
                            ConversationView.Detail -> Model(item, o, Modifier.widthIn(max = 114.dp))
                            else -> Unit
                        }
                    }
                    when (view) {
                        ConversationView.Compact -> Wrap { Model(item, o); Total(item, o); Receipt(item, o) }
                        ConversationView.DoubleRow -> {
                            Wrap { Model(item, o); Total(item, o); Phase(item, verbose = true) }
                            Wrap { Preparation(local, true) }
                        }
                        ConversationView.Register -> Register(item, o)
                        ConversationView.Avatar -> {
                            Wrap { Model(item, o); Receipt(item, o) }
                            Wrap {
                                if (stage != Stage.Ready) Caption(stringResource(item.primaryLabel), Modifier.clearAndSetSemantics {}, color = stageColor(stage))
                                Preparation(local)
                            }
                        }
                        ConversationView.Groups -> {
                            Row { Model(item, o, Modifier.weight(1f)); Total(item, o) }
                            Wrap { Preparation(local) }
                        }
                        ConversationView.Path -> {
                            Wrap { Receipt(item, o); Model(item, o) }
                            Wrap { Preparation(local) }
                            if (!item.approval || stage != Stage.Ready) Path(item)
                        }
                        ConversationView.Detail -> Wrap { Total(item, o); Receipt(item, o); Preparation(local); Phase(item) }
                        ConversationView.Quick -> {
                            Wrap { Preparation(local, true); Phase(item, verbose = true) }
                            Wrap { Receipt(item, o); Model(item, o) }
                        }
                        ConversationView.Draft -> {
                            Preview(local, o.hideDraft)
                            Wrap { Model(item, o); Total(item, o); Preparation(local, draft = false); Phase(item, verbose = true) }
                        }
                        ConversationView.Lane -> Wrap { Model(item, o); Preparation(local) }
                        ConversationView.Classic -> Unit
                    }
                }
                if (view == ConversationView.Lane) Phase(item, always = !item.approval)
                if (view == ConversationView.Detail) IconButton(onClick = toggle, modifier = Modifier.size(48.dp)) {
                    Icon(AF.ExpandMore, stringResource(if (expanded) R.string.drawer_close_detail else R.string.drawer_detail),
                        Modifier.rotate(if (expanded) 180f else 0f), tint = mint)
                }
            }
        }
        if (view == ConversationView.Detail && expanded) Column(Modifier.fillMaxWidth().background(c.raised).padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Preview(local, o.hideDraft)
            Wrap { Preparation(local, true, draft = false) }
            if (stage != Stage.Ready) Caption(stringResource(item.primaryLabel), color = stageColor(stage), lines = 2)
        }
        HorizontalDivider(color = c.tertiary.copy(alpha = .2f))
    }
}

@Composable private fun LegendLine(description: Int, symbol: @Composable () -> Unit) {
    Row(Modifier.fillMaxWidth().padding(vertical = 5.dp).semantics(mergeDescendants = true) {},
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        Box(Modifier.size(24.dp).clearAndSetSemantics {}, contentAlignment = Alignment.Center) { symbol() }
        Caption(stringResource(description), Modifier.weight(1f), C.colors.text, 14, Int.MAX_VALUE)
    }
}

@Composable private fun LegendTitle(id: Int) {
    Caption(stringResource(id), Modifier.padding(top = 12.dp, bottom = 4.dp).semantics { heading() }, mint, 16, 3, true)
}

@Composable internal fun SignalLegend() {
    LegendTitle(R.string.v3_hot)
    LegendLine(R.string.v3_guide_busy) { Phase(Stage.Busy, animate = false) }
    LegendLine(R.string.v3_guide_tool) { Phase(Stage.Busy, animate = false, toolRunning = true) }
    LegendLine(R.string.v3_guide_stream) { Phase(Stage.Stream, animate = false) }
    LegendLine(R.string.v3_guide_done) { Phase(Stage.Done) }
    LegendLine(R.string.v3_stop) { Phase(Stage.Stopped) }
    LegendLine(R.string.v3_guide_ready) { Phase(Stage.Ready, always = true) }
    Caption(stringResource(R.string.v3_guide_live), lines = Int.MAX_VALUE)
    LegendTitle(R.string.v3_delivery)
    LegendLine(R.string.v3_guide_send) { Phase(Stage.Waiting) }
    LegendLine(R.string.v3_guide_ack) { Phase(Stage.Ack) }
    LegendLine(R.string.v3_guide_lost) { Phase(Stage.Lost) }
    LegendLine(R.string.v3_guide_fail) { Phase(Stage.Failed) }
    Caption(stringResource(R.string.v3_guide_path), lines = Int.MAX_VALUE)
    LegendTitle(R.string.v3_reading)
    LegendLine(R.string.v3_guide_read) { UnreadDot() }
    LegendLine(R.string.v3_guide_total) { Icon(AF.ChatBubbleOutline, null, tint = C.colors.text) }
    LegendLine(R.string.v3_pinned_row) { Icon(AF.PushPin, null, tint = mint) }
    LegendLine(R.string.v3_star_row) { Icon(AF.Star, null, tint = gold) }
    LegendLine(R.string.v3_approve) { Icon(AF.VerifiedUser, null, tint = gold) }
    LegendLine(R.string.v3_draft) { Icon(AF.Edit, null, tint = gold) }
    LegendLine(R.string.v3_guide_empty) { Icon(AF.Description, null, tint = gold) }
    LegendLine(R.string.v3_guide_files) { Icon(AF.AttachFile, null, tint = sky) }
    LegendLine(R.string.v3_mic) { Icon(AF.Mic, null, tint = C.colors.red) }
    LegendLine(R.string.v3_guide_stt) { Icon(AF.GraphicEq, null, tint = sky) }
    LegendLine(R.string.v3_guide_zip) { Icon(AF.CloseFullscreen, null, tint = C.colors.voice) }
    Caption(stringResource(R.string.v3_guide_filter), Modifier.padding(vertical = 8.dp), lines = Int.MAX_VALUE)
    LegendLine(R.string.v3_guide_search) { Icon(AF.Search, null, tint = C.colors.text) }
    Caption(stringResource(R.string.v3_help), lines = Int.MAX_VALUE)
}

@Composable internal fun ActivityCard(item: ConversationItem, o: ConversationOptions, modifier: Modifier) {
    Column(modifier.background(C.colors.raised, RoundedCornerShape(10.dp)).padding(9.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) { Name(item, Modifier.weight(1f)); Phase(item, animate = false) }
        Wrap { Model(item, o); Total(item, o); Receipt(item, o); Preparation(item.local) }
    }
}
