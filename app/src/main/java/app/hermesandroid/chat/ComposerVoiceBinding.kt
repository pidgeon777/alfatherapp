package app.hermesandroid.chat

/** Snapshot for exactly one composer. Pass a stable account/profile/thread identity, including local drafts.
 * Commands are bound to that owner; the controller must reject stale IDs and consume stop intent atomically.
 * stopSend requests submission of the FINAL transcript, never of the text currently in the field.
 * Recreate the snapshot when capture or transcription ownership changes. Level is sampled only while recording.
 */
internal data class ComposerVoiceBinding(
    val ownerKey: Any,
    val recordingId: Long?,
    val isRecordingElsewhere: Boolean,
    val isTranscribingHere: Boolean,
    val level: () -> Float,
    val start: () -> Unit,
    val stopDraft: (Long) -> Unit,
    val stopSend: (Long) -> Unit,
    val returnToRecording: () -> Unit,
) {
    val isRecordingHere get() = recordingId != null
}
