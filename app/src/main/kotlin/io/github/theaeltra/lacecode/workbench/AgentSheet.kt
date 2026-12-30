package io.github.theaeltra.lacecode.workbench

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.theaeltra.lacecode.R
import io.github.theaeltra.lacecode.agent.AgentOption
import io.github.theaeltra.lacecode.agent.Choice
import io.github.theaeltra.lacecode.agent.isAboutModel
import io.github.theaeltra.lacecode.agent.visible
import io.github.theaeltra.lacecode.agent.visibleProse
import io.github.theaeltra.lacecode.theme.LaceTheme

/** What the sheet is opened for: the model and its effort, or everything else, such as the mode. */
internal enum class Picking { Model, Work }

/** [name] is the service of the models, when the agent tells it. */
internal data class ModelGroup(val name: String?, val choices: List<Choice>, val isRecent: Boolean = false)

/** Lists that are longer than this can be searched, and show recent choices first. */
private const val LONG = 8

/** The models that have every word of [filter], by their service. */
internal fun modelGroups(choices: List<Choice>, recent: List<String>, filter: String): List<ModelGroup> {
    val words = filter.split(' ').filter { it.isNotEmpty() }
    val found = choices.filter { choice ->
        words.all { word ->
            listOfNotNull(choice.name, choice.value, choice.group).any { it.contains(word, ignoreCase = true) }
        }
    }
    val groups = found.groupBy { it.group }.map { (name, models) -> ModelGroup(name, models) }
    if (words.isNotEmpty() || choices.size <= LONG) return groups
    val latest = recent.mapNotNull { value -> choices.firstOrNull { it.value == value } }
    return if (latest.isEmpty()) groups else listOf(ModelGroup(null, latest, isRecent = true)) + groups
}

/** The settings that the agent of [session] offers. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun AgentSheet(
    workbench: Workbench,
    agents: Agents,
    session: AgentSession,
    picking: Picking,
    onClose: () -> Unit,
) {
    val options = session.transcript.options.filter { it.isAboutModel == (picking == Picking.Model) }
    val model = options.firstOrNull { it.category == "model" }
    // The list of models scrolls by itself.
    val scrolling = if (model == null) Modifier.verticalScroll(rememberScrollState()) else Modifier
    ModalBottomSheet(onDismissRequest = onClose) {
        Column(Modifier.fillMaxWidth().then(scrolling).navigationBarsPadding()) {
            Text(
                text = stringResource(if (picking == Picking.Model) R.string.model else R.string.agent_settings),
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp).semantics { heading() },
                color = LaceTheme.colors["foreground"],
                fontWeight = FontWeight.Medium,
            )
            for (option in options) {
                if (option === model) continue
                val set = { value: Any -> agents.setOption(session, option.id, value) }
                when {
                    option.isSwitch -> SwitchRow(option) { set(it) }
                    option.choices.none { it.description != null } -> ChoiceChips(option) { set(it) }
                    else -> ChoiceList(option) { set(it) }
                }
            }
            if (model != null) {
                ModelList(model, workbench.state.models) { value ->
                    onClose()
                    if (value == model.current) return@ModelList
                    workbench.onModelChosen(value)
                    agents.setOption(session, model.id, value)
                }
            }
        }
    }
}

@Composable
private fun Label(text: String) {
    Text(
        text = text,
        modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 4.dp),
        color = LaceTheme.colors["descriptionForeground"],
        fontSize = 12.sp,
    )
}

@Composable
private fun SwitchRow(option: AgentOption, onSet: (Boolean) -> Unit) {
    val isOn = option.current == "true"
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .toggleable(isOn, role = Role.Switch, onValueChange = onSet)
            .heightIn(min = 48.dp)
            .padding(horizontal = 16.dp, vertical = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(16.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(visible(option.name), Modifier.weight(1f), color = LaceTheme.colors["foreground"])
        Switch(checked = isOn, onCheckedChange = null)
    }
}

/** Short choices stand side by side. */
@Composable
private fun ChoiceChips(option: AgentOption, onPick: (String) -> Unit) {
    val colors = LaceTheme.colors
    val shape = MaterialTheme.shapes.small
    Label(visible(option.name))
    Row(
        modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 16.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        for (choice in option.choices) {
            val isChosen = choice.value == option.current
            Box(
                modifier = Modifier
                    .clip(shape)
                    .selectable(isChosen, role = Role.RadioButton) { if (!isChosen) onPick(choice.value) }
                    .then(
                        if (isChosen) {
                            Modifier.background(colors["button.background"], shape)
                        } else {
                            Modifier.border(1.dp, colors["input.border"], shape)
                        },
                    )
                    .heightIn(min = 48.dp)
                    .padding(horizontal = 16.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = visible(choice.name),
                    color = colors[if (isChosen) "button.foreground" else "foreground"],
                    fontSize = 13.sp,
                )
            }
        }
    }
}

@Composable
private fun ChoiceList(option: AgentOption, onPick: (String) -> Unit) {
    Label(visible(option.name))
    Column {
        for (choice in option.choices) {
            val isChosen = choice.value == option.current
            ChoiceRow(choice, isChosen) { if (!isChosen) onPick(choice.value) }
        }
    }
}

@Composable
private fun ModelList(option: AgentOption, recent: List<String>, onPick: (String) -> Unit) {
    var filter by remember { mutableStateOf(TextFieldValue()) }
    val groups = remember(option.choices, recent, filter.text) { modelGroups(option.choices, recent, filter.text) }
    if (option.choices.size > LONG) {
        QueryField(
            value = filter,
            label = R.string.search_models,
            onValueChange = { filter = it },
            onEnter = { groups.singleOrNull()?.choices?.singleOrNull()?.let { onPick(it.value) } },
            onKey = { false },
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
        )
    }
    LazyColumn(Modifier.fillMaxWidth().heightIn(max = 420.dp)) {
        for (group in groups) {
            val name = group.name
            if (group.isRecent || name != null) {
                item { Label(if (group.isRecent) stringResource(R.string.recent) else visible(name.orEmpty())) }
            }
            items(group.choices) { choice -> ChoiceRow(choice, choice.value == option.current) { onPick(choice.value) } }
        }
    }
}

@Composable
private fun ChoiceRow(choice: Choice, isChosen: Boolean, onPick: () -> Unit) {
    val colors = LaceTheme.colors
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 4.dp)
            .clip(MaterialTheme.shapes.small)
            .selectable(isChosen, role = Role.RadioButton, onClick = onPick)
            .heightIn(min = 48.dp)
            .padding(horizontal = 12.dp, vertical = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(visible(choice.name), color = colors["foreground"])
            choice.description?.takeIf { it.isNotBlank() }?.let {
                Text(visibleProse(it), color = colors["descriptionForeground"], fontSize = 12.sp)
            }
        }
        if (isChosen) Glyph(Codicon.Check)
    }
}
