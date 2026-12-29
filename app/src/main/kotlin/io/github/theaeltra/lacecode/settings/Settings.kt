package io.github.theaeltra.lacecode.settings

import androidx.annotation.StringRes
import io.github.theaeltra.lacecode.R
import io.github.theaeltra.lacecode.theme.LaceDark
import io.github.theaeltra.lacecode.workbench.DEFAULT_AGENT
import io.github.theaeltra.lacecode.workbench.DEFAULT_PANEL_AGENT
import io.github.theaeltra.lacecode.workbench.DEFAULT_ROW_KEYS
import org.json.JSONObject

internal enum class SettingGroup(@StringRes val title: Int) {
    Editor(R.string.settings_editor),
    Appearance(R.string.settings_appearance),
    Keyboard(R.string.settings_keyboard),
    Terminal(R.string.settings_terminal),
    Agent(R.string.settings_agent),
}

/** How the settings screen lets the user change a value. */
internal sealed interface Control {
    data object Switch : Control

    class Number(val range: ClosedFloatingPointRange<Float>, val step: Float) : Control

    class Choice(val values: List<String>) : Control

    data object Text : Control

    data object ColorTheme : Control

    data object IconTheme : Control
}

/** An entry of settings.json. [read] gives null for a value that makes no sense. */
internal class Setting<T : Any>(
    val key: String,
    val default: T,
    val group: SettingGroup,
    val control: Control,
    @StringRes val title: Int,
    @StringRes val description: Int,
    /** Whether a project can set it too. Never for anything that starts a program. */
    val countsInProjects: Boolean = false,
    val read: (Any) -> T?,
)

/** The names are those of VS Code where the meaning is the same. */
internal object Settings {
    val FontSize = Setting(
        "editor.fontSize", 13f, SettingGroup.Editor, Control.Number(8f..32f, 1f),
        R.string.setting_font_size, R.string.setting_font_size_help,
    ) { number(it, 8f..32f) }
    val TabSize = Setting(
        "editor.tabSize", 4, SettingGroup.Editor, Control.Number(1f..16f, 1f),
        R.string.setting_tab_size, R.string.setting_tab_size_help, countsInProjects = true,
    ) { number(it, 1f..16f)?.toInt() }
    val InsertSpaces = Setting(
        "editor.insertSpaces", true, SettingGroup.Editor, Control.Switch,
        R.string.setting_insert_spaces, R.string.setting_insert_spaces_help, countsInProjects = true,
    ) { it as? Boolean }
    val QuickSuggestions = Setting(
        "editor.quickSuggestions", true, SettingGroup.Editor, Control.Switch,
        R.string.setting_quick_suggestions, R.string.setting_quick_suggestions_help, countsInProjects = true,
    ) { it as? Boolean }
    val LanguageServers = Setting(
        "lace.languageServers.enabled", true, SettingGroup.Editor, Control.Switch,
        R.string.setting_language_servers, R.string.setting_language_servers_help,
    ) { it as? Boolean }
    val DefaultFormatter = Setting(
        "editor.defaultFormatter", "", SettingGroup.Editor, Control.Text,
        R.string.setting_formatter, R.string.setting_formatter_help, countsInProjects = true,
    ) { it as? String }
    val FormatOnSave = Setting(
        "editor.formatOnSave", false, SettingGroup.Editor, Control.Switch,
        R.string.setting_format_on_save, R.string.setting_format_on_save_help, countsInProjects = true,
    ) { it as? Boolean }
    val FixOnSave = Setting(
        "lace.fixOnSave", false, SettingGroup.Editor, Control.Switch,
        R.string.setting_fix_on_save, R.string.setting_fix_on_save_help, countsInProjects = true,
    ) { it as? Boolean }
    val DetectIndentation = Setting(
        "editor.detectIndentation", true, SettingGroup.Editor, Control.Switch,
        R.string.setting_detect_indentation, R.string.setting_detect_indentation_help, countsInProjects = true,
    ) { it as? Boolean }
    val WordWrap = Setting(
        "editor.wordWrap", "on", SettingGroup.Editor, Control.Choice(listOf("on", "off")),
        R.string.setting_word_wrap, R.string.setting_word_wrap_help, countsInProjects = true,
    ) { value -> (value as? String)?.let { if (it == "off") "off" else "on" } }
    val AutoClosingBrackets = Setting(
        "editor.autoClosingBrackets", "always", SettingGroup.Editor, Control.Choice(listOf("always", "never")),
        R.string.setting_auto_closing, R.string.setting_auto_closing_help, countsInProjects = true,
    ) { value -> (value as? String)?.let { if (it == "never") "never" else "always" } }
    val TabCompletion = Setting(
        "editor.tabCompletion", "onlySnippets", SettingGroup.Editor, Control.Choice(listOf("onlySnippets", "off")),
        R.string.setting_tab_completion, R.string.setting_tab_completion_help, countsInProjects = true,
    ) { value -> (value as? String)?.let { if (it == "off") "off" else "onlySnippets" } }

    val ColorTheme = Setting(
        "workbench.colorTheme", LaceDark.id, SettingGroup.Appearance, Control.ColorTheme,
        R.string.color_theme, R.string.setting_color_theme_help,
    ) { text(it) }
    val FollowsSystem = Setting(
        "window.autoDetectColorScheme", false, SettingGroup.Appearance, Control.Switch,
        R.string.setting_follow_system, R.string.setting_follow_system_help,
    ) { it as? Boolean }
    val LightTheme = Setting(
        "workbench.preferredLightColorTheme", "lace-light", SettingGroup.Appearance, Control.ColorTheme,
        R.string.setting_light_theme, R.string.setting_light_theme_help,
    ) { text(it) }
    val DarkTheme = Setting(
        "workbench.preferredDarkColorTheme", LaceDark.id, SettingGroup.Appearance, Control.ColorTheme,
        R.string.setting_dark_theme, R.string.setting_dark_theme_help,
    ) { text(it) }

    /** Empty for Lace's own icons, for which VS Code writes null. */
    val IconTheme = Setting(
        "workbench.iconTheme", "", SettingGroup.Appearance, Control.IconTheme,
        R.string.file_icon_theme, R.string.setting_icon_theme_help,
    ) { if (it == JSONObject.NULL) "" else it as? String }

    val ShowsKeyRow = Setting(
        "lace.keyRow.visible", true, SettingGroup.Keyboard, Control.Switch,
        R.string.setting_key_row, R.string.setting_key_row_help,
    ) { it as? Boolean }
    val RowKeys = Setting(
        "lace.keyRow.keys", DEFAULT_ROW_KEYS, SettingGroup.Keyboard, Control.Text,
        R.string.setting_row_keys, R.string.setting_row_keys_help,
    ) { text(it) }

    val TerminalFontSize = Setting(
        "terminal.integrated.fontSize", 12f, SettingGroup.Terminal, Control.Number(6f..32f, 1f),
        R.string.setting_terminal_font_size, R.string.setting_terminal_font_size_help,
    ) { number(it, 6f..32f) }

    val AgentCommand = Setting(
        "lace.agent.command", DEFAULT_PANEL_AGENT, SettingGroup.Agent, Control.Text,
        R.string.setting_agent, R.string.setting_agent_help,
    ) { text(it) }
    val TerminalAgent = Setting(
        "lace.agent.terminalCommand", DEFAULT_AGENT, SettingGroup.Agent, Control.Text,
        R.string.setting_terminal_agent, R.string.setting_terminal_agent_help,
    ) { text(it) }

    val all: List<Setting<*>> = listOf(
        FontSize,
        TabSize,
        InsertSpaces,
        DetectIndentation,
        WordWrap,
        AutoClosingBrackets,
        TabCompletion,
        QuickSuggestions,
        LanguageServers,
        DefaultFormatter,
        FormatOnSave,
        FixOnSave,
        ColorTheme,
        FollowsSystem,
        LightTheme,
        DarkTheme,
        IconTheme,
        ShowsKeyRow,
        RowKeys,
        TerminalFontSize,
        AgentCommand,
        TerminalAgent,
    )

    private fun number(value: Any, range: ClosedFloatingPointRange<Float>) =
        (value as? Number)?.toFloat()?.takeIf { it in range }

    private fun text(value: Any) = (value as? String)?.takeIf { it.isNotBlank() }
}

/** What the user wrote, with the few values that the open project sets. */
internal class SettingValues(
    private val own: JSONObject = JSONObject(),
    private val project: JSONObject = JSONObject(),
) {
    operator fun <T : Any> get(setting: Setting<T>): T {
        if (setting.countsInProjects) project.opt(setting.key)?.let(setting.read)?.let { return it }
        return own.opt(setting.key)?.let(setting.read) ?: setting.default
    }

    fun isSet(setting: Setting<*>) = own.has(setting.key)

    fun isWrong(setting: Setting<*>) = own.opt(setting.key)?.let { setting.read(it) == null } ?: false

    fun isFromProject(setting: Setting<*>) =
        setting.countsInProjects && project.opt(setting.key)?.let { setting.read(it) } != null
}
