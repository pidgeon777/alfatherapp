package app.hermesandroid.devices

import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.hermesandroid.R
import app.hermesandroid.ui.icons.AF

@Composable
internal fun HomeEntry(
    device: HomeDevice, face: HomeFace, index: Int, count: Int,
    onEnter: (String) -> Unit, onEdit: (String) -> Unit,
    artwork: @Composable (String, Modifier) -> Unit, modifier: Modifier,
) {
    val colors = MaterialTheme.colorScheme
    val shape = if (face == HomeFace.INDEX) androidx.compose.ui.graphics.RectangleShape else MaterialTheme.shapes.large
    val editLabel = stringResource(R.string.device_home_edit, device.name)
    val edit = { onEdit(device.id) }
    val enterLabel = stringResource(R.string.device_home_enter)
    val background = if (face == HomeFace.INDEX) colors.background else colors.surfaceContainerHigh
    Column(modifier.fillMaxWidth().clip(shape).background(background).combinedClickable(
        role = Role.Button, onClickLabel = enterLabel, onClick = { onEnter(device.id) },
        onLongClickLabel = editLabel, onLongClick = edit,
    )) {
        if (face == HomeFace.ROW || face == HomeFace.INDEX) {
            Row(Modifier.fillMaxWidth().heightIn(min = 76.dp).padding(horizontal = 8.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (face == HomeFace.INDEX) Text((index + 1).toString().padStart(2, '0'),
                    style = MaterialTheme.typography.labelMedium, fontFamily = FontFamily.Monospace, color = colors.onSurface)
                HomeArt(device.id, artwork, Modifier.size(if (face == HomeFace.INDEX) 32.dp else 48.dp).clip(MaterialTheme.shapes.small))
                HomeLabels(device, face, Modifier.weight(1f))
                HomeEdit(editLabel, edit)
            }
            if (face == HomeFace.INDEX) HorizontalDivider(color = colors.outlineVariant)
        } else {
            val feature = face == HomeFace.FEATURE
            // Captions sit on opaque theme surfaces, never directly over uncontrolled photos.
            Box(Modifier.fillMaxWidth().height(when {
                feature && count == 1 -> 160.dp
                feature -> 120.dp
                count == 1 -> 144.dp
                index == 0 -> 108.dp
                else -> 82.dp
            })) {
                HomeArt(device.id, artwork, Modifier.matchParentSize())
                Box(Modifier.align(Alignment.TopEnd).padding(4.dp)) { HomeEdit(editLabel, edit) }
            }
            Column(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 10.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                if (feature) Text(stringResource(R.string.device_home_featured), style = MaterialTheme.typography.labelLarge, color = colors.onSurfaceVariant)
                HomeLabels(device, face, Modifier)
                if (feature) {
                    HorizontalDivider(Modifier.padding(vertical = 4.dp), color = colors.outlineVariant)
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Text(enterLabel, Modifier.weight(1f), style = MaterialTheme.typography.labelLarge, color = colors.onSurface)
                        Icon(AF.KeyboardArrowRight, contentDescription = null, tint = colors.onSurface)
                    }
                }
            }
        }
    }
}

@Composable
private fun HomeArt(id: String, artwork: @Composable (String, Modifier) -> Unit, modifier: Modifier) {
    Box(modifier.background(MaterialTheme.colorScheme.surfaceVariant).clearAndSetSemantics { }) {
        artwork(id, Modifier.matchParentSize())
    }
}

@Composable
private fun HomeEdit(label: String, edit: () -> Unit) {
    IconButton(onClick = edit, modifier = Modifier.size(48.dp),
        colors = IconButtonDefaults.iconButtonColors(containerColor = MaterialTheme.colorScheme.surface,
            contentColor = MaterialTheme.colorScheme.onSurface)) {
        Icon(AF.More, label, Modifier.rotate(90f))
    }
}

@Composable
private fun HomeLabels(device: HomeDevice, face: HomeFace, modifier: Modifier) {
    val type = MaterialTheme.typography
    val colors = MaterialTheme.colorScheme
    Column(modifier, verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(device.name, style = when (face) {
            HomeFace.FEATURE -> type.headlineMedium
            HomeFace.ROW -> type.titleMedium
            else -> type.titleLarge
        }, fontFamily = if (face == HomeFace.INDEX) FontFamily.Serif else null,
            maxLines = 2, overflow = TextOverflow.Ellipsis, color = colors.onSurface)
        if (device.subtitle.isNotBlank()) Text(device.subtitle, style = type.bodySmall, maxLines = 1,
            overflow = TextOverflow.Ellipsis, color = colors.onSurfaceVariant)
        if (device.status.isNotBlank()) Text(device.status, style = type.labelLarge, color = colors.onSurface)
    }
}
