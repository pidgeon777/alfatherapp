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
import app.hermesandroid.voice.CaptureSpool
import app.hermesandroid.voice.HermesAudioUpload
import app.hermesandroid.voice.RecordingRecovery
import app.hermesandroid.voice.IncomingCall
import app.hermesandroid.voice.LiveCall
import app.hermesandroid.R
import app.hermesandroid.HermesApp
import app.hermesandroid.login.VerifiedConnection
import app.hermesandroid.net.Store
import app.hermesandroid.net.bindFixtureTicket
import app.hermesandroid.net.str
import app.hermesandroid.ui.theme.AfTheme
import java.time.Duration
import kotlinx.coroutines.*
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
    private var graph = AppGraph(app, Store(app, false).apply {
        commitConnection(null, VerifiedConnection("https://fixture.invalid", "account-a", "fixture", "", "", "", ""), true)
    })
    private val chat get() = graph.chat
    private val frames = mutableListOf<JsonObject>()
    private val clock = BroadcastFrameClock()
    private val scope = CoroutineScope(Dispatchers.Main.immediate + SupervisorJob() + clock)
    private val recomposer = Recomposer(scope.coroutineContext)
    private val view = ComposeView(host.get())
    private var frame = 0L
    private val speech get() = Shadows.shadowOf(ShadowSpeechRecognizer.getLatestSpeechRecognizer())
    private fun words(text: String) = Bundle().apply { putStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION, arrayListOf(text)) }

    private fun mount(grant: Boolean = true, content: @Composable () -> Unit = { ChatScreen(graph, {}) }) {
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
        client.bindFixtureTicket(graph.store)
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

    private fun hasText(value: String) = tree().any { node ->
        node.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == value }
    }

    @Test @Config(qualifiers = "it-w390dp-h844dp-mdpi")
    fun ambiguousOutcomeIsActuallyVisibleUntilTheRightTerminal() {
        mount(); chat.open("S", "Shared"); settle()
        reply(calls("session.resume").single(), """{"session_id":"R","resumed":"S","running":false}""")
        fun event(type: String, payload: String) {
            graph.client.javaClass.getDeclaredMethod("handle", String::class.java).apply { isAccessible = true }
                .invoke(graph.client, """{"method":"event","params":{"type":"message.$type","session_id":"R","payload":$payload}}""")
            settle()
        }
        event("start", """{"turn_id":"A"}""")
        event("complete", """{"status":"complete"}""")
        event("start", """{"turn_id":"B"}""")
        event("complete", """{"status":"complete"}""")
        assertEquals("Esito non confermato", chat.statusText)
        assertTrue(hasText("Esito non confermato"))
        event("complete", """{"turn_id":"B","status":"complete"}""")
        assertFalse(hasText("Esito non confermato"))
        assertTrue(calls("prompt.submit").isEmpty())
    }

    @Test fun mergedClarificationCardsDoNotReuseAnotherProfilesQuestion() {
        mount()
        fun show(profile: String, question: String) {
            chat.open("S", "Shared", profile)
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            reply(calls("session.resume").last(), """{"session_id":"R","resumed":"S","info":{"profile_name":"$profile"},"open_requests":[{"id":"q","method":"clarify","params":{"session_id":"R","question":"$question"}}]}""")
            assertEquals(question, chat.requests.single().params.str("question"))
        }
        show("helper", "Only helper?")
        assertTrue(hasText("Only helper?"))
        show("default", "Only default?")
        assertFalse(hasText("Only helper?"))
        assertTrue(hasText("Only default?"))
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

    private fun visibleText(text: String) = tree().any { node -> node.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == text } }
    private fun awaitUi(description: String, ready: () -> Boolean) {
        val end = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(12)
        while (!ready() && System.nanoTime() < end) { settle(); Thread.sleep(5) }
        assertTrue(description, ready())
    }

    @Test fun failedHermesRecordingIsVisibleWithoutTextAndRetriesOnlyForReview() {
        mockwebserver3.MockWebServer().use { server ->
            server.start()
            val store = graph.store
            store.commitConnection(null, VerifiedConnection(server.url("/").toString(), "fixture", "pass", "", "", "sid=fixture; Path=/", ""), true)
            // Construct a fresh graph from the authenticated local fixture; no real service or mic.
            graph = AppGraph(app, store)
            store.dictation = "hermes"
            server.enqueue(mockwebserver3.MockResponse.Builder().body("""{"transcript":"Words recovered"}""").build())
            server.enqueue(mockwebserver3.MockResponse.Builder().code(503).build())
            val captured = java.util.concurrent.atomic.AtomicInteger()
            org.robolectric.shadows.ShadowAudioRecord.setSource(object : org.robolectric.shadows.ShadowAudioRecord.AudioRecordSource {
                override fun readInByteArray(bytes: ByteArray, offset: Int, size: Int, blocking: Boolean): Int {
                    if (captured.get() >= 4 * 1024 * 1024 + 16384) return 0
                    bytes.fill(48, offset, offset + size); captured.addAndGet(size); return size
                }
            })
            try {
                mount(); chat.draft = "original"; tap("Dictate")
                awaitUi("Synthetic microphone recorded multiple WAV parts") { captured.get() >= 4 * 1024 * 1024 + 16384 }
                assertEquals(0, server.requestCount); val origin = chat.composerAddress()
                tap("Stop and send after transcription")
                awaitUi("Audio alone makes the saved dictations shelf reachable after unlock") { visibleText("Saved dictations") }
                assertEquals(2, server.requestCount); assertTrue(chat.dictationDelivery.recoveries.isEmpty())
                chat.openNew(); chat.draft = "unrelated edits"; settle(); tap("Saved dictations")
                val release = java.util.concurrent.CountDownLatch(1)
                server.dispatcher = object : mockwebserver3.Dispatcher() {
                    override fun dispatch(request: mockwebserver3.RecordedRequest): mockwebserver3.MockResponse {
                        check(release.await(15, java.util.concurrent.TimeUnit.SECONDS))
                        return mockwebserver3.MockResponse.Builder().body("""{"transcript":"for review."}""").build()
                    }
                }
                val retry = action("Transcribe again for review"); retry(); retry()
                try {
                    awaitUi("Exactly one retry is in flight") { server.requestCount == 3 }
                    chat.openNew(); chat.draft = "edits made during retry"; settle()
                } finally { release.countDown() }
                awaitUi("Transcript can be read in the original shelf") { visibleText("Words recovered for review.") }
                tap("Copy text"); assertEquals("Words recovered for review.", app.getSystemService(android.content.ClipboardManager::class.java).primaryClip?.getItemAt(0)?.text)
                assertEquals(3, server.requestCount); assertEquals("edits made during retry", chat.draft)
                val persisted = ChatState(graph, app).dictationDelivery.recoveries.single()
                assertEquals(origin, persisted.origin.address); assertEquals("Words recovered for review.", persisted.result.text)
                assertTrue(calls("session.create").isEmpty()); assertTrue(calls("prompt.submit").isEmpty())
                store.username = "replacement"; settle()
                assertFalse(visibleText("Words recovered for review.")); assertFalse(visibleText("Copy text"))
                assertFalse(chat.dictationDelivery.openRecovery(persisted.jobId)); chat.dictationDelivery.dismiss(persisted.jobId)
                store.username = "fixture"; awaitUi("Restored account still has its saved review") { visibleText("Saved dictations") }
                tap("Saved dictations"); assertTrue(visibleText("Words recovered for review."))
            } finally { org.robolectric.shadows.ShadowAudioRecord.clearSource() }
        }
    }

    private fun seedSavedRecording(title: String): app.hermesandroid.voice.RecoverableRecording {
        chat.openNew(); val origin = checkNotNull(chat.captureDictation()).copy(title = title, draft = LocalComposer())
        val spool = CaptureSpool(app.cacheDir)
        spool.append(ByteArray(8192) { 32 }, 8192); spool.sealPart()
        val recovery = RecordingRecovery(app, HermesAudioUpload(graph))
        return recovery.prepare(spool, java.util.UUID.randomUUID().toString(), Json.encodeToString(origin)).also(recovery::unlock)
    }

    @Test fun restartedScreenRetainsWavWhenRetryLosesReplyOrAccountChanges() {
        mockwebserver3.MockWebServer().use { server ->
            server.start(); val store = graph.store
            fun token(provider: String) = """{"provider":"$provider","user_id":"alice","access_token":"fixture"}"""
            val good = token("work")
            store.commitConnection(null, VerifiedConnection(server.url("/").toString(), "alice", "", "", "", "", good), true)
            graph = AppGraph(app, store); val recording = seedSavedRecording("Original audio chat")
            graph.scope.cancel(); graph = AppGraph(app, Store(app, false)); mount()
            awaitUi("Reopening discovers audio without any upload") { visibleText("Saved dictations") }
            tap("Saved dictations"); assertTrue(visibleText("Original audio chat")); assertEquals(0, server.requestCount)
            tap("Delete recording"); tap("Keep recording")
            val delivery = chat.dictationDelivery; val account = checkNotNull(delivery.shelf())
            val row = runBlocking { delivery.audio(account).single() }
            val staleRetry = action("Transcribe again for review")
            server.enqueue(mockwebserver3.MockResponse.Builder().onResponseStart(mockwebserver3.SocketEffect.CloseSocket()).build())
            staleRetry(); settle(); awaitUi("Lost reply does not authorize another request") {
                server.requestCount == 1 && !chat.dictationDelivery.processing(recording.id) && visibleText("Transcribe again for review")
            }
            val release = java.util.concurrent.CountDownLatch(1)
            server.dispatcher = object : mockwebserver3.Dispatcher() {
                override fun dispatch(request: mockwebserver3.RecordedRequest): mockwebserver3.MockResponse {
                    check(release.await(15, java.util.concurrent.TimeUnit.SECONDS))
                    return mockwebserver3.MockResponse.Builder().body("""{"transcript":"Private words from A"}""").build()
                }
            }
            try {
                tap("Transcribe again for review"); awaitUi("Explicit second try started") { server.requestCount == 2 }
                store.oauthTokens = token("home"); settle()
                assertFalse(visibleText("Transcribe again for review")); assertFalse(visibleText("Original audio chat"))
                // Exercise retained command bindings, not a detached Compose accessibility node.
                delivery.act(account, row, discard = true); delivery.act(account, row, discard = false); release.countDown()
                awaitUi("Changed account never receives the callback") { !chat.dictationDelivery.processing(recording.id) }
                assertTrue(chat.dictationDelivery.recoveries.isEmpty()); assertFalse(visibleText("Private words from A"))
                assertEquals(2, server.requestCount); assertTrue(DeviceChatMemory(app).recoveries().isEmpty())
                store.oauthTokens = good; awaitUi("Original account still owns the WAV") { visibleText("Saved dictations") }
                tap("Saved dictations"); assertTrue(visibleText("Original audio chat")); assertEquals(2, server.requestCount)
                assertTrue(calls("prompt.submit").isEmpty()); assertTrue(calls("session.create").isEmpty())
            } finally { release.countDown() }
        }
    }

    @Test fun deleteRequiresConfirmationAndRemovesOnlyTheSelectedWav() {
        val first = seedSavedRecording("One"); val second = seedSavedRecording("Two")
        mount(); awaitUi("Shelf available") { visibleText("Saved dictations") }; tap("Saved dictations")
        fun listed() = runBlocking { graph.dictation.recoverableRecordings().map { it.id }.toSet() }
        // Multiple rows may be composed, so select the button in the row identified by its title.
        val title = tree().first { n -> n.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == "One" || it.text == "Two" } }
        val label = title.config[SemanticsProperties.Text].single().text
        fun rowDelete() = tree().first { n -> n.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == "Delete recording" } && SemanticsActions.OnClick in n.config }.config[SemanticsActions.OnClick].action!!()
        rowDelete(); settle(); tap("Keep recording"); assertEquals(setOf(first.id, second.id), listed())
        rowDelete(); settle(); tap("Yes, delete this recording")
        awaitUi("Only the selected recording is deleted") { listed() == setOf(if (label == "One") second.id else first.id) }
        assertTrue(calls("prompt.submit").isEmpty()); assertTrue(chat.dictationDelivery.recoveries.isEmpty())
    }

    @Test fun sameChatRestartsOnlyAfterPhysicalReleaseAndCommitsReverseFinalsInOrder() {
        mount(); chat.draftField = TextFieldValue("🐈 old!", TextRange(6, 3)); settle()
        tap("Dictate"); val first = speech
        first.triggerOnPartialResults(words("temporary")); settle()
        tap("Stop dictation")
        val processing = app.getString(R.string.dictation_processing)
        assertTrue(SemanticsProperties.Disabled in named(processing).config)
        first.triggerOnEndOfSpeech(); settle()
        assertFalse("Released mic must be reusable during STT", SemanticsProperties.Disabled in named(processing).config)
        assertTrue(SemanticsProperties.Disabled in named("Send").config)
        tap(processing); val second = speech; assertNotSame(first, second)
        second.triggerOnPartialResults(words("later")); settle()
        tap("Stop dictation"); second.triggerOnResults(words("two")); settle()
        assertEquals("🐈 temporary!", chat.draft)
        first.triggerOnResults(words("one")); second.triggerOnResults(words("duplicate")); settle()
        assertEquals(TextFieldValue("🐈 one two!", TextRange(10)), chat.draftField)
        assertTrue(calls("session.create").isEmpty()); assertTrue(calls("prompt.submit").isEmpty())
        action("Dictate")
    }

    @Test fun savedEmptyOriginSurvivesNavigationAndRealResumeMetadata() = lateBusyRead("steer", false)
    @Test fun lateInterruptDefaultCannotUpgradeQueuedDictation() = lateBusyRead("interrupt", true)

    private fun lateBusyRead(mode: String, busy: Boolean) {
        mount(); chat.open("aa", "A"); settle()
        // The socket batches one JSON object per line. A literal newline would drop the reply.
        val resumed = """{"session_id":"runtime-a","session_key":"aa","resumed":"aa","running":false,"info":{"stored_session_id":"aa","profile_name":"default","model":"fixture","running":false}}"""
        reply(calls("session.resume").single(), resumed)
        assertEquals("runtime-a", chat.runtimeId)
        val config = calls("config.get").single { it.getValue("params").jsonObject.str("key") == "busy" }
        assertEquals(BusyAction.Queue, chat.busyAction); assertEquals(TextFieldValue(), chat.draftField)
        tap("Dictate"); val first = speech; tap("Stop and send after transcription")
        first.triggerOnEndOfSpeech(); settle()
        reply(config, """{"key":"busy","value":"$mode","scope":"session"}""")
        assertEquals(if (busy) BusyAction.Interrupt else BusyAction.Steer, chat.busyAction)
        chat.close(); chat.open("bb", "B"); chat.draft = "B only"; settle()
        reply(calls("session.resume").last(), """{"session_id":"runtime-b","resumed":"bb","running":false}""")
        chat.open("cc", "C"); chat.draft = "C only"; settle(); val opened = chat.opened
        reply(calls("session.resume").last(), """{"session_id":"runtime-c","resumed":"cc","running":false}""")
        first.triggerOnResults(words("from A")); settle()
        val request = calls("session.resume").last()
        assertEquals("aa", request["params"]!!.jsonObject.str("session_id")); reply(request, resumed.replace("false", busy.toString()))
        val prompt = calls("prompt.submit").single(); val body = prompt["params"]!!.jsonObject
        assertEquals("runtime-a", body.str("session_id")); assertEquals("default", body.str("profile"))
        assertEquals(busy, "queued" in body); if (busy) assertTrue(body.getValue("queued").jsonPrimitive.boolean)
        assertTrue(calls("session.steer").isEmpty()); assertTrue(calls("session.redirect").isEmpty())
        assertEquals("from A", body.str("text")); reply(prompt, if (busy) """{"status":"queued"}""" else """{"status":"streaming"}""")
        assertEquals(opened, chat.opened); assertEquals("C only", chat.draft); assertEquals("runtime-c", chat.runtimeId)
        chat.open("bb", "B"); assertEquals("B only", chat.draft); assertTrue(chat.dictationDelivery.recoveries.isEmpty())
    }

    @Test fun cancellingReleasedPhoneJobDoesNotTrapNextRecordingOrPublishStaleWords() {
        mount(); tap("Dictate"); val old = speech; val id = requireNotNull(graph.dictation.composerRecordingId)
        tap("Stop and send after transcription"); old.triggerOnEndOfSpeech(); settle()
        graph.dictation.cancelComposer(id); settle()
        assertFalse(chat.dictationDelivery.isPendingHere())
        tap("Dictate"); val next = speech; old.triggerOnResults(words("stale")); settle()
        assertTrue(graph.dictation.listening); tap("Stop dictation"); next.triggerOnResults(words("kept")); settle()
        assertEquals("kept", chat.draft); assertTrue(calls("session.create").isEmpty()); assertTrue(calls("prompt.submit").isEmpty())
    }

    @Test fun hermesUploadsOverlapAcrossSavedChatsAndDeliverToTheirOwnProfiles() {
        mockwebserver3.MockWebServer().use { server ->
            val gates = List(3) { java.util.concurrent.CountDownLatch(1) }
            val requests = java.util.concurrent.CopyOnWriteArrayList<String?>()
            server.dispatcher = object : mockwebserver3.Dispatcher() {
                override fun dispatch(request: mockwebserver3.RecordedRequest): mockwebserver3.MockResponse {
                    val i = requests.size
                    requests += request.url.queryParameter("profile")
                    check(gates[i].await(20, java.util.concurrent.TimeUnit.SECONDS))
                    return mockwebserver3.MockResponse.Builder().body("""{"transcript":"words$i"}""").build()
                }
            }
            server.start(); val store = graph.store; graph.scope.cancel()
            store.commitConnection(null, VerifiedConnection(server.url("/").toString(), "fixture", "pass", "", "", "sid=fixture; Path=/", ""), true)
            graph = AppGraph(app, store); store.dictation = "hermes"
            val captured = java.util.concurrent.atomic.AtomicInteger()
            org.robolectric.shadows.ShadowAudioRecord.setSource(object : org.robolectric.shadows.ShadowAudioRecord.AudioRecordSource {
                override fun readInByteArray(bytes: ByteArray, offset: Int, size: Int, blocking: Boolean): Int {
                    if (captured.get() >= 16384) return 0
                    bytes.fill(48, offset, offset + size); captured.addAndGet(size); return size
                }
            })
            fun resumed(id: String, profile: String) = """{"session_id":"r$id","session_key":"$id","resumed":"$id","running":false,"info":{"stored_session_id":"$id","profile_name":"$profile"}}"""
            try {
                mount()
                for ((i, id) in listOf("a", "b", "c").withIndex()) {
                    val profile = if (i == 0) "alpha" else "default"
                    chat.close(); chat.open(id, id, profile); settle()
                    reply(calls("session.resume").last(), resumed(id, profile)); assertEquals("r$id", chat.runtimeId)
                    if (i != 0) chat.draft = "$id: "
                    captured.set(0); tap("Dictate"); awaitUi("PCM for $id") { captured.get() >= 16384 }
                    tap(if (i == 1) "Stop dictation" else "Stop and send after transcription")
                    awaitUi("Released mic and started independent request for $id") { !graph.dictation.micReserved && requests.size == i + 1 }
                }
                assertEquals(listOf("alpha", null, null), requests.toList()); val opened = chat.opened
                gates[1].countDown()
                val owner = requireNotNull(chat.composerAddress()).owner
                val memory = DeviceChatMemory(app)
                awaitUi("B completed independently") { memory.load(owner, ComposerSlot.Stored("b"))?.text == "b: words1" }
                assertTrue(calls("prompt.submit").isEmpty()); assertEquals("c: ", chat.draft)
                for ((index, id) in listOf("a", "c").withIndex()) {
                    val profile = if (id == "a") "alpha" else "default"
                    gates[if (id == "a") 0 else 2].countDown()
                    awaitUi("Dispatch for $id after navigation") { calls("session.resume").size == 4 + index }
                    val resume = calls("session.resume").last(); val args = resume.getValue("params").jsonObject
                    assertEquals(id, args.str("session_id")); assertEquals(profile, args.str("profile"))
                    reply(resume, resumed(id, profile))
                    val submit = calls("prompt.submit")[index]; val params = submit.getValue("params").jsonObject
                    assertEquals(profile, params.str("profile")); assertEquals("r$id", params.str("session_id"))
                    assertEquals(if (id == "a") "words0" else "c: words2", params.str("text"))
                    reply(submit, """{"status":"streaming"}""")
                    assertEquals(opened, chat.opened); assertEquals("rc", chat.runtimeId)
                    assertEquals(if (id == "a") "c: " else "", chat.draft)
                }
                assertEquals(2, calls("prompt.submit").size); assertEquals(3, server.requestCount)
                assertTrue(calls("session.create").isEmpty()); assertTrue(chat.dictationDelivery.recoveries.isEmpty())
                assertNull(memory.load(owner.copy(profile = "alpha"), ComposerSlot.Stored("a")))
                chat.open("b", "B"); assertEquals("b: words1", chat.draft)
                val active = HermesAudioUpload(graph, liveCapture = true)
                val shelf = HermesAudioUpload(graph)
                chat.open("a", "A", "alpha")
                active.verifyTarget()
                assertTrue(runCatching { shelf.verifyTarget() }.isFailure)
                graph.switchProfile("beta")
                assertTrue(runCatching { active.verifyTarget() }.isFailure)
            } finally { gates.forEach { it.countDown() }; org.robolectric.shadows.ShadowAudioRecord.clearSource() }
        }
    }

    @After fun close() { recomposer.cancel(); scope.cancel(); graph.client.stop(); graph.scope.cancel(); host.pause().stop().destroy() }
}
