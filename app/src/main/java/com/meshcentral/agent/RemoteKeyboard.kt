package com.meshcentral.agent

import android.accessibilityservice.InputMethod
import android.graphics.Point
import android.graphics.Rect
import android.graphics.RectF
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.view.KeyEvent
import android.view.View
import android.view.accessibility.AccessibilityNodeInfo
import androidx.annotation.RequiresApi
import kotlin.math.abs

// Turns the operator's keyboard into typing, shortcuts and moving around. Android 13 and later can
// type straight into a field. On older versions we rewrite the text in the field instead.
internal class RemoteKeyboard(private val service: RemoteTouchService) {
    private var shift = false
    private var ctrl = false
    private var alt = false

    // Android sorts a selection, so remember which end Shift and the arrows should move.
    private var selectionField: String? = null
    private var selectionAnchor = 0
    private var selectionFocus = 0

    // A field can take a moment to show new text. Reading it too soon would lose the last letter.
    private var writtenField: String? = null
    private var writtenText = ""
    private var writtenCursor = 0
    private var writtenAt = 0L

    // Android hides passwords, so remember what was typed since the field was selected.
    private var passwordField: String? = null
    private val password = StringBuilder()

    fun reset() {
        shift = false
        ctrl = false
        alt = false
        selectionField = null
        writtenField = null
        writtenText = ""
        passwordField = null
        password.setLength(0)
        endDragSelection()
    }

    fun pointerPressed() { selectionField = null }

    // MARK: - Keys
    // Returns false if this isn't a key we handle.
    fun handleKey(key: Int, down: Boolean): Boolean {
        when (key) {
            16, 160, 161 -> {
                if (!down || !shift) selectionField = null
                shift = down
                return true
            }
            17, 162, 163 -> { ctrl = down; return true }
            18, 164, 165 -> { alt = down; return true }
        }
        if (!down) return false
        // The next key can arrive before Android has noticed the new selection.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) service.clearCache()
        if (key !in 37..40 || ctrl) selectionField = null
        if (ctrl) {
            handleShortcut(key)
            return true
        }
        when (key) {
            8 -> pressLockScreenKey("delete_button") || sendKey(KeyEvent.KEYCODE_DEL) || deleteText(forward = false)
            46 -> sendKey(KeyEvent.KEYCODE_FORWARD_DEL) || deleteText(forward = true)
            13 -> pressEnter()
            9 -> (focusedField() != null && sendKey(KeyEvent.KEYCODE_TAB)) ||
                navigation()?.moveFocus(if (shift) View.FOCUS_BACKWARD else View.FOCUS_FORWARD) == true
            32 -> typeText(" ")
            37 -> pressArrow(KeyEvent.KEYCODE_DPAD_LEFT, View.FOCUS_LEFT, -1, byLine = false)
            39 -> pressArrow(KeyEvent.KEYCODE_DPAD_RIGHT, View.FOCUS_RIGHT, 1, byLine = false)
            38 -> pressArrow(KeyEvent.KEYCODE_DPAD_UP, View.FOCUS_UP, -1, byLine = true)
            40 -> pressArrow(KeyEvent.KEYCODE_DPAD_DOWN, View.FOCUS_DOWN, 1, byLine = true)
            else -> return false
        }
        return true
    }

    private fun pressEnter() {
        if (usesLockScreenKeys()) {
            pressLockScreenKey("key_enter")
            return
        }
        val field = service.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)?.takeIf { it.isEditable }
        if (field != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && (!field.isPassword || service.isLocked) &&
            field.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)) return
        if (sendKey(KeyEvent.KEYCODE_ENTER)) return
        if (field != null) insertText("\n") else navigation()?.clickFocused()
    }

    // MARK: - Shortcuts
    private fun handleShortcut(key: Int) {
        val menuAction = when (key) {
            65 -> android.R.id.selectAll
            67 -> android.R.id.copy
            86 -> android.R.id.paste
            88 -> android.R.id.cut
            else -> null
        }
        if (menuAction != null) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                connection()?.let {
                    it.performContextMenuAction(menuAction)
                    return
                }
            }
            val field = navigation()?.editable() ?: return
            when (key) {
                65 -> select(field, 0, textOf(field).length)
                67 -> field.performAction(AccessibilityNodeInfo.ACTION_COPY)
                86 -> field.performAction(AccessibilityNodeInfo.ACTION_PASTE)
                88 -> field.performAction(AccessibilityNodeInfo.ACTION_CUT)
            }
            return
        }
        sendKey(when (key) {
            in 65..90 -> KeyEvent.KEYCODE_A + (key - 65)
            37 -> KeyEvent.KEYCODE_DPAD_LEFT
            38 -> KeyEvent.KEYCODE_DPAD_UP
            39 -> KeyEvent.KEYCODE_DPAD_RIGHT
            40 -> KeyEvent.KEYCODE_DPAD_DOWN
            8 -> KeyEvent.KEYCODE_DEL
            46 -> KeyEvent.KEYCODE_FORWARD_DEL
            else -> return
        })
    }

    private fun pressArrow(keyCode: Int, direction: Int, step: Int, byLine: Boolean): Boolean {
        val field = focusedField() ?: return navigation()?.moveFocus(direction) == true
        if (!shift && sendKey(keyCode)) return true
        return moveCursor(field, step, byLine)
    }

    // MARK: - Direct Typing on Android 13 and Later
    private fun connection(): InputMethod.AccessibilityInputConnection? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return null
        // This can still point to an old field when the PIN pad appears.
        if (usesLockScreenKeys()) return null
        return service.inputMethod?.currentInputConnection
    }

    private fun sendKey(keyCode: Int): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return false
        val connection = connection() ?: return false
        var modifiers = 0
        if (shift) modifiers = modifiers or KeyEvent.META_SHIFT_ON or KeyEvent.META_SHIFT_LEFT_ON
        if (ctrl) modifiers = modifiers or KeyEvent.META_CTRL_ON or KeyEvent.META_CTRL_LEFT_ON
        if (alt) modifiers = modifiers or KeyEvent.META_ALT_ON or KeyEvent.META_ALT_LEFT_ON
        val now = SystemClock.uptimeMillis()
        connection.sendKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_DOWN, keyCode, 0, modifiers))
        connection.sendKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_UP, keyCode, 0, modifiers))
        return true
    }

    // MARK: - Typing
    fun typeText(text: String): Boolean {
        selectionField = null
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) service.clearCache()
        // A PIN pad has buttons, not a text field.
        if (usesLockScreenKeys()) {
            return text.all { it.isDigit() && pressLockScreenKey("key$it", it.toString()) }
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            connection()?.let {
                it.commitText(text, 1, null)
                return true
            }
        }
        if (text == " " && navigation()?.editable() == null) return navigation()?.clickFocused() == true
        return insertText(text)
    }

    private fun insertText(text: String): Boolean {
        val field = navigation()?.editable() ?: return false
        if (field.isPassword) return writePassword(field) { append(text) }
        val (old, start, end) = contents(field)
        return write(field, old.replaceRange(start, end, text), start + text.length)
    }

    private fun deleteText(forward: Boolean): Boolean {
        val field = navigation()?.editable() ?: return false
        if (field.isPassword) {
            if (forward) return false
            return writePassword(field) { if (isNotEmpty()) setLength(offsetByCodePoints(length, -1)) }
        }
        val (old, start, end) = contents(field)
        val from = if (start == end && !forward && start > 0) old.offsetByCodePoints(start, -1) else start
        val to = if (start == end && forward && end < old.length) old.offsetByCodePoints(end, 1) else end
        return from == to || write(field, old.removeRange(from, to), from)
    }

    private fun writePassword(field: AccessibilityNodeInfo, edit: StringBuilder.() -> Unit): Boolean {
        if (passwordField != idOf(field)) {
            passwordField = idOf(field)
            password.setLength(0)
        }
        password.edit()
        return setText(field, password.toString())
    }

    private fun write(field: AccessibilityNodeInfo, text: String, cursor: Int): Boolean {
        val focusedKey = if (field.isFocused) null else navigation()?.focused()?.takeIf { it.isFocused && it != field }
        if (!setText(field, text)) return false
        select(field, cursor, cursor)
        // Writing can take the focus away from a TV keyboard, so give it back.
        focusedKey?.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
        writtenField = idOf(field)
        writtenText = text
        writtenCursor = cursor
        writtenAt = SystemClock.uptimeMillis()
        return true
    }

    private fun setText(field: AccessibilityNodeInfo, text: String): Boolean =
        field.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        })

    // MARK: - Reading Fields
    private fun navigation(): DesktopNavigation? = service.rootInActiveWindow?.let { DesktopNavigation(it) }
    private fun focusedField(): AccessibilityNodeInfo? = navigation()?.focused()?.takeIf { it.isEditable && it.isFocused }
    private fun idOf(field: AccessibilityNodeInfo) = "${field.windowId}:${field.hashCode()}"

    // Placeholder text looks like real text, so treat it as empty.
    private fun textOf(field: AccessibilityNodeInfo): String =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && field.isShowingHintText) "" else field.text?.toString().orEmpty()

    private fun contents(field: AccessibilityNodeInfo): Triple<String, Int, Int> {
        val text = textOf(field)
        if (writtenField == idOf(field) && text != writtenText && SystemClock.uptimeMillis() - writtenAt < 800L) {
            return Triple(writtenText, writtenCursor, writtenCursor)
        }
        val start = field.textSelectionStart.takeIf { it in 0..text.length } ?: text.length
        val end = field.textSelectionEnd.takeIf { it in 0..text.length } ?: start
        return Triple(text, minOf(start, end), maxOf(start, end))
    }

    private fun select(field: AccessibilityNodeInfo, start: Int, end: Int): Boolean =
        field.performAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, Bundle().apply {
            putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, minOf(start, end))
            putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, maxOf(start, end))
        })

    // MARK: - Moving the Cursor
    private fun moveCursor(field: AccessibilityNodeInfo, step: Int, byLine: Boolean): Boolean {
        val (text, start, end) = contents(field)
        val continuing = shift && selectionField == idOf(field)
        val from = if (continuing) selectionFocus.coerceIn(0, text.length) else end
        val target = when {
            byLine -> cursorOnNextLine(text, from, step)
            // Without Shift, an arrow key moves to that end of the selection.
            !shift && start != end -> if (step < 0) start else end
            else -> (from + step).coerceIn(0, text.length)
        }
        if (!shift) return select(field, target, target)
        val anchor = if (continuing) selectionAnchor.coerceIn(0, text.length) else start
        if (!select(field, anchor, target)) return false
        selectionField = idOf(field)
        selectionAnchor = anchor
        selectionFocus = target
        return true
    }

    // MARK: - The Lock Screen
    // The PIN display looks like a text field, but only its buttons work.
    private fun usesLockScreenKeys(): Boolean = service.isLocked && (focusedField() == null ||
        service.rootInActiveWindow?.findAccessibilityNodeInfosByViewId("com.android.systemui:id/key0")?.isNotEmpty() == true)

    // Android's PIN buttons have fixed names. On other lock screens, look for the number.
    private fun pressLockScreenKey(name: String, label: String? = null): Boolean {
        if (!service.isLocked) return false
        val root = service.rootInActiveWindow ?: return false
        val button = root.findAccessibilityNodeInfosByViewId("com.android.systemui:id/$name").firstOrNull { it.isEnabled }
            ?: label?.let {
                root.findAccessibilityNodeInfosByText(it).firstOrNull { node ->
                    node.isClickable && (node.text?.toString() == it || node.contentDescription?.toString() == it)
                }
            }
        return button?.performAction(AccessibilityNodeInfo.ACTION_CLICK) == true
    }

    // MARK: - Selecting Text by Dragging
    // Dragging over the selected field selects text, like a mouse does. Some fields don't tell us where
    // their letters are, so those keep the normal touch behavior.
    private var dragField: AccessibilityNodeInfo? = null
    private var dragCharacters: List<RectF?> = emptyList()
    private var dragAnchor = 0

    fun beginDragSelection(press: Point): Boolean {
        endDragSelection()
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return false
        val field = focusedField()?.takeIf { !it.isPassword } ?: return false
        if (!Rect().also(field::getBoundsInScreen).contains(press.x, press.y)) return false
        val characters = characterBounds(field) ?: return false
        dragAnchor = textOffsetAt(characters, press.x, press.y) ?: return false
        dragCharacters = characters
        dragField = field
        return true
    }

    // Returns false if no text is being selected.
    fun updateDragSelection(point: Point): Boolean {
        val field = dragField ?: return false
        textOffsetAt(dragCharacters, point.x, point.y)?.let { select(field, dragAnchor, it) }
        return true
    }

    fun endDragSelection() {
        dragField = null
        dragCharacters = emptyList()
    }

    @Suppress("DEPRECATION")
    @RequiresApi(Build.VERSION_CODES.O)
    private fun characterBounds(field: AccessibilityNodeInfo): List<RectF?>? {
        val length = textOf(field).length.coerceAtMost(AccessibilityNodeInfo.EXTRA_DATA_TEXT_CHARACTER_LOCATION_ARG_MAX_LENGTH)
        if (length == 0) return null
        val key = AccessibilityNodeInfo.EXTRA_DATA_TEXT_CHARACTER_LOCATION_KEY
        val request = Bundle().apply {
            putInt(AccessibilityNodeInfo.EXTRA_DATA_TEXT_CHARACTER_LOCATION_ARG_START_INDEX, 0)
            putInt(AccessibilityNodeInfo.EXTRA_DATA_TEXT_CHARACTER_LOCATION_ARG_LENGTH, length)
        }
        if (!field.refreshWithExtraData(key, request)) return null
        return field.extras.getParcelableArray(key)?.map { it as? RectF }?.takeIf { all -> all.any { it != null } }
    }
}

// MARK: - Finding a Place in the Text
// Same place on the line above or below, or the end of the text if there is no line.
internal fun cursorOnNextLine(text: String, cursor: Int, step: Int): Int {
    val lineStart = if (cursor == 0) 0 else text.lastIndexOf('\n', cursor - 1) + 1
    val column = cursor - lineStart
    if (step < 0) {
        if (lineStart == 0) return 0
        val previousStart = if (lineStart == 1) 0 else text.lastIndexOf('\n', lineStart - 2) + 1
        return (previousStart + column).coerceAtMost(lineStart - 1)
    }
    val lineEnd = text.indexOf('\n', cursor)
    if (lineEnd < 0) return text.length
    val nextEnd = text.indexOf('\n', lineEnd + 1).let { if (it < 0) text.length else it }
    return (lineEnd + 1 + column).coerceAtMost(nextEnd)
}

// Find the letter closest to a point. Pick the line first, then the letter.
private fun textOffsetAt(characters: List<RectF?>, x: Int, y: Int): Int? {
    val line = characters.filterNotNull().minByOrNull { maxOf(it.top - y, y - it.bottom, 0f) } ?: return null
    var last = -1
    for ((index, box) in characters.withIndex()) {
        if (box == null || abs(box.top - line.top) > 0.5f || abs(box.bottom - line.bottom) > 0.5f) continue
        if (x < box.centerX()) return index
        last = index
    }
    return last + 1
}
