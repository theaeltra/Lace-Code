package io.github.theaeltra.lacecode.workbench

import android.view.KeyEvent
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import io.github.theaeltra.lacecode.R
import io.github.theaeltra.lacecode.text.plainJson
import java.io.File
import java.io.IOException
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

private class KeyName(val name: String, val label: String, val code: Int)

/** The keys as VS Code writes them in keybindings.json. */
private val KEY_NAMES = buildList {
    for (letter in 'a'..'z') {
        add(KeyName(letter.toString(), letter.uppercase(), KeyEvent.KEYCODE_A + (letter - 'a')))
    }
    for (digit in '0'..'9') add(KeyName(digit.toString(), digit.toString(), KeyEvent.KEYCODE_0 + (digit - '0')))
    for (number in 1..12) add(KeyName("f$number", "F$number", KeyEvent.KEYCODE_F1 + number - 1))
    add(KeyName("enter", "Enter", KeyEvent.KEYCODE_ENTER))
    add(KeyName("escape", "Esc", KeyEvent.KEYCODE_ESCAPE))
    add(KeyName("tab", "Tab", KeyEvent.KEYCODE_TAB))
    add(KeyName("space", "Space", KeyEvent.KEYCODE_SPACE))
    add(KeyName("backspace", "Backspace", KeyEvent.KEYCODE_DEL))
    add(KeyName("delete", "Delete", KeyEvent.KEYCODE_FORWARD_DEL))
    add(KeyName("insert", "Insert", KeyEvent.KEYCODE_INSERT))
    add(KeyName("home", "Home", KeyEvent.KEYCODE_MOVE_HOME))
    add(KeyName("end", "End", KeyEvent.KEYCODE_MOVE_END))
    add(KeyName("pageup", "PageUp", KeyEvent.KEYCODE_PAGE_UP))
    add(KeyName("pagedown", "PageDown", KeyEvent.KEYCODE_PAGE_DOWN))
    add(KeyName("left", "Left", KeyEvent.KEYCODE_DPAD_LEFT))
    add(KeyName("right", "Right", KeyEvent.KEYCODE_DPAD_RIGHT))
    add(KeyName("up", "Up", KeyEvent.KEYCODE_DPAD_UP))
    add(KeyName("down", "Down", KeyEvent.KEYCODE_DPAD_DOWN))
    add(KeyName(",", ",", KeyEvent.KEYCODE_COMMA))
    add(KeyName(".", ".", KeyEvent.KEYCODE_PERIOD))
    add(KeyName("/", "/", KeyEvent.KEYCODE_SLASH))
    add(KeyName("\\", "\\", KeyEvent.KEYCODE_BACKSLASH))
    add(KeyName(";", ";", KeyEvent.KEYCODE_SEMICOLON))
    add(KeyName("'", "'", KeyEvent.KEYCODE_APOSTROPHE))
    add(KeyName("[", "[", KeyEvent.KEYCODE_LEFT_BRACKET))
    add(KeyName("]", "]", KeyEvent.KEYCODE_RIGHT_BRACKET))
    add(KeyName("-", "-", KeyEvent.KEYCODE_MINUS))
    add(KeyName("=", "=", KeyEvent.KEYCODE_EQUALS))
    add(KeyName("`", "`", KeyEvent.KEYCODE_GRAVE))
}

/** Reads `ctrl+shift+p`. Null for keys that Lace does not know, and for two combinations in a row. */
internal fun shortcutOf(text: String): Shortcut? {
    val parts = text.trim().lowercase().split('+')
    val key = KEY_NAMES.find { it.name == parts.last() } ?: return null
    val modifiers = parts.dropLast(1)
    if (modifiers.any { it != "ctrl" && it != "shift" && it != "alt" }) return null
    return Shortcut(key.label, key.code, "ctrl" in modifiers, "shift" in modifiers, "alt" in modifiers)
}

/** The name of a key alone, such as `p` or `pagedown`. */
internal fun keyName(keyCode: Int): String? = KEY_NAMES.find { it.code == keyCode }?.name

/** The opposite of [shortcutOf]. */
internal fun nameOf(shortcut: Shortcut): String? {
    val key = keyName(shortcut.keyCode) ?: return null
    return buildString {
        if (shortcut.ctrl) append("ctrl+")
        if (shortcut.shift) append("shift+")
        if (shortcut.alt) append("alt+")
        append(key)
    }
}

/** Whether typing still works when a command takes this. */
internal val Shortcut.leavesTyping
    get() = ctrl || alt || keyCode in KeyEvent.KEYCODE_F1..KeyEvent.KEYCODE_F12

/** What the user chose for a command. Null means no keys at all. */
internal class Chosen(val shortcut: Shortcut?)

/**
 * The entries of keybindings.json in the format of VS Code. Entries that Lace cannot follow, such as those with a
 * `when`, are kept and have no effect.
 */
internal class Keybindings(private val entries: List<JSONObject> = emptyList()) {
    fun of(command: String, usual: Shortcut?): Chosen? {
        val plain = entries.filter { it.isPlain }
        plain.lastOrNull { it.optString("command") == command && shortcutOf(it.optString("key")) != null }
            ?.let { return Chosen(shortcutOf(it.optString("key"))) }
        val isRemoved = usual != null && plain.any { entry ->
            entry.optString("command") == "-$command" &&
                (!entry.has("key") || shortcutOf(entry.optString("key"))?.isSame(usual) == true)
        }
        return if (isRemoved) Chosen(null) else null
    }

    /** With [wanted] equal to [usual], nothing about the command is left in the file. */
    fun change(command: String, usual: Shortcut?, wanted: Shortcut?): Keybindings {
        val others = entries.filterNot { it.isPlain && it.optString("command").removePrefix("-") == command }
        val isUsual = if (wanted == null) usual == null else usual != null && wanted.isSame(usual)
        if (isUsual) return Keybindings(others)
        val removal = usual?.let { JSONObject().putOpt("key", nameOf(it)).put("command", "-$command") }
        val addition = wanted?.let { JSONObject().put("key", nameOf(it)).put("command", command) }
        return Keybindings(others + listOfNotNull(removal, addition))
    }

    fun text(): String = JSONArray(entries).toString(4)

    private val JSONObject.isPlain get() = !has("when") && !has("args")

    companion object {
        /** A file that cannot be read counts as empty. */
        fun read(text: String): Keybindings = try {
            val array = JSONArray(plainJson(text))
            Keybindings(List(array.length()) { array.optJSONObject(it) }.filterNotNull())
        } catch (_: JSONException) {
            Keybindings()
        }
    }
}

/** The user's keybindings.json. Only for the main thread. */
internal class UserShortcuts(
    private val scope: CoroutineScope,
    private val disk: CoroutineContext,
    private val file: File,
    private val notices: Notices,
) {
    var bindings by mutableStateOf(Keybindings())
        private set

    suspend fun start() {
        val text = try {
            withContext(disk) { if (file.exists()) String(file.readBytes()) else null }
        } catch (_: IOException) {
            null
        }
        if (text != null) bindings = Keybindings.read(text)
    }

    fun change(command: WorkbenchCommand, wanted: Shortcut?) {
        bindings = bindings.change(command.id, command.usual, wanted)
        val text = bindings.text()
        scope.launch {
            try {
                withContext(disk) { replace(file, text.toByteArray()) }
            } catch (_: IOException) {
                notices.show(Message(R.string.settings_not_saved))
            }
        }
    }
}
