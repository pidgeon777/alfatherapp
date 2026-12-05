package app.hermesandroid.sessions

import app.hermesandroid.chat.*
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class) @Config(sdk = [29])
class DrawerSearchOccurrenceTest {
    private val session = SearchThread("device", "profile", "id")
    private val message = ChatMsg(1L, Role.Assistant, "😀 **café** / café", rowId = 8L)
    @Test fun secondRenderedMatchIsNotTheFirstOrTheMarkdownOffset() = runBlocking {
        val hits = loadedMatches(session, 3, listOf(message), "café")
        assertEquals(listOf(3,10), hits.map { it.start })
        val selected = hits.last()
        assertEquals("café", selected.text.substring(selected.start, selected.end))
        assertEquals(0, selected.locate(session, 3, listOf(message)))
        assertNull(selected.locate(session.copy(dashboard="other"), 3, listOf(message)))
        assertNull(selected.locate(session.copy(id="other"), 3, listOf(message)))
        assertNull(selected.locate(session.copy(profile="other"), 3, listOf(message)))
        assertNull(selected.locate(session, 4, listOf(message)))
        assertNull(selected.locate(session, 3, listOf(message.copy(text="café"))))
        assertNull(selected.locate(session, 3, emptyList()))
        assertNull(selected.locate(session, 3, listOf(message,message.copy(key=9))))
    }
    @Test fun hiddenAndUnaddressablePartsAreNotOccurrences() = runBlocking {
        val msgs = listOf(message.copy(text="[safe](https://needle.example)"), message.copy(role=Role.Tool,rowId=2,text="needle"), message.copy(role=Role.User,rowId=null,text="needle"))
        assertTrue(loadedMatches(session, 1, msgs,"needle").isEmpty())
    }
    @Test fun capsAThousandLoadedRowsAndRejectsDuplicateDatabaseIdentities() = runBlocking {
        val rows=(1L..1000L).map { ChatMsg(it,Role.User,"found found",rowId=it) }
        assertEquals(80,loadedMatches(session,1,rows,"found").size)
        val duplicate=rows.first().copy(key=2500)
        assertTrue(loadedMatches(session,1,listOf(rows.first(),duplicate),"found").isEmpty())
        assertTrue(loadedMatches(session,1,rows,"x").isEmpty())
    }
}
