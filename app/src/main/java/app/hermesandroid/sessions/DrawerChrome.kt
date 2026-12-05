package app.hermesandroid.sessions

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.dp
import app.hermesandroid.Page
import app.hermesandroid.R
import app.hermesandroid.ui.icons.AF
import app.hermesandroid.ui.shell.Avatar
import app.hermesandroid.ui.theme.*

internal val DrawerLayout.tint: Color get() = when(this) {
    DrawerLayout.Rail -> Color(0xffa2e2c6); DrawerLayout.Radar -> Color(0xff90e0d4)
    DrawerLayout.Ledger -> Color(0xffe5d39e); DrawerLayout.Lens -> Color(0xffd9beff)
    DrawerLayout.Accordion -> Color(0xfff9c09a); else -> Color(0xfff4f4f3)
}
private data class Shortcut(val page: Page, val icon: ImageVector, val title: String, val count: Int = 0)

@Composable internal fun DrawerShortcuts(tasks: Int, pulse: Int?, go: (Page) -> Unit) {
    val items = listOfNotNull(Shortcut(Page.Tasks, AF.Board,stringResource(R.string.chatsscreen_tasks),tasks),
        Shortcut(Page.Bots, AF.Bots,stringResource(R.string.drawer_bots)),
        Shortcut(Page.Projects, AF.Folder,stringResource(R.string.chatsscreen_projects)),
        Shortcut(Page.Artifacts, AF.GridView,stringResource(R.string.chatsscreen_artifacts)),
        pulse?.let { Shortcut(Page.Pulse, AF.Pulse,"Pulse",it) })
    val density = LocalDensity.current; val measure = rememberTextMeasurer()
    val labels = items.map { if(it.count > 0) "${it.title} · ${it.count}" else it.title }
    val widths = remember(labels, density, measure) { labels.map { with(density) { measure.measure(it, CType.footnote).size.width.toDp() + 16.dp }.coerceAtLeast(48.dp) } }
    BoxWithConstraints(Modifier.fillMaxWidth().padding(horizontal = 4.dp)) {
        val allFit = widths.sumOf { it.value.toDouble() } <= maxWidth.value
        val visible = if (allFit) items.size else {
            var used = 48.dp; widths.takeWhile { used += it; used <= maxWidth }.size
        }
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            items.take(visible).forEachIndexed { index, item ->
                Column(Modifier.weight(widths[index].value).heightIn(min=48.dp).clickable(role=Role.Button) { go(item.page) },
                    horizontalAlignment=Alignment.CenterHorizontally, verticalArrangement=Arrangement.Center) {
                    Icon(item.icon,null,Modifier.size(16.dp),tint=C.colors.secondary)
                    Text(labels[index],style=CType.footnote,color=C.colors.text,maxLines=1)
                }
            }
            if (visible < items.size) {
                var more by remember { mutableStateOf(false) }; Box {
                    IconButton(onClick={more=true},modifier=Modifier.size(48.dp)) { Icon(AF.MoreHoriz,stringResource(R.string.drawer_more)) }
                    DropdownMenu(more,{more=false}) { for(i in visible until items.size) {
                        DropdownMenuItem(text={Text(labels[i])},leadingIcon={Icon(items[i].icon,null)},onClick={ more=false;go(items[i].page) })
                    } }
                }
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable internal fun DrawerFooter(layout: DrawerLayout, profile: String, image: ByteArray?, onSettings: ()->Unit,
                                      onProfiles: ()->Unit, onNew: ()->Unit) {
    val switchLabel=stringResource(R.string.drawer_profile)
    Row(Modifier.fillMaxWidth().padding(horizontal=10.dp,vertical=4.dp),verticalAlignment=Alignment.CenterVertically) {
        Row(Modifier.weight(1f).heightIn(min=48.dp).combinedClickable(onClick=onSettings,onLongClick=onProfiles,onLongClickLabel=switchLabel,role=Role.Button),
            verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(6.dp)) {
            Avatar(profile, size=28.dp,image=image)
            Text(stringResource(R.string.chatsscreen_settings),style=CType.callout,color=C.colors.text)
        }
        Spacer(Modifier.width(6.dp))
        Row(Modifier.weight(1f).background(layout.tint,RoundedCornerShape(24.dp)).heightIn(min=48.dp).clickable(role=Role.Button,onClick=onNew).padding(horizontal=8.dp),
            verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.Center) {
            Icon(AF.Add,null,Modifier.size(18.dp),tint=C.colors.onAccent)
            Text(stringResource(R.string.chatsscreen_new_chat),style=CType.callout.medium(),color=C.colors.onAccent)
        }
    }
}
