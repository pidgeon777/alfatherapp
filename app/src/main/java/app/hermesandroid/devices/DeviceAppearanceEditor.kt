package app.hermesandroid.devices

import android.content.ActivityNotFoundException
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.hermesandroid.R
import app.hermesandroid.ui.theme.Backdrop
import app.hermesandroid.ui.theme.C
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/** Single editor for the card overflow and long press. onSave must persist synchronously before dismissing. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DeviceAppearanceEditor(id: String, look: DeviceLook, onSave: (DeviceLook) -> Unit,
                           onConnection: () -> Unit, onRemove: () -> Unit, onDismiss: () -> Unit) = key(id) {
    val ctx = LocalContext.current.applicationContext
    val images = remember(id) { DeviceImages(ctx, id) }
    var draft by remember { mutableStateOf(look) }
    val owned = remember { mutableSetOf<String>() }
    var job by remember { mutableStateOf<Job?>(null) }
    var busy by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    fun release(key: String) { if (owned.remove(key)) images.scheduleDiscard(key) }
    DisposableEffect(images) {
        onDispose { job?.cancel(); owned.forEach(images::scheduleDiscard); owned.clear() }
    }
    val picker = rememberLauncherForActivityResult(LocalDeviceImagePicker) { uri ->
        if (uri != null && !busy) {
            val token = images.newKey()
            owned.add(token); busy = true; failed = false
            job = scope.launch {
                var published = false
                try {
                    images.import(uri, token)
                    release(draft.image)
                    draft = draft.copy(image = token, focusX = .5f, focusY = .5f)
                    published = true
                } catch (cancel: CancellationException) { throw cancel }
                  catch (_: Exception) { failed = true }
                finally { if (!published) release(token); busy = false }
            }
        }
    }
    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).imePadding().padding(horizontal = 20.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(stringResource(R.string.devices_appearance_title), style = MaterialTheme.typography.headlineSmall)
            OutlinedTextField(draft.name, { draft = draft.copy(name = it.take(80)) }, Modifier.fillMaxWidth(),
                singleLine = true, label = { Text(stringResource(R.string.devices_appearance_name)) })
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                OutlinedButton(enabled = !busy, onClick = {
                    try { picker.launch(Unit) } catch (_: ActivityNotFoundException) { failed = true }
                }) { Text(stringResource(R.string.devices_appearance_choose)) }
                if (draft.image.isNotEmpty()) TextButton(enabled = !busy, onClick = {
                    release(draft.image); failed = false
                    draft = draft.copy(image = "", scope = WallpaperScope.CARD, focusX = .5f, focusY = .5f)
                }) { Text(stringResource(R.string.devices_appearance_remove_image)) }
            }
            Text(stringResource(R.string.devices_appearance_local), style = MaterialTheme.typography.bodySmall)
            if (busy) { LinearProgressIndicator(Modifier.fillMaxWidth()); Text(stringResource(R.string.devices_appearance_busy)) }
            if (failed) Text(stringResource(R.string.devices_appearance_error), color = MaterialTheme.colorScheme.error)
            DevicePreviews(id, draft)
            if (draft.image.isNotEmpty()) {
                Text(stringResource(R.string.devices_appearance_scope), style = MaterialTheme.typography.titleMedium)
                Column(Modifier.selectableGroup()) {
                    for (choice in WallpaperScope.entries) {
                        val selected = draft.scope == choice
                        Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).selectable(selected, role = Role.RadioButton,
                            onClick = { draft = draft.copy(scope = choice) }), verticalAlignment = Alignment.CenterVertically) {
                            RadioButton(selected, onClick = null)
                            Text(stringResource(when (choice) {
                                WallpaperScope.CARD -> R.string.devices_appearance_card
                                WallpaperScope.CHAT -> R.string.devices_appearance_chat
                                WallpaperScope.DEVICE -> R.string.devices_appearance_device
                            }), Modifier.padding(start = 12.dp))
                        }
                    }
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(stringResource(R.string.devices_appearance_focus), Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                    TextButton(onClick = { draft = draft.copy(focusX = .5f, focusY = .5f) }) { Text(stringResource(R.string.devices_appearance_center)) }
                }
                FocalSlider(R.string.devices_appearance_horizontal, draft.focusX) { draft = draft.copy(focusX = it) }
                FocalSlider(R.string.devices_appearance_vertical, draft.focusY) { draft = draft.copy(focusY = it) }
            }
            HorizontalDivider()
            TextButton(onClick = { onDismiss(); onConnection() }) { Text(stringResource(R.string.devices_appearance_connection)) }
            TextButton(onClick = { onDismiss(); onRemove() }) { Text(stringResource(R.string.devices_appearance_remove_device), color = MaterialTheme.colorScheme.error) }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                TextButton(onClick = onDismiss) { Text(stringResource(R.string.devices_appearance_cancel)) }
                Button(enabled = !busy, onClick = { onSave(draft); onDismiss() }) { Text(stringResource(R.string.devices_appearance_save)) }
            }
            Spacer(Modifier.height(12.dp))
        }
    }
}

@Composable
private fun FocalSlider(label: Int, value: Float, onChange: (Float) -> Unit) {
    val text = stringResource(label)
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(text, Modifier.widthIn(min = 80.dp))
        Slider(value, onChange, Modifier.weight(1f).semantics { contentDescription = text })
    }
}

@Composable
private fun DevicePreviews(id: String, look: DeviceLook) {
    val shape = RoundedCornerShape(14.dp)
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        Column(Modifier.weight(1f)) {
            Text(stringResource(R.string.devices_appearance_preview_card), style = MaterialTheme.typography.labelMedium)
            Box(Modifier.fillMaxWidth().height(80.dp).clip(shape), contentAlignment = Alignment.BottomStart) {
                DeviceArtwork(id, look, Modifier.matchParentSize())
                Text(look.name.ifBlank { stringResource(R.string.devices_appearance_generic) },
                    Modifier.fillMaxWidth().background(Color.Black.copy(alpha = .58f)).padding(6.dp), color = Color.White,
                    maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.labelMedium)
            }
        }
        Column(Modifier.weight(1f)) {
            Text(stringResource(R.string.devices_appearance_preview_chat), style = MaterialTheme.typography.labelMedium)
            // Same scoped painter and crop as the real chat; card-only intentionally leaves the canvas matte.
            Box(Modifier.fillMaxWidth().height(140.dp).clip(shape), contentAlignment = Alignment.CenterEnd) {
                ProvideDeviceBackdrop(id, look, chat = true) { Backdrop(Modifier.matchParentSize()) }
                Text(stringResource(R.string.devices_appearance_message), Modifier.padding(8.dp).background(C.colors.bubble, shape).padding(8.dp),
                    color = C.colors.text, style = MaterialTheme.typography.labelSmall)
            }
        }
    }
}
