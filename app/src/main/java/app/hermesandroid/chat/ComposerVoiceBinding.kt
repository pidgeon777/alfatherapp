package app.hermesandroid.chat

/** Snapshot for exactly one composer. Pass a stable account/profile/thread identity, including local drafts.
 * Commands are bound to that owner; the controller must reject stale IDs and consume stop intent atomically.
 * stopSend requests submission of the FINAL transcript, never of the text currently in the field.
 * Recreate the snapshot when capture or transcription ownership changes. Level is sampled only while recording.
 */
internal data class ComposerVoiceBinding(
    val ownerKey: Any,
    val recordingId: String?,
    val isRecordingElsewhere: Boolean,
    val isTranscribingHere: Boolean,
    val level: () -> Float,
    val start: () -> Unit,
    val stopDraft: (String) -> Unit,
    val stopSend: (String) -> Unit,
    val returnToRecording: () -> Unit,
    // Only the mic owner can attest release while a transcript is pending.
    val canStart: Boolean = !isTranscribingHere,
) {
    val isRecordingHere get() = recordingId != null
}
