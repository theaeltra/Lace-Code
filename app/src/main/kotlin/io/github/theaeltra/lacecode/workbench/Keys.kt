package io.github.theaeltra.lacecode.workbench

import android.os.SystemClock
import android.view.InputDevice
import android.view.KeyCharacterMap
import android.view.KeyEvent
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import io.github.theaeltra.lacecode.editor.KeyTarget

/** A modifier tapped in the key row: off, for the next key only, or until it is tapped again. */
internal enum class Hold { Off, Once, Locked }

private const val LOCK_MS = 400L

internal fun nextHold(hold: Hold, sinceLastTapMs: Long) = when (hold) {
    Hold.Off -> Hold.Once
    Hold.Once -> if (sinceLastTapMs <= LOCK_MS) Hold.Locked else Hold.Off
    Hold.Locked -> Hold.Off
}

/** Keys that belong to the app. Without a [command] they do nothing, because the user took them away. */
internal class Press(val command: WorkbenchCommand?)

/** The user's own shortcuts win over the usual ones. Those of editor commands only count in the editor. */
internal fun findPress(commands: List<WorkbenchCommand>, isEditing: Boolean, isPressed: (Shortcut) -> Boolean): Press? {
    val command = commands.find { command ->
        command.isOwn && command.shortcut?.let(isPressed) == true && (isEditing || command.usual?.inEditor != true)
    } ?: commands.find { !it.isOwn && it.shortcut?.let(isPressed) == true }
    if (command != null) return Press(command)
    val isTakenAway = isEditing && commands.any { it.isOwn && it.usual?.copy(inEditor = false)?.let(isPressed) == true }
    return if (isTakenAway) Press(null) else null
}

/** Finds shortcuts in key events and adds the modifiers held in the key row to what is typed next. */
internal class Keys(
    private val commands: () -> List<WorkbenchCommand>,
    private val isEditing: () -> Boolean,
    private val target: () -> KeyTarget?,
) {
    var ctrl by mutableStateOf(Hold.Off)
        private set
    var alt by mutableStateOf(Hold.Off)
        private set
    private var lastTap = 0L
    private var swallowed = KeyEvent.KEYCODE_UNKNOWN

    private val isHolding get() = ctrl != Hold.Off || alt != Hold.Off

    fun tapCtrl() {
        ctrl = nextHold(ctrl, sinceLastTap())
        target()?.restartInput()
    }

    fun tapAlt() {
        alt = nextHold(alt, sinceLastTap())
        target()?.restartInput()
    }

    /** Whether Alt is held for a tap in the text. That uses it up. */
    fun takeAlt(): Boolean {
        if (alt == Hold.Off) return false
        if (alt == Hold.Once) alt = Hold.Off
        return true
    }

    private fun sinceLastTap(): Long {
        val now = SystemClock.uptimeMillis()
        return (now - lastTap).also { lastTap = now }
    }

    private fun release() {
        if (ctrl == Hold.Once) ctrl = Hold.Off
        if (alt == Hold.Once) alt = Hold.Off
    }

    fun dispatch(event: KeyEvent, forward: (KeyEvent) -> Boolean): Boolean {
        val isPlainKey = event.action == KeyEvent.ACTION_DOWN || event.action == KeyEvent.ACTION_UP
        if (!isPlainKey || event.isSystem || KeyEvent.isModifierKey(event.keyCode)) return forward(event)
        if (event.action == KeyEvent.ACTION_UP) {
            if (event.keyCode == swallowed) {
                swallowed = KeyEvent.KEYCODE_UNKNOWN
                return true
            }
            return forward(withHeld(event)).also { release() }
        }
        val key = withHeld(event)
        val press = findPress(commands(), isEditing()) {
            it.matches(key.keyCode, key.isCtrlPressed, key.isShiftPressed, key.isAltPressed)
        } ?: return forward(key)
        swallowed = key.keyCode
        if (key.repeatCount == 0) {
            release()
            press.command?.let { if (it.isEnabled()) it.run() }
        }
        return true
    }

    private fun withHeld(event: KeyEvent): KeyEvent {
        if (!isHolding) return event
        var meta = event.metaState
        if (ctrl != Hold.Off) meta = meta or KeyEvent.META_CTRL_ON or KeyEvent.META_CTRL_LEFT_ON
        if (alt != Hold.Off) meta = meta or KeyEvent.META_ALT_ON or KeyEvent.META_ALT_LEFT_ON
        return with(event) {
            KeyEvent(downTime, eventTime, action, keyCode, repeatCount, meta, deviceId, scanCode, flags, source)
        }
    }

    /** Presses a key as a hardware keyboard would. */
    fun press(keyCode: Int, meta: Int = 0) {
        val receiver = target() ?: return
        val now = SystemClock.uptimeMillis()
        for (action in intArrayOf(KeyEvent.ACTION_DOWN, KeyEvent.ACTION_UP)) {
            receiver.pressKey(
                KeyEvent(
                    now,
                    SystemClock.uptimeMillis(),
                    action,
                    keyCode,
                    0,
                    meta,
                    KeyCharacterMap.VIRTUAL_KEYBOARD,
                    0,
                    KeyEvent.FLAG_SOFT_KEYBOARD,
                    InputDevice.SOURCE_KEYBOARD,
                ),
            )
        }
    }

    /** Types a symbol of the key row. */
    fun type(text: String) {
        if (interceptText(text)) return
        target()?.typeText(text)
    }

    /** Turns a character from the soft keyboard into a key press while a modifier is held. */
    fun interceptText(text: String): Boolean {
        if (!isHolding || text.isEmpty()) return false
        val key = if (text.length == 1) keyFor(text[0]) else null
        if (key == null) {
            release()
            return false
        }
        press(key.keyCode, key.metaState and (KeyEvent.META_SHIFT_ON or KeyEvent.META_SHIFT_LEFT_ON))
        target()?.restartInput()
        return true
    }

    private fun keyFor(character: Char): KeyEvent? =
        KeyCharacterMap.load(KeyCharacterMap.VIRTUAL_KEYBOARD).getEvents(charArrayOf(character))
            ?.find { it.action == KeyEvent.ACTION_DOWN && !KeyEvent.isModifierKey(it.keyCode) }
}
