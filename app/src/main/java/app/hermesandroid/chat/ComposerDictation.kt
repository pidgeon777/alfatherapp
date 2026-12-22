package app.hermesandroid.chat

import app.hermesandroid.R
import app.hermesandroid.tr
import app.hermesandroid.voice.Dictation

/** Main-looper bridge owned by ChatState. The asynchronous path knows a job ID, never a screen. */
internal class ComposerDictation(
    private val chat: ChatState, private val mic: Dictation, private val delivery: DictationDelivery,
) {
    fun binding(): ComposerVoiceBinding {
        val address = chat.composerAddress()
        val account = chat.dictationAccount()
        val view = chat.opened
        fun current() = address != null && chat.opened == view && chat.composerAddress() == address && chat.dictationAccount() == account
        val capture = mic.composerRecordingId?.takeIf { mic.listening }
        val origin = capture?.let(delivery::origin)?.takeIf(chat::sameDictationAccount)
        val here = capture?.takeIf { origin != null && origin.address == address }
        val elsewhere = origin != null && origin.address != address
        val pending = here == null && delivery.isPendingHere()
        val canStart = address != null && address.slot != ComposerSlot.PendingBot && !mic.micReserved && !chat.graph.liveCall.phoneMicReserved
        fun stop(id: String, send: Boolean) {
            if (current() && id == here && mic.composerRecordingId == id && mic.listening && delivery.seal(id, send)) mic.stopComposer(id)
        }
        return ComposerVoiceBinding(address to account, here, elsewhere, pending, { mic.level }, start = {
            if (canStart && current() && !mic.micReserved && !chat.graph.liveCall.phoneMicReserved) start()
        }, stopDraft = { stop(it, false) }, stopSend = { stop(it, true) }, returnToRecording = {
            if (current() && elsewhere && mic.composerRecordingId == capture && mic.listening) chat.openDictationOrigin(origin)
        }, canStart = canStart)
    }

    private fun start() {
        val id = delivery.start() ?: return
        // Only immutable routing metadata goes into the sealed recording; never its draft or send intent.
        val origin = checkNotNull(delivery.origin(id)).copy(draft = LocalComposer(), epoch = null, council = false)
        val admitted = mic.startComposerAt(id, kotlinx.serialization.json.Json.encodeToString(origin), { delivery.partial(id, it) }, { delivery.finish(id, it) }, { reason ->
            delivery.fail(id); chat.graph.notify(reason)
        }, onCancelled = { delivery.fail(id) })
        if (!admitted) { delivery.fail(id); chat.graph.notify(tr(R.string.manual_mic_busy)) }
    }
}
