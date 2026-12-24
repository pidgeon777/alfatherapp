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
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import app.hermesandroid.AppGraph
import app.hermesandroid.Page
import app.hermesandroid.settings.ConversationFields
import app.hermesandroid.ui.shell.Avatar as ProfileAvatar
import app.hermesandroid.ui.shell.profileTitle
import app.hermesandroid.sessions.ConversationView.*

internal enum class Panel { Filters, Fields, Tools, Settings, Pins, Legend }

internal class ConversationBar(val graph: AppGraph, val low: Boolean, val narrow: Boolean) {
    val options get() = graph.store.conversations
    val view get() = options.view
    val chats get() = graph.chats
    val controls get() = chats.drawer.controls
    val rail get() = view == Register && !low && !narrow
    var panel by mutableStateOf<Panel?>(null)
    var grid by mutableStateOf(true)
    var tray by mutableStateOf(false)
    fun apply(filter: Filter) {
        panel = null
        chats.applyFilter(filter)
        chats.drawer.list.requestScrollToItem(0)
    }
}

@Composable internal fun Action(icon: ImageVector, label: String, modifier: Modifier = Modifier,
    active: Boolean = false, text: Boolean = false, primary: Boolean = false, click: () -> Unit) {
    val color = if (primary) C.colors.canvas else if (active) mint else C.colors.text
    Row(modifier.defaultMinSize(minWidth = 44.dp, minHeight = 44.dp).clip(RoundedCornerShape(if (primary) 22.dp else 9.dp))
        .background(if (primary) mint else if (active) mint.copy(alpha = .13f) else Color.Transparent)
        .clickable(role = Role.Button, onClick = click).padding(horizontal = 5.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.Center) {
        Icon(icon, label, Modifier.size(21.dp), tint = color)
        if (text) Caption(label, Modifier.padding(start = 5.dp), color, bold = true)
    }
}

@Composable private fun ConversationBar.Tools(modifier: Modifier = Modifier, text: Boolean = false) {
    Action(AF.GridView, stringResource(R.string.v3_tools), modifier, text = text) {
        when {
            view == Avatar && !low -> grid = !grid
            view == Path && !low -> tray = !tray
            else -> panel = Panel.Tools
        }
    }
}

@Composable private fun ConversationBar.Settings() {
    Action(AF.Settings, stringResource(R.string.chatsscreen_settings)) { panel = Panel.Settings }
}

@Composable private fun ConversationBar.Profile(showProfile: () -> Unit) {
    val label = stringResource(R.string.v3_profile) + ": " + profileTitle(graph.profile)
    Box(Modifier.size(46.dp).semantics { contentDescription = label }.clickable(onClick = showProfile), contentAlignment = Alignment.Center) {
        ProfileAvatar(graph.profile, size = 32.dp, image = graph.avatars[graph.profile])
    }
}

@Composable private fun Create(modifier: Modifier = Modifier, named: Boolean = false, create: () -> Unit) {
    Action(AF.Add, stringResource(R.string.chatsscreen_new_chat), modifier, text = named, primary = true, click = create)
}

@Composable internal fun ConversationBar.Header(searching: Boolean, search: () -> Unit, create: () -> Unit, profile: () -> Unit) {
    Row(Modifier.fillMaxWidth().padding(start = 13.dp, end = 4.dp).heightIn(min = if (low) 44.dp else 52.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Caption(stringResource(R.string.app_name), Modifier.weight(1f), C.colors.text, 21, bold = true)
        when (view) {
            Register, Quick -> Settings()
            Avatar -> Profile(profile)
            Groups -> Tools()
            Draft -> Create(create = create)
            Lane -> Action(AF.Tune, stringResource(R.string.v3_fields)) { panel = Panel.Fields }
            else -> Unit
        }
        Action(AF.FilterList, stringResource(R.string.chatsscreen_filters), active = chats.filter != Filter.All) { panel = Panel.Filters }
        Action(AF.Search, stringResource(R.string.chatsscreen_search), active = searching, click = search)
    }
}

@Composable internal fun ConversationBar.Strip(count: Int, create: () -> Unit) {
    HorizontalDivider(color = C.colors.tertiary.copy(alpha = .25f))
    Row(Modifier.fillMaxWidth().background(C.colors.surface).padding(horizontal = 5.dp), verticalAlignment = Alignment.CenterVertically) {
        Row(Modifier.weight(1f).heightIn(min = 46.dp).clickable { panel = Panel.Pins }.padding(horizontal = 4.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            Icon(AF.PushPin, null, Modifier.size(16.dp), tint = mint)
            Caption(stringResource(controls.pins.label), Modifier.weight(1f, fill = false), C.colors.text, lines = 2, bold = true)
            Icon(AF.ExpandMore, null, Modifier.size(16.dp), tint = mint)
            Caption(count.toString(), color = mint)
        }
        if (view == Groups) Caption(stringResource(R.string.v3_by), Modifier.clip(RoundedCornerShape(8.dp))
            .background(if (controls.grouped) mint.copy(alpha = .16f) else C.colors.raised).clickable {
                controls.grouped = !controls.grouped
                chats.drawer.list.requestScrollToItem(0)
            }.padding(horizontal = 7.dp, vertical = 13.dp), mint, bold = true)
        if (view != Lane) Action(AF.Tune, stringResource(R.string.v3_fields), text = !narrow && view != Groups) { panel = Panel.Fields }
        when (view) {
            Compact -> if (low) Settings()
            DoubleRow, Detail, Draft -> Settings()
            Register, Quick -> Create(create = create)
            Avatar -> Tools()
            Lane -> Action(AF.ExpandMore, stringResource(R.string.v3_lane), active = controls.lane, text = true) { controls.lane = !controls.lane }
            else -> Unit
        }
    }
    HorizontalDivider(color = C.colors.tertiary.copy(alpha = .25f))
}

@Composable internal fun ConversationBar.Destinations(go: (Page) -> Unit, create: () -> Unit, side: Boolean = false, popup: Boolean = false) {
    val pages = listOf(Page.Tasks, Page.Bots, Page.Projects, Page.Artifacts)
    val tiled = popup || view == Avatar
    val icons = side || low && !popup || view == Register
    @Composable fun Destination(page: Page, modifier: Modifier) {
        val (image, name) = when (page) {
            Page.Tasks -> AF.Board to R.string.chatsscreen_tasks
            Page.Bots -> AF.Bots to R.string.drawer_bots
            Page.Projects -> AF.Folder to R.string.chatsscreen_projects
            else -> AF.GridView to R.string.chatsscreen_artifacts
        }
        val label = stringResource(name)
        val target = modifier.heightIn(min = 48.dp).clip(RoundedCornerShape(8.dp))
            .background(if (tiled) C.colors.raised else Color.Transparent).clickable(role = Role.Button) { panel = null; go(page) }
        @Composable fun Glyph() {
            Box {
                Icon(image, label, Modifier.size(20.dp), tint = C.colors.text)
                if (page == Page.Tasks && graph.tasks.unread.isNotEmpty()) Box(Modifier.size(7.dp).align(Alignment.TopEnd).background(mint, CircleShape))
            }
        }
        if (tiled) Row(target.padding(horizontal = 10.dp), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(7.dp)) { Glyph(); Caption(label, color = C.colors.text, lines = 2) }
        else Column(target, horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
            Glyph()
            if (!icons) Caption(label, color = C.colors.text, size = 12)
        }
    }
    if (side) Column(Modifier.width(48.dp).fillMaxHeight().background(C.colors.surface).verticalScroll(rememberScrollState())) {
        for (page in pages) Destination(page, Modifier.fillMaxWidth())
    } else Column(Modifier.fillMaxWidth().padding(if (tiled) 7.dp else 2.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
        for (group in pages.chunked(if (tiled) 2 else 4)) Row(Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(if (tiled) 6.dp else 2.dp)) {
            group.forEachIndexed { index, page ->
                if (!popup && view == DoubleRow && index == 2) Create(create = create)
                Destination(page, Modifier.weight(1f))
            }
            if (!popup && low && view == Compact) Create(create = create)
        }
    }
}

@Composable internal fun ConversationBar.Dock(count: Int, go: (Page) -> Unit, create: () -> Unit, profile: () -> Unit) {
    if (rail) return
    HorizontalDivider(color = C.colors.tertiary.copy(alpha = .25f))
    if (view == DoubleRow || view == Quick || view == Register || view == Compact && low) {
        Destinations(go, create)
        return
    }
    if (view == Path && tray && !low) Destinations(go, create)
    Row(Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = if (low) 2.dp else 7.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        when (view) {
            Compact -> { Profile(profile); Settings(); Spacer(Modifier.weight(.35f)); Create(Modifier.weight(1f), true, create) }
            Groups -> { Create(Modifier.weight(1f), true, create); Profile(profile); Settings() }
            Path -> { Tools(); Create(Modifier.weight(1f), true, create); Settings() }
            Detail -> { Tools(Modifier.weight(.85f).background(C.colors.raised, RoundedCornerShape(10.dp)), true); Create(Modifier.weight(1f), true, create) }
            Draft -> {
                Tools(Modifier.weight(.8f), true)
                Action(if (options.hideDraft) AF.Visibility else AF.VisibilityOff,
                    stringResource(if (options.hideDraft) R.string.v3_show else R.string.v3_hide), Modifier.weight(1.2f), text = true) {
                    graph.store.conversations = options.copy(hideDraft = !options.hideDraft)
                }
            }
            else -> { Settings(); Create(Modifier.weight(1f), true, create); if (low && view == Lane) Tools() }
        }
    }
    if (view == Draft && !low) Strip(count, create)
}

internal val categories = listOf(Filter.All, Filter.Starred, Filter.Unread, Filter.Approval, Filter.Running, Filter.Voice, Filter.Scheduled, Filter.Archived)
@Composable internal fun filterTitle(f: Filter, short: Boolean = false): String {
    if (f is Filter.Source) return f.name.replaceFirstChar { it.uppercase() }
    return stringResource(when (f) {
        Filter.Starred -> R.string.v3_stars
        Filter.Unread -> R.string.v3_read
        Filter.Approval -> if (short) R.string.v3_short_approve else R.string.v3_approve
        Filter.Running -> R.string.v3_working
        Filter.Voice -> R.string.v3_voice
        Filter.Scheduled -> R.string.v3_scheduled
        Filter.Archived -> R.string.v3_archive
        else -> R.string.v3_all
    })
}

@Composable private fun Option(label: String, icon: ImageVector, count: String = "", checked: Boolean = false, onClick: () -> Unit) {
    val color = if (checked) mint else C.colors.text
    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).background(if (checked) mint.copy(alpha = .12f) else Color.Transparent)
        .clickable(onClick = onClick).padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        Icon(icon, null, Modifier.size(19.dp), tint = color)
        Caption(label, Modifier.weight(1f), color, 14, 2)
        if (count.isNotEmpty()) Caption(count, Modifier.widthIn(max = 110.dp), color)
        else if (checked) Icon(AF.Check, null, tint = color)
    }
}

/** In-tree sheet so the drawer remains mounted, with the same scroll anchor, search and filter. */
@Composable internal fun ConversationBar.Sheet(counts: Map<Filter, Int>, go: (Page) -> Unit, create: () -> Unit,
    profile: () -> Unit, reset: () -> Unit) {
    val sheet = panel ?: return
    BackHandler { panel = null }
    Box(Modifier.fillMaxSize().background(Color.Black.copy(alpha = .54f)).clickable { panel = null }, contentAlignment = Alignment.BottomCenter) {
        Column(Modifier.fillMaxWidth().fillMaxHeight(if (low) 1f else .88f), verticalArrangement = Arrangement.Bottom) {
            Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(topStart = 20.dp, topEnd = 20.dp)).background(C.colors.surface)
                .semantics { isTraversalGroup = true }.padding(horizontal = 12.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    val name = when (sheet) {
                        Panel.Pins -> R.string.chatsscreen_pinned
                        Panel.Fields -> R.string.v3_fields
                        Panel.Filters -> R.string.chatsscreen_filters
                        Panel.Tools -> R.string.v3_tools
                        Panel.Settings -> R.string.chatsscreen_settings
                        Panel.Legend -> R.string.v3_legend
                    }
                    Caption(stringResource(name), Modifier.weight(1f), C.colors.text, 19, bold = true)
                    Action(AF.Close, stringResource(R.string.drawer_close_detail)) { panel = null }
                }
                key(sheet) {
                    Column(Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState()).padding(bottom = 10.dp)) {
                        when (sheet) {
                            Panel.Pins -> PinMode.entries.forEach { mode ->
                                Option(stringResource(mode.label), AF.PushPin, checked = mode == controls.pins) {
                                    controls.changeMode(mode); panel = null; chats.drawer.list.requestScrollToItem(0)
                                }
                            }
                            Panel.Filters -> {
                                Caption(stringResource(R.string.v3_loaded))
                                val icons = listOf(AF.Chats, AF.Star, AF.MarkEmailUnread, AF.VerifiedUser, AF.Pending, AF.Mic, AF.Schedule, AF.Archive)
                                categories.forEachIndexed { i, f ->
                                    Option(filterTitle(f), icons[i], (counts[f] ?: 0).toString(), f == chats.filter) { apply(f) }
                                }
                                Caption(stringResource(R.string.v3_source))
                                chats.sources().forEach { source ->
                                    val f = Filter.Source(source)
                                    Option(filterTitle(f), AF.Chat, (counts[f] ?: 0).toString(), f == chats.filter) { apply(f) }
                                }
                                Option(stringResource(R.string.v3_mark), AF.MarkEmailRead) { chats.markAllRead(); panel = null }
                            }
                            Panel.Fields -> ConversationFields(graph.store)
                            Panel.Tools -> Destinations(go, create, popup = true)
                            Panel.Settings -> {
                                Option(stringResource(R.string.v3_profile), AF.Person, profileTitle(graph.profile)) { panel = null; profile() }
                                Option(stringResource(R.string.v3_fields), AF.Tune, stringResource(options.format.title)) { panel = Panel.Fields }
                                Option(stringResource(R.string.v3_legend), AF.Info) { panel = Panel.Legend }
                                if (graph.hostPlugin.reports("pulse")) Option("Pulse", AF.Pulse, graph.pulse.pending.size.toString()) { panel = null; go(Page.Pulse) }
                                Option(stringResource(R.string.chatsscreen_settings), AF.Settings) { panel = null; go(Page.Settings) }
                            }
                            Panel.Legend -> {
                                SignalLegend()
                                Caption(stringResource(R.string.v3_help), lines = 4)
                            }
                        }
                    }
                }
                if (sheet == Panel.Filters) Option(stringResource(R.string.v3_reset), AF.RestartAlt) { panel = null; reset() }
            }
        }
    }
}
