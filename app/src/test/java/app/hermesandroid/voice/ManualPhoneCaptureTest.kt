package app.hermesandroid.voice

import android.content.Intent
import android.content.pm.ResolveInfo
import android.content.pm.ServiceInfo
import android.os.Bundle
import android.os.Looper
import android.speech.RecognitionService
import android.speech.SpeechRecognizer
import app.hermesandroid.HermesApp
import java.time.Duration
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode
import org.robolectric.shadows.ShadowSpeechRecognizer

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], application = HermesApp::class)
@ConscryptMode(ConscryptMode.Mode.OFF)
class ManualPhoneCaptureTest {
    private val app get() = RuntimeEnvironment.getApplication() as HermesApp
    private val d get() = app.graph.dictation
    private val main get() = shadowOf(Looper.getMainLooper())
    private val speech get() = shadowOf(ShadowSpeechRecognizer.getLatestSpeechRecognizer())
    private fun words(text: String) = Bundle().apply { putStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION, arrayListOf(text)) }

    private fun installRecognizer() {
        shadowOf(app.packageManager).addResolveInfoForIntent(Intent(RecognitionService.SERVICE_INTERFACE), ResolveInfo().apply {
            serviceInfo = ServiceInfo().apply { packageName = "test.speech"; name = "test.speech.Recognizer" }
        })
    }

    @Test fun oneShotAssistantStillAcceptsItsPartialOnNoMatchWithoutRestart() {
        installRecognizer(); val final = mutableListOf<String>()
        d.listenOnce({}, { final.add(it) }); main.idle(); val assistant = speech
        assistant.triggerOnPartialResults(words("assistant")); assistant.triggerOnError(SpeechRecognizer.ERROR_NO_MATCH)
        main.idleFor(Duration.ofSeconds(1)); assistant.triggerOnResults(words("duplicate"))
        assertEquals(listOf("assistant"), final); assertFalse(d.micReserved); assertSame(assistant, speech)
    }

    @Test fun silenceRestartsUntilStopAndLateResultCannotReleaseNextOwner() {
        installRecognizer()
        val final = mutableListOf<String>()
        val partial = mutableListOf<String>()
        fun begin(id: String) = d.startComposer(id, { partial.add(it) }, { final.add("$id:$it") }, { throw AssertionError(it) })
        assertTrue(begin("A")); assertFalse(begin("B"))
        main.idle(); speech.triggerOnPartialResults(words("one")); speech.triggerOnResults(words("one two"))
        main.idleFor(Duration.ofSeconds(1))
        // A genuinely silent segment (no words) does not invalidate confirmed speech.
        speech.triggerOnError(SpeechRecognizer.ERROR_NO_MATCH)
        main.idleFor(Duration.ofMinutes(3))
        assertTrue(final.isEmpty()); assertEquals("A", d.composerRecordingId)
        speech.triggerOnPartialResults(words("three")); assertEquals("one two three", partial.last())
        val a = speech
        d.stopComposer("A")
        a.triggerOnEndOfSpeech() // provider acknowledges that it is no longer capturing
        assertTrue(begin("B")); main.idle()
        d.stopComposer("A"); d.cancelAssistant()
        a.triggerOnResults(words("three four"))
        assertEquals(listOf("A:one two three four"), final)
        assertEquals("B", d.composerRecordingId)
        assertTrue(d.listening)
        d.cancelComposer("B"); assertNull(d.composerRecordingId)
        val faults = mutableListOf<String>()
        assertTrue(d.startComposer("C", {}, { fail("Fatal audio error must never submit a partial") }, { faults.add(it) }))
        main.idle(); speech.triggerOnPartialResults(words("tentative")); speech.triggerOnError(SpeechRecognizer.ERROR_AUDIO)
        assertEquals(1, faults.size); assertNull(d.composerRecordingId)
    }
}
