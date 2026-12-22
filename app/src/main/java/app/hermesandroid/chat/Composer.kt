package app.hermesandroid.chat

import app.hermesandroid.ui.theme.AppearWith
import androidx.compose.ui.graphics.graphicsLayer
import app.hermesandroid.ui.theme.Appear
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.key
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.runtime.derivedStateOf
import app.hermesandroid.ui.theme.well
import app.hermesandroid.ui.theme.Radii
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.core.content.FileProvider
import app.hermesandroid.ui.shell.VoiceButton
import app.hermesandroid.ui.shell.profileTitle
import app.hermesandroid.ui.theme.C
import app.hermesandroid.ui.theme.CType
import app.hermesandroid.ui.theme.Haptic
import app.hermesandroid.ui.theme.chatTextStyle
import app.hermesandroid.ui.theme.glass
import app.hermesandroid.ui.theme.pressable
import app.hermesandroid.ui.theme.medium
import app.hermesandroid.ui.theme.semibold
import java.io.File
import app.hermesandroid.ui.icons.AF
import androidx.compose.ui.res.stringResource
import app.hermesandroid.R
import app.hermesandroid.tr

// ComposerBar, as in Claude's app: one card that stays put, the field over a bar (attach, model, context, agents,
// dictate, and the main button: voice, send or stop). docs/design-allfather.md.

@Composable
internal fun Composer(s: ChatState, profile: String, onModel: () -> Unit, onContext: () -> Unit, onAgents: () -> Unit,
    voice: ComposerVoiceBinding,
) {
    val c = C.colors
    val ctx = LocalContext.current
    var fullEditor by remember { mutableStateOf(false) }
    var attachMenu by remember { mutableStateOf(false) }
    var cameraUri by remember { mutableStateOf<Uri?>(null) }

    val pickMedia = rememberLauncherForActivityResult(ActivityResultContracts.PickMultipleVisualMedia(8)) { s.addAttachments(it) }
    val pickFiles = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { s.addAttachments(it) }
    val takePicture = rememberLauncherForActivityResult(ActivityResultContracts.TakePicture()) { ok -> if (ok) cameraUri?.let { s.addAttachments(listOf(it)) } }

    Column {
        val slashQuery = s.draft.takeIf { it.startsWith("/") && ' ' !in it }?.drop(1)?.lowercase()
        AppearWith(slashQuery) { q -> SlashPopover(s.slashCommands.filter { it.name.startsWith(q) }) { s.draft = "/${it.name} " } }
        val connected by s.graph.client.connected.collectAsState()
        val refused by s.graph.client.authRefused.collectAsState()
        if (connected && !refused && s.preparingSession) {
            Text(stringResource(R.string.chat_session_preparing), style = CType.footnote, color = c.secondary, modifier = Modifier.padding(horizontal = 20.dp))
        } else if (connected && s.sessionPreparationFailed && !s.workerChat) {
            TextButton(onClick = s::retryPreparation) { Text(stringResource(R.string.chat_session_retry)) }
        }
        ComposerCard {
            Appear(s.attachments.isNotEmpty() || s.council) { AttachmentStrip(s) }
            Row(verticalAlignment = Alignment.Top) {
                ComposerField(s.draftField, { s.draftField = it }, stringResource(R.string.composer_message_to, profileTitle(profile)), Modifier.weight(1f))
                Appear(s.draft.lines().size > 3) {
                    Box(Modifier.padding(top = 4.dp).size(40.dp).pressable(label = stringResource(R.string.composer_full_editor)) { fullEditor = true }, contentAlignment = Alignment.Center) {
                        Icon(AF.OpenInFull, null, tint = c.secondary, modifier = Modifier.size(14.dp))
                    }
                }
            }
            ComposerBar {
                Box {
                    ToolCircle(AF.Add, stringResource(R.string.composer_attach)) { attachMenu = true }
                    AttachMenu(attachMenu, { attachMenu = false }, pickMedia, pickFiles, onCouncil = { s.council = true }.takeIf { s.graph.profiles.size > 1 }) { cameraUri = newCameraUri(ctx); takePicture.launch(cameraUri!!) }
                }
                Box(Modifier.weight(1f)) { ModelPill(s, onModel) }
                val working by remember(s) { derivedStateOf { s.subagents.count { it.status == "running" } } }
                val cached = s.cachedAgents?.takeIf { working==0 && it>0 }
                if (working > 0 || cached != null) Row(Modifier.pressable(label = stringResource(R.string.composer_agents), onClick = onAgents), verticalAlignment = Alignment.CenterVertically) {
                    Icon(AF.Group, null, tint = c.accent, modifier = Modifier.size(15.dp))
                    Text(if(cached!=null) "~$cached" else "$working", style = CType.data.semibold(), color = c.accent)
                }
                ContextRing(s.contextPercent, s.percentCached, onContext)
                key(s.opened, s.graph.activeDashboard, voice.ownerKey, voice.recordingId,
                    voice.isTranscribingHere, voice.isRecordingElsewhere, voice.canStart) {
                    val gate = rememberVoiceGate(s, voice)
                    DictateButton(s, voice, gate)
                    if (voice.recordingId != null) {
                        ToolCircle(AF.ArrowUpward, stringResource(R.string.composer_stop_send), main = true) {
                            gate.once { voice.stopSend(voice.recordingId) }
                        }
                    } else MainButton(s, gate, transcribing = voice.isTranscribingHere)
                }
            }
        }
    }
    if (fullEditor) FullEditor(s, profile, !voice.isRecordingHere && !voice.isTranscribingHere) { fullEditor = false }
}

/** The bar's height: its round tools, the model pill and the main button. */
private val BarItem = 36.dp

/** The composer's card (the chat and bot rooms): the field over a bar of tools, as in Claude's app. */
@Composable
internal fun ComposerCard(content: @Composable ColumnScope.() -> Unit) {
    val c = C.colors
    Column(
        Modifier.padding(start = 12.dp, end = 12.dp, top = 6.dp, bottom = 10.dp).fillMaxWidth()
            .background(c.composer, Radii.xl).border(Dp.Hairline, c.composerStroke, Radii.xl),
        content = content,
    )
}

/** The card's bottom bar: tools on the left, the main button on the right. */
@Composable
internal fun ComposerBar(content: @Composable RowScope.() -> Unit) =
    Row(Modifier.padding(start = 10.dp, end = 10.dp, bottom = 10.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp), content = content)

/** The model as Claude's app names it ("Opus 5.5" and the effort), in a raised pill; a tap changes it. */
@Composable
private fun ModelPill(s: ChatState, onClick: () -> Unit) {
    val c = C.colors
    Row(
        Modifier.heightIn(min = BarItem).well(Radii.pill).pressable(label = stringResource(R.string.composer_model), onClick = onClick).padding(horizontal = 14.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp),
    ) {
        if (s.yolo) Icon(AF.RemoveModerator, "YOLO", tint = c.orange, modifier = Modifier.size(13.dp))
        Text(if (s.localPicker && s.visiblePick == null && s.pickerModel != null) stringResource(R.string.picker_default,modelLabel(s.pickerModel)) else modelLabel(s.pickerModel), style = CType.subheadline.medium(), color = c.text, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false))
        s.pickerEffort?.let { Text(reasoningLabel(it), style = CType.subheadline, color = c.secondary, maxLines = 1) }
    }
}

private val CLAUDE_MODEL = Regex("""^(?:.*/)?claude-([a-z]+)-(\d+)(?:[-.](\d{1,2}))?(?:-\d+)?$""")

/** "claude-opus-5-5" → "Opus 5.5" ("-5.1", "-5" and date suffixes too), as Claude's app names it; other ids only lose a "provider/" prefix. */
internal fun modelLabel(id: String?): String {
    if (id.isNullOrBlank()) return tr(R.string.composer_model)
    CLAUDE_MODEL.find(id)?.destructured?.let { (family, major, minor) ->
        return "${family.replaceFirstChar { it.uppercase() }} $major" + if (minor.isEmpty()) "" else ".$minor"
    }
    return id.substringAfterLast('/')
}

/** Disposing an owner/capture invalidates old button actions and pending permission continuations. */
private class VoiceGate(val matchesChat: () -> Boolean) {
    var mounted = true
    private var stopped = false
    fun current() = mounted && !stopped && matchesChat()
    fun once(action: () -> Unit) { if (current()) { stopped = true; action() } }
}

@Composable
private fun rememberVoiceGate(s: ChatState, voice: ComposerVoiceBinding): VoiceGate {
    val opened = s.opened
    val dashboard = s.graph.activeDashboard
    val profile = s.graph.profile
    val gate = remember(opened, dashboard, profile, voice.ownerKey) {
        VoiceGate { opened == s.opened && dashboard == s.graph.activeDashboard && profile == s.graph.profile }
    }
    DisposableEffect(gate) { onDispose { gate.mounted = false } }
    return gate
}

@Composable
private fun DictateButton(s: ChatState, voice: ComposerVoiceBinding, gate: VoiceGate) {
    val c = C.colors
    val ctx = LocalContext.current
    // Keep the initiating closure, not the latest composition's start/toggle function.
    var pending by remember { mutableStateOf<(() -> Unit)?>(null) }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { ok ->
        val requested = pending; pending = null
        if (requested != null && gate.current()) {
            if (ok) requested() else s.graph.notify(tr(R.string.composer_mic_needed))
        }
    }
    val id = voice.recordingId
    val processing = voice.isTranscribingHere
    val elsewhere = voice.isRecordingElsewhere
    val label = stringResource(when {
        id != null -> R.string.composer_stop_dictation
        elsewhere -> R.string.composer_return_recording
        processing -> R.string.dictation_processing
        else -> R.string.composer_dictate
    })
    Box(Modifier.size(BarItem), contentAlignment = Alignment.Center) {
        if (id != null) {
            val level = app.hermesandroid.voice.rememberVoiceLevel(voice.level, true)
            Box(Modifier.size(BarItem).graphicsLayer {
                val k = 1f + 0.21f * level.floatValue.coerceIn(0f, 1f); scaleX = k; scaleY = k
            }.clip(CircleShape).background(c.accent.copy(alpha = 0.18f)))
        }
        ToolCircle(if (id != null) AF.Stop else if (elsewhere) AF.ArrowBack else AF.Mic, label,
            enabled = (id != null || elsewhere || voice.canStart) && pending == null,
            clickLabel = if (processing && voice.canStart && !elsewhere) stringResource(R.string.composer_dictate) else label,
            status = if (elsewhere && processing) stringResource(R.string.dictation_processing) else null,
            tint = if (id != null || processing) c.accent else c.text) {
            if (!gate.current() || pending != null) return@ToolCircle
            when {
                id != null -> gate.once { voice.stopDraft(id) }
                elsewhere -> voice.returnToRecording()
                !voice.canStart -> Unit
                androidx.core.content.ContextCompat.checkSelfPermission(ctx, android.Manifest.permission.RECORD_AUDIO) == android.content.pm.PackageManager.PERMISSION_GRANTED -> voice.start()
                else -> { pending = voice.start; permission.launch(android.Manifest.permission.RECORD_AUDIO) }
            }
        }
        if (processing) androidx.compose.material3.CircularProgressIndicator(Modifier.size(BarItem)
            .clearAndSetSemantics {}, color = c.accent, strokeWidth = 2.dp)
    }
}

private fun newCameraUri(ctx: android.content.Context): Uri {
    val dir = File(ctx.cacheDir, "media").apply { mkdirs() }
    val file = File(dir, "photo-${System.currentTimeMillis()}.jpg")
    return FileProvider.getUriForFile(ctx, "${ctx.packageName}.files", file)
}

@Composable
private fun AttachMenu(
    open: Boolean,
    onDismiss: () -> Unit,
    pickMedia: androidx.activity.compose.ManagedActivityResultLauncher<PickVisualMediaRequest, List<Uri>>,
    pickFiles: androidx.activity.compose.ManagedActivityResultLauncher<Array<String>, List<Uri>>,
    onCouncil: (() -> Unit)?,
    onCamera: () -> Unit,
) {
    DropdownMenu(open, onDismiss) {
        onCouncil?.let { DropdownMenuItem({ Text(stringResource(R.string.composer_ask_helpers)) }, { onDismiss(); it() }, leadingIcon = { Icon(AF.Group, null) }) }
        DropdownMenuItem({ Text(stringResource(R.string.composer_camera)) }, { onDismiss(); onCamera() }, leadingIcon = { Icon(AF.PhotoCamera, null) })
        DropdownMenuItem({ Text(stringResource(R.string.composer_photos)) }, { onDismiss(); pickMedia.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)) }, leadingIcon = { Icon(AF.Image, null) })
        DropdownMenuItem({ Text(stringResource(R.string.composer_document)) }, { onDismiss(); pickFiles.launch(arrayOf("*/*")) }, leadingIcon = { Icon(AF.Description, null) })
    }
}

@Composable
private fun AttachmentStrip(s: ChatState) {
    val c = C.colors
    @Composable
    fun chip(icon: ImageVector, label: String, onRemove: () -> Unit) = Row(
        Modifier.clip(RoundedCornerShape(14.dp)).background(c.text.copy(alpha = 0.06f)).padding(start = 10.dp, end = 4.dp, top = 6.dp, bottom = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Icon(icon, null, tint = c.accent, modifier = Modifier.size(15.dp))
        Text(label, style = CType.caption, color = c.text, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.widthIn(max = 140.dp))
        Box(Modifier.size(24.dp).pressable(label = stringResource(R.string.composer_remove)) { onRemove() }, contentAlignment = Alignment.Center) {
            Icon(AF.Close, null, tint = c.secondary, modifier = Modifier.size(13.dp))
        }
    }
    Row(Modifier.horizontalScroll(rememberScrollState()).padding(horizontal = 12.dp, vertical = 7.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        if (s.council) chip(AF.Group, stringResource(R.string.composer_with_helpers)) { s.council = false }
        s.attachments.forEach { a -> chip(if (a.isImage) AF.Image else AF.Description, a.name) { s.attachments.remove(a) } }
    }
}

@Composable
private fun SlashPopover(commands: List<SlashCommand>, onPick: (SlashCommand) -> Unit) {
    val c = C.colors
    if (commands.isEmpty()) return
    LazyColumn(Modifier.padding(horizontal = 14.dp).fillMaxWidth().heightIn(max = 280.dp).glass(RoundedCornerShape(20.dp))) {
        items(commands.take(40), key = { it.name }) { cmd ->
            Row(Modifier.fillMaxWidth().pressable(haptic = Haptic.Selection) { onPick(cmd) }.padding(horizontal = 14.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("/${cmd.name}", style = CType.subheadline.semibold().copy(fontFamily = CType.mono), color = c.text, modifier = Modifier.widthIn(min = 90.dp))
                Text(cmd.description, style = CType.footnote, color = c.secondary, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                cmd.category?.let { Text(it, style = CType.caption2, color = c.accent, modifier = Modifier.clip(CircleShape).background(c.accent.copy(alpha = 0.12f)).padding(horizontal = 7.dp, vertical = 2.dp), maxLines = 1) }
            }
        }
    }
}

@Composable
internal fun ComposerField(value: String, onValue: (String) -> Unit, placeholder: String, modifier: Modifier = Modifier) {
    ComposerFieldFrame(value.isEmpty(), placeholder, modifier) {
        BasicTextField(value, onValue, textStyle = chatTextStyle().copy(color = C.colors.text), cursorBrush = SolidColor(C.colors.accent),
            maxLines = 8, modifier = Modifier.fillMaxWidth().semantics { contentDescription = placeholder })
    }
}

@Composable
private fun ComposerField(value: TextFieldValue, onValue: (TextFieldValue) -> Unit, placeholder: String, modifier: Modifier = Modifier) {
    val c = C.colors
    ComposerFieldFrame(value.text.isEmpty(), placeholder, modifier) {
        BasicTextField(
            value, onValue,
            textStyle = chatTextStyle().copy(color = c.text),
            cursorBrush = SolidColor(c.accent),
            maxLines = 8,
            // The placeholder is a sibling Text, not part of the field: name the field for TalkBack.
            modifier = Modifier.fillMaxWidth().semantics { contentDescription = placeholder },
        )
    }
}

@Composable
private fun ComposerFieldFrame(empty: Boolean, placeholder: String, modifier: Modifier, content: @Composable () -> Unit) {
    Box(modifier.heightIn(min = 48.dp).padding(start = 16.dp, end = 16.dp, top = 14.dp, bottom = 8.dp), contentAlignment = Alignment.TopStart) {
        if (empty) Text(placeholder, style = chatTextStyle(), color = C.colors.secondary)
        content()
    }
}

@Composable
private fun FullEditor(s: ChatState, profile: String, canSend: Boolean, onClose: () -> Unit) {
    val c = C.colors
    Dialog(onClose, DialogProperties(usePlatformDefaultWidth = false)) {
        Column(Modifier.fillMaxSize().background(c.canvas).statusBarsPadding().imePadding()) {
            Row(Modifier.fillMaxWidth().padding(8.dp), verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.size(44.dp).pressable(label = stringResource(R.string.composer_close), onClick = onClose), contentAlignment = Alignment.Center) { Icon(AF.CloseFullscreen, null, tint = c.accent) }
                Text(stringResource(R.string.composer_message_to_title, profileTitle(profile)), style = CType.headline, color = c.text, modifier = Modifier.weight(1f))
                ToolCircle(AF.ArrowUpward, stringResource(R.string.composer_send), main = true, enabled = canSend && s.draft.isNotBlank()) { if (canSend) { onClose(); s.send() } }
            }
            BasicTextField(s.draftField, { s.draftField = it }, textStyle = chatTextStyle().copy(color = c.text), cursorBrush = SolidColor(c.accent), modifier = Modifier.fillMaxSize().padding(18.dp))
        }
    }
}

/** A round tool in the composer's bar: a raised well, or off-white when it's the main action. */
@Composable
internal fun ToolCircle(
    icon: ImageVector, label: String, main: Boolean = false, enabled: Boolean = true, tint: Color? = null,
    status: String? = null, onLongClick: (() -> Unit)? = null, clickLabel: String = label, onClick: () -> Unit,
) {
    val c = C.colors
    Box(
        Modifier.size(BarItem).clip(CircleShape).background(if (main) c.accent.copy(alpha = if (enabled) 1f else 0.3f) else c.raised)
            .pressable(enabled = enabled, label = clickLabel, haptic = Haptic.Light, onLongClick = onLongClick, onClick = onClick)
            .semantics { if (status != null) stateDescription = status },
        contentAlignment = Alignment.Center,
    ) { Icon(icon, label, tint = tint ?: if (main) c.onAccent else c.text, modifier = Modifier.size(17.dp)) }
}

/**
 * The bar's main button, as in Claude's app: voice while there's nothing to send, send once there is (the keyboard
 * goes down so the answer can be read), stop while a turn runs, and the busy action when typing during one (a long
 * press offers the other ways to send).
 */
@Composable
private fun MainButton(s: ChatState, gate: VoiceGate, transcribing: Boolean) {
    val focus = LocalFocusManager.current
    var menu by remember { mutableStateOf(false) }
    val hasText = s.draft.isNotBlank() || s.attachments.isNotEmpty()
    val blocked = s.runtimeId == null && s.pendingSend != null
    val stopping = s.running && !hasText
    data class A(val icon: ImageVector, val label: String, val run: () -> Unit)
    // null = the voice button. Keyed by label below, so a new lambda each recomposition doesn't replay the morph.
    val action = when {
        !s.running && !hasText && !blocked -> null
        stopping -> A(AF.Stop, stringResource(R.string.composer_stop)) { s.stop() }
        s.running -> when (s.busyAction) {
            BusyAction.Queue -> A(AF.Queue, stringResource(R.string.composer_queue)) { s.send(BusyAction.Queue) }
            BusyAction.Steer -> A(AF.Navigation, stringResource(R.string.composer_steer)) { s.send(BusyAction.Steer) }
            BusyAction.Interrupt -> A(AF.BackHand, stringResource(R.string.composer_interrupt)) { s.send(BusyAction.Interrupt) }
        }
        blocked -> A(AF.Lock, stringResource(R.string.composer_unavailable)) {}
        else -> A(AF.ArrowUpward, stringResource(R.string.composer_send)) { focus.clearFocus(); s.send() }
    }
    // Never leave an outgoing interactive button around during a morph. Its command may target an old job.
    key(action?.label) {
        val mounted = remember { VoiceGate(gate::current) }
        DisposableEffect(mounted) { onDispose { mounted.mounted = false } }
        if (action == null) {
            val begin = app.hermesandroid.voice.rememberVoiceAction(s.graph)
            VoiceButton(onClick = { if (mounted.current()) begin() }, live = s.graph.liveCall.active, size = BarItem)
        } else {
            val enabled = !blocked && !(transcribing && hasText)
            Box {
                ToolCircle(action.icon, action.label, main = action.icon != AF.Stop, enabled = enabled,
                    onLongClick = if (enabled && s.running && hasText) ({ if (mounted.current()) menu = true }) else null) {
                    if (enabled && mounted.current()) action.run()
                }
                DropdownMenu(menu && enabled, { menu = false }) {
                    BusyAction.entries.forEach { b -> DropdownMenuItem({ Text(stringResource(b.label)) }, {
                        menu = false; if (mounted.current() && enabled) s.send(b)
                    }) }
                }
            }
        }
    }
}

/** The well has the same painted diameter as the adjacent buttons. Text scales until it would hit the arc. */
@Composable
internal fun ContextRing(percent: Int?, cached: Boolean = false, onClick: () -> Unit) {
    val c = C.colors
    val used = percent?.coerceIn(0, 100)
    val label = if (cached && used!=null) stringResource(R.string.picker_last_context,used) else if (used == null) stringResource(R.string.composer_context_unknown) else stringResource(R.string.composer_context, used)
    val ink = when {
        used == null -> c.secondary
        used <= 50 -> androidx.compose.ui.graphics.lerp(c.success, c.yellow, used / 50f)
        used <= 75 -> androidx.compose.ui.graphics.lerp(c.yellow, c.orange, (used - 50) / 25f)
        else -> androidx.compose.ui.graphics.lerp(c.orange, c.red, (used - 75) / 25f)
    }
    Box(Modifier.size(BarItem).clip(CircleShape).background(c.raised)
        .semantics { contentDescription = label }.pressable(label = label, onClick = onClick), contentAlignment = Alignment.Center) {
        Canvas(Modifier.fillMaxSize()) {
            val st = Stroke(2.dp.toPx(), cap = StrokeCap.Round)
            val inset = st.width / 2
            val arcSize = Size(size.width - st.width, size.height - st.width)
            drawArc(ink.copy(alpha = if (used == null) 0.30f else 0.48f), 0f, 360f, false, Offset(inset, inset), arcSize, style = st)
            if (used != null && used > 0) drawArc(ink, -90f, 360f * used / 100f, false, Offset(inset, inset), arcSize, style = st)
        }
        val maxSize = with(androidx.compose.ui.platform.LocalDensity.current) { (if (used == 100) 11.dp else 13.dp).toSp() }
        val size = minOf(CType.data.fontSize.value, maxSize.value).sp
        Text(if(cached && used != null) "~$used" else used?.toString() ?: "—", style = CType.data.semibold().copy(fontSize = size, lineHeight = size),
            maxLines = 1, softWrap = false, color = c.text, modifier = Modifier.clearAndSetSemantics {})
    }
}
