package io.github.theaeltra.lacecode.workbench

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import io.github.theaeltra.lacecode.R
import io.github.theaeltra.lacecode.settings.Setting
import io.github.theaeltra.lacecode.settings.SettingValues
import io.github.theaeltra.lacecode.settings.Settings
import io.github.theaeltra.lacecode.settings.SettingsProblem
import io.github.theaeltra.lacecode.settings.readSettings
import io.github.theaeltra.lacecode.settings.withSetting
import java.io.File
import java.io.IOException
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject

/** The user's settings.json. Only for the main thread. */
internal class UserSettings(
    private val scope: CoroutineScope,
    private val disk: CoroutineContext,
    private val file: File,
    private val notices: Notices,
    private val onChanged: () -> Unit,
) {
    var text by mutableStateOf(EMPTY)
        private set
    var values by mutableStateOf(SettingValues())
        private set

    /** Why the file cannot be used. It is left alone until the user corrects its text. */
    var problem by mutableStateOf<String?>(null)
        private set

    private var own = JSONObject()
    private var project = JSONObject()

    /** Reads the file. Without one, [old] holds what earlier versions kept elsewhere. */
    suspend fun start(old: List<Pair<Setting<*>, Any?>>) {
        try {
            val found = withContext(disk) { if (file.exists()) String(file.readBytes()) else null }
            text = found ?: changed(EMPTY, old)
            own = readSettings(text)
            if (found == null && old.isNotEmpty()) save(text)
        } catch (error: IOException) {
            problem = error.message.orEmpty()
        } catch (error: SettingsProblem) {
            problem = error.message.orEmpty()
        }
        values = SettingValues(own, project)
    }

    /** Null puts the usual value back. */
    fun set(setting: Setting<*>, value: Any?) = set(listOf(setting to value))

    fun set(changes: List<Pair<Setting<*>, Any?>>) {
        if (problem != null) {
            notices.show(Message(R.string.settings_are_broken))
            return
        }
        take(changed(text, changes))
    }

    /** Uses and stores [text], or returns what is wrong with it. */
    fun take(text: String): String? {
        val read = try {
            readSettings(text)
        } catch (error: SettingsProblem) {
            return error.message.orEmpty()
        }
        val isSame = text == this.text && problem == null
        this.text = text
        problem = null
        own = read
        values = SettingValues(own, project)
        if (!isSame) {
            scope.launch { save(text) }
            onChanged()
        }
        return null
    }

    /** Everything that is set, for the programs of extensions. */
    val both: JSONObject get() = JSONObject().put("own", own).put("project", project)

    /** Sets any key, for one [language] when it is given. Returns what is wrong, or null. */
    fun change(key: String, value: Any?, language: String?): String? {
        problem?.let { return it }
        return take(withAny(text, own, key, value, language))
    }

    /** The settings.json of the open project. One that cannot be read counts as empty. */
    fun useProject(text: String?) {
        val read = try {
            text?.let(::readSettings) ?: JSONObject()
        } catch (_: SettingsProblem) {
            JSONObject()
        }
        if (read.toString() == project.toString()) return
        project = read
        values = SettingValues(own, project)
        onChanged()
    }

    private fun changed(text: String, changes: List<Pair<Setting<*>, Any?>>) =
        changes.fold(text) { result, (setting, value) ->
            withSetting(result, setting.key, value.takeIf { it != setting.default })
        }

    private suspend fun save(text: String) {
        try {
            withContext(disk) { replace(file, text.toByteArray()) }
        } catch (_: IOException) {
            notices.show(Message(R.string.settings_not_saved))
        }
    }

    private companion object {
        const val EMPTY = "{\n}\n"
    }
}

/** Changes [key] in [text], whose content is [settings]. Null removes it. */
internal fun withAny(text: String, settings: JSONObject, key: String, value: Any?, language: String?): String {
    if (language == null) return withSetting(text, key, value)
    val block = "[$language]"
    val own = JSONObject(settings.optJSONObject(block)?.toString() ?: "{}").put(key, value)
    return withSetting(text, block, own.takeIf { it.length() > 0 })
}

internal fun SettingValues.themes() = ThemeChoice(
    theme = this[Settings.ColorTheme],
    followsSystem = this[Settings.FollowsSystem],
    light = this[Settings.LightTheme],
    dark = this[Settings.DarkTheme],
)

internal fun SettingValues.iconTheme() = this[Settings.IconTheme].ifEmpty { null }

internal fun settingsOf(choice: ThemeChoice): List<Pair<Setting<*>, Any?>> = listOf(
    Settings.ColorTheme to choice.theme,
    Settings.FollowsSystem to choice.followsSystem,
    Settings.LightTheme to choice.light,
    Settings.DarkTheme to choice.dark,
)
