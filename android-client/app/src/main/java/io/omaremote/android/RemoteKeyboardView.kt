package io.omaremote.android

import android.content.Context
import android.graphics.Rect
import android.text.Editable
import android.text.InputType
import android.text.Selection
import android.text.SpannableStringBuilder
import android.view.KeyEvent
import android.view.View
import android.view.inputmethod.BaseInputConnection
import android.view.inputmethod.CompletionInfo
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import android.view.inputmethod.InputMethodManager

/** An unsaved IME bridge. The remote desktop remains the visible editor. */
internal class RemoteKeyboardView(context: Context) : View(context) {
    var deliver: (RemoteKeyAction) -> Boolean = { false }
    var dismissed: () -> Unit = {}
    private var connection: RemoteConnection? = null
    private val inputManager get() = context.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
    init {
        isFocusable = true; isFocusableInTouchMode = true
        isSaveEnabled = false
        importantForAutofill = IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
    }
    fun showKeyboard() {
        if (!isEnabled) return
        requestFocus()
        inputManager.restartInput(this)
        post { if (isEnabled && hasFocus()) inputManager.showSoftInput(this, 0) }
    }
    /** Dock navigation shares the IME's ordered text/key path. A toolbar or
     * accessibility action can move focus while the keyboard remains visible.
     * Reclaim it only for this attached, enabled view in the focused window;
     * focus loss has already discarded the previous composition connection.
     */
    fun sendNavigationKey(key:String):Boolean {
        if(!isEnabled || !isAttachedToWindow || !hasWindowFocus() ||
            ShortcutCatalog.navigationKeys.none {it.key==key})return false
        if(!hasFocus() && !requestFocus())return false
        val current=connection
        if(current?.hasPending()==true && !current.finishComposingText())return false
        val accepted=deliver(RemoteKeyAction.Chord(key))
        if(accepted)current?.resetHistory()
        return accepted
    }
    fun hideKeyboard() {
        discardConnection()
        inputManager.hideSoftInputFromWindow(windowToken, 0)
        clearFocus()
    }
    private fun discardConnection() { connection?.closeConnection(); connection = null }
    override fun onFocusChanged(gainFocus: Boolean, direction: Int, previouslyFocusedRect: Rect?) {
        if (!gainFocus) discardConnection()
        super.onFocusChanged(gainFocus, direction, previouslyFocusedRect)
    }
    override fun onDetachedFromWindow() { discardConnection(); super.onDetachedFromWindow() }
    override fun onCheckIsTextEditor() = isEnabled
    override fun onCreateInputConnection(outAttrs: EditorInfo): InputConnection? {
        if (!isEnabled) return null
        discardConnection()
        outAttrs.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD or
            InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS or InputType.TYPE_TEXT_FLAG_MULTI_LINE
        outAttrs.imeOptions = EditorInfo.IME_ACTION_NONE or EditorInfo.IME_FLAG_NO_ENTER_ACTION or
            EditorInfo.IME_FLAG_NO_EXTRACT_UI or EditorInfo.IME_FLAG_NO_FULLSCREEN or EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
        outAttrs.initialSelStart = 0; outAttrs.initialSelEnd = 0
        return RemoteConnection().also { connection = it }
    }
    override fun onKeyPreIme(keyCode: Int, event: KeyEvent): Boolean {
        if (keyCode == KeyEvent.KEYCODE_BACK) {
            if (event.action == KeyEvent.ACTION_UP) { hideKeyboard(); dismissed() }
            return true
        }
        return super.onKeyPreIme(keyCode, event)
    }
    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean = key(event) || super.onKeyDown(keyCode, event)
    override fun onKeyUp(keyCode: Int, event: KeyEvent): Boolean = key(event) || super.onKeyUp(keyCode, event)
    private fun key(event: KeyEvent): Boolean {
        val action = remoteKeyAction(KeyEvent.keyCodeToString(event.keyCode).removePrefix("KEYCODE_"), event.unicodeChar,
            event.isCtrlPressed, event.isAltPressed, event.isShiftPressed, event.isMetaPressed,
            event.metaState and KeyEvent.META_ALT_RIGHT_ON != 0) ?: return false
        if (event.action == KeyEvent.ACTION_DOWN && connection?.hasPending() == true && connection?.finishComposingText() != true) return false
        return if (event.action == KeyEvent.ACTION_DOWN) isEnabled && deliver(action) else true
    }

    private inner class RemoteConnection : BaseInputConnection(this@RemoteKeyboardView, true) {
        private val buffer = SpannableStringBuilder().apply { Selection.setSelection(this, 0) }
        private val history = ImeHistory()
        private var closed = false
        private fun active() = !closed && isEnabled && hasFocus() && connection === this
        override fun getEditable(): Editable = buffer
        fun hasPending() = buffer.isNotEmpty()
        fun resetHistory() { history.reset() }
        private fun clear() { buffer.clear(); removeComposingSpans(buffer); Selection.setSelection(buffer, 0) }
        override fun commitText(text: CharSequence?, newCursorPosition: Int): Boolean {
            if (!active() || text == null || !validRemoteText(text.toString())) return false
            val value = text.toString()
            if (value.isNotEmpty() && !deliver(RemoteKeyAction.Text(value))) return false
            history.committed(value); clear()
            return true
        }
        override fun setComposingText(text: CharSequence?, newCursorPosition: Int): Boolean {
            if (!active() || text == null || !validRemoteText(text.toString())) return false
            return super.setComposingText(text, newCursorPosition)
        }
        override fun finishComposingText(): Boolean {
            if (!active()) return false
            return commitText(buffer.toString(), 1)
        }
        override fun commitCompletion(text: CompletionInfo?): Boolean = text?.text?.let { commitText(it, 1) } ?: false
        override fun deleteSurroundingText(beforeLength: Int, afterLength: Int): Boolean = delete(beforeLength, afterLength, false)
        override fun deleteSurroundingTextInCodePoints(beforeLength: Int, afterLength: Int): Boolean = delete(beforeLength, afterLength, true)
        private fun delete(before: Int, after: Int, codePoints: Boolean): Boolean {
            if (!active() || before !in 0..64 || after !in 0..64 || before + after > 64) return false
            if (buffer.isNotEmpty()) return if (codePoints) super.deleteSurroundingTextInCodePoints(before, after) else super.deleteSurroundingText(before, after)
            val keys = history.deletion(before, after, codePoints) ?: return false
            return keys.all { deliver(RemoteKeyAction.Chord(it)) }
        }
        override fun sendKeyEvent(event: KeyEvent): Boolean {
            if (!active()) return false
            history.reset()
            return if (event.action == KeyEvent.ACTION_MULTIPLE && event.characters != null) commitText(event.characters, 1) else key(event)
        }
        override fun performEditorAction(editorAction: Int): Boolean = active() && finishComposingText() && deliver(RemoteKeyAction.Chord("enter"))
        override fun closeConnection() {
            // Base close calls finishComposingText; invalidate first so it can
            // never flush unfinished input into a closing/replacement session.
            closed = true; clear(); history.reset()
            super.closeConnection()
        }
    }
}
