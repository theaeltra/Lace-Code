package io.github.theaeltra.lacecode.workbench

import android.text.format.DateUtils
import androidx.annotation.StringRes
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.theaeltra.lacecode.R
import io.github.theaeltra.lacecode.agent.Activity
import io.github.theaeltra.lacecode.agent.AgentState
import io.github.theaeltra.lacecode.agent.activityOf
import io.github.theaeltra.lacecode.theme.LaceTheme
import kotlinx.coroutines.delay

private const val SHINE_MS = 1_600
private const val PULSE_MS = 800

/**
 * Shows that the agent is alive, what it does, and for how long, or that the connection to it is gone.
 *
 * It stands below the conversation, so it is seen wherever the user reads.
 */
@Composable
internal fun WorkingRow(session: AgentSession, isConnected: Boolean) {
    val transcript = session.transcript
    val isReady = transcript.state == AgentState.Ready
    val isStarting = when {
        !session.isLoaded -> session.isSending
        else -> transcript.state == AgentState.Starting || session.isWaking && !isReady
    }
    // A question to the user says for itself that the agent waits.
    val isBusy = (session.isRunning || session.isSending) && !session.isWaiting
    AnimatedVisibility(
        visible = isStarting || isBusy,
        enter = fadeIn() + expandVertically(),
        exit = fadeOut() + shrinkVertically(),
    ) {
        val activity by remember(transcript) { derivedStateOf { activityOf(transcript.items) } }
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (!isConnected) {
                val color = LaceTheme.colors["editorWarning.foreground"]
                Glyph(Codicon.Warning, color = color)
                Text(stringResource(R.string.agent_reconnects), color = color, fontSize = 13.sp)
                return@Row
            }
            Box(Modifier.pulsing()) { Glyph(Codicon.Sparkle, color = LaceTheme.colors["textLink.foreground"]) }
            val label = if (isStarting) R.string.agent_starts else activity.label
            ShiningText(stringResource(label), Modifier.weight(1f, fill = false))
            if (session.isRunning && !isStarting) Elapsed(transcript.began)
        }
    }
}

@get:StringRes
private val Activity.label
    get() = when (this) {
        Activity.Thinking -> R.string.agent_thinks
        Activity.Writing -> R.string.agent_writes
        Activity.Reading -> R.string.agent_reads
        Activity.Searching -> R.string.agent_searches
        Activity.Editing -> R.string.agent_edits
        Activity.Running -> R.string.agent_runs
        Activity.Fetching -> R.string.agent_fetches
        Activity.Working -> R.string.agent_works
    }

@Composable
private fun Elapsed(began: Long) {
    val now by produceState(System.currentTimeMillis(), began) {
        while (true) {
            value = System.currentTimeMillis()
            delay(1_000)
        }
    }
    val time = now - began
    // The clock of another machine can be wrong.
    if (began <= 0 || time < 1_000 || time > DateUtils.DAY_IN_MILLIS) return
    Text(
        text = DateUtils.formatElapsedTime(time / 1_000),
        color = LaceTheme.colors["descriptionForeground"],
        fontSize = 12.sp,
    )
}

/** Text with a light that wanders over it, for something that goes on. */
@Composable
internal fun ShiningText(text: String, modifier: Modifier = Modifier) {
    val bright = LaceTheme.colors["foreground"]
    val shine = rememberInfiniteTransition(label = "shine")
        .animateFloat(0f, 1f, infiniteRepeatable(tween(SHINE_MS, easing = LinearEasing)), label = "place")
    Text(
        text = text,
        modifier = modifier
            .graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }
            .drawWithContent {
                drawContent()
                val reach = size.width / 2
                val start = -reach + (size.width + 2 * reach) * shine.value
                val light = Brush.linearGradient(
                    colors = listOf(bright.copy(alpha = 0f), bright, bright.copy(alpha = 0f)),
                    start = Offset(start, 0f),
                    end = Offset(start + reach, 0f),
                )
                drawRect(light, blendMode = BlendMode.SrcAtop)
            },
        color = LaceTheme.colors["descriptionForeground"],
        fontSize = 13.sp,
    )
}

/** Breathes, for an icon of something that goes on. */
@Composable
internal fun Modifier.pulsing(): Modifier {
    val pulse = rememberInfiniteTransition(label = "pulse")
        .animateFloat(0.4f, 1f, infiniteRepeatable(tween(PULSE_MS), RepeatMode.Reverse), label = "strength")
    return graphicsLayer {
        alpha = pulse.value
        scaleX = 0.8f + 0.2f * pulse.value
        scaleY = scaleX
    }
}
