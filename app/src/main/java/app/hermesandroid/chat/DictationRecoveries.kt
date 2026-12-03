package app.hermesandroid.chat

import android.content.ClipData
import android.content.ClipboardManager
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import app.hermesandroid.R
import app.hermesandroid.ui.components.SettingsButton
import app.hermesandroid.ui.theme.C
import app.hermesandroid.ui.theme.CType

/** Account-filtered shelf. A saved result is never a retry button or a replacement for live edits. */
@Composable
internal fun DictationRecoveries(delivery: DictationDelivery) {
    val saved = delivery.recoveries
    if (saved.isEmpty()) return
    val context = LocalContext.current
    var expanded by remember(saved.first().origin.account) { mutableStateOf(false) }
    Column(Modifier.fillMaxWidth().padding(horizontal = 12.dp)) {
        SettingsButton(stringResource(if (expanded) R.string.dictation_review_close else R.string.dictation_review_saved)) { expanded = !expanded }
        if (expanded) LazyColumn(Modifier.fillMaxWidth().heightIn(max = 200.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            items(saved, key = { it.jobId }) { item ->
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(item.origin.title, style = CType.headline, color = C.colors.text)
                    Text(stringResource(when (item.reason) {
                        RecoveryReason.Conflict -> R.string.dictation_review_conflict
                        RecoveryReason.CheckChat -> R.string.dictation_review_check
                        RecoveryReason.UnknownOutcome -> R.string.dictation_review_unknown
                        RecoveryReason.LocalDraft -> R.string.dictation_review_local
                        RecoveryReason.UnconfirmedSpeech -> R.string.dictation_review_unconfirmed
                    }), style = CType.footnote, color = C.colors.secondary)
                    Text(item.result.text, style = CType.subheadline, color = C.colors.text)
                    item.result.files.forEach { Text(it.name, style = CType.footnote, color = C.colors.secondary) }
                    SettingsButton(stringResource(R.string.dictation_review_copy)) {
                        delivery.recoveries.firstOrNull { it.jobId == item.jobId }?.let {
                            context.getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText(it.origin.title, it.result.text))
                        }
                    }
                    SettingsButton(stringResource(R.string.dictation_review_open)) { if (delivery.openRecovery(item.jobId)) expanded = false }
                    SettingsButton(stringResource(R.string.dictation_review_dismiss)) { delivery.dismiss(item.jobId) }
                }
            }
        }
    }
}
