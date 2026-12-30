package io.github.theaeltra.lacecode.workbench

import androidx.annotation.StringRes
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.theaeltra.lacecode.R
import io.github.theaeltra.lacecode.agent.AgentRequest
import io.github.theaeltra.lacecode.agent.Answer
import io.github.theaeltra.lacecode.agent.Field
import io.github.theaeltra.lacecode.agent.FieldType
import io.github.theaeltra.lacecode.agent.Permission
import io.github.theaeltra.lacecode.agent.PermissionOption
import io.github.theaeltra.lacecode.agent.Question
import io.github.theaeltra.lacecode.agent.ToolKind
import io.github.theaeltra.lacecode.agent.Warning
import io.github.theaeltra.lacecode.agent.formAnswer
import io.github.theaeltra.lacecode.agent.startValues
import io.github.theaeltra.lacecode.agent.visible
import io.github.theaeltra.lacecode.agent.visibleProse
import io.github.theaeltra.lacecode.agent.warnings
import io.github.theaeltra.lacecode.theme.LaceTheme
import kotlinx.coroutines.delay

/** A tap meant for what was at this place a moment ago must not answer. */
private const val GUARD_MS = 500L

@Composable
internal fun RequestRow(agents: Agents, session: AgentSession, request: AgentRequest, place: AgentPlace) {
    val answer = request.answer
    when (request) {
        is Permission -> if (answer != null) {
            AnsweredRow(answer, permissionQuestion(request))
        } else {
            PermissionCard(agents, session, request, place)
        }
        is Question -> if (answer != null) {
            AnsweredRow(answer, R.string.agent_asks)
        } else {
            QuestionCard(agents, session, request)
        }
    }
}

@Composable
private fun AnsweredRow(answer: Answer, @StringRes question: Int) {
    val choice = when (val choice = answer.choice) {
        null -> stringResource(R.string.request_withdrawn)
        "accept" -> stringResource(R.string.answer_sent)
        "decline" -> stringResource(R.string.answer_declined)
        "cancel" -> stringResource(R.string.request_withdrawn)
        else -> visible(choice)
    }
    Row(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Glyph(Codicon.Question)
        Text(
            text = stringResource(question) + " " + choice,
            modifier = Modifier.weight(1f).padding(start = 8.dp),
            color = LaceTheme.colors["descriptionForeground"],
            fontSize = 13.sp,
        )
    }
}

@StringRes
private fun permissionQuestion(permission: Permission): Int = when (permission.tool.kind) {
    ToolKind.Read -> R.string.allow_read
    ToolKind.Edit -> R.string.allow_edit
    ToolKind.Delete -> R.string.allow_delete
    ToolKind.Move -> R.string.allow_move
    ToolKind.Execute -> R.string.allow_run
    ToolKind.Fetch -> R.string.allow_fetch
    else -> if (permission.tool.command != null) R.string.allow_run else R.string.allow_other
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun PermissionCard(agents: Agents, session: AgentSession, permission: Permission, place: AgentPlace) {
    val tool = permission.tool
    var isGuarded by remember { mutableStateOf(true) }
    LaunchedEffect(Unit) {
        delay(GUARD_MS)
        isGuarded = false
    }
    val found = remember(tool, place) { warnings(tool.paths, tool.command, place.root, place.home) }
    Card {
        Text(
            text = stringResource(permissionQuestion(permission)),
            color = LaceTheme.colors["foreground"],
            fontWeight = FontWeight.Medium,
        )
        // The details show a command in full.
        if (tool.title.isNotBlank() && tool.title != tool.command) {
            Text(
                text = visible(tool.title),
                color = LaceTheme.colors["descriptionForeground"],
                fontSize = 12.sp,
            )
        }
        ToolDetails(tool, place)
        for (warning in found) WarningRow(warning)
        FlowRow(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(12.dp, Alignment.End),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            // Many buttons of different widths are hard to read side by side.
            val width = if (permission.options.size > 3) Modifier.fillMaxWidth() else Modifier
            for (option in inOrder(permission.options)) {
                OutlinedButton(
                    onClick = { agents.choose(session, permission, option) },
                    modifier = width.heightIn(min = 48.dp),
                    enabled = !isGuarded && session.answering == null,
                    shape = MaterialTheme.shapes.small,
                ) { Text(visible(option.name)) }
            }
        }
        if (permission.options.isEmpty()) {
            Text(stringResource(R.string.no_options_given), color = LaceTheme.colors["errorForeground"])
        }
    }
}

/** Refusing first, then what lasts, then what counts once. */
internal fun inOrder(options: List<PermissionOption>) = options.sortedBy { option ->
    when {
        option.isAllowing == false -> 0
        option.isLasting == true -> 1
        else -> 2
    }
}

@Composable
private fun WarningRow(warning: Warning) {
    val text = when (warning) {
        Warning.Outside -> R.string.warning_outside
        Warning.GitSettings -> R.string.warning_git
        Warning.ShellStartup -> R.string.warning_shell
        Warning.AgentSettings -> R.string.warning_agent
        Warning.TermuxSettings -> R.string.warning_termux
    }
    Row {
        Glyph(Codicon.Warning, color = LaceTheme.colors["editorWarning.foreground"])
        Text(
            text = stringResource(text),
            modifier = Modifier.weight(1f).padding(start = 8.dp),
            color = LaceTheme.colors["foreground"],
            fontSize = 13.sp,
        )
    }
}

@Composable
private fun QuestionCard(agents: Agents, session: AgentSession, question: Question) {
    val fields = question.fields
    var values by remember { mutableStateOf(startValues(fields)) }
    var isGuarded by remember { mutableStateOf(true) }
    LaunchedEffect(Unit) {
        delay(GUARD_MS)
        isGuarded = false
    }
    val answer = remember(fields, values) { formAnswer(fields, values) }
    val isFree = !isGuarded && session.answering == null
    Card {
        Text(stringResource(R.string.agent_asks), color = LaceTheme.colors["foreground"], fontWeight = FontWeight.Medium)
        Text(visibleProse(question.message), color = LaceTheme.colors["foreground"])
        for (field in fields) {
            FieldRow(field, values[field.name]) { values = values + (field.name to it) }
        }
        Row(Modifier.align(Alignment.End), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            TextAction(R.string.decline, enabled = isFree) { agents.reply(session, question, null) }
            PanelButton(R.string.send_answer, enabled = isFree && answer != null) {
                agents.reply(session, question, answer)
            }
        }
    }
}

@Composable
private fun FieldRow(field: Field, value: Any?, onChange: (Any) -> Unit) {
    val colors = LaceTheme.colors
    val title = visibleProse(field.title) + if (field.isRequired) " *" else ""
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        if (field.type != FieldType.Switch) Text(title, color = colors["foreground"], fontSize = 13.sp)
        field.description?.let {
            Text(visibleProse(it), color = colors["descriptionForeground"], fontSize = 12.sp)
        }
        when (field.type) {
            FieldType.Switch -> {
                val isOn = value == true
                ChoiceRow(title, Modifier.toggleable(isOn, role = Role.Checkbox) { onChange(it) }) {
                    Checkbox(checked = isOn, onCheckedChange = null)
                }
            }
            FieldType.Choice -> for (choice in field.choices) {
                val isChosen = value == choice.value
                ChoiceRow(
                    choice.name,
                    Modifier.selectable(isChosen, role = Role.RadioButton) { onChange(choice.value) },
                ) { RadioButton(selected = isChosen, onClick = null) }
            }
            FieldType.Choices -> {
                val chosen = (value as? List<*>).orEmpty()
                for (choice in field.choices) {
                    val isChosen = choice.value in chosen
                    ChoiceRow(
                        choice.name,
                        Modifier.toggleable(isChosen, role = Role.Checkbox) { isAdded ->
                            onChange(if (isAdded) chosen + choice.value else chosen - choice.value)
                        },
                    ) { Checkbox(checked = isChosen, onCheckedChange = null) }
                }
            }
            FieldType.Text, FieldType.Number, FieldType.Integer -> BasicTextField(
                value = value as? String ?: "",
                onValueChange = onChange,
                modifier = Modifier
                    .fillMaxWidth()
                    .border(1.dp, colors["input.border"], MaterialTheme.shapes.small)
                    .background(colors["input.background"], MaterialTheme.shapes.small)
                    .padding(12.dp)
                    .semantics { contentDescription = title },
                textStyle = TextStyle(color = colors["input.foreground"], fontSize = 14.sp),
                cursorBrush = SolidColor(colors["editorCursor.foreground"]),
                maxLines = 4,
                keyboardOptions = KeyboardOptions(
                    keyboardType = when (field.type) {
                        FieldType.Integer -> KeyboardType.Number
                        FieldType.Number -> KeyboardType.Decimal
                        else -> KeyboardType.Text
                    },
                ),
            )
        }
    }
}

@Composable
private fun ChoiceRow(name: String, modifier: Modifier, mark: @Composable () -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth().then(modifier).heightIn(min = 48.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        mark()
        Text(visibleProse(name), Modifier.weight(1f), color = LaceTheme.colors["foreground"])
    }
}

@Composable
private fun Card(content: @Composable ColumnScope.() -> Unit) {
    val colors = LaceTheme.colors
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 8.dp)
            .border(1.dp, colors["focusBorder"], MaterialTheme.shapes.medium)
            .background(colors["editorWidget.background"], MaterialTheme.shapes.medium)
            .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
        content = content,
    )
}
