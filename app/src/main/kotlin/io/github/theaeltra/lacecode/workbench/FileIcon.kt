package io.github.theaeltra.lacecode.workbench

import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import io.github.theaeltra.lacecode.theme.LaceTheme
import io.github.theaeltra.lacecode.theme.ThemeKind

/** Where [FileIcon] finds its icons. */
internal class FileIcons(val themes: IconThemes, val languages: Languages, val kind: ThemeKind)

internal val LocalFileIcons = staticCompositionLocalOf<FileIcons?> { null }

/** The icon of a file or folder in the chosen icon theme. The name stands beside it, so it has no description. */
@Composable
internal fun FileIcon(
    name: String,
    parent: String? = null,
    isFolder: Boolean = false,
    isExpanded: Boolean = false,
    alpha: Float = 1f,
) {
    val icons = LocalFileIcons.current
    val set = icons?.themes?.current
    val names = icons?.languages?.names
    val icon = remember(icons, names, set, name, parent, isFolder, isExpanded) {
        when {
            icons == null || set == null -> null
            isFolder -> set.theme.folder(name, isExpanded, isRoot = false, icons.kind)
            else -> set.theme.file(name, parent, names?.languageOf(name), icons.kind)
        }
    }
    val color = LaceTheme.colors["icon.foreground"]
    val own = when {
        !isFolder -> fileIcon(name)
        isExpanded -> Codicon.FolderOpened
        else -> Codicon.Folder
    }
    if (icons == null || set == null || icon == null) {
        Glyph(own, color = color.copy(alpha = color.alpha * alpha))
        return
    }
    val size = 16.dp
    val pixels = with(LocalDensity.current) { size.roundToPx() }
    val tint = color.toArgb()
    var drawn by remember(set, icon, pixels, tint) { mutableStateOf(icons.themes.known(icon, pixels, tint)) }
    LaunchedEffect(set, icon, pixels, tint) {
        if (drawn == null) drawn = icons.themes.draw(set, icon, pixels, tint)
    }
    val result = drawn
    val image = result?.image
    when {
        result == null -> Spacer(Modifier.size(size))
        image == null -> Glyph(own, color = color.copy(alpha = color.alpha * alpha))
        else -> Image(bitmap = image, contentDescription = null, modifier = Modifier.size(size), alpha = alpha)
    }
}
