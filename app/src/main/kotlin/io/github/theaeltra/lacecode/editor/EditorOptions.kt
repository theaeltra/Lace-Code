package io.github.theaeltra.lacecode.editor

/** What the settings say about typing. The values are those the editor core starts with. */
internal data class EditorOptions(
    val tab: Int = 4,
    val spaces: Boolean = true,
    val detect: Boolean = true,
    val autoClose: Boolean = true,
)
