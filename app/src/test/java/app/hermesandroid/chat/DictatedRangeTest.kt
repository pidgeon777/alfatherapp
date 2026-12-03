package app.hermesandroid.chat

import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import org.junit.Assert.*
import org.junit.Test

class DictatedRangeTest {
    @Test fun insertsAtCaretIncludingInsideAWord() {
        val v = TextFieldValue("ab🙂cd", TextRange(4))
        val r = DictatedRange(v).applyTo(v, "XY")!!
        assertEquals("ab🙂XYcd", r.text)
        assertEquals(TextRange(6), r.selection)
    }
    @Test fun replacesReverseSelectionAndRevisesPartialWithoutDuplication() {
        val v = TextFieldValue("uno XX tre", TextRange(6, 4))
        val anchor = DictatedRange(v)
        val partial = anchor.applyTo(v, "d")!!
        assertEquals("uno d tre", partial.text)
        val final = anchor.applyTo(partial, "due")!!
        assertEquals("uno due tre", final.text)
        assertEquals(TextRange(7), final.selection)
    }
    @Test fun emptyTranscriptDoesNotDeleteSelectionAndTypingIsNeverOverwritten() {
        val v = TextFieldValue("prima dopo", TextRange(0, 5))
        val anchor = DictatedRange(v)
        assertNull(anchor.applyTo(v, "   "))
        assertNull(anchor.applyTo(TextFieldValue("prima nuova dopo"), "risultato"))
    }
    @Test fun worksAtBothEndsAndWithEntireDraftSelected() {
        for ((range, expected) in listOf(TextRange(0) to "Xabc", TextRange(3) to "abcX", TextRange(0, 3) to "X")) {
            val v = TextFieldValue("abc", range)
            assertEquals(expected, DictatedRange(v).applyTo(v, "X")!!.text)
        }
    }
}
