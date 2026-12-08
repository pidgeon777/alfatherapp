package app.hermesandroid.chat

import android.os.Looper
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import app.hermesandroid.AppGraph
import app.hermesandroid.HermesApp
import app.hermesandroid.login.ConnectionAttempt
import app.hermesandroid.login.ConnectionForm
import app.hermesandroid.login.VerifiedConnection
import kotlinx.coroutines.runBlocking
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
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

    @Test fun directSendLeavesPhonePreviewUntouchedUntilAckInExistingChat() {
        connect(); chat.open("stored-a", "A"); looper.idle()
        val resumed = """{"session_id":"runtime-a","resumed":"stored-a","running":false}"""
        reply(calls("session.resume").single(), resumed)
        val leading = "\n".repeat(10)
        val prefix = "${leading}X"; val suffix = " tail\n\n"
        val original = TextFieldValue("$prefix🐈$suffix", TextRange(prefix.length + 1, prefix.length))
        chat.draftField = original
        val file = java.io.File(app.cacheDir, "fixture.txt").apply { writeText("synthetic fixture") }
        val attachment = Attachment(android.net.Uri.fromFile(file), file.name, "text/plain", file.length())
        chat.attachments += attachment
        val delivery = chat.dictationDelivery; val job = requireNotNull(delivery.start())
        delivery.partial(job, "preview")
        val preview = TextFieldValue("${prefix}preview$suffix", TextRange(prefix.length + "preview".length))
        fun assertPendingComposer() {
            assertEquals(preview, chat.draftField)
            assertEquals(listOf(attachment), chat.attachments.toList())
            assertTrue(chat.messages.none { it.role == Role.User })
        }
        assertPendingComposer()
        assertTrue(delivery.seal(job, send = true))
        delivery.partial(job, "late partial")
        assertPendingComposer()
        val transcript = "one\n\ntwo"
        delivery.finish(job, transcript)
        assertPendingComposer()
        looper.idle()
        val resume = calls("session.resume")[1]
        assertEquals("stored-a", resume["params"]!!.jsonObject.str("session_id"))
        assertPendingComposer()
        reply(resume, resumed)
        val upload = awaitFileAttach()
        val fileParams = upload["params"]!!.jsonObject
        assertEquals("fixture.txt", fileParams.str("name"))
        assertEquals("runtime-a", fileParams.str("session_id"))
        assertEquals("default", fileParams.str("profile"))
        assertPendingComposer()
        assertTrue(finalCalls().isEmpty())
        reply(upload, """{"ref_text":"@file:fixture"}""")
        val submit = calls("prompt.submit").single()
        val wire = "$prefix$transcript$suffix\n@file:fixture"
        assertEquals(wire, submit["params"]!!.jsonObject.str("text"))
        delivery.finish(job, "duplicate")
        assertPendingComposer()
        reply(submit, """{"status":"streaming"}""")
        assertEquals(TextFieldValue(), chat.draftField)
        assertTrue(chat.attachments.isEmpty())
        assertEquals("stored-a", chat.storedId)
        assertEquals(wire, chat.messages.single { it.role == Role.User }.text)
        assertEquals(listOf(submit), finalCalls())
        assertTrue(calls("session.create").isEmpty())
    }

    private fun awaitFileAttach(): JsonObject {
        val deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(5)
        while (calls("file.attach").isEmpty() && System.nanoTime() < deadline) { Thread.sleep(10); looper.idle() }
        return calls("file.attach").single()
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

    @Test fun firstDictatedPromptKeepsReceivingTheAttachedRuntime() {
        connect();chat.openNew();val d=chat.dictationDelivery;val a=requireNotNull(d.start());d.seal(a,true);d.finish(a,"fixture");looper.idle()
        reply(calls("session.create").single(), """{"session_id":"runtime","stored_session_id":"saved"}""")
        reply(calls("prompt.submit").single(), """{"status":"streaming"}""")
        graph.client.javaClass.getDeclaredMethod("handle", String::class.java).apply { isAccessible=true }.invoke(graph.client,
            """{"method":"event","params":{"type":"message.delta","session_id":"runtime","payload":{"text":"reply"}}}""");looper.idle()
        assertEquals("reply",chat.messages.last().text)
    }

    @Test fun networkLossAfterCreateIntentDoesNotSubmitOnReconnect() {
        connect(); chat.openNew(); val d = chat.dictationDelivery
        val original = TextFieldValue("draft", TextRange(4, 1)); chat.draftField = original
        val a = requireNotNull(d.start()); d.seal(a, true); d.finish(a, "keep me"); looper.idle()
        val create = calls("session.create").single(); graph.client.connected.value = false
        reply(create, """{"session_id":"stale","stored_session_id":"other"}"""); connect(2); d.finish(a, "keep me"); looper.idle()
        assertEquals(original, chat.draftField); assertNull(chat.storedId); assertEquals(1, calls("session.create").size)
        assertEquals(0, calls("prompt.submit").size)
        assertEquals("dkeep met", d.recoveries.single().result.text)
        assertEquals(RecoveryReason.CheckChat, d.recoveries.single().reason)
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
        val upload = awaitFileAttach(); assertEquals("origin.txt", upload["params"]!!.jsonObject.str("name")); assertTrue(calls("image.attach_bytes").isEmpty())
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

    private fun oauthLogin(subject: String? = "alice") {
        MockWebServer().use { server ->
            server.start()
            val response = buildJsonObject {
                put("access_token", "fixture-access"); put("refresh_token", "fixture-refresh")
                put("provider", "work"); subject?.let { put("user_id", it) }
            }
            server.enqueue(MockResponse.Builder().body(response.toString()).build())
            val form = ConnectionForm(server.url("/").toString())
            val verified = runBlocking { ConnectionAttempt(form).oauth("fixture-code", "fixture-verifier") }
            assertEquals("/auth/native/token", server.takeRequest().url.encodedPath)
            store.commitConnection(null, verified, activate = true)
        }
    }

    @Test fun verifiedOAuthSubmitsOnceToTheOriginatingChat() {
        oauthLogin(); connect(); chat.open("chat-a", "A")
        val delivery = chat.dictationDelivery
        val job = requireNotNull(delivery.start()); assertTrue(delivery.seal(job, true))
        chat.openNew(); chat.draft = "B only"
        delivery.finish(job, "for A"); delivery.finish(job, "late"); looper.idle()
        val resume = calls("session.resume").single()
        assertEquals("chat-a", resume["params"]!!.jsonObject.str("session_id"))
        reply(resume, """{"session_id":"runtime-a","resumed":"chat-a","running":false}""")
        val submit = calls("prompt.submit").single()
        val params = submit["params"]!!.jsonObject
        assertEquals("runtime-a", params.str("session_id")); assertEquals("for A", params.str("text")); assertEquals("default", params.str("profile"))
        reply(submit, """{"status":"streaming"}"""); delivery.finish(job, "late again"); looper.idle()
        assertEquals(listOf(submit), finalCalls()); assertEquals("B only", chat.draft)
    }

    private fun finalCalls() = frames.filter { it.str("method") in setOf("prompt.submit", "session.steer", "session.redirect") }

    @Test fun providerOnlyAtStartCannotAcquireConsentFromALaterLogin() {
        // The real subject below equals the old fallback display name, on purpose.
        oauthLogin(subject = null); connect(); chat.openNew()
        val d = chat.dictationDelivery; val job = requireNotNull(d.start()); d.seal(job, true)
        val before = store.oauthTokens
        store.oauthTokens = JsonObject(Json.parseToJsonElement(before).jsonObject + ("user_id" to JsonPrimitive("work"))).toString()
        d.finish(job, "not authorized"); looper.idle()
        assertTrue(calls("session.create").isEmpty()); assertTrue(finalCalls().isEmpty())
        assertEquals("not authorized", DeviceChatMemory(app).recoveries().single().result.text)
        store.oauthTokens = before
        val fresh = ChatState(graph, app).dictationDelivery
        assertTrue("An ambiguous identity cannot claim a saved result", fresh.recoveries.isEmpty())
        assertFalse(fresh.openRecovery(job)); fresh.dismiss(job)
        assertEquals(job, DeviceChatMemory(app).recoveries().single().jobId)
        connect(2); assertTrue(finalCalls().isEmpty())
    }

    @Test fun providerOnlyThroughoutSendsNothingAndPreservesTheText() {
        oauthLogin(subject = null); connect(); chat.openNew(); val d = chat.dictationDelivery
        val job = requireNotNull(d.start()); assertTrue(d.seal(job, true)); d.finish(job, "local only"); looper.idle()
        assertTrue(calls("session.create").isEmpty()); assertTrue(finalCalls().isEmpty())
        assertEquals(TextFieldValue(), chat.draftField); assertEquals("local only", DeviceChatMemory(app).recoveries().single().result.text)
        assertTrue(d.recoveries.isEmpty()); assertFalse(d.openRecovery(job))
    }

    @Test fun oldPasswordAndOAuthRecoveryAccountsStillDecodeWithoutGrantingOAuthOwnership() {
        fun legacy(oauth: Boolean) = Json.decodeFromString<DictationAccount>(
            """{"dashboard":"device","url":"https://fixture.invalid","user":"work","oauth":$oauth}""")
        assertTrue(legacy(false).identified); assertFalse(legacy(true).identified)
    }

    private fun interruptOAuthDelivery(change: () -> Unit) {
        oauthLogin(); connect(); chat.openNew(); val d = chat.dictationDelivery
        val job = requireNotNull(d.start()); d.seal(job, true); d.finish(job, "only alice"); looper.idle()
        val create = calls("session.create").single(); val original = store.oauthTokens
        change()
        reply(create, """{"session_id":"runtime-b","stored_session_id":"chat-b"}""")
        assertTrue(finalCalls().isEmpty()); assertTrue(d.recoveries.isEmpty()); assertFalse(d.openRecovery(job))
        d.dismiss(job); store.oauthTokens = original
        val fresh = ChatState(graph, app).dictationDelivery
        assertEquals("only alice", fresh.recoveries.single().result.text)
        val persisted = app.getSharedPreferences("device-chat-v1", 0).getString("dictation-recovery:$job", null)!!
        assertFalse(listOf("access_token", "refresh_token", "fixture-access", "fixture-refresh", "password", "cookies").any { it in persisted })
        connect(2); d.finish(job, "duplicate"); looper.idle(); assertTrue(finalCalls().isEmpty())
    }
    private fun changeTokenField(key: String, value: String?) {
        val token = Json.parseToJsonElement(store.oauthTokens).jsonObject.toMutableMap()
        if (value == null) token.remove(key) else token[key] = JsonPrimitive(value)
        store.oauthTokens = JsonObject(token).toString()
    }
    @Test fun differentProviderBeforeSubmitCannotSendOrClaimRecovery() = interruptOAuthDelivery { changeTokenField("provider", "personal") }
    @Test fun differentSubjectBeforeSubmitCannotSendOrClaimRecovery() = interruptOAuthDelivery { changeTokenField("user_id", "bob") }
    @Test fun lostSubjectBeforeSubmitCannotSendOrClaimRecovery() = interruptOAuthDelivery { changeTokenField("user_id", null) }
    @Test fun signOutBeforeSubmitCannotSendOrClaimRecovery() = interruptOAuthDelivery { store.signOutActive() }

    @After fun close() { graph.client.stop(); graph.scope.cancel() }

    @Test fun explicitNewChatDoesNotReuseAnotherUnsentComposer() {
        connect(); chat.openNew(); chat.draftField = TextFieldValue("private A", TextRange(6, 2))
        chat.openNew()
        assertEquals(TextFieldValue(), chat.draftField)
        assertTrue(calls("session.create").isEmpty())
    }
}
