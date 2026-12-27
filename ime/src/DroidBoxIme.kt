package io.droidbox.ime

import android.inputmethodservice.InputMethodService
import android.text.InputType
import android.view.KeyEvent
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.ExtractedTextRequest
import android.view.inputmethod.InputConnection

class DroidBoxIme : InputMethodService() {
    companion object {
        internal var session: Session? = null
            private set
    }

    override fun onEvaluateFullscreenMode() = false
    override fun onEvaluateInputViewShown() = false

    override fun onStartInput(attribute: EditorInfo?, restarting: Boolean) {
        session = null
        super.onStartInput(attribute, restarting)
        val info = attribute ?: return
        val connection = currentInputConnection ?: return
        if (info.inputType == InputType.TYPE_NULL || info.packageName.isNullOrEmpty()) return
        session = Session(AndroidEditor(info, connection))
    }

    override fun onFinishInput() {
        session = null
        super.onFinishInput()
    }

    override fun onUnbindInput() {
        session = null
        super.onUnbindInput()
    }

    override fun onDestroy() {
        session = null
        super.onDestroy()
    }

    private inner class AndroidEditor(
        private val info: EditorInfo,
        private val ic: InputConnection
    ) : Editor {
        private val app = info.packageName
        private val field = info.fieldId
        private val type = info.inputType
        private val textClass = type and InputType.TYPE_MASK_CLASS == InputType.TYPE_CLASS_TEXT
        private val variation = type and InputType.TYPE_MASK_VARIATION
        private val password = if (textClass) {
            variation == InputType.TYPE_TEXT_VARIATION_PASSWORD ||
                variation == InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD ||
                variation == InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD
        } else {
            type and InputType.TYPE_MASK_CLASS == InputType.TYPE_CLASS_NUMBER &&
                variation == InputType.TYPE_NUMBER_VARIATION_PASSWORD
        }
        override val multiline = textClass && type and (InputType.TYPE_TEXT_FLAG_MULTI_LINE or
            InputType.TYPE_TEXT_FLAG_IME_MULTI_LINE) != 0
        private val actionCode = info.imeOptions and EditorInfo.IME_MASK_ACTION
        override val advertised = when {
            info.imeOptions and EditorInfo.IME_FLAG_NO_ENTER_ACTION != 0 || info.actionId != 0 -> null
            else -> when (actionCode) {
                EditorInfo.IME_ACTION_SEARCH -> "search"
                EditorInfo.IME_ACTION_DONE -> "done"
                EditorInfo.IME_ACTION_GO -> "go"
                EditorInfo.IME_ACTION_NEXT -> "next"
                EditorInfo.IME_ACTION_SEND -> "send"
                EditorInfo.IME_ACTION_NONE -> "enter"
                else -> null
            }
        }

        override fun current() = currentInputStarted && currentInputConnection === ic &&
            currentInputEditorInfo === info && info.packageName == app && info.fieldId == field &&
            info.inputType == type

        override fun read(): Field? {
            if (password) return null
            val request = ExtractedTextRequest().apply { hintMaxChars = MAX_FIELD + 1 }
            val snapshot = ic.getExtractedText(request, 0) ?: return null
            val text = snapshot.text ?: return null
            if (snapshot.startOffset != 0 || snapshot.partialStartOffset != -1 ||
                snapshot.partialEndOffset != -1 || text.length > MAX_FIELD) return null
            fun boundary(i: Int) = i in 0..text.length &&
                !(i > 0 && i < text.length && Character.isSurrogatePair(text[i - 1], text[i]))
            if (!boundary(snapshot.selectionStart) || !boundary(snapshot.selectionEnd)) return null
            return Field(text.toString(), snapshot.selectionStart, snapshot.selectionEnd)
        }

        override fun select(start: Int, end: Int) = ic.setSelection(start, end)
        override fun commit(text: String) = ic.commitText(text, 1)
        override fun delete(count: Int) = ic.deleteSurroundingTextInCodePoints(count, 0)
        override fun perform(action: String): Boolean {
            if (action != advertised || !current()) return false
            if (action != "enter") return ic.performEditorAction(actionCode)
            if (!ic.sendKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ENTER))) return false
            return current() && ic.sendKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_ENTER))
        }
    }
}
