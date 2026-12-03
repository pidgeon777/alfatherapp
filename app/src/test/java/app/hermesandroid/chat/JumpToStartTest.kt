package app.hermesandroid.chat

import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class JumpToStartTest {
    @Test fun hiddenOnlyAtAbsoluteZero() {
        assertFalse(showJumpToStart(0, 0, false))
        assertTrue(showJumpToStart(0, 1, false))
        assertTrue(showJumpToStart(1, 0, false))
        assertTrue(showJumpToStart(0, 0, true)) // first loaded row is not the first message
    }

    @Test fun fetchesAllMissingPagesBeforePositioning() = runBlocking {
        var pages = 3
        val events = mutableListOf<Int>()
        jumpToHistoryStart({ true }, { pages > 0 }, { events += pages-- }, { events += 0 })
        assertEquals(listOf(3, 2, 1, 0), events)
    }

    @Test fun alreadyLoadedDoesNotFetch() = runBlocking {
        var landed = false
        jumpToHistoryStart({ true }, { false }, { fail("unexpected fetch") }, { landed = true })
        assertTrue(landed)
    }

    @Test fun leavingChatDuringFetchCannotScrollTheNextChat() = runBlocking {
        var current = true
        var calls = 0
        jumpToHistoryStart({ current }, { calls < 2 }, { calls++; current = false }, { fail("stale scroll") })
        assertEquals(1, calls)
    }
}
