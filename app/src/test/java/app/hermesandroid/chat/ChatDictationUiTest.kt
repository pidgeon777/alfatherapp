package app.hermesandroid.chat

import android.Manifest
import android.content.Intent
import android.content.pm.ResolveInfo
import android.content.pm.ServiceInfo
import android.os.Bundle
import android.os.Looper
import android.speech.RecognitionService
import android.speech.SpeechRecognizer
import android.view.View
import android.view.ViewGroup
import androidx.activity.ComponentActivity
import androidx.compose.runtime.*
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import app.hermesandroid.AppGraph
import app.hermesandroid.voice.IncomingCall
import app.hermesandroid.voice.LiveCall
import app.hermesandroid.R
import app.hermesandroid.HermesApp
import app.hermesandroid.login.VerifiedConnection
import app.hermesandroid.net.Store
import app.hermesandroid.net.str
import app.hermesandroid.ui.theme.AfTheme
import java.time.Duration
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.serialization.json.*
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.*
import org.robolectric.annotation.*
import org.robolectric.shadows.ShadowSpeechRecognizer

/** Actual ChatScreen, graph, speech adapter and delivery. Only the OS recognizer and wire are synthetic. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], qualifiers = "en-rUS-w390dp-h844dp-mdpi", application = HermesApp::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@ConscryptMode(ConscryptMode.Mode.OFF)
class ChatDictationUiTest {
    private val host = Robolectric.buildActivity(ComponentActivity::class.java).setup()
    private val app = host.get().application as HermesApp
    private val graph = AppGraph(app, Store(app, false).apply {
        commitConnection(null, VerifiedConnection("https://fixture.invalid", "account-a", "fixture", "", "", "", ""), true)
    })
    private val chat = graph.chat
    private val frames = mutableListOf<JsonObject>()
    private val clock = BroadcastFrameClock()
    private val scope = CoroutineScope(Dispatchers.Main.immediate + SupervisorJob() + clock)
    private val recomposer = Recomposer(scope.coroutineContext)
    private val view = ComposeView(host.get())
    private var frame = 0L
    private val speech get() = Shadows.shadowOf(ShadowSpeechRecognizer.getLatestSpeechRecognizer())
    private fun words(text: String) = Bundle().apply { putStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION, arrayListOf(text)) }

    @Suppress("UNCHECKED_CAST") private fun mount(grant: Boolean = true, content: @Composable () -> Unit = { ChatScreen(graph, {}) }) {
        if (grant) Shadows.shadowOf(app).grantPermissions(Manifest.permission.RECORD_AUDIO)
        Shadows.shadowOf(app.packageManager).addResolveInfoForIntent(Intent(RecognitionService.SERVICE_INTERFACE), ResolveInfo().apply {
            serviceInfo = ServiceInfo().apply { packageName = "test.speech"; name = "test.speech.Recognizer" }
        })
        val client = graph.client
        client.javaClass.getDeclaredField("http").apply { isAccessible = true }.set(client,
            okhttp3.OkHttpClient.Builder().addInterceptor { throw java.io.IOException("No HTTP in UI fixture") }.build())
        client.javaClass.getDeclaredField("ws").apply { isAccessible = true }.set(client, object : okhttp3.WebSocket {
            override fun request() = okhttp3.Request.Builder().url("http://fixture.invalid/").build()
            override fun queueSize() = 0L
            override fun send(text: String): Boolean { frames += Json.parseToJsonElement(text).jsonObject; return true }
            override fun send(bytes: okio.ByteString) = false
            override fun close(code: Int, reason: String?) = true
            override fun cancel() {}
        })
        (client.connectedDashboard as MutableStateFlow<String?>).value = graph.store.activeId
        graph.javaClass.getDeclaredMethod("setConnectedEpoch", Int::class.javaPrimitiveType).apply { isAccessible = true }.invoke(graph, 1)
        client.connected.value = true
        chat.prepareLocalDraft()
        scope.launch { recomposer.runRecomposeAndApplyChanges() }
        view.setParentCompositionContext(recomposer); view.setContent { AfTheme { content() } }
        host.get().setContentView(view); settle()
    }

    private fun settle() = repeat(12) {
        Snapshot.sendApplyNotifications(); Shadows.shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(16))
        clock.sendFrame(++frame * 16_000_000L); Shadows.shadowOf(Looper.getMainLooper()).idle()
        roots(view).forEach { it.measureAndLayoutForTest() }
    }
    private fun roots(v: View): Sequence<RootForTest> = sequence {
        if (v is RootForTest) yield(v)
        if (v is ViewGroup) for (i in 0 until v.childCount) yieldAll(roots(v.getChildAt(i)))
    }
    private fun nodes(n: SemanticsNode): Sequence<SemanticsNode> = sequence { yield(n); for (c in n.children) yieldAll(nodes(c)) }
    private fun tree() = nodes(roots(view).single().semanticsOwner.rootSemanticsNode)
    private fun named(name: String) = tree().single { name in it.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty() || it.config.getOrNull(SemanticsActions.OnClick)?.label == name || (SemanticsActions.OnClick in it.config && it.config.getOrNull(SemanticsProperties.Text).orEmpty().any { t -> t.text == name }) }
    private fun action(name: String): () -> Boolean {
        val n = named(name); assertFalse("Disabled: $name", SemanticsProperties.Disabled in n.config)
        return n.config[SemanticsActions.OnClick].action!!
    }
    private fun tap(name: String) { assertTrue(action(name)()); settle() }
    private fun calls(method: String) = frames.filter { it.str("method") == method }
    private fun reply(frame: JsonObject, result: String, key: String = "result") {
        graph.client.javaClass.getDeclaredMethod("handle", String::class.java).apply { isAccessible = true }
            .invoke(graph.client, """{"id":${frame["id"]},"$key":$result}"""); settle()
    }

    @Test fun squareKeepsSelectionReplacementInOriginalChatAfterReturn() {
        mount(); chat.draftField = TextFieldValue("🐈 left right", TextRange(7, 3)); settle()
        val ring = named("Context usage unknown").boundsInRoot
        assertTrue(ring.right <= named("Dictate").boundsInRoot.left)
        tap("Dictate"); val a = speech; val job = requireNotNull(graph.dictation.composerRecordingId)
        a.triggerOnPartialResults(words("partial")); assertEquals("🐈 partial right", chat.draft)
        chat.openNew(); chat.draft = "B"; settle(); assertEquals(job, graph.dictation.composerRecordingId)
        tap("Return to the recording chat"); assertEquals("🐈 partial right", chat.draft)
        val arrow = action("Stop and send after transcription"); action("Stop dictation")(); arrow(); settle()
        a.triggerOnEndOfSpeech(); settle(); named(app.getString(R.string.dictation_processing))
        a.triggerOnResults(words("final")); settle()
        assertEquals(TextFieldValue("🐈 final right", TextRange(8)), chat.draftField)
        assertTrue(calls("session.create").isEmpty()); assertTrue(calls("prompt.submit").isEmpty())
    }

    @Test fun arrowsSealEachChatOnceEvenWhenBFinishesBeforeOffscreenA() {
        mount(); chat.draftField = TextFieldValue("X🐈Y", TextRange(2, 1)); settle()
        tap("Dictate"); val a = speech; a.triggerOnPartialResults(words("temp")); settle()
        val arrow = action("Stop and send after transcription"); arrow(); arrow(); settle()
        a.triggerOnEndOfSpeech(); settle()
        val processing = app.getString(R.string.dictation_processing)
        named(processing); assertFalse(tree().any { n -> n.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == processing } })
        chat.openNew(); chat.draft = "B: "; settle(); tap("Dictate"); val b = speech
        tap("Stop and send after transcription"); assertTrue(calls("session.create").isEmpty())
        b.triggerOnResults(words("second")); settle(); reply(calls("session.create").single(), """{"session_id":"run-b","stored_session_id":"saved-b"}""")
        val pb = calls("prompt.submit").single(); assertEquals("B: second", pb["params"]!!.jsonObject.str("text")); reply(pb, """{"status":"streaming"}""")
        chat.draftField = TextFieldValue("next B", TextRange(5, 2)); val opened = chat.opened
        a.triggerOnResults(words("first")); settle(); reply(calls("session.create")[1], """{"session_id":"run-a","stored_session_id":"saved-a"}""")
        val pa = calls("prompt.submit")[1]; assertEquals("XfirstY", pa["params"]!!.jsonObject.str("text")); assertEquals("run-a", pa["params"]!!.jsonObject.str("session_id"))
        reply(pa, """{"status":"streaming"}"""); a.triggerOnResults(words("duplicate")); settle()
        assertEquals(2, calls("prompt.submit").size); assertEquals(opened, chat.opened); assertEquals("saved-b", chat.storedId)
        assertEquals(TextFieldValue("next B", TextRange(5, 2)), chat.draftField)
    }

    @Test fun stalePermissionNeverStartsADifferentChat() {
        var request: Int? = null
        val registry = object : androidx.activity.result.ActivityResultRegistry() {
            override fun <I, O> onLaunch(requestCode: Int, contract: androidx.activity.result.contract.ActivityResultContract<I, O>, input: I, options: androidx.core.app.ActivityOptionsCompat?) { request = requestCode }
        }
        val owner = object : androidx.activity.result.ActivityResultRegistryOwner { override val activityResultRegistry = registry }
        mount(grant = false) { CompositionLocalProvider(androidx.activity.compose.LocalActivityResultRegistryOwner provides owner) { ChatScreen(graph, {}) } }
        tap("Dictate"); val reqA = requireNotNull(request); chat.openNew(); settle(); registry.dispatchResult(reqA, true); settle()
        assertFalse(graph.dictation.micReserved); assertFalse(chat.dictationDelivery.isPendingHere())
        tap("Dictate"); registry.dispatchResult(requireNotNull(request), true); settle(); named("Stop dictation")
    }

    @Test fun admissionFailureReleasesTheDraft() {
        mount(); graph.store.dictation = "invalid-fixture-engine"; tap("Dictate")
        assertFalse(graph.dictation.micReserved); assertFalse(chat.dictationDelivery.isPendingHere()); action("Dictate")
    }

    @Test fun unconfirmedMiddleSegmentKeepsRecordingButArrowOnlySavesForReview() {
        mount(); chat.draftField = TextFieldValue("Note: !", TextRange(6)); settle()
        for (ending in listOf(SpeechRecognizer.ERROR_NO_MATCH, SpeechRecognizer.ERROR_SPEECH_TIMEOUT, null)) {
            tap("Dictate"); val job = graph.dictation.composerRecordingId
            speech.triggerOnResults(words("first")); settle()
            val middle = speech
            middle.triggerOnPartialResults(words("maybe")); middle.triggerOnPartialResults(words("maybe two"))
            if (ending == null) middle.triggerOnResults(words("")) else middle.triggerOnError(ending)
            settle(); middle.triggerOnResults(words("stale"))
            assertEquals(job, graph.dictation.composerRecordingId)
            val last = speech; last.triggerOnPartialResults(words("las")); settle()
            val arrow = action("Stop and send after transcription"); arrow(); arrow(); settle()
            last.triggerOnResults(words("last")); last.triggerOnResults(words("duplicate")); settle()
            assertTrue("Incomplete dictation cannot start a send", calls("session.create").isEmpty())
            assertTrue(calls("prompt.submit").isEmpty()); assertEquals("Note: !", chat.draft)
            val saved = chat.dictationDelivery.recoveries.single(); assertEquals(job, saved.jobId)
            assertEquals("Note: first maybe two last!", saved.result.text)
            tap("Saved dictations")
            val warning = app.getString(R.string.dictation_review_unconfirmed)
            assertTrue(tree().any { n -> n.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == warning } })
            tap("Copy text")
            assertEquals(saved.result.text, app.getSystemService(android.content.ClipboardManager::class.java).primaryClip?.getItemAt(0)?.text)
            tap("Dismiss saved result")
        }
        assertTrue(calls("prompt.submit").isEmpty())
    }

    @Test fun emptyFinalAfterStopKeepsLateWordsForReviewWithoutReplacingAnEdit() {
        mount(); val original = TextFieldValue("pre old tail", TextRange(7, 4)); chat.draftField = original; settle()
        tap("Dictate"); val capture = speech
        tap("Stop and send after transcription")
        capture.triggerOnPartialResults(words("late words")); settle()
        assertEquals("Stop freezes the composer preview", original, chat.draftField)
        chat.draftField = TextFieldValue("my edit", TextRange(5, 2))
        capture.triggerOnResults(words("")); capture.triggerOnResults(words("duplicate")); settle()
        val shelf = ChatState(graph, app).dictationDelivery
        val item = shelf.recoveries.single(); assertEquals("pre late words tail", item.result.text)
        assertEquals(RecoveryReason.UnconfirmedSpeech, item.reason)
        assertTrue(chat.dictationDelivery.openRecovery(item.jobId))
        assertEquals(TextFieldValue("my edit", TextRange(5, 2)), chat.draftField)
        assertTrue(calls("session.create").isEmpty()); assertTrue(calls("prompt.submit").isEmpty())

        // A new intentional capture has a clean confirmation state and can send exactly once.
        tap("Dictate"); val next = speech; tap("Stop and send after transcription")
        capture.triggerOnResults(words("stale")); next.triggerOnResults(words("new")); settle()
        reply(calls("session.create").single(), """{"session_id":"new","stored_session_id":"saved-new"}""")
        val submit = calls("prompt.submit").single(); assertEquals("mynewit", submit["params"]!!.jsonObject.str("text"))
        reply(submit, """{"status":"streaming"}"""); next.triggerOnResults(words("again")); settle()
        assertEquals(1, calls("prompt.submit").size)
    }

    @Test fun fatalErrorOrBlankFinalCannotPromotePartialToSubmission() {
        mount(); val original = TextFieldValue("before", TextRange(5, 1)); chat.draftField = original; settle()
        for (error in listOf(true, false)) {
            tap("Dictate"); val capture = speech; capture.triggerOnPartialResults(words("tentative")); settle()
            tap("Stop and send after transcription")
            if (error) capture.triggerOnError(SpeechRecognizer.ERROR_NETWORK) else capture.triggerOnResults(words(""))
            settle(); assertEquals(original, chat.draftField); assertFalse(graph.dictation.micReserved); assertFalse(chat.dictationDelivery.isPendingHere())
            assertTrue(calls("session.create").isEmpty()); assertTrue(calls("prompt.submit").isEmpty())
            val item = chat.dictationDelivery.recoveries.single(); assertEquals("btentativee", item.result.text)
            chat.dictationDelivery.dismiss(item.jobId)
        }
    }

    @Test fun liveAndAssistantCannotClaimDictationMicEvenWhileStopIsDraining() {
        mount(); tap("Dictate"); val id = requireNotNull(graph.dictation.composerRecordingId)
        var assistant = "unset"; graph.dictation.listenOnce({}, { assistant = it }); assertEquals("", assistant)
        graph.dictation.cancelAssistant(); graph.liveCall.start()
        assertEquals(LiveCall.State.Idle, graph.liveCall.state)
        assertEquals(id, graph.dictation.composerRecordingId)
        tap("Stop dictation"); assertTrue(graph.dictation.micReserved)
        graph.answerIncoming(IncomingCall("qa", dashboard = graph.store.activeId))
        assertFalse(graph.showCall); assertEquals(LiveCall.State.Idle, graph.liveCall.state)
        speech.triggerOnEndOfSpeech(); assertFalse(graph.dictation.micReserved)
    }

    @Test fun sdk29LiveRecorderKeepsItsClaimThroughPhysicalRelease() {
        mount(); val live = graph.liveCall
        val entered = java.util.concurrent.CountDownLatch(1); val release = java.util.concurrent.CountDownLatch(1)
        org.robolectric.shadows.ShadowAudioRecord.setSource(object : org.robolectric.shadows.ShadowAudioRecord.AudioRecordSource {
            override fun readInByteArray(bytes: ByteArray, offset: Int, size: Int, blocking: Boolean): Int {
                entered.countDown(); release.await(8, java.util.concurrent.TimeUnit.SECONDS); return 0
            }
        })
        try {
            // Supply a synthetic connected state; no foreground service, token request or Live socket.
            live.javaClass.getDeclaredMethod("setState", LiveCall.State::class.java).apply { isAccessible = true }.invoke(live, LiveCall.State.Listening)
            live.javaClass.getDeclaredMethod("startAudio").apply { isAccessible = true }.invoke(live)
            assertTrue(entered.await(5, java.util.concurrent.TimeUnit.SECONDS))
            fun begin() = graph.dictation.startComposer("synthetic", {}, {}, {})
            assertFalse(begin()); live.hangUp(); assertFalse("The old recording worker still holds the device", begin())
            release.countDown()
            val deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(5)
            while (graph.dictation.composerRecordingId == null && System.nanoTime() < deadline) {
                Shadows.shadowOf(Looper.getMainLooper()).idle(); if (!begin()) Thread.sleep(5)
            }
            assertEquals("synthetic", graph.dictation.composerRecordingId)
        } finally { release.countDown(); org.robolectric.shadows.ShadowAudioRecord.clearSource() }
    }

    @Test fun failedLiveRecorderReleasesPhoneMicOnAndroid10() {
        mount(); val live = graph.liveCall
        val entered = java.util.concurrent.CountDownLatch(1)
        org.robolectric.shadows.ShadowAudioRecord.setSource(object : org.robolectric.shadows.ShadowAudioRecord.AudioRecordSource {
            override fun readInByteArray(bytes: ByteArray, offset: Int, size: Int, blocking: Boolean): Int {
                entered.countDown(); return android.media.AudioRecord.ERROR_INVALID_OPERATION
            }
        })
        try {
            live.javaClass.getDeclaredMethod("setState", LiveCall.State::class.java).apply { isAccessible = true }.invoke(live, LiveCall.State.Listening)
            live.javaClass.getDeclaredMethod("startAudio").apply { isAccessible = true }.invoke(live)
            assertTrue(entered.await(5, java.util.concurrent.TimeUnit.SECONDS))
            val deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(5)
            while (live.phoneMicReserved && System.nanoTime() < deadline) { Thread.sleep(5); Shadows.shadowOf(Looper.getMainLooper()).idle() }
            assertFalse(live.phoneMicReserved); assertEquals(LiveCall.State.Ended, live.state)
        } finally { org.robolectric.shadows.ShadowAudioRecord.clearSource() }
    }

    @Test fun editedDraftAndLostAckHaveExplicitCopyOnlyRecovery() {
        mount(); chat.draft = "A: "; tap("Dictate"); val a = speech; tap("Stop and send after transcription")
        chat.draft = "edited A"; a.triggerOnResults(words("conflict")); settle(); assertTrue(calls("session.create").isEmpty())
        fun review(expected: String, reason: String) {
            tap("Saved dictations"); assertTrue(tree().any { it.config.getOrNull(SemanticsProperties.Text).orEmpty().any { t -> t.text == expected } })
            assertTrue(tree().any { it.config.getOrNull(SemanticsProperties.Text).orEmpty().any { t -> t.text == reason } })
            tap("Copy text")
            val clip = app.getSystemService(android.content.ClipboardManager::class.java).primaryClip
            assertEquals(expected, clip?.getItemAt(0)?.text?.toString()); tap("Open original chat")
        }
        review("A: conflict", "The draft was edited. Both versions were kept."); assertEquals("edited A", chat.draft)
        tap("Saved dictations"); tap("Dismiss saved result")
        chat.openNew(); settle(); tap("Dictate"); val b = speech; tap("Stop and send after transcription"); b.triggerOnResults(words("uncertain")); settle()
        reply(calls("session.create").single(), """{"session_id":"run-b","stored_session_id":"saved-b"}""")
        val submit = calls("prompt.submit").single(); chat.draft = "edited B"; reply(submit, """{"code":503,"message":"lost"}""", "error")
        review("uncertain", "Delivery is unconfirmed. Check the original chat before sending again.")
        assertEquals("edited B", chat.draft); assertEquals(1, calls("prompt.submit").size)
    }

    @After fun close() { recomposer.cancel(); scope.cancel(); graph.client.stop(); graph.scope.cancel(); host.pause().stop().destroy() }
}
