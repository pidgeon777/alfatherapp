package app.hermesandroid.chat

import org.junit.Assert.*
import org.junit.Test

class JumpToStartTest {
    // The destination is the local beginning even when more server pages exist.
    @Test fun onlyShowWhenLocalBeginningIsNotAlreadyVisible() {
        assertFalse(showJumpToStart(0, 0)); assertTrue(showJumpToStart(0, 1)); assertTrue(showJumpToStart(1, 0))
    }
}
