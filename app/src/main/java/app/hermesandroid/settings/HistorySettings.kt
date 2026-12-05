package app.hermesandroid.settings

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import app.hermesandroid.R
import app.hermesandroid.net.Store
import app.hermesandroid.ui.icons.AF

@Composable
internal fun HistorySettings(store: Store) {
    Card(stringResource(R.string.history_title), AF.Chat) {
        Help(stringResource(R.string.history_help))
        HistoryField(R.string.history_open, store.historyOpen, false) { store.historyOpen = it }
        HistoryField(R.string.history_tap, store.historyTap, false) { store.historyTap = it }
        HistoryField(R.string.history_hold, store.historyHoldMs, true) { store.historyHoldMs = it }
    }
}

@Composable
private fun HistoryField(label: Int, initial: Int, duration: Boolean, save: (Int) -> Unit) {
    var text by remember { mutableStateOf(initial.takeUnless { duration && it == 0 }?.toString().orEmpty()) }
    val system = duration && text.isEmpty()
    val valid = text.toIntOrNull()?.takeIf { it > 0 && (duration || it <= 500) }
    OutlinedTextField(value = text, onValueChange = { input ->
        text = input
        if (duration && input.isEmpty()) save(0) else input.toIntOrNull()?.takeIf { it > 0 && (duration || it <= 500) }?.let(save)
    }, modifier = Modifier.fillMaxWidth(), singleLine = true, isError = !system && valid == null,
        label = { Text(stringResource(label)) }, placeholder = { if (duration) Text(stringResource(R.string.history_android)) },
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
        supportingText = { Text(stringResource(if (duration) R.string.history_hold_help else R.string.history_limits)) })
    if (duration) TextButton(onClick = { text = ""; save(0) }, enabled = !system) { Text(stringResource(R.string.history_android)) }
}
