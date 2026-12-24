package app.hermesandroid.sessions

import app.hermesandroid.R
import app.hermesandroid.chat.ChatOwner
import app.hermesandroid.chat.ComposerSlot
import app.hermesandroid.chat.DictationAddress
import app.hermesandroid.chat.DraftFile
import app.hermesandroid.chat.LocalComposer
import app.hermesandroid.net.HermesEvent
import java.time.ZoneId
import java.time.ZonedDateTime
import java.util.Locale
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.*
import org.junit.Test

class ConversationDrawerTest {
    @Test fun relativeUsesLocalCalendarAcrossShortDayAndAbsoluteFormatsUseLocalZone() {
        val zone = ZoneId.of("Europe/Rome")
        val clock = ReceiptClock(Locale.ITALIAN, zone)
        val now = ZonedDateTime.of(2026, 3, 30, 0, 0, 30, 0, zone)
        fun stamp(time: ZonedDateTime, mode: ReceiptFormat = ReceiptFormat.Relative) =
            clock.format(time.toEpochSecond().toDouble(), now.toInstant().toEpochMilli(), mode) { id, n -> "$id:$n" }
        assertEquals("${R.string.v3_now}:0", stamp(now))
        assertEquals("${R.string.v3_second}:1", stamp(now.minusSeconds(1)))
        assertEquals("${R.string.v3_yesterday}:1", stamp(now.minusSeconds(31)))
        assertEquals("${R.string.v3_before}:2", stamp(now.minusHours(24)))
        assertEquals("${R.string.v3_days}:4", stamp(now.minusDays(4)))
        assertEquals("2026-03-30 00:00", stamp(now, ReceiptFormat.Iso))
        assertEquals("30 mar 2026 00:00", stamp(now, ReceiptFormat.Absolute))
    }

    @Test fun indexRetiresWithItsOwnerAndNeverLendsDraftOrLateAckToAnotherProfile() {
        val index = ConversationIndex()
        val a = DictationAddress(ChatOwner("site", "p"), ComposerSlot.Stored("same"))
        val draft = LocalComposer("new", files = listOf(DraftFile("test", "file", "text/plain", 2)))
        index.composer(a, draft)
        index.voice(a, false, 1)
        index.voice(a, false, 1)
        index.voice(a, true, 0)
        index.compress(a, 1)
        val old = index.pending(a)
        val current = index.pending(a)
        old(Stage.Ack)
        assertEquals(LocalSignals("new", 1, true, 2, 1, Stage.Waiting), index.get("p", "same"))
        assertEquals(LocalSignals(), index.get("other", "same"))
        current(Stage.Lost)
        assertEquals(Stage.Lost, index.get("p", "same").send)
        index.terminal("p", "same")
        assertNull(index.get("p", "same").send)
        val late = index.pending(a)
        index.retire()
        late(Stage.Ack)
        index.composer(a, draft)
        assertEquals(LocalSignals(), index.get("p", "same"))
    }

    @Test fun streamRetiresOnRuntimeRebindAndOnlyASuccessfulMappedCompletionAdvancesReception() {
        val live = SessionListLive({ _, _, _ -> }, {})
        fun event(type: String, data: String = "{}") = live.event(HermesEvent(type, "runtime", Json.parseToJsonElement(data).jsonObject), "p")
        event("message.complete")
        event("session.info", """{"stored_session_id":"a","profile_name":"p"}""")
        event("message.start")
        assertTrue("start is not text", live.streaming.isEmpty())
        event("message.delta", """{"text":"first"}""")
        val revision = live.version
        repeat(10000) { event("message.delta", """{"text":"token"}""") }
        assertEquals(revision, live.version)
        assertEquals(mapOf("a" to true), live.streaming.toMap())
        assertTrue(live.receipts.isEmpty())
        event("session.info", """{"stored_session_id":"b","running":true}""")
        assertTrue("stale stream after runtime remap", live.streaming.isEmpty())
        event("message.complete", """{"status":"error"}""")
        assertTrue(live.receipts.isEmpty())
        event("message.start")
        event("message.complete", """{"completion_id":"receipt","profile_name":"other"}""")
        assertTrue(live.receipts.isEmpty())
        event("message.complete", """{"completion_id":"receipt"}""")
        assertEquals(setOf("b"), live.receipts.keys.toSet())
        val received = live.receipts.getValue("b")
        event("message.done")
        event("message.complete", """{"completion_id":"receipt"}""")
        assertEquals(received, live.receipts.getValue("b"), 0.0)
        live.disconnect()
        assertTrue(live.receipts.isEmpty())
    }
}
