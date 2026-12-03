package app.hermesandroid.chat

import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import app.hermesandroid.AppGraph
import app.hermesandroid.HermesApp
import kotlinx.coroutines.cancel
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = HermesApp::class)
@ConscryptMode(ConscryptMode.Mode.OFF)
class DeviceChatTest {
    private val app get() = RuntimeEnvironment.getApplication() as HermesApp
    private val graph by lazy { AppGraph(app).also { it.store.activeId = "A" } }
    private val chat get() = graph.chat
    @After fun stop() { graph.client.stop(); graph.scope.cancel() }

    private val looper get() = org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper())
    // Substitute only the socket boundary. All RPC frames, waiting continuations and ChatState transitions are real.
    private val frames = mutableListOf<kotlinx.serialization.json.JsonObject>()
    private fun connectFixture() {
        val socket = object : okhttp3.WebSocket {
            override fun request() = okhttp3.Request.Builder().url("http://localhost/").build()
            override fun queueSize() = 0L
            override fun send(text: String): Boolean { frames += kotlinx.serialization.json.Json.parseToJsonElement(text) as kotlinx.serialization.json.JsonObject; return true }
            override fun send(bytes: okio.ByteString) = false
            override fun close(code: Int, reason: String?) = true
            override fun cancel() {}
        }
        graph.client.javaClass.getDeclaredField("ws").apply { isAccessible = true }.set(graph.client, socket)
        graph.client.connected.value = true
    }
    private fun calls(method: String) = frames.filter { it["method"].toString() == "\"$method\"" }
    private fun reply(method: String, payload: String, error: Boolean = false) {
        val id = calls(method).last()["id"]
        val key = if (error) "error" else "result"
        graph.client.javaClass.getDeclaredMethod("handle", String::class.java).apply { isAccessible = true }
            .invoke(graph.client, """{"id":$id,"$key":$payload}""")
        looper.idle()
    }

    @Test fun createOnlyOnFirstValidSendAndRecoverFromRejectedSubmit() {
        connectFixture()
        chat.openNew()
        chat.draft = "   "
        chat.send()
        looper.idle()
        assertEquals(0, calls("session.create").size)
        chat.draft = "hello"
        chat.send(); chat.send(); looper.idle()
        assertEquals(1, calls("session.create").size)
        reply("session.create", """{"session_id":"runtime","stored_session_id":"saved"}""")
        assertEquals(1, calls("prompt.submit").size)
        reply("prompt.submit", """{"code":400,"message":"refused"}""", error = true)
        assertEquals("hello", chat.draft)
        assertEquals("saved", chat.storedId)
        chat.send(); looper.idle()
        assertEquals(1, calls("session.create").size)
        assertEquals(2, calls("prompt.submit").size)
    }

    @Test fun delayedCreateNeverSubmitsNewerTyping() {
        connectFixture(); chat.openNew(); chat.draft = "original"; chat.send(); looper.idle()
        chat.draft = "next message"
        reply("session.create", """{"session_id":"runtime","stored_session_id":"saved"}""")
        val params = calls("prompt.submit").single()["params"] as kotlinx.serialization.json.JsonObject
        assertEquals("\"original\"", params["text"].toString())
        assertEquals("next message", chat.draft)
    }

    @Test fun lateCreateAfterLeaveDoesNotDeliverToOtherDevice() {
        connectFixture(); chat.prepareLocalDraft(); chat.draft = "only A"; chat.send(); looper.idle()
        chat.leaveDevice(); graph.store.activeId = "B"; chat.close(); chat.restoreDeviceChat()
        reply("session.create", """{"session_id":"old","stored_session_id":"A-only"}""")
        assertEquals(0, calls("prompt.submit").size); assertNull(chat.storedId); assertEquals("", chat.draft)
        chat.leaveDevice(); graph.store.activeId = "A"; chat.restoreDeviceChat(); looper.idle()
        assertEquals("only A", chat.draft); assertEquals(1, calls("session.create").size)
    }

    @Test fun restoreLastFromFreshStateKeepsActualChatProfile() {
        chat.open("same", "helper chat", "helper"); chat.draft = "only helper"; chat.leaveDevice()
        val fresh = ChatState(graph, app)
        fresh.restoreDeviceChat()
        assertEquals("same", fresh.storedId); assertEquals("helper", fresh.chatProfile); assertEquals("only helper", fresh.draft)
        fresh.leaveDevice(); fresh.open("same", "ordinary"); assertEquals("", fresh.draft)
        fresh.leaveDevice()
    }

    @Test fun sameStoredIdDoesNotShareDraftAcrossDashboards() {
        chat.open("same", "A chat")
        val input = TextFieldValue("private text", TextRange(6, 2))
        val attachment = Attachment(android.net.Uri.parse("content://files/a"), "a", "text/plain", 5)
        chat.draftField = input
        chat.attachments += attachment
        chat.close()
        graph.store.activeId = "B"
        chat.open("same", "B chat")
        assertEquals("", chat.draft)
        chat.close()
        graph.store.activeId = "A"
        chat.open("same", "A chat")
        assertEquals(input, chat.draftField)
        assertEquals(listOf(attachment), chat.attachments.toList())
    }

    @Test fun offlineSendKeepsEditableDraftAndSelection() {
        chat.openNew()
        val input = TextFieldValue("  hello  ", TextRange(6, 2))
        chat.draftField = input
        chat.send()
        assertEquals(input, chat.draftField)
        assertNull(chat.storedId)
        assertNull(chat.runtimeId)
    }
}
