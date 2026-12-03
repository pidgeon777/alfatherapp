package app.hermesandroid.chat

import android.os.Looper
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import app.hermesandroid.AppGraph
import app.hermesandroid.HermesApp
import app.hermesandroid.login.VerifiedConnection
import app.hermesandroid.net.Store
import app.hermesandroid.net.str
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.serialization.json.*
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = HermesApp::class)
@ConscryptMode(ConscryptMode.Mode.OFF)
class DictationDeliveryTest {
    private val app get() = RuntimeEnvironment.getApplication() as HermesApp
    private val store by lazy { Store(app, encrypted = false).apply {
        commitConnection(null, VerifiedConnection("https://fixture.invalid", "account-a", "fixture", "", "", "", ""), true)
    } }
    private val graph by lazy { AppGraph(app, store) }
    private val chat get() = graph.chat
    private val looper get() = shadowOf(Looper.getMainLooper())
    private val frames = mutableListOf<JsonObject>()
    @Suppress("UNCHECKED_CAST") private fun connect(epoch: Int = 1) {
        val client = graph.client
        val socket = object : okhttp3.WebSocket {
            override fun request() = okhttp3.Request.Builder().url("http://localhost/").build()
            override fun queueSize() = 0L
            override fun send(text: String): Boolean { frames += Json.parseToJsonElement(text).jsonObject; return true }
            override fun send(bytes: okio.ByteString) = false
            override fun close(code: Int, reason: String?) = true
            override fun cancel() {}
        }
        client.javaClass.getDeclaredField("ws").apply { isAccessible = true }.set(client, socket)
        (client.connectedDashboard as MutableStateFlow<String?>).value = store.activeId
        graph.javaClass.getDeclaredMethod("setConnectedEpoch", Int::class.javaPrimitiveType).apply { isAccessible = true }.invoke(graph, epoch)
        client.connected.value = true
        looper.idle()
    }
    private fun calls(method: String) = frames.filter { it.str("method") == method }
    private fun reply(frame: JsonObject, result: String, key: String = "result") {
        graph.client.javaClass.getDeclaredMethod("handle", String::class.java).apply { isAccessible = true }
            .invoke(graph.client, """{"id":${frame["id"]},"$key":$result}""")
        looper.idle()
    }
    @Test fun outOfOrderStopUpdatesOnlyOriginAndNeverCreatesSessions() {
        connect(); chat.open("stored-a", "Alice"); chat.draftField = TextFieldValue("🐈 left right", TextRange(7, 3))
        val d = chat.dictationDelivery
        val a = requireNotNull(d.start()); d.partial(a, "uno"); assertEquals("🐈 uno right", chat.draft)
        assertTrue(d.seal(a, send = false)); assertFalse(d.seal(a, send = true))
        chat.openNew(); chat.draft = "B: "
        val b = requireNotNull(d.start()); d.seal(b, send = false); d.finish(b, "due")
        val visible = chat.draftField; val opened = chat.opened
        d.finish(a, "finale"); d.finish(a, "duplicato")
        assertEquals(TextFieldValue("B: due", TextRange(6)), visible); assertEquals(visible, chat.draftField)
        assertEquals(opened, chat.opened); assertFalse(chat.asked); assertFalse(chat.running)
        chat.open("stored-a", "Alice"); assertEquals(TextFieldValue("🐈 finale right", TextRange(9)), chat.draftField)
        assertTrue(calls("session.create").isEmpty()); assertTrue(calls("prompt.submit").isEmpty())
    }

    @Test fun arrowSubmitsEachWholeOriginOnceEvenWhenBFinishesFirst() {
        connect(); val d = chat.dictationDelivery
        chat.openNew(); chat.draftField = TextFieldValue("pre cat post", TextRange(7, 4)); chat.council = true
        val a = requireNotNull(d.start()); d.seal(a, true)
        chat.openNew(); chat.draft = "B: "; val b = requireNotNull(d.start()); d.seal(b, true)
        val opened = chat.opened
        assertTrue(calls("session.create").isEmpty()); d.finish(b, "two"); looper.idle()
        reply(calls("session.create").single(), """{"session_id":"runtime-b","stored_session_id":"saved-b"}""")
        val pb = calls("prompt.submit").single(); assertEquals("B: two", pb["params"]!!.jsonObject.str("text"))
        chat.draft = "next B"; reply(pb, """{"status":"streaming"}""")
        d.finish(a, "one"); d.finish(a, "again"); looper.idle()
        reply(calls("session.create")[1], """{"session_id":"runtime-a","stored_session_id":"saved-a"}""")
        val pa = calls("prompt.submit")[1]["params"]!!.jsonObject
        assertEquals("runtime-a", pa.str("session_id")); assertEquals("default", pa.str("profile"))
        assertTrue(pa.str("text")!!.contains("[Helper council")); assertEquals("pre one post", ChatState.userWords(pa.str("text")!!))
        reply(calls("prompt.submit")[1], """{"status":"streaming"}"""); d.finish(b, "again")
        assertEquals("next B", chat.draft); assertEquals("saved-b", chat.storedId); assertEquals(opened, chat.opened)
        assertEquals(2, calls("prompt.submit").size); assertEquals(2, calls("session.create").size)
    }

    @Test fun networkLossAfterCreateIntentDoesNotSubmitOnReconnect() {
        connect(); chat.openNew(); val d = chat.dictationDelivery
        val a = requireNotNull(d.start()); d.seal(a, true); d.finish(a, "keep me"); looper.idle()
        val create = calls("session.create").single(); graph.client.connected.value = false
        reply(create, """{"session_id":"stale","stored_session_id":"other"}"""); connect(2); d.finish(a, "keep me"); looper.idle()
        assertEquals("keep me", chat.draft); assertNull(chat.storedId); assertEquals(1, calls("session.create").size)
        assertEquals(0, calls("prompt.submit").size)
    }

    @Test fun anEditOrChangedAttachmentPreservesBothVersionsAcrossChatStateRecreation() {
        connect(); chat.openNew(); val d = chat.dictationDelivery
        val original = Attachment(android.net.Uri.parse("content://files/a"), "photo", "image/png", 42)
        chat.attachments += original; chat.draftField = TextFieldValue("food cold", TextRange(9, 5))
        val a = requireNotNull(d.start()); d.partial(a, "tiepido"); d.seal(a, true)
        chat.draftField = TextFieldValue("my newer draft", TextRange(7, 2)); chat.attachments.clear()
        chat.openNew(); chat.draft = "B only"; d.finish(a, "caldo"); looper.idle()
        assertEquals("B only", chat.draft); assertTrue(calls("session.create").isEmpty())
        val fresh = ChatState(graph, app); val delivery = fresh.dictationDelivery
        val item = delivery.recoveries.single(); assertEquals("food caldo", item.result.text)
        assertEquals(listOf(original), item.result.attachments()); assertEquals(RecoveryReason.Conflict, item.reason)
        assertTrue(delivery.openRecovery(a)); assertEquals(TextFieldValue("my newer draft", TextRange(7, 2)), fresh.draftField)
        assertTrue(fresh.attachments.isEmpty()); assertTrue(calls("prompt.submit").isEmpty())
    }

    @Test fun midSurrogateSelectionIsExpandedWithoutSplittingEmoji() {
        connect(); chat.openNew(); chat.draftField = TextFieldValue("X🐈Y", TextRange(2, 1))
        val d = chat.dictationDelivery; val a = requireNotNull(d.start()); d.seal(a, false); d.finish(a, "gatto")
        assertEquals(TextFieldValue("XgattoY", TextRange(6)), chat.draftField)
    }

    @Test fun abortRestoresReversedSelectionWithoutSendingPartials() {
        connect(); chat.openNew(); val original = TextFieldValue("cat test", TextRange(8, 4)); chat.draftField = original
        val d = chat.dictationDelivery; val a = requireNotNull(d.start()); d.partial(a, "change"); d.seal(a, true); d.fail(a); d.finish(a, "late")
        assertEquals(original, chat.draftField); assertTrue(calls("session.create").isEmpty())
    }

    @Test fun uncertainSubmitNeverRetriesAndKeepsTheNextDraft() {
        connect(); chat.openNew(); val d = chat.dictationDelivery
        val a = requireNotNull(d.start()); d.seal(a, true); d.finish(a, "hello"); looper.idle()
        reply(calls("session.create").single(), """{"session_id":"runtime","stored_session_id":"saved"}""")
        val p = calls("prompt.submit").single(); chat.draft = "next message"; graph.client.connected.value = false
        reply(p, """{"code":503,"message":"lost"}""", "error"); connect(2); d.finish(a, "again"); looper.idle()
        assertEquals("next message", chat.draft); assertEquals(1, calls("prompt.submit").size)
        assertEquals("hello", d.recoveries.single().result.text); assertEquals(RecoveryReason.UnknownOutcome, d.recoveries.single().reason)
    }

    @Test fun alteredAccountDuringCreateCannotUseOrSeeOriginalDictation() {
        connect(); chat.openNew(); val d = chat.dictationDelivery
        val a = requireNotNull(d.start()); d.seal(a, true); d.finish(a, "private"); looper.idle()
        val create = calls("session.create").single(); store.username = "account-b"
        reply(create, """{"session_id":"runtime","stored_session_id":"other"}""")
        assertTrue(calls("prompt.submit").isEmpty()); assertTrue(d.recoveries.isEmpty()); assertFalse(d.openRecovery(a))
        store.username = "account-a"; assertEquals("private", d.recoveries.single().result.text)
    }

    @Test fun existingOffscreenSessionUploadsOnlyItsOwnFileAndUsesBusyQueue() {
        connect(); chat.open("aa", "A"); val d = chat.dictationDelivery
        val file = java.io.File(app.cacheDir, "origin.txt").apply { writeText("only A") }
        chat.attachments += Attachment(android.net.Uri.fromFile(file), file.name, "text/plain", file.length())
        val a = requireNotNull(d.start()); d.seal(a, true); chat.openNew(); chat.draft = "B"
        val other = Attachment(android.net.Uri.parse("content://files/b"), "b.jpg", "image/jpeg", 7); chat.attachments += other
        val opened = chat.opened; d.finish(a, "question"); looper.idle()
        val resume = calls("session.resume").single(); assertEquals("aa", resume["params"]!!.jsonObject.str("session_id"))
        reply(resume, """{"session_id":"run-a","resumed":"aa","running":true}""")
        val deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(5)
        while (calls("file.attach").isEmpty() && System.nanoTime() < deadline) { Thread.sleep(10); looper.idle() }
        val upload = calls("file.attach").single(); assertEquals("origin.txt", upload["params"]!!.jsonObject.str("name")); assertTrue(calls("image.attach_bytes").isEmpty())
        reply(upload, """{"ref_text":"@file:origin"}"""); val submit = calls("prompt.submit").single()
        val p = submit["params"]!!.jsonObject; assertEquals("run-a", p.str("session_id")); assertEquals("question\n@file:origin", p.str("text")); assertEquals(true, p["queued"]!!.jsonPrimitive.boolean)
        reply(submit, """{"status":"queued"}"""); assertEquals(opened, chat.opened); assertFalse(chat.asked); assertFalse(chat.running)
        assertEquals(TextFieldValue("B", TextRange(1)), chat.draftField); assertEquals(listOf(other), chat.attachments.toList()); assertTrue(calls("session.create").isEmpty())
    }

    @Test fun optionsChangedBeforeLeavingNeverAuthorizeAStaleCouncilPrompt() {
        connect(); chat.openNew(); chat.council = true; val d = chat.dictationDelivery
        val a = requireNotNull(d.start()); d.seal(a, true); chat.council = false; chat.openNew(); d.finish(a, "words"); looper.idle()
        assertTrue(calls("session.create").isEmpty()); assertEquals("words", d.recoveries.single().result.text)
    }

    @Test fun reenteringUnaddressedNewChatCannotClaimPendingLocalSlot() {
        connect(); chat.prepareLocalDraft(); chat.draft = "A: "; val d = chat.dictationDelivery
        val a = requireNotNull(d.start()); d.seal(a, true); chat.open("elsewhere", "Other"); chat.prepareLocalDraft()
        assertEquals("", chat.draft); chat.draft = "B only"; d.finish(a, "hello"); looper.idle()
        reply(calls("session.create").single(), """{"session_id":"runtime-a","stored_session_id":"saved-a"}""")
        val p = calls("prompt.submit").single()["params"]!!.jsonObject; assertEquals("A: hello", p.str("text")); assertEquals("runtime-a", p.str("session_id"))
        assertEquals("B only", chat.draft); assertNull(chat.storedId)
    }

    @Test fun targetClaimingTheRuntimeOfAnOpenDifferentSessionCannotSubmit() {
        connect(); val d = chat.dictationDelivery; chat.open("aa", "A"); val a = requireNotNull(d.start()); d.seal(a, true)
        chat.openNew(); val b = requireNotNull(d.start()); d.seal(b, true); d.finish(b, "B"); looper.idle()
        reply(calls("session.create").single(), """{"session_id":"runtime-b","stored_session_id":"bb"}""")
        reply(calls("prompt.submit").single(), """{"status":"streaming"}"""); chat.draft = "Next B"; d.finish(a, "A"); looper.idle()
        reply(calls("session.resume").single(), """{"session_id":"runtime-b","resumed":"aa","running":false}""")
        assertEquals(1, calls("prompt.submit").size); assertEquals("Next B", chat.draft); assertEquals("A", d.recoveries.single().result.text)
    }

    @After fun close() { graph.client.stop(); graph.scope.cancel() }

    @Test fun explicitNewChatDoesNotReuseAnotherUnsentComposer() {
        connect(); chat.openNew(); chat.draftField = TextFieldValue("private A", TextRange(6, 2))
        chat.openNew()
        assertEquals(TextFieldValue(), chat.draftField)
        assertTrue(calls("session.create").isEmpty())
    }
}
