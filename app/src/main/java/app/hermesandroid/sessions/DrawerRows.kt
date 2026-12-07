package app.hermesandroid.sessions

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.hermesandroid.R
import app.hermesandroid.ui.components.ago
import app.hermesandroid.ui.icons.AF
import app.hermesandroid.ui.theme.*

internal data class DrawerSignals(val approval: Boolean=false,val unread: Boolean=false,val phase: String?=null,
                                val starred: Boolean=false,val bot: String?=null,val selected: Boolean=false,
                                val delegates: Int?=null, val lastEvent: String?=null, val model: String?=null)

@Composable internal fun phaseLabel(phase: String?): String? = when(phase) {
    "working", "running" -> stringResource(R.string.drawer_working)
    "waiting" -> stringResource(R.string.drawer_waiting)
    "starting" -> stringResource(R.string.drawer_starting)
    "finished" -> stringResource(R.string.progress_done)
    "failed" -> stringResource(R.string.progress_failed)
    "stopped" -> stringResource(R.string.progress_stopped)
    "idle" -> stringResource(R.string.drawer_idle)
    else -> null
}

@Composable private fun Note(text: String, color: Color=C.colors.secondary, lines: Int=2) {
    Text(text, style=CType.footnote,color=color,maxLines=lines,overflow=TextOverflow.Ellipsis)
}
@Composable internal fun DrawerMetadata(row: SessionRow, appearance: DrawerAppearance, signals: DrawerSignals) {
    if (appearance.modelPhase) {
        val phase = phaseLabel(signals.phase)?.let { label ->
            if (signals.phase in setOf("finished", "failed", "stopped")) "$label · ${stringResource(if (signals.unread) R.string.drawer_unread else R.string.drawer_read)}" else label
        }
        listOfNotNull(signals.model ?: row.model, phase, signals.delegates?.let { stringResource(R.string.sheets_agents_title, it) })
            .takeIf { it.isNotEmpty() }?.let { Note(it.joinToString(" · ")) }
    }
    if (appearance.activityCount) LastEvent(signals)
    if (appearance.activityCount) listOfNotNull(
        row.lastActivity?.let { stringResource(R.string.drawer_last, ago(it)) },
        row.messageCount?.let { stringResource(R.string.drawer_messages,it) },
    ).takeIf { it.isNotEmpty() }?.let { Note(it.joinToString(" · ")) }
}

@Composable private fun LastEvent(signals: DrawerSignals) {
    when (signals.lastEvent) {
        "tool.start", "tool.complete" -> Note(stringResource(R.string.chatscreen_tool) + " · " + stringResource(if (signals.lastEvent == "tool.start") R.string.drawer_working else R.string.progress_done))
        "subagent.start", "subagent.complete" -> Note(stringResource(R.string.delegate_unnamed) + " · " + stringResource(if (signals.lastEvent == "subagent.start") R.string.drawer_working else R.string.progress_done))
        "message.start" -> Note(stringResource(R.string.drawer_working))
        "message.complete", "message.done" -> phaseLabel(signals.phase)?.let { Note(it) }
    }
}

@Composable private fun Signals(signals: DrawerSignals, layout: DrawerLayout, showPhase: Boolean) {
    val c=C.colors
    if (signals.approval) Icon(AF.VerifiedUser,stringResource(R.string.chatsscreen_awaiting_approval),Modifier.size(18.dp),tint=c.attention)
    if (layout == DrawerLayout.Radar) {
        Note(stringResource(if (signals.unread) R.string.drawer_unread else R.string.drawer_read),if(signals.unread) c.attention else c.secondary)
        if (showPhase) phaseLabel(signals.phase)?.let { Note(it,layout.tint) }
    } else {
        if (signals.unread) Icon(AF.MarkEmailUnread,stringResource(R.string.drawer_unread),Modifier.size(16.dp),tint=c.attention)
    }
    if (!signals.approval && signals.phase in setOf("working","running","waiting","starting") && (layout != DrawerLayout.Radar || !showPhase)) {
        Icon(AF.Sync,phaseLabel(signals.phase),Modifier.size(16.dp),tint=c.text)
    }
    if(signals.starred) Icon(AF.Star,stringResource(R.string.chatsscreen_filter_starred),Modifier.size(14.dp),tint=c.accent)
}

/** A line running up to both row boundaries (not isolated dots or a per-frame animation). */
@Composable private fun Track(layout: DrawerLayout) {
    val color=layout.tint
    Canvas(Modifier.width(20.dp).fillMaxHeight()) {
        val x=size.width/2; val y=size.height/2
        drawLine(color.copy(alpha=.65f),Offset(x,0f),Offset(x,size.height),1.5.dp.toPx())
        if(layout == DrawerLayout.Rail) drawRect(color, Offset(x-3.dp.toPx(),y-3.dp.toPx()),androidx.compose.ui.geometry.Size(6.dp.toPx(),6.dp.toPx()))
        else drawCircle(color,4.dp.toPx(),Offset(x,y))
    }
}

/** Live row renderer. Navigation, menu actions and swipe handling belong to the wrapper. */
@Composable internal fun DrawerRowBody(entry: DrawerEntry, appearance: DrawerAppearance, signals: DrawerSignals,
                                      expanded: Boolean, toggleDetail: ()->Unit, modifier: Modifier=Modifier,
                                      branch: @Composable ()->Unit = {}) {
    val layout=appearance.layout; val row=entry.row; val c=C.colors
    val shade=when {
        signals.selected -> layout.tint.copy(alpha=.12f)
        layout == DrawerLayout.Ledger && entry.number % 2 == 0 -> c.raised
        else -> Color.Transparent
    }
    val large=LocalDensity.current.fontScale > 1.25f
    Column(Modifier.fillMaxWidth().background(shade)) {
        Row(modifier.fillMaxWidth().height(IntrinsicSize.Min).heightIn(min=when(layout){DrawerLayout.Tree->52.dp;DrawerLayout.Accordion->56.dp;else->48.dp}).padding(horizontal=10.dp),
            verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(6.dp)) {
            branch()
            when(layout) {
                DrawerLayout.Index -> Box(Modifier.widthIn(min=24.dp)) { Text(entry.initial,style=CType.title3,color=layout.tint) }
                DrawerLayout.Activity,DrawerLayout.Rail -> Track(layout)
                DrawerLayout.Tree -> Icon(AF.AccountTree,null,Modifier.size(16.dp),tint=c.secondary)
                DrawerLayout.Ledger -> Text(entry.number.toString(),style=CType.data,color=layout.tint,modifier=Modifier.widthIn(min=24.dp))
                DrawerLayout.Search,DrawerLayout.Lens -> Icon(AF.Search,null,Modifier.size(16.dp),tint=layout.tint)
                else -> Unit
            }
            val sideData=(layout == DrawerLayout.Ledger || layout == DrawerLayout.Rail) && !large && appearance.activityCount
            Column(Modifier.weight(1f).padding(vertical=4.dp)) {
                Text(row.title,style=if(signals.unread) CType.headline.semibold() else CType.headline,color=c.text,maxLines=if(large) 2 else 1,overflow=TextOverflow.Ellipsis)
                signals.bot?.let { Note(it) }
                if(layout != DrawerLayout.Accordion) {
                    DrawerMetadata(row,appearance.copy(activityCount=appearance.activityCount && !sideData),signals.copy(phase=signals.phase.takeUnless { layout == DrawerLayout.Radar }))
                }
                if (large) Row(horizontalArrangement=Arrangement.spacedBy(6.dp),verticalAlignment=Alignment.CenterVertically) { Signals(signals,layout,appearance.modelPhase) }
            }
            if(sideData) {
                LastEvent(signals)
                row.lastActivity?.let { Text(ago(it),style=CType.data,color=c.secondary,maxLines=1) }
                row.messageCount?.let { val label=stringResource(R.string.drawer_messages,it); Text("$it",Modifier.semantics { contentDescription=label },style=CType.data,color=c.text) }
            }
            if(!large) Row(verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(4.dp)) { Signals(signals,layout,appearance.modelPhase) }
            if(layout == DrawerLayout.Accordion) IconButton(onClick=toggleDetail,modifier=Modifier.size(48.dp)) {
                Icon(AF.ExpandMore,stringResource(if(expanded) R.string.drawer_close_detail else R.string.drawer_detail),Modifier.rotate(if(expanded) 180f else 0f),tint=layout.tint)
            }
        }
        if(layout == DrawerLayout.Accordion && expanded) Column(Modifier.fillMaxWidth().background(layout.tint.copy(alpha=.09f)).padding(horizontal=16.dp,vertical=10.dp)) {
            Note(stringResource(R.string.drawer_detail),layout.tint)
            row.preview?.let { Text(it,style=CType.body,color=c.text) }
            Note(stringResource(R.string.drawer_source,row.source)); DrawerMetadata(row,appearance,signals)
        }
        HorizontalDivider(color=c.hairline)
    }
}
