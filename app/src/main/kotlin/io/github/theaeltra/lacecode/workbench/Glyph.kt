package io.github.theaeltra.lacecode.workbench

import android.os.SystemClock
import androidx.annotation.StringRes
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.text.BasicText
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import io.github.theaeltra.lacecode.R
import io.github.theaeltra.lacecode.theme.LaceTheme

/** The icons in use, by their code point in the Codicons font. */
internal enum class Codicon(val code: Int) {
    Menu(0xEB94),
    Panels(0xEB86),
    Preview(0xEB28),
    Run(0xEB2C),
    Edit(0xEA73),
    Files(0xEAF0),
    Gear(0xEAF8),
    NewFile(0xEA7F),
    NewFolder(0xEA80),
    Refresh(0xEB37),
    More(0xEA7C),
    Close(0xEA76),
    ChevronRight(0xEAB6),
    ChevronDown(0xEAB4),
    Folder(0xEA83),
    FolderOpened(0xEAF7),
    File(0xEA7B),
    FileCode(0xEAE9),
    FileMedia(0xEAEA),
    Markdown(0xEB1D),
    ArrowLeft(0xEA9B),
    ArrowRight(0xEA9C),
    ArrowUp(0xEAA1),
    ArrowDown(0xEA9A),
    Home(0xEB06),
    Device(0xEADB),
    Unsaved(0xEA71),
    Link(0xEB15),
    Check(0xEAB2),
    Copy(0xEBCC),
    Discard(0xEAE2),
    Trash(0xEA81),
    Move(0xEB22),
    CaseSensitive(0xEAB1),
    WholeWord(0xEB7E),
    Regex(0xEB38),
    Replace(0xEB3D),
    ReplaceAll(0xEB3C),
    Search(0xEA6D),
    Terminal(0xEA85),
    Add(0xEA60),
    ChevronUp(0xEAB7),
    Sparkle(0xEC10),
    Keyboard(0xEA65),
    SymbolModule(0xEA8B),
    SymbolClass(0xEB5B),
    SymbolStruct(0xEA91),
    SymbolInterface(0xEB61),
    SymbolEnum(0xEA95),
    SymbolEnumMember(0xEB5E),
    SymbolMethod(0xEA8C),
    SymbolField(0xEB5F),
    SymbolConstant(0xEB5D),
    SymbolVariable(0xEA88),
    SymbolProperty(0xEB65),
    SymbolText(0xEA93),
    SymbolRuler(0xEA96),
    SymbolMisc(0xEB63),
    SourceControl(0xEA68),
    Sync(0xEA77),
    Remove(0xEB3B),
    Send(0xEC0F),
    Stop(0xEAD7),
    Error(0xEA87),
    Info(0xEA74),
    Snippet(0xEB66),
    Warning(0xEA6C),
    Blocked(0xEABD),
    Dot(0xEB8A),
    Comments(0xEAC7),
    Question(0xEB32),
    History(0xEA82),
    Extensions(0xEAE6),
}

private val Codicons = FontFamily(Font(R.font.codicon))

@Composable
internal fun Glyph(
    icon: Codicon,
    description: String? = null,
    size: Dp = 16.dp,
    color: Color = LaceTheme.colors["icon.foreground"],
) {
    val fontSize = with(LocalDensity.current) { size.toSp() }
    Box(
        modifier = Modifier
            .size(size)
            .clearAndSetSemantics { if (description != null) contentDescription = description },
        contentAlignment = Alignment.Center,
    ) {
        BasicText(
            text = String(Character.toChars(icon.code)),
            style = TextStyle(
                color = color,
                fontFamily = Codicons,
                fontSize = fontSize,
                lineHeight = fontSize,
            ),
        )
    }
}

/** An icon button with a finger-sized target. */
@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun IconAction(
    icon: Codicon,
    @StringRes label: Int,
    modifier: Modifier = Modifier,
    width: Dp = 48.dp,
    enabled: Boolean = true,
    color: Color = LaceTheme.colors["icon.foreground"],
    @StringRes holdLabel: Int? = null,
    onHold: (() -> Unit)? = null,
    onClick: () -> Unit,
) {
    Box(
        modifier = modifier
            .size(width = width, height = 48.dp)
            .clip(MaterialTheme.shapes.medium)
            .combinedClickable(
                enabled = enabled,
                role = Role.Button,
                onLongClickLabel = holdLabel?.let { stringResource(it) },
                onLongClick = onHold,
                onClick = onClick,
            ),
        contentAlignment = Alignment.Center,
    ) {
        Glyph(
            icon = icon,
            description = stringResource(label),
            size = 20.dp,
            color = if (enabled) color else color.copy(alpha = 0.4f),
        )
    }
}

/** A menu of registered commands. */
@Composable
internal fun CommandMenu(
    workbench: Workbench,
    isOpen: Boolean,
    onClose: () -> Unit,
    ids: List<String>,
) {
    DropdownMenu(expanded = isOpen, onDismissRequest = onClose) {
        for (id in ids) {
            val command = workbench.commands.find { it.id == id } ?: continue
            DropdownMenuItem(
                text = { Text(stringResource(command.title)) },
                trailingIcon = command.shortcut?.let { shortcut ->
                    {
                        Text(
                            text = shortcut.label,
                            color = LaceTheme.colors["descriptionForeground"],
                        )
                    }
                },
                enabled = command.isEnabled(),
                onClick = {
                    onClose()
                    command.run()
                },
            )
        }
    }
}

/** Tells a second tap on the same thing, while the first one has already acted. */
internal class DoubleTap {
    private var last: Any? = null
    private var at = 0L

    fun tap(key: Any): Boolean {
        val now = SystemClock.uptimeMillis()
        val isSecond = key == last && now - at <= WITHIN_MS
        last = if (isSecond) null else key
        at = now
        return isSecond
    }

    private companion object {
        const val WITHIN_MS = 300L
    }
}
