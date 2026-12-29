package io.github.theaeltra.lacecode.workbench

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import io.github.theaeltra.lacecode.R
import io.github.theaeltra.lacecode.theme.BUILT_IN_THEMES
import io.github.theaeltra.lacecode.theme.ColorTheme
import io.github.theaeltra.lacecode.theme.LaceDark
import io.github.theaeltra.lacecode.theme.ThemeKind
import io.github.theaeltra.lacecode.theme.ThemeProblem
import java.io.IOException
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** The themes that the user chose, by id. */
internal data class ThemeChoice(
    val theme: String = LaceDark.id,
    /** Whether [light] or [dark] is used instead, as the phone is set. */
    val followsSystem: Boolean = false,
    val light: String = "lace-light",
    val dark: String = LaceDark.id,
) {
    fun wanted(isSystemDark: Boolean) = if (!followsSystem) theme else if (isSystemDark) dark else light

    fun with(id: String, isSystemDark: Boolean) = when {
        !followsSystem -> copy(theme = id)
        isSystemDark -> copy(dark = id)
        else -> copy(light = id)
    }
}

/** A theme in the list. [load] reads files. */
internal class ThemeEntry(val id: String, val label: String, val kind: ThemeKind, val load: () -> ColorTheme)

/** The colors of the app, and the themes to choose from. Only for the main thread. */
internal class Themes(
    private val scope: CoroutineScope,
    private val worker: CoroutineContext,
    private val notices: Notices,
    private val readAsset: (String) -> String,
    isSystemDark: Boolean,
    private val onChosen: (ThemeChoice) -> Unit,
) {
    var current by mutableStateOf(LaceDark)
        private set
    var choice by mutableStateOf(ThemeChoice())
        private set
    var isOpen by mutableStateOf(false)
    var entries by mutableStateOf(builtIn())
        private set
    private var isSystemDark by mutableStateOf(isSystemDark)
    private var loading: Job? = null

    /** The one that is used now, or will be as soon as it is read. */
    val chosen get() = choice.wanted(isSystemDark)

    /** Returns when the chosen theme is there, so that the app does not start with other colors. */
    suspend fun start(choice: ThemeChoice) {
        this.choice = choice
        load()
    }

    fun choose(id: String) = change(choice.with(id, isSystemDark))

    fun followSystem(follows: Boolean) = change(
        if (follows) choice.copy(followsSystem = true) else choice.copy(followsSystem = false, theme = chosen),
    )

    fun onSystem(isDark: Boolean) {
        if (isDark == isSystemDark) return
        isSystemDark = isDark
        apply()
    }

    private fun change(choice: ThemeChoice) {
        if (choice == this.choice) return
        this.choice = choice
        onChosen(choice)
        apply()
    }

    private fun apply() {
        loading?.cancel()
        loading = scope.launch { load() }
    }

    private suspend fun load() {
        val id = chosen
        if (id == current.id) return
        val entry = entries.firstOrNull { it.id == id }
        val theme = try {
            withContext(worker) { entry?.load() }
        } catch (_: IOException) {
            null
        } catch (_: ThemeProblem) {
            null
        }
        if (theme == null) notices.show(Message(R.string.theme_failed, entry?.label ?: id))
        current = theme ?: LaceDark
    }

    private fun builtIn() = listOf(ThemeEntry(LaceDark.id, LaceDark.label, LaceDark.kind) { LaceDark }) +
        BUILT_IN_THEMES.map { ThemeEntry(it.id, it.label, it.kind) { it.load(readAsset) } }
}
