package app.hermesandroid.chat

import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.TextRange

/** Each partial revises the same range captured when the microphone was tapped. */
internal class DictatedRange(private val initial: TextFieldValue) {
    private var expectedText = initial.text
    fun applyTo(current: TextFieldValue, said: String): TextFieldValue? {
        if (said.isBlank() || current.text != expectedText) return null
        val result = said.trim()
        fun insidePair(i: Int) = i > 0 && i < initial.text.length &&
            initial.text[i - 1].isHighSurrogate() && initial.text[i].isLowSurrogate()
        val lo = initial.selection.min
        val hi = initial.selection.max
        // IMEs usually give code point boundaries, but stale/restored UTF-16 offsets may bisect an emoji.
        val start = if (!insidePair(lo)) lo else if (lo == hi) lo + 1 else lo - 1
        val end = if (insidePair(hi)) hi + 1 else hi
        expectedText = initial.text.replaceRange(start, end, result)
        return TextFieldValue(expectedText, TextRange(start + result.length))
    }
}
