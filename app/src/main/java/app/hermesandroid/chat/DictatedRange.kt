package app.hermesandroid.chat

import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.TextRange

/** Each partial revises the same range captured when the microphone was tapped. */
internal class DictatedRange(private val initial: TextFieldValue) {
    private var expectedText = initial.text
    fun applyTo(current: TextFieldValue, said: String): TextFieldValue? {
        if (said.isBlank() || current.text != expectedText) return null
        val result = said.trim()
        val start = initial.selection.min
        expectedText = initial.text.replaceRange(start, initial.selection.max, result)
        return TextFieldValue(expectedText, TextRange(start + result.length))
    }
}
