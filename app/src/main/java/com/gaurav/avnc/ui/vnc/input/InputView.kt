/*
 * Copyright (c) 2026  Gaurav Ujjwal.
 *
 * SPDX-License-Identifier:  GPL-3.0-or-later
 *
 * See COPYING.txt for more details.
 */

package com.gaurav.avnc.ui.vnc.input

import android.annotation.SuppressLint
import android.content.Context
import android.os.Build
import android.os.SystemClock
import android.text.InputType
import android.text.TextUtils
import android.util.AttributeSet
import android.view.KeyCharacterMap
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.PointerIcon
import android.view.View
import android.view.inputmethod.BaseInputConnection
import android.view.inputmethod.EditorInfo
import com.gaurav.avnc.viewmodel.VncViewModel

/**
 * This is a simple, transparent view to handle input events.
 * It acts as an edit box to handle key events.
 */
class InputView(context: Context?, attrs: AttributeSet? = null) : View(context, attrs) {

    private var inputHandler: InputHandler? = null

    /**
     * Input connection used for intercepting key events and IME text.
     *
     * Soft keyboards (especially voice input and non-Latin IMEs) stream text via
     * setComposingText/commitText and delete via deleteSurroundingText instead of sending
     * plain key events. The remote session has no local editing buffer, so we maintain a
     * shadow copy of the text inserted through this connection and translate every IME
     * edit into the corresponding cursor moves, backspaces and key presses.
     */
    inner class InputConnection : BaseInputConnection(this@InputView, false) {

        /**
         * Text inserted through this connection since it was created, along with the
         * cursor/selection and the composing region. All indices are UTF-16 offsets,
         * matching the InputConnection API.
         */
        private val text = StringBuilder()
        private var selectionStart = 0
        private var selectionEnd = 0
        private var composingStart = -1
        private var composingEnd = -1

        /**
         * Region of the last committed text, used to recognize streaming corrections
         * from IMEs (notably voice input) that don't keep a composing region.
         */
        private var lastSubmitStart = -1
        private var lastSubmitEnd = -1
        private var lastSubmitText = ""
        private var lastSubmitTime = 0L
        private var lastSubmitFromComposing = false

        /************************************************************************************
         * IME text editing
         ***********************************************************************************/

        override fun setComposingText(text: CharSequence?, newCursorPosition: Int): Boolean {
            val newText = text?.toString().orEmpty()
            val range = composingRange() ?: selectionRange()
            resetLastSubmit()
            replaceRange(range.first, range.second, newText, newCursorPosition, composing = true)
            return true
        }

        override fun commitText(text: CharSequence?, newCursorPosition: Int): Boolean {
            val newText = text?.toString().orEmpty()
            val now = SystemClock.uptimeMillis()
            val composing = composingRange()
            val correction = if (composing == null) correctionRange(newText, now) else null
            val range = composing ?: correction ?: selectionRange()
            val fromComposing = composing != null ||
                    (correction != null && lastSubmitFromComposing)
            replaceRange(range.first, range.second, newText, newCursorPosition, composing = false)
            if (newText.isNotEmpty())
                rememberSubmit(range.first, range.first + newText.length, newText, now, fromComposing)
            else
                resetLastSubmit()
            return true
        }

        override fun finishComposingText(): Boolean {
            val range = composingRange()
            if (range != null && range.first < range.second) {
                rememberSubmit(range.first, range.second,
                    text.substring(range.first, range.second),
                    SystemClock.uptimeMillis(), fromComposing = true)
            }
            composingStart = -1
            composingEnd = -1
            return true
        }

        override fun setComposingRegion(start: Int, end: Int): Boolean {
            resetLastSubmit()
            val s = minOf(start, end).coerceIn(0, text.length)
            val e = maxOf(start, end).coerceIn(0, text.length)
            if (s == e) {
                composingStart = -1
                composingEnd = -1
            } else {
                composingStart = s
                composingEnd = e
            }
            return true
        }

        override fun deleteSurroundingText(beforeLength: Int, afterLength: Int): Boolean {
            deleteSurrounding(beforeLength, afterLength, byCodePoint = false)
            return true
        }

        override fun deleteSurroundingTextInCodePoints(beforeLength: Int, afterLength: Int): Boolean {
            deleteSurrounding(beforeLength, afterLength, byCodePoint = true)
            return true
        }

        override fun setSelection(start: Int, end: Int): Boolean {
            resetLastSubmit()
            val s = minOf(start, end).coerceIn(0, text.length)
            val e = maxOf(start, end).coerceIn(0, text.length)
            moveRemoteCursor(selectionEnd, e)
            selectionStart = s
            selectionEnd = e
            return true
        }

        override fun getTextBeforeCursor(length: Int, flags: Int): CharSequence? {
            if (length <= 0)
                return ""
            val end = selectionStart.coerceIn(0, text.length)
            val start = (end - length).coerceAtLeast(0)
            return text.substring(start, end)
        }

        override fun getTextAfterCursor(length: Int, flags: Int): CharSequence? {
            if (length <= 0)
                return ""
            val start = selectionEnd.coerceIn(0, text.length)
            val end = (start + length).coerceAtMost(text.length)
            return text.substring(start, end)
        }

        override fun getSelectedText(flags: Int): CharSequence? {
            val s = minOf(selectionStart, selectionEnd).coerceIn(0, text.length)
            val e = maxOf(selectionStart, selectionEnd).coerceIn(0, text.length)
            return if (s == e) null else text.substring(s, e)
        }

        override fun getCursorCapsMode(reqModes: Int): Int {
            val cursor = selectionEnd.coerceIn(0, text.length)
            return TextUtils.getCapsMode(text, cursor, reqModes)
        }

        override fun performEditorAction(actionCode: Int): Boolean {
            sendKeyCode(KeyEvent.KEYCODE_ENTER)
            return true
        }

        /************************************************************************************
         * Key events
         ***********************************************************************************/

        override fun sendKeyEvent(event: KeyEvent): Boolean {
            val handled = inputHandler?.onKeyEvent(event) == true
            if (handled)
                trackKeyEvent(event)
            return handled
        }

        /**
         * Keeps the shadow buffer in sync with key events that were already sent to the
         * remote session. Key presses are not re-emitted here.
         */
        private fun trackKeyEvent(event: KeyEvent) {
            resetLastSubmit()
            when (event.action) {
                KeyEvent.ACTION_DOWN -> when (event.keyCode) {
                    KeyEvent.KEYCODE_DEL -> deleteBeforeCursor(1)
                    KeyEvent.KEYCODE_FORWARD_DEL -> deleteAfterCursor(1)
                    KeyEvent.KEYCODE_DPAD_LEFT -> moveBufferCursor(-1)
                    KeyEvent.KEYCODE_DPAD_RIGHT -> moveBufferCursor(1)
                    KeyEvent.KEYCODE_MOVE_HOME -> moveBufferCursor(-selectionEnd)
                    KeyEvent.KEYCODE_MOVE_END -> moveBufferCursor(text.length - selectionEnd)
                    KeyEvent.KEYCODE_ENTER,
                    KeyEvent.KEYCODE_NUMPAD_ENTER -> replaceSelectionInBuffer("\n")
                    KeyEvent.KEYCODE_TAB -> replaceSelectionInBuffer("\t")
                    else -> {
                        if (!KeyEvent.isModifierKey(event.keyCode) &&
                            !event.isCtrlPressed && !event.isAltPressed && !event.isMetaPressed) {
                            val uChar = event.getUnicodeChar(event.metaState)
                            if (uChar > 0 && !Character.isISOControl(uChar))
                                replaceSelectionInBuffer(String(Character.toChars(uChar)))
                        }
                    }
                }

                KeyEvent.ACTION_MULTIPLE -> {
                    if (event.keyCode == KeyEvent.KEYCODE_UNKNOWN) {
                        val chars = event.characters
                        if (!chars.isNullOrEmpty())
                            replaceSelectionInBuffer(chars)
                    }
                }
            }
        }

        /************************************************************************************
         * Shadow buffer helpers
         ***********************************************************************************/

        private fun selectionRange(): Pair<Int, Int> {
            val s = minOf(selectionStart, selectionEnd).coerceIn(0, text.length)
            val e = maxOf(selectionStart, selectionEnd).coerceIn(s, text.length)
            return s to e
        }

        private fun composingRange(): Pair<Int, Int>? {
            if (composingStart < 0 || composingEnd < 0)
                return null
            val s = composingStart.coerceIn(0, text.length)
            val e = composingEnd.coerceIn(s, text.length)
            return s to e
        }

        /**
         * Returns the previous commit's region if [newText] looks like a streaming
         * correction of it (prefix relationship within a short time window).
         */
        private fun correctionRange(newText: String, now: Long): Pair<Int, Int>? {
            if (newText.isEmpty() || lastSubmitText.isEmpty())
                return null
            if (lastSubmitStart < 0 || lastSubmitStart > lastSubmitEnd || lastSubmitEnd > text.length)
                return null
            if (now - lastSubmitTime > 1500L)
                return null
            if (!newText.startsWith(lastSubmitText) && !lastSubmitText.startsWith(newText))
                return null
            if (newText == lastSubmitText && lastSubmitText.length <= 1 && !lastSubmitFromComposing)
                return null
            return lastSubmitStart to lastSubmitEnd
        }

        private fun rememberSubmit(start: Int, end: Int, content: String,
                                   time: Long, fromComposing: Boolean) {
            lastSubmitStart = start
            lastSubmitEnd = end
            lastSubmitText = content
            lastSubmitTime = time
            lastSubmitFromComposing = fromComposing
        }

        private fun resetLastSubmit() {
            lastSubmitStart = -1
            lastSubmitEnd = -1
            lastSubmitText = ""
            lastSubmitTime = 0L
            lastSubmitFromComposing = false
        }

        /**
         * Replaces [replaceStart, replaceEnd) with [newText], sends the minimal set of
         * edits to the remote session and updates the shadow buffer.
         */
        private fun replaceRange(replaceStart: Int, replaceEnd: Int, newText: String,
                                 newCursorPosition: Int, composing: Boolean) {
            val start = replaceStart.coerceIn(0, text.length)
            val end = replaceEnd.coerceIn(start, text.length)
            val oldRange = text.substring(start, end)

            // Skip the identical leading/trailing parts to avoid needless backspaces
            var prefix = 0
            val maxPrefix = minOf(oldRange.length, newText.length)
            while (prefix < maxPrefix && oldRange[prefix] == newText[prefix])
                prefix++

            var suffix = 0
            val maxSuffix = minOf(oldRange.length - prefix, newText.length - prefix)
            while (suffix < maxSuffix &&
                oldRange[oldRange.length - 1 - suffix] == newText[newText.length - 1 - suffix])
                suffix++

            val deleteStart = start + prefix
            val deleteEnd = end - suffix
            val inserted = newText.substring(prefix, newText.length - suffix)

            val oldCursor = selectionEnd
            val newCursor = start + cursorPositionIn(newText.length, newCursorPosition)

            moveRemoteCursor(oldCursor, deleteEnd)
            repeat(deleteEnd - deleteStart) { sendBackspace() }
            if (inserted.isNotEmpty())
                sendText(inserted)
            moveRemoteCursor(deleteStart + inserted.length, newCursor)

            text.replace(start, end, newText)
            selectionStart = newCursor
            selectionEnd = newCursor
            if (composing) {
                composingStart = start
                composingEnd = start + newText.length
            } else {
                composingStart = -1
                composingEnd = -1
            }
        }

        private fun deleteSurrounding(beforeLength: Int, afterLength: Int, byCodePoint: Boolean) {
            val before = beforeLength.coerceAtLeast(0)
            val after = afterLength.coerceAtLeast(0)
            if (before == 0 && after == 0)
                return
            resetLastSubmit()

            // The remote cursor may be positioned in text that predates this connection,
            // so always send the requested number of deletions to the remote.
            repeat(before) { sendBackspace() }
            repeat(after) { sendKeyCode(KeyEvent.KEYCODE_FORWARD_DEL) }

            val cursor = selectionEnd.coerceIn(0, text.length)
            val deleteStart: Int
            val deleteEnd: Int
            if (byCodePoint) {
                val cpBefore = text.codePointCount(0, cursor)
                val cpAfter = text.codePointCount(cursor, text.length)
                deleteStart = text.offsetByCodePoints(cursor, -minOf(before, cpBefore))
                deleteEnd = text.offsetByCodePoints(cursor, minOf(after, cpAfter))
            } else {
                deleteStart = (cursor - before).coerceAtLeast(0)
                deleteEnd = (cursor + after).coerceAtMost(text.length)
            }

            if (deleteEnd > deleteStart) {
                text.delete(deleteStart, deleteEnd)
                adjustComposingForDelete(deleteStart, deleteEnd)
            }
            selectionStart = deleteStart
            selectionEnd = deleteStart
        }

        private fun adjustComposingForDelete(deleteStart: Int, deleteEnd: Int) {
            if (composingStart < 0 || composingEnd < 0)
                return

            val deleted = deleteEnd - deleteStart
            val newStart = when {
                composingStart >= deleteEnd -> composingStart - deleted
                composingStart >= deleteStart -> deleteStart
                else -> composingStart
            }
            val newEnd = when {
                composingEnd <= deleteStart -> composingEnd
                composingEnd <= deleteEnd -> deleteStart
                else -> composingEnd - deleted
            }

            if (newEnd <= newStart) {
                composingStart = -1
                composingEnd = -1
            } else {
                composingStart = newStart.coerceIn(0, text.length)
                composingEnd = newEnd.coerceIn(composingStart, text.length)
            }
        }

        private fun deleteBeforeCursor(count: Int) {
            val cursor = selectionEnd.coerceIn(0, text.length)
            val start = (cursor - count).coerceAtLeast(0)
            if (cursor > start) {
                text.delete(start, cursor)
                adjustComposingForDelete(start, cursor)
                selectionStart = start
                selectionEnd = start
            }
        }

        private fun deleteAfterCursor(count: Int) {
            val cursor = selectionEnd.coerceIn(0, text.length)
            val end = (cursor + count).coerceAtMost(text.length)
            if (end > cursor) {
                text.delete(cursor, end)
                adjustComposingForDelete(cursor, end)
                selectionStart = cursor
                selectionEnd = cursor
            }
        }

        private fun moveBufferCursor(delta: Int) {
            val newCursor = (selectionEnd + delta).coerceIn(0, text.length)
            selectionStart = newCursor
            selectionEnd = newCursor
            composingStart = -1
            composingEnd = -1
        }

        private fun replaceSelectionInBuffer(replacement: String) {
            val (start, end) = selectionRange()
            text.replace(start, end, replacement)
            val newCursor = start + replacement.length
            selectionStart = newCursor
            selectionEnd = newCursor
            composingStart = -1
            composingEnd = -1
        }

        private fun cursorPositionIn(length: Int, newCursorPosition: Int): Int {
            val pos = if (newCursorPosition > 0)
                length - (newCursorPosition - 1)
            else
                length + newCursorPosition
            return pos.coerceIn(0, length)
        }

        /************************************************************************************
         * Remote emission
         ***********************************************************************************/

        private fun moveRemoteCursor(from: Int, to: Int) {
            if (to > from)
                repeat(to - from) { sendKeyCode(KeyEvent.KEYCODE_DPAD_RIGHT) }
            else if (to < from)
                repeat(from - to) { sendKeyCode(KeyEvent.KEYCODE_DPAD_LEFT) }
        }

        private fun sendBackspace() = sendKeyCode(KeyEvent.KEYCODE_DEL)

        private fun sendKeyCode(keyCode: Int) {
            val handler = inputHandler ?: return
            handler.onKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, keyCode))
            handler.onKeyEvent(KeyEvent(KeyEvent.ACTION_UP, keyCode))
        }

        /**
         * Sends [text] as a series of key events. Newlines and tabs are emitted as their
         * dedicated key codes because those have well-defined behavior on remote apps.
         */
        private fun sendText(text: String) {
            val handler = inputHandler ?: return
            if (text.isEmpty())
                return

            var runStart = 0
            var i = 0
            while (i < text.length) {
                val c = text[i]
                if (c == '\n' || c == '\r' || c == '\t') {
                    if (i > runStart)
                        sendTextRun(handler, text.substring(runStart, i))
                    when (c) {
                        '\t' -> sendKeyCode(KeyEvent.KEYCODE_TAB)
                        '\r' -> if (i + 1 >= text.length || text[i + 1] != '\n')
                            sendKeyCode(KeyEvent.KEYCODE_ENTER)
                        '\n' -> sendKeyCode(KeyEvent.KEYCODE_ENTER)
                    }
                    if (c == '\r' && i + 1 < text.length && text[i + 1] == '\n')
                        i++
                    i++
                    runStart = i
                } else {
                    i++
                }
            }
            if (runStart < text.length)
                sendTextRun(handler, text.substring(runStart))
        }

        private fun sendTextRun(handler: InputHandler, text: String) {
            if (text.isEmpty())
                return
            handler.onKeyEvent(KeyEvent(SystemClock.uptimeMillis(), text, KeyCharacterMap.VIRTUAL_KEYBOARD, 0))
        }
    }

    init {
        isFocusable = true
        isFocusableInTouchMode = true
        setWillNotDraw(true)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            defaultFocusHighlightEnabled = false
        }
    }

    /**
     * Should be called from [com.gaurav.avnc.ui.vnc.VncActivity.onCreate].
     */
    fun initialize(viewModel: VncViewModel, inputHandler: InputHandler) {
        this.inputHandler = inputHandler

        // Hide local cursor if requested and supported
        if (Build.VERSION.SDK_INT >= 24 && viewModel.pref.input.hideLocalCursor)
            pointerIcon = PointerIcon.getSystemIcon(context, PointerIcon.TYPE_NULL)
    }

    override fun onCreateInputConnection(outAttrs: EditorInfo): InputConnection {
        // Advertise a real text field so IMEs use composing/commit text APIs consistently
        // instead of mixing them with raw key events (which duplicates characters).
        outAttrs.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
        outAttrs.imeOptions = outAttrs.imeOptions or
                EditorInfo.IME_FLAG_NO_EXTRACT_UI or
                EditorInfo.IME_FLAG_NO_FULLSCREEN
        return InputConnection()
    }

    override fun onCheckIsTextEditor(): Boolean {
        return true
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        return inputHandler?.onTouchEvent(event) == true
    }

    override fun onGenericMotionEvent(event: MotionEvent): Boolean {
        return inputHandler?.onGenericMotionEvent(event) == true
    }

    override fun onHoverEvent(event: MotionEvent): Boolean {
        return inputHandler?.onHoverEvent(event) == true
    }

    override fun onCapturedPointerEvent(event: MotionEvent): Boolean {
        return inputHandler?.onCapturedPointerEvent(event) == true
    }
}
