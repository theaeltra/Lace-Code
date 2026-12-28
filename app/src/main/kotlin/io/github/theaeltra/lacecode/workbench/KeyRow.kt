package io.github.theaeltra.lacecode.workbench

import android.view.KeyEvent
import androidx.annotation.StringRes
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.theaeltra.lacecode.R
import io.github.theaeltra.lacecode.theme.LaceTheme
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

private val Symbols = listOf(
    "{", "}", "(", ")", "[", "]", "<", ">", "/", "\\", "|", "=", "+", "-", "_",
    ";", ":", "\"", "'", "`", "!", "&", "$", "#",
)

/** The keys a phone keyboard lacks. */
@Composable
internal fun KeyRow(keys: Keys) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(44.dp)
            .background(LaceTheme.colors["statusBar.background"])
            .horizontalScroll(rememberScrollState()),
    ) {
        TextKey("Esc") { keys.press(KeyEvent.KEYCODE_ESCAPE) }
        TextKey("Tab") { keys.press(KeyEvent.KEYCODE_TAB) }
        HoldKey("Ctrl", keys.ctrl, keys::tapCtrl)
        HoldKey("Alt", keys.alt, keys::tapAlt)
        ArrowKey(Codicon.ArrowLeft, R.string.key_left) { keys.press(KeyEvent.KEYCODE_DPAD_LEFT) }
        ArrowKey(Codicon.ArrowDown, R.string.key_down) { keys.press(KeyEvent.KEYCODE_DPAD_DOWN) }
        ArrowKey(Codicon.ArrowUp, R.string.key_up) { keys.press(KeyEvent.KEYCODE_DPAD_UP) }
        ArrowKey(Codicon.ArrowRight, R.string.key_right) { keys.press(KeyEvent.KEYCODE_DPAD_RIGHT) }
        for (symbol in Symbols) TextKey(symbol) { keys.type(symbol) }
    }
}

@Composable
private fun TextKey(
    label: String,
    modifier: Modifier = Modifier,
    background: Color = Color.Transparent,
    color: Color = LaceTheme.colors["statusBar.foreground"],
    onClick: () -> Unit,
) {
    Box(
        modifier = modifier
            .fillMaxHeight()
            .widthIn(min = 44.dp)
            .background(background)
            .clickable(role = Role.Button, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Text(text = label, color = color, fontSize = 15.sp)
    }
}

@Composable
private fun HoldKey(label: String, hold: Hold, onClick: () -> Unit) {
    val colors = LaceTheme.colors
    val state = when (hold) {
        Hold.Off -> null
        Hold.Once -> stringResource(R.string.key_held)
        Hold.Locked -> stringResource(R.string.key_locked)
    }
    TextKey(
        label = label,
        modifier = Modifier.semantics { if (state != null) stateDescription = state },
        background = when (hold) {
            Hold.Off -> Color.Transparent
            Hold.Once -> colors["button.secondaryBackground"]
            Hold.Locked -> colors["button.background"]
        },
        color = colors[if (hold == Hold.Locked) "button.foreground" else "statusBar.foreground"],
        onClick = onClick,
    )
}

/** Repeats while it is held. A sideways drag scrolls the row instead. */
@Composable
private fun ArrowKey(icon: Codicon, @StringRes label: Int, onPress: () -> Unit) {
    val press by rememberUpdatedState(onPress)
    Box(
        modifier = Modifier
            .fillMaxHeight()
            .widthIn(min = 44.dp)
            .semantics {
                role = Role.Button
                onClick {
                    press()
                    true
                }
            }
            .pointerInput(Unit) {
                coroutineScope {
                    awaitEachGesture {
                        awaitFirstDown()
                        var hasRepeated = false
                        val repeat = launch {
                            delay(REPEAT_AFTER_MS)
                            hasRepeated = true
                            while (true) {
                                press()
                                delay(REPEAT_EVERY_MS)
                            }
                        }
                        val up = try {
                            waitForUpOrCancellation()
                        } finally {
                            repeat.cancel()
                        }
                        if (up != null && !hasRepeated) press()
                    }
                }
            },
        contentAlignment = Alignment.Center,
    ) {
        Glyph(icon, stringResource(label), size = 18.dp, color = LaceTheme.colors["statusBar.foreground"])
    }
}

private const val REPEAT_AFTER_MS = 400L
private const val REPEAT_EVERY_MS = 50L
