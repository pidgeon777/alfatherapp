package app.hermesandroid.chat

import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.key.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.LocalViewConfiguration
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import app.hermesandroid.R
import app.hermesandroid.ui.theme.C
import app.hermesandroid.ui.theme.Haptic

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun HistoryControls(usual: Int, remaining: Long?, holdMs: Int, onLoad: (Long?) -> Unit) {
    var choosing by remember { mutableStateOf(false) }
    val view = LocalView.current
    val duration = holdMs.takeIf { it > 0 }?.toLong() ?: LocalViewConfiguration.current.longPressTimeoutMillis
    val n = minOf(usual.toLong(), remaining ?: Long.MAX_VALUE)
    val choose = stringResource(R.string.history_pick)
    val label = if (remaining == null) stringResource(R.string.history_load_unknown, n)
        else stringResource(R.string.history_load_known, n, remaining)
    val spoken = if (remaining == null) label else stringResource(R.string.history_say_known, n, remaining)
    val narrow = LocalConfiguration.current.screenWidthDp < 600 || LocalDensity.current.fontScale > 1.3f
    Box {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            val tap by rememberUpdatedState { onLoad(n) }
            val longPress by rememberUpdatedState { Haptic.Medium.perform(view); choosing = true }
            Box(Modifier.heightIn(min = 48.dp).semantics(mergeDescendants = true) {
                role = Role.Button
                onClick(spoken) { tap(); true }; onLongClick(choose) { longPress(); true }
            }.onKeyEvent {
                if (it.key !in listOf(Key.Enter, Key.NumPadEnter, Key.Spacebar, Key.DirectionCenter)) false
                else { if (it.type == KeyEventType.KeyUp) tap(); true }
            }.focusable().pointerInput(duration) {
                awaitEachGesture {
                    val down = awaitFirstDown(); down.consume()
                    // A release/cancellation is distinct from a timeout; dragging out must do neither.
                    val outcome = withTimeoutOrNull(duration) {
                        val up = waitForUpOrCancellation(); up?.consume(); up != null
                    }
                    if (outcome == true) tap() else if (outcome == null) {
                        longPress(); waitForUpOrCancellation()?.consume()
                    }
                }
            }.padding(horizontal = 12.dp), contentAlignment = Alignment.Center) { Text(label, color = C.colors.text) }
            // Focusable alternate entry point for keyboard, switch access and readers unable to hold.
            TextButton(onClick = { choosing = true }, modifier = Modifier.heightIn(min = 48.dp)) { Text(choose) }
        }
        if (choosing) {
            val dismiss = { choosing = false }
            val submit: (Long?) -> Unit = { if (choosing) { choosing = false; onLoad(it) } }
            if (narrow) ModalBottomSheet(onDismissRequest = dismiss,
                sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
                Column(Modifier.verticalScroll(rememberScrollState()).imePadding().navigationBarsPadding()) {
                    HistoryQuantity(usual, remaining, dismiss, submit)
                }
            } else DropdownMenu(expanded = true, onDismissRequest = dismiss) { HistoryQuantity(usual, remaining, dismiss, submit) }
        }
    }
}

@Composable
private fun HistoryQuantity(usual: Int, remaining: Long?, dismiss: () -> Unit, submit: (Long?) -> Unit) {
    var option by remember { mutableIntStateOf(0) }
    var input by remember { mutableStateOf("") }
    val custom = input.toLongOrNull()?.takeIf { it > 0 }
    val overflow = remaining != null && custom != null && custom > remaining
    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(stringResource(R.string.history_prompt), style = MaterialTheme.typography.titleMedium)
        Column(Modifier.selectableGroup()) {
            listOf(if (remaining == null) stringResource(R.string.history_all) else stringResource(R.string.history_all_n, remaining),
                stringResource(R.string.history_usual, usual), stringResource(R.string.history_custom)).forEachIndexed { index, label ->
                Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).selectable(selected = option == index, role = Role.RadioButton,
                    onClick = { option = index }), verticalAlignment = Alignment.CenterVertically) {
                    RadioButton(selected = option == index, onClick = null); Spacer(Modifier.width(10.dp)); Text(label)
                }
            }
        }
        if (option == 2) OutlinedTextField(input, { input = it }, singleLine = true,
            label = { Text(stringResource(R.string.history_custom)) }, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
            isError = overflow || (input.isNotEmpty() && custom == null), supportingText = {
                if (overflow) Text(stringResource(R.string.history_too_many, remaining))
                else if (input.isNotEmpty() && custom == null) Text(stringResource(R.string.history_invalid))
            })
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            TextButton(onClick = dismiss) { Text(stringResource(R.string.history_cancel)) }
            Button(enabled = option != 2 || (custom != null && !overflow), onClick = {
                submit(when (option) { 0 -> null; 1 -> usual.toLong(); else -> custom })
            }) { Text(stringResource(R.string.history_load)) }
        }
    }
}
