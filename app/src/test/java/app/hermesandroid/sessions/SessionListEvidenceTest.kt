package app.hermesandroid.sessions

import app.hermesandroid.net.HermesEvent
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.*
import org.junit.Test

class SessionListEvidenceTest {
    private val finished = mutableListOf<String>()
    private val live = SessionListLive({ id, _, _ -> finished += id }, {})
    private fun snapshot(rows: String) = live.active(Json.parseToJsonElement("""{"sessions":$rows}"""), live.version)
    private fun event(kind: String, data: String = "{}") = live.event(HermesEvent(kind, "r", Json.parseToJsonElement(data).jsonObject), "default")

    @Test fun failedOrMalformedSnapshotIsUnknownAndCannotFinishAnotherTurn() {
        snapshot("""[{"id":"r","session_key":"a","status":"working"}]""")
        snapshot("""[{"id":"r","status":"idle"}]""")
        assertNull(live.phases["a"])
        event("message.complete")
        assertTrue(finished.isEmpty())
    }

    @Test fun retainedBindingEndsOnReclaimRebindForeignAttachmentOrDisconnect() {
        for (cause in listOf("reclaim", "rebind", "foreign", "disconnect")) {
            snapshot("""[{"id":"r","session_key":"a","status":"working"}]""")
            event("message.start", """{"submission_id":"$cause"}""")
            live.active(null, live.version)
            assertEquals(cause, live.turn("a")?.submission)
            when (cause) {
                "reclaim" -> event("session.reclaimed")
                "rebind" -> snapshot("""[{"id":"r","session_key":"b","status":"working"}]""")
                "foreign" -> live.active(null, live.version, foreignRuntime = "r")
                "disconnect" -> live.disconnect()
            }
            assertNull(live.turn("a")); assertNotEquals("a", live.stored("r"))
            event("message.complete", """{"submission_id":"$cause"}""")
            assertTrue(finished.isEmpty())
            live.disconnect()
        }
    }

    @Test fun explicitForeignProfileRevokesRetainedRuntime() {
        snapshot("""[{"id":"r","session_key":"a","status":"working"}]""")
        event("message.start", """{"turn_id":"B"}""")
        live.active(null, live.version)
        assertEquals("B", live.turn("a")?.id)
        snapshot("""[{"id":"r","session_key":"a","profile_name":"helper","status":"working"}]""")
        assertNull(live.stored("r")); assertNull(live.turn("a"))
        event("message.complete", """{"turn_id":"B"}""")
        assertTrue(finished.isEmpty())
    }

    @Test fun runtimeReboundCannotLeaveAnOldRowWorking() {
        snapshot("""[{"id":"r","session_key":"old","status":"working"}]""")
        event("session.info", """{"session_id":"r","stored_session_id":"new","running":true}""")
        assertNull(live.phases["old"]); assertEquals("working", live.phases["new"])
        assertTrue(finished.isEmpty())
    }

    @Test fun newerPushWinsAndHistoricalChildrenAndBackgroundAreNeverCounted() {
        snapshot("""[{"id":"r","session_key":"a","status":"idle"}]""")
        val at = live.version
        event("message.start"); live.active(Json.parseToJsonElement("""{"sessions":[]}"""), at)
        assertEquals("working", live.phases["a"])
        live.roster(Json.parseToJsonElement("""{"sessions":[{"session_id":"a","subagents":2,"background":8},{"session_id":"b","background":1}]}"""))
        assertEquals(mapOf("a" to 2), live.delegates.toMap())
        live.disconnect(); assertTrue(live.delegates.isEmpty()); assertTrue(live.phases.isEmpty()); assertTrue(finished.isEmpty())
    }
}
