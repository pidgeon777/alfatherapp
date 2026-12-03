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
import app.hermesandroid.voice.RecordingRecovery
import kotlinx.coroutines.CancellationException
import java.text.DateFormat
import java.util.Date
import app.hermesandroid.ui.components.SettingsButton
import app.hermesandroid.ui.theme.C
import app.hermesandroid.ui.theme.CType

/** Account-filtered shelf. A saved result is never a retry button or a replacement for live edits. */
@Composable
internal fun DictationRecoveries(delivery: DictationDelivery) {
    val identity by delivery.identityChanges.collectAsState()
    // Also react to graph catalog/profile changes that may follow the preference notification.
    val scope = remember(delivery, identity) { derivedStateOf { delivery.shelf() } }.value ?: return
    key(scope) { RecoveryShelf(delivery, scope) }
}

@Composable
private fun RecoveryShelf(delivery: DictationDelivery, scope: DictationDelivery.Shelf) {
    val saved = delivery.results(scope)
    val revision by RecordingRecovery.changes.collectAsState()
    var expanded by remember { mutableStateOf(false) }
    var audio by remember { mutableStateOf(emptyList<DictationDelivery.Audio>()) }
    var confirming by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(delivery, scope, revision, expanded) {
        audio = try { delivery.audio(scope) } catch (e: CancellationException) { throw e }
            catch (_: Exception) { emptyList() }
    }
    if (saved.isEmpty() && audio.isEmpty()) {
        LaunchedEffect(Unit) { expanded = false; confirming = null }
        return
    }
    val context = LocalContext.current

    Column(Modifier.fillMaxWidth().padding(horizontal = 12.dp)) {
        SettingsButton(stringResource(if (expanded) R.string.dictation_review_close else R.string.dictation_review_saved)) { expanded = !expanded; confirming = null }
        if (expanded) LazyColumn(Modifier.fillMaxWidth().heightIn(max = 200.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            items(audio, key = { "wav:${it.recording.id}" }) { row ->
                val id = row.recording.id
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(row.origin.title.ifBlank { stringResource(R.string.dictation_audio_title) }, style = CType.headline, color = C.colors.text)
                    val whenRecorded = remember(row.recording.recordedAt) { DateFormat.getDateTimeInstance().format(Date(row.recording.recordedAt)) }
                    Text(stringResource(R.string.dictation_audio_saved, whenRecorded, row.recording.parts), style = CType.footnote, color = C.colors.secondary)
                    if (delivery.processing(id)) Text(stringResource(R.string.dictation_processing), color = C.colors.secondary)
                    else if (confirming == id) {
                        Text(stringResource(R.string.dictation_audio_confirm), color = C.colors.text)
                        SettingsButton(stringResource(R.string.dictation_audio_keep)) { confirming = null }
                        SettingsButton(stringResource(R.string.dictation_audio_delete_yes)) {
                            if (confirming == id) { confirming = null; delivery.act(scope, row, discard = true) }
                        }
                    } else {
                        SettingsButton(stringResource(R.string.dictation_audio_retry)) { delivery.act(scope, row, discard = false) }
                        SettingsButton(stringResource(R.string.dictation_audio_delete)) { confirming = id }
                    }
                }
            }
            items(saved, key = { it.jobId }) { item ->
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(item.origin.title.ifBlank { stringResource(R.string.dictation_audio_title) }, style = CType.headline, color = C.colors.text)
                    Text(stringResource(when (item.reason) {
                        RecoveryReason.RecordingReview -> R.string.dictation_audio_review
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
                    if (item.origin.address.slot != ComposerSlot.UnknownRecording) SettingsButton(stringResource(R.string.dictation_review_open)) { if (delivery.openRecovery(item.jobId)) expanded = false }
                    SettingsButton(stringResource(R.string.dictation_review_dismiss)) { delivery.dismiss(item.jobId) }
                }
            }
        }
    }
}
