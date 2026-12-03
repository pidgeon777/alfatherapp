package app.hermesandroid.voice

import android.content.Intent
import android.content.pm.ResolveInfo
import android.content.pm.ServiceInfo
import android.speech.RecognitionService
import android.speech.SpeechRecognizer
import app.hermesandroid.HermesApp
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29, 30], application = HermesApp::class)
@ConscryptMode(ConscryptMode.Mode.OFF)
class LegacyPhoneDictationTest {
    @Test fun composerMicStartsTheSystemRecognizerOnPreSPhones() {
        val app = RuntimeEnvironment.getApplication() as HermesApp
        val service = ResolveInfo().apply {
            serviceInfo = ServiceInfo().apply { packageName = "test.speech"; name = "test.speech.Recognizer" }
        }
        shadowOf(app.packageManager).addResolveInfoForIntent(Intent(RecognitionService.SERVICE_INTERFACE), service)
        assertTrue(SpeechRecognizer.isRecognitionAvailable(app))

        val dictation = app.graph.dictation
        var failure: String? = null
        assertTrue(dictation.startComposer("test-job", {}, {}, { failure = it }))
        assertNull(failure)
        assertTrue(dictation.listening)
        dictation.stopComposer("test-job")
        org.junit.Assert.assertFalse("Stop must end the listening UI immediately", dictation.listening)
        assertTrue("Wait visibly for the recognizer result", dictation.transcribing)
        shadowOf(android.os.Looper.getMainLooper()).idleFor(java.time.Duration.ofSeconds(20))
        org.junit.Assert.assertFalse("A silent recognizer cannot leave the composer stuck", dictation.transcribing)
        org.junit.Assert.assertNotNull(failure)
    }
}
