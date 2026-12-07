package app.hermesandroid.chat

import androidx.compose.runtime.DisposableEffect
import app.hermesandroid.ui.theme.row
import app.hermesandroid.ui.theme.rows
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Switch
import androidx.compose.foundation.selection.toggleable
import androidx.compose.ui.semantics.Role
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.hermesandroid.net.bool
import app.hermesandroid.net.num
import app.hermesandroid.net.obj
import app.hermesandroid.net.str
import app.hermesandroid.ui.components.SettingsButton
import app.hermesandroid.ui.components.SettingsGroup
import app.hermesandroid.ui.theme.C
import app.hermesandroid.ui.theme.CType
import app.hermesandroid.ui.theme.Haptic
import app.hermesandroid.ui.theme.medium
import app.hermesandroid.ui.theme.pressable
import app.hermesandroid.ui.theme.semibold
import app.hermesandroid.ui.theme.settingsCard
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import app.hermesandroid.ui.icons.AF
import androidx.compose.ui.res.stringResource
import app.hermesandroid.R
import app.hermesandroid.tr

// Bottom sheets of the conversation: model picker (ModelPickerView), context (ContextSheet), delegate agents.

/** Reasoning efforts and their names, for the model sheet and the composer's pill. */
internal val REASONING = listOf(
    "none" to R.string.sheets_reasoning_none, "minimal" to R.string.sheets_reasoning_minimal, "low" to R.string.sheets_reasoning_low,
    "medium" to R.string.sheets_reasoning_medium, "high" to R.string.sheets_reasoning_high, "xhigh" to R.string.sheets_reasoning_xhigh,
    "max" to R.string.sheets_reasoning_max, "ultra" to R.string.sheets_reasoning_ultra,
)

/** An effort's name ("high" → "High"); an unknown one as it comes. */
internal fun reasoningLabel(value: String) = REASONING.firstOrNull { it.first == value }?.second?.let { tr(it) } ?: value.replaceFirstChar { it.uppercase() }


@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AfSheet(onDismiss: () -> Unit, content: @Composable () -> Unit) {
    val c = C.colors
    val notices = app.hermesandroid.ui.components.LocalNotices.current
    DisposableEffect(notices) {
        notices?.let { it.sheets++ }
        onDispose { notices?.let { it.sheets-- } }
    }
    ModalBottomSheet(
        onDismissRequest = onDismiss, containerColor = c.surface, contentColor = c.text,
        shape = androidx.compose.foundation.shape.RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp),
        scrimColor = androidx.compose.ui.graphics.Color.Black.copy(alpha = 0.55f),
        dragHandle = {
            androidx.compose.foundation.layout.Box(
                Modifier.padding(top = 10.dp, bottom = 14.dp).size(width = 36.dp, height = 4.dp)
                    .clip(androidx.compose.foundation.shape.CircleShape).background(c.text.copy(alpha = 0.22f)),
            )
        },
    ) {
        // The notice over the sheet's foot: behind it, the scrim would hide it (the sheet is its own window).
        androidx.compose.foundation.layout.Box(Modifier.fillMaxWidth()) {
            app.hermesandroid.devices.DevicePanelBackdrop(Modifier.matchParentSize())
            androidx.compose.foundation.layout.Column(Modifier.fillMaxWidth()) { content() }
            notices?.let { n ->
                app.hermesandroid.ui.components.NoticeBar(
                    n.current, n::undo, n::settle,
                    Modifier.align(androidx.compose.ui.Alignment.BottomCenter).padding(start = 16.dp, end = 16.dp, bottom = 16.dp),
                )
            }
        }
    }
}

@Composable
fun ModelPickerSheet(s: ChatState, onDismiss: () -> Unit) {
    val c = C.colors
    val scope = rememberCoroutineScope()
    val profile = s.pickerProfile
    val connection by s.graph.client.connected.collectAsState()
    val identity by s.graph.store.identityChanges.collectAsState()
    val catalog = remember(connection,identity,s.inventory) { s.inventory }
    val providers = catalog?.providers.orEmpty()
    val picked = s.pickerModel to s.pickerProvider
    var open by remember(s.opened, catalog) { mutableStateOf(picked.second ?: providers.firstOrNull()?.slug) }
    var error by remember(s.opened) { mutableStateOf<String?>(null) }
    LaunchedEffect(s.opened, profile, s.graph.connectedEpoch) { s.graph.modelCatalog.load(profile) }

    // Every pick applies at once (a separate "apply" button sat below the model list, and closing the sheet
    // without reaching it silently dropped the choice).
    fun run(block: suspend () -> Unit) = scope.launch {
        error = null
        try { block() } catch (e: Exception) { error = e.message }
    }
    fun pickModel(m: String, p: String) = run { s.setModel(m, p) }

    AfSheet(onDismiss) {
        LazyColumn(Modifier.fillMaxWidth().heightIn(max = 640.dp), contentPadding = androidx.compose.foundation.layout.PaddingValues(start = 16.dp, end = 16.dp, bottom = 24.dp), verticalArrangement = Arrangement.spacedBy(24.dp)) {
            item { Text(stringResource(R.string.sheets_model), style = CType.headline, color = c.text, modifier = Modifier.fillMaxWidth().padding(top = 4.dp)) }
            error?.let { item { app.hermesandroid.ui.components.ErrorState(it, inset = 0.dp) } }
            item {
                SettingsGroup(stringResource(R.string.sheets_reasoning), AF.Psychology) {
                    if (s.canInherit && s.visiblePick?.effort!=null) TextButton({ s.resetRequestedEffort() }) { Text(stringResource(R.string.picker_default_effort)) }
                    if (catalog?.option(picked.second,picked.first)?.let { it.reasoning != false && it.levels == null } == true)
                        Text(stringResource(R.string.picker_requested_effort),style=CType.footnote,color=c.secondary,modifier=Modifier.padding(12.dp))
                    Row(Modifier.horizontalScroll(rememberScrollState()).padding(12.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        val option = catalog?.option(picked.second,picked.first)
                        val efforts = option?.efforts.orEmpty()
                        if (efforts.isEmpty()) Text(stringResource(R.string.picker_no_effort),style=CType.footnote,color=c.secondary)
                        efforts.forEach { value ->
                            val sel = s.pickerEffort == value
                            Text(
                                reasoningLabel(value),
                                style = if (sel) CType.subheadline.semibold() else CType.subheadline,
                                color = if (sel) c.onAccent else c.text,
                                modifier = Modifier.heightIn(min = 36.dp).clip(CircleShape)
                                    .background(if (sel) c.accent else c.text.copy(alpha = 0.05f))
                                    .border(0.5.dp, if (sel) c.accent else c.text.copy(alpha = 0.07f), CircleShape)
                                    .pressable(haptic = Haptic.Selection) { if (!sel) run { s.setOption("reasoning", value) } }
                                    .padding(horizontal = 14.dp, vertical = 8.dp),
                            )
                        }
                    }
                }
            }
            item {
                SettingsGroup(stringResource(R.string.sheets_model), AF.Memory) {
                    if (s.canInherit) TextButton({ s.inheritPick() }) { Text(stringResource(R.string.picker_inherit)) }
                    if (!connection || s.graph.modelCatalog.owner(profile)==null) Text(stringResource(R.string.picker_disconnected),style=CType.footnote,color=c.secondary)
                    else if (catalog == null && !s.graph.modelCatalog.failed(profile)) Text(stringResource(R.string.sheets_loading), style = CType.footnote, color = c.secondary, modifier = Modifier.padding(16.dp))
                    if (connection && (s.graph.modelCatalog.failed(profile) || catalog != null)) TextButton({ s.graph.modelCatalog.load(profile,true) }) {
                        Text(stringResource(if (s.graph.modelCatalog.failed(profile)) R.string.controls_retry else R.string.picker_refresh))
                    }
                    providers.forEachIndexed { i, p ->
                        if (i > 0) app.hermesandroid.ui.components.Divider(inset = 46.dp)
                        val expanded = open == p.slug
                        Row(Modifier.fillMaxWidth().heightIn(min = 50.dp).pressable(haptic = Haptic.Light) { open = if (expanded) null else p.slug }.padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
                            Icon(AF.ViewInAr, null, tint = c.accent, modifier = Modifier.width(20.dp).size(18.dp))
                            Spacer(Modifier.width(10.dp))
                            Text(p.title, style = CType.subheadline.semibold(), color = c.text, modifier = Modifier.weight(1f))
                            Text("${p.models.size}", style = CType.caption, color = c.secondary)
                            Icon(AF.ExpandMore, null, tint = c.tertiary, modifier = Modifier.rotate(if (expanded) 180f else 0f))
                        }
                        if (expanded) p.models.forEach { (id, label) ->
                            val sel = picked.first == id && picked.second == p.slug
                            Row(
                                Modifier.fillMaxWidth().padding(horizontal = 8.dp).clip(RoundedCornerShape(12.dp))
                                    .background(if (sel) c.accent.copy(alpha = if (c.dark) 0.14f else 0.08f) else androidx.compose.ui.graphics.Color.Transparent)
                                    .pressable(haptic = Haptic.Selection) { if (!sel) pickModel(id, p.slug) }
                                    .padding(start = 34.dp, end = 12.dp, top = 12.dp, bottom = 12.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Column(Modifier.weight(1f)) {
                                    // The name the composer's pill shows, then the server's label and the id it stands for.
                                    Text(modelLabel(id), style = CType.subheadline.medium(), color = c.text, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    listOfNotNull(label, id.takeIf { it != modelLabel(it) }).joinToString(" · ").takeIf { it.isNotEmpty() }
                                        ?.let { Text(it, style = CType.caption, color = c.secondary, maxLines = 1, overflow = TextOverflow.Ellipsis) }
                                }
                                if (sel) Icon(AF.CheckCircle, null, tint = c.accent)
                            }
                        }
                    }
                }
            }
            item {
                if (!s.localPicker) SettingsGroup(stringResource(R.string.sheets_execution), AF.Tune) {
                    ToggleRow(stringResource(R.string.sheets_fast_mode), stringResource(R.string.sheets_fast_mode_detail), s.fast) { on -> run { s.setOption("fast", if (on) "fast" else "normal") } }
                    app.hermesandroid.ui.components.Divider(inset = 16.dp)
                    ToggleRow("YOLO", stringResource(R.string.sheets_yolo_detail), s.yolo) { on -> run { s.setOption("yolo", if (on) "1" else "0") } }
                }
            }
        }
    }

}

@Composable
private fun ToggleRow(title: String, detail: String, value: Boolean, onChange: (Boolean) -> Unit) {
    val c = C.colors
    Row(
        Modifier.fillMaxWidth().toggleable(value, interactionSource = null, indication = null, role = Role.Switch, onValueChange = onChange)
            .padding(horizontal = 16.dp, vertical = 11.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(title, style = CType.callout.semibold(), color = c.text)
            Text(detail, style = CType.subheadline, color = c.text.copy(alpha = 0.58f))
        }
        Switch(value, null, colors = SwitchDefaults.colors(checkedTrackColor = c.accent, checkedThumbColor = c.onAccent))
    }
}

internal data class ContextSheetRead(val epoch: Int, val runtime: String?, val request: kotlinx.coroutines.Deferred<JsonObject?>?)

@Composable
internal fun ContextSheet(s: ChatState, initial: ContextSheetRead?, onDismiss: () -> Unit) {
    val c = C.colors
    val view = s.opened
    val runtime = s.runtimeId
    val epoch = s.graph.connectedEpoch
    var data by remember(view, runtime, epoch) { mutableStateOf<JsonObject?>(null) }
    var loaded by remember(view, runtime, epoch) { mutableStateOf(false) }
    var focus by remember(view) { mutableStateOf("") }
    LaunchedEffect(view, runtime, epoch) {
        if (runtime != null) {
            val original = initial?.takeIf { it.epoch == epoch && it.runtime == runtime }?.request
            data = (original ?: s.requestContext())?.await()
            loaded = true
        }
    }
    AfSheet(onDismiss) {
        Column(Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, bottom = 24.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
            Text(stringResource(R.string.sheets_context), style = CType.headline, color = c.text)
            val amount = s.contextAmount
            if (amount != null) {
                Text(stringResource(R.string.sheets_tokens, amount.used, amount.maximum), style = CType.title3.semibold(), color = c.text)
            } else {
                Text(stringResource(if (loaded) R.string.composer_context_unknown else R.string.sheets_loading), style = CType.footnote, color = c.secondary)
            }
            val d = data
            if (d != null) {
                Column(Modifier.fillMaxWidth().settingsCard(RoundedCornerShape(20.dp)).padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    (d["categories"] as? JsonArray).orEmpty().mapNotNull { it.obj() }.forEach { cat ->
                        Row {
                            Icon(AF.DonutLarge, null, tint = c.accent, modifier = Modifier.size(14.dp))
                            Spacer(Modifier.width(8.dp))
                            Text(cat.str("label").orEmpty(), style = CType.subheadline, color = c.text, modifier = Modifier.weight(1f))
                            Text("%,d".format((cat.num("tokens") ?: 0.0).toLong()), style = CType.subheadline.copy(fontFamily = CType.mono), color = c.secondary)
                        }
                    }
                }
            }
            Text(stringResource(R.string.sheets_compress_info), style = CType.footnote, color = c.secondary)
            Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(17.dp)).background(c.text.copy(alpha = 0.06f)).padding(14.dp)) {
                Box(Modifier.weight(1f)) {
                    val hint = stringResource(R.string.sheets_focus_hint)
                    if (focus.isEmpty()) Text(hint, style = CType.body, color = c.secondary)
                    BasicTextField(focus, { focus = it }, textStyle = CType.body.copy(color = c.text), cursorBrush = SolidColor(c.accent), singleLine = true, modifier = Modifier.semantics { contentDescription = hint })
                }
            }
            SettingsButton(stringResource(R.string.sheets_compress_now), prominent = true) { s.compress(focus); onDismiss() }
        }
    }
}

@Composable
fun SubagentsSheet(s: ChatState, onDismiss: () -> Unit) {
    val c = C.colors
    val scope = rememberCoroutineScope()
    var paused by remember { mutableStateOf<Boolean?>(null) }
    var tailOf by remember { mutableStateOf<String?>(null) }
    var tail by remember(s.opened, s.runtimeId, tailOf) { mutableStateOf("") }
    LaunchedEffect(Unit) { s.refreshSubagents(); paused = s.delegationPaused() }
    val selected = s.subagents.firstOrNull { it.id == tailOf }
    LaunchedEffect(s.opened, s.runtimeId, s.graph.connectedEpoch, selected?.id, selected?.status) {
        val child = selected ?: return@LaunchedEffect
        do {
            s.tailSubagent(child.id).takeIf(String::isNotBlank)?.let { tail = it }
            if (child.status != "running") break
            kotlinx.coroutines.delay(2000)
        } while (true)
    }
    AfSheet(onDismiss) {
        LazyColumn(Modifier.fillMaxWidth().heightIn(max = 640.dp), contentPadding = androidx.compose.foundation.layout.PaddingValues(start = 16.dp, end = 16.dp, bottom = 24.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            item {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(AF.Group, null, tint = c.accent)
                    Spacer(Modifier.width(8.dp))
                    Text(if (s.agentsKnown) stringResource(R.string.sheets_agents_title, s.subagents.count { it.status == "running" }) else stringResource(R.string.composer_agents), style = CType.headline, color = c.text, modifier = Modifier.weight(1f))
                }
            }
            paused?.let { p ->
                item {
                    Row(Modifier.fillMaxWidth().settingsCard(RoundedCornerShape(20.dp)), verticalAlignment = Alignment.CenterVertically) {
                        ToggleRow(stringResource(R.string.sheets_pause_delegation), stringResource(R.string.sheets_pause_detail), p) { v -> scope.launch { paused = s.setDelegationPaused(v) ?: p } }
                    }
                }
            }
            if (s.subagents.isEmpty() && s.agentsKnown) item { Text(stringResource(R.string.sheets_no_agents), style = CType.subheadline, color = c.secondary) }
            rows(s.subagents, key = { it.id }) { a ->
                var steer by remember(a.id) { mutableStateOf("") }
                Column(Modifier.fillMaxWidth().settingsCard(RoundedCornerShape(22.dp)).padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(a.goal.ifBlank { a.id }, style = CType.subheadline.semibold(), color = c.text, modifier = Modifier.weight(1f), maxLines = if (tailOf == a.id) Int.MAX_VALUE else 2, overflow = TextOverflow.Ellipsis)
                        Text(a.status, style = CType.caption.semibold(), color = if (a.status == "running") c.accent else c.secondary)
                    }
                    if (a.text.isNotBlank()) Text(a.text, style = CType.data, color = c.text)
                    s.childReceipts[a.id]?.let { Text(it, style = CType.caption, color = c.secondary) }
                    if (tailOf == a.id) Text(tail.takeLast(3000).ifBlank { stringResource(R.string.sheets_no_output) }, style = CType.data, color = c.text,
                        modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(c.text.copy(alpha = 0.06f)).padding(10.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        SettingsButton(stringResource(if (tailOf == a.id) R.string.sheets_hide_output else R.string.sheets_show_output)) { tailOf = if (tailOf == a.id) null else a.id }
                        if (a.status == "running" && a.id !in s.pendingChild) SettingsButton(stringResource(R.string.sheets_stop), AF.Stop) { s.interruptSubagent(a.id) }
                    }
                    if (a.status == "running" && a.acceptsSteer) Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(c.text.copy(alpha = 0.05f)).padding(start = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                        Box(Modifier.weight(1f).padding(vertical = 10.dp)) {
                            val hint = stringResource(R.string.sheets_steer_label)
                            if (steer.isEmpty()) Text(stringResource(R.string.sheets_steer_hint), style = CType.subheadline, color = c.secondary)
                            BasicTextField(steer, { steer = it }, textStyle = CType.subheadline.copy(color = c.text), cursorBrush = SolidColor(c.accent), singleLine = true, modifier = Modifier.semantics { contentDescription = hint })
                        }
                        Box(Modifier.size(40.dp).pressable(enabled = steer.isNotBlank() && a.id !in s.pendingChild) { val sent = steer; s.steerSubagent(a.id, sent) { if (steer == sent) steer = "" } }, contentAlignment = Alignment.Center) {
                            Icon(AF.Send, stringResource(R.string.sheets_send), tint = c.accent, modifier = Modifier.size(18.dp))
                        }
                    }
                }
            }
        }
    }
}
