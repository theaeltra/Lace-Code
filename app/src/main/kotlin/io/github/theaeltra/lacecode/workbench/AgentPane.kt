package io.github.theaeltra.lacecode.workbench

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.theaeltra.lacecode.R
import io.github.theaeltra.lacecode.agent.AgentOption
import io.github.theaeltra.lacecode.agent.AgentRequest
import io.github.theaeltra.lacecode.agent.AgentState
import io.github.theaeltra.lacecode.agent.AgentText
import io.github.theaeltra.lacecode.agent.Changes
import io.github.theaeltra.lacecode.agent.FileContext
import io.github.theaeltra.lacecode.agent.Note
import io.github.theaeltra.lacecode.agent.Plan
import io.github.theaeltra.lacecode.agent.ToolCall
import io.github.theaeltra.lacecode.agent.TurnEnd
import io.github.theaeltra.lacecode.agent.Unrecorded
import io.github.theaeltra.lacecode.agent.UserMessage
import io.github.theaeltra.lacecode.agent.knownAgent
import io.github.theaeltra.lacecode.agent.mentionAt
import io.github.theaeltra.lacecode.agent.visible
import io.github.theaeltra.lacecode.agent.visibleProse
import io.github.theaeltra.lacecode.host.FoundFile
import io.github.theaeltra.lacecode.host.HostException
import io.github.theaeltra.lacecode.host.HostText
import io.github.theaeltra.lacecode.theme.LaceTheme
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** Conversations with coding agents in this project. */
@Composable
internal fun AgentPane(workbench: Workbench, project: Project, modifier: Modifier = Modifier) {
    val agents = project.agents
    Column(modifier.fillMaxHeight().background(LaceTheme.colors["sideBar.background"])) {
        Header(workbench, agents)
        if (!workbench.hasRoom || workbench.keptHost != null) OldHostBanner(workbench, mayHide = false)
        when {
            !workbench.state.trusts(project.root) -> Lead(R.string.agent_needs_trust, R.string.trust_folder) {
                workbench.trust(project.root)
            }
            agents.isListed -> SessionList(agents)
            else -> key(agents.active) { Conversation(workbench, project, agents.active) }
        }
    }
}

@Composable
private fun Lead(text: Int, action: Int, onAction: () -> Unit) {
    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(stringResource(text), color = LaceTheme.colors["descriptionForeground"])
        PanelButton(action, onClick = onAction)
    }
}

@Composable
private fun titleOf(session: AgentSession) =
    session.title?.takeIf { it.isNotBlank() }?.let(::visible) ?: stringResource(R.string.new_session)

@Composable
private fun Header(workbench: Workbench, agents: Agents) {
    val session = agents.active
    val isListed = agents.isListed
    var isMenuOpen by remember { mutableStateOf(false) }
    var isDeleting by remember { mutableStateOf(false) }
    Row(verticalAlignment = Alignment.CenterVertically) {
        if (isListed) IconAction(Codicon.ArrowLeft, R.string.back) { agents.closeList() }
        Text(
            text = if (isListed) stringResource(R.string.all_sessions) else titleOf(session),
            modifier = Modifier.weight(1f).padding(start = if (isListed) 0.dp else 16.dp),
            color = LaceTheme.colors["foreground"],
            fontWeight = FontWeight.Medium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        IconAction(Codicon.Add, R.string.new_session, width = 40.dp) { agents.start() }
        if (!isListed) IconAction(Codicon.History, R.string.all_sessions, width = 40.dp) { agents.showList() }
        Box {
            IconAction(Codicon.More, R.string.more) { isMenuOpen = true }
            DropdownMenu(expanded = isMenuOpen, onDismissRequest = { isMenuOpen = false }) {
                @Composable
                fun Entry(label: Int, run: () -> Unit) = DropdownMenuItem(
                    text = { Text(stringResource(label)) },
                    onClick = {
                        isMenuOpen = false
                        run()
                    },
                )
                if (!isListed && !session.isNew) {
                    val state = session.transcript.state
                    if (state == AgentState.Ready || state == AgentState.Starting) {
                        Entry(R.string.stop_agent) { agents.stop(session) }
                    }
                    Entry(R.string.delete_session) { isDeleting = true }
                }
                Entry(R.string.choose_agent) { workbench.isAgentOpen = true }
                Entry(R.string.api_keys) { workbench.isKeysOpen = true }
                Entry(R.string.open_agent) { workbench.openAgent() }
            }
        }
        IconAction(Codicon.Close, R.string.close) { agents.isOpen = false }
    }
    if (isDeleting) DeleteDialog(agents, session) { isDeleting = false }
}

@Composable
private fun DeleteDialog(agents: Agents, session: AgentSession, onClose: () -> Unit) {
    AlertDialog(
        onDismissRequest = onClose,
        title = { Text(stringResource(R.string.delete_session_question)) },
        text = { Text(stringResource(R.string.delete_session_explained)) },
        confirmButton = {
            TextAction(R.string.delete) {
                onClose()
                agents.delete(session)
            }
        },
        dismissButton = { TextAction(R.string.cancel, onClick = onClose) },
    )
}

@Composable
private fun SessionList(agents: Agents) {
    var deleting by remember { mutableStateOf<AgentSession?>(null) }
    val colors = LaceTheme.colors
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(bottom = 48.dp)) {
        if (agents.sessions.isEmpty()) {
            item(key = "empty") {
                Text(
                    text = stringResource(R.string.no_sessions),
                    modifier = Modifier.padding(16.dp),
                    color = colors["descriptionForeground"],
                )
            }
        }
        items(agents.sessions, key = { it.id }) { session ->
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 4.dp)
                    .clip(MaterialTheme.shapes.small)
                    .clickable(role = Role.Button) { agents.open(session) }
                    .heightIn(min = 56.dp)
                    .padding(start = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f)) {
                    Text(titleOf(session), color = colors["foreground"], maxLines = 1, overflow = TextOverflow.Ellipsis)
                    val state = when {
                        session.isWaiting -> R.string.agent_waits
                        session.isRunning -> R.string.agent_works
                        else -> null
                    }
                    Text(
                        text = state?.let { stringResource(it) } ?: visible(session.entry.command.joinToString(" ")),
                        color = colors[if (session.isWaiting) "editorWarning.foreground" else "descriptionForeground"],
                        fontSize = 12.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                IconAction(Codicon.Trash, R.string.delete_session) { deleting = session }
            }
        }
    }
    deleting?.let { DeleteDialog(agents, it) { deleting = null } }
}

/** The number of the newest entry that the list has followed. No state, because nothing is drawn from it. */
private class Followed(var key: Long? = null)

@Composable
private fun ColumnScope.Conversation(workbench: Workbench, project: Project, session: AgentSession) {
    val agents = project.agents
    val transcript = session.transcript
    val place = remember(project, workbench.state.home) {
        AgentPlace(project.root, workbench.state.home, workbench::openLinkOfAgent, workbench::refuseLink)
    }
    val reader = remember { AgentRows() }
    val rows by remember { derivedStateOf { reader.of(transcript.items).asReversed() } }
    val list = rememberLazyListState()
    val scope = rememberCoroutineScope()

    val newest = transcript.items.lastOrNull()?.key
    val followed = remember { Followed() }
    SideEffect {
        if (newest == followed.key) return@SideEffect
        val isAtEnd = list.firstVisibleItemIndex == 0 && list.firstVisibleItemScrollOffset < 100
        if (followed.key == null || isAtEnd) list.requestScrollToItem(0)
        followed.key = newest
    }

    // The host repeats the message as soon as the turn runs.
    val pending = session.pending?.takeIf { !session.isRunning }
    val isEmpty = pending == null && rows.isEmpty() && (session.isNew || session.isLoaded)
    Box(Modifier.fillMaxWidth().weight(1f)) {
        // Not below the list, which would take the taps.
        if (isEmpty) return@Box Welcome(workbench, agents, session)
        // The list starts at its end, so new text does not move what is being read above it.
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            state = list,
            reverseLayout = true,
            contentPadding = PaddingValues(vertical = 8.dp),
        ) {
            if (pending != null) item(key = "pending") { UserRow(UserMessage(-1, pending, emptyList())) }
            items(rows, key = { it.key }, contentType = { it::class }) { row ->
                when (row) {
                    is AgentRow.Part -> MessageBlock(row.block, place)
                    is AgentRow.Entry -> when (val item = row.item) {
                        is UserMessage -> UserRow(item)
                        is AgentText -> ThoughtRow(item)
                        is ToolCall -> ToolRow(item, place)
                        is Plan -> PlanRow(item)
                        is AgentRequest -> RequestRow(agents, session, item, place)
                        is Note -> NoteRow(item)
                        is TurnEnd -> TurnEndRow(item)
                        is Unrecorded -> UnrecordedRow(item)
                        is Changes -> ChangesRow(agents, session, item) { file ->
                            workbench.reviewTurn(session, item.turn, file)
                        }
                    }
                }
            }
        }
        val isAway by remember { derivedStateOf { list.firstVisibleItemIndex > 1 } }
        if (isAway) {
            IconAction(
                icon = Codicon.ArrowDown,
                label = R.string.go_to_end,
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .padding(12.dp)
                    .background(LaceTheme.colors["button.secondaryBackground"], MaterialTheme.shapes.medium),
            ) { scope.launch { list.scrollToItem(0) } }
        }
    }
    val hidden by remember {
        derivedStateOf {
            val open = transcript.waiting.firstOrNull()?.key?.toString()
            open?.takeIf { key -> list.layoutInfo.visibleItemsInfo.none { it.key == key } }
        }
    }
    hidden?.let { key ->
        TextAction(R.string.agent_waits, Modifier.fillMaxWidth()) {
            val index = rows.indexOfFirst { it.key == key }
            if (index >= 0) scope.launch { list.animateScrollToItem(index) }
        }
    }
    StatusRow(workbench, agents, session)
    Composer(workbench, project, session) { list.requestScrollToItem(0) }
}

/** Shown until the first message. A suggestion only fills the input. */
@Composable
private fun Welcome(workbench: Workbench, agents: Agents, session: AgentSession) {
    val colors = LaceTheme.colors
    val file = workbench.activeFile
    val suggestions = if (file != null) {
        listOf(R.string.suggest_explain_file, R.string.suggest_fix_file, R.string.suggest_test_file)
    } else {
        listOf(R.string.suggest_explain_project, R.string.suggest_improve_project)
    }
    Column(
        modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(24.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp, Alignment.CenterVertically),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Glyph(Codicon.Sparkle, size = 40.dp, color = colors["descriptionForeground"])
        Text(
            text = stringResource(R.string.agent_welcome),
            color = colors["foreground"],
            fontSize = 18.sp,
            fontWeight = FontWeight.Medium,
            textAlign = TextAlign.Center,
        )
        Text(
            text = stringResource(R.string.agent_explained),
            color = colors["descriptionForeground"],
            fontSize = 12.sp,
            textAlign = TextAlign.Center,
        )
        for (suggestion in suggestions) {
            val text = stringResource(suggestion)
            Box(
                modifier = Modifier
                    .border(1.dp, colors["input.border"], MaterialTheme.shapes.small)
                    .clickable(role = Role.Button) {
                        if (file != null) agents.attach(FileContext(file.path))
                        session.draft = TextFieldValue(text, TextRange(text.length))
                        agents.prepare(session)
                    }
                    .heightIn(min = 48.dp)
                    .padding(horizontal = 16.dp, vertical = 12.dp),
                contentAlignment = Alignment.Center,
            ) { Text(text, color = colors["textLink.foreground"], textAlign = TextAlign.Center) }
        }
    }
}

@Composable
private fun Picker(name: String, value: String, isEnabled: Boolean, hasList: Boolean, onClick: () -> Unit) {
    val colors = LaceTheme.colors
    Row(
        modifier = Modifier
            .clickable(enabled = isEnabled, role = Role.Button, onClick = onClick)
            .semantics { contentDescription = "$name: $value" }
            .heightIn(min = 48.dp)
            .padding(horizontal = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(2.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = value,
            modifier = Modifier.widthIn(max = 160.dp),
            color = colors["descriptionForeground"],
            fontSize = 12.sp,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        if (hasList) Glyph(Codicon.ChevronDown, size = 12.dp, color = colors["descriptionForeground"])
    }
}

/** The agent, and the settings that it offers, such as its model and mode. */
@Composable
private fun Pickers(workbench: Workbench, agents: Agents, session: AgentSession, modifier: Modifier) {
    val transcript = session.transcript
    var picking by remember { mutableStateOf<String?>(null) }
    Row(modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        val command = if (session.isNew) agents.nextCommand else session.entry.command
        val hasBegun = session.isSending || session.hasBegun || !session.isNew && !session.isLoaded
        val agent = transcript.agentName ?: knownAgent(command)?.name ?: command.firstOrNull().orEmpty()
        Picker(stringResource(R.string.agent), visible(agent), isEnabled = !hasBegun, hasList = !hasBegun) {
            workbench.isAgentOpen = true
        }
        for (option in transcript.options) {
            val name = visible(option.name)
            val value = if (option.isSwitch) {
                name + ": " + stringResource(
                    if (option.current == "true") R.string.switched_on else R.string.switched_off,
                )
            } else {
                visible(option.currentName)
            }
            Picker(name, value, isEnabled = transcript.state == AgentState.Ready, hasList = !option.isSwitch) {
                if (option.isSwitch) {
                    agents.setOption(session, option.id, option.current != "true")
                } else {
                    picking = option.id
                }
            }
        }
    }
    transcript.options.firstOrNull { it.id == picking }?.let { option ->
        OptionDialog(option, onClose = { picking = null }) { agents.setOption(session, option.id, it) }
    }
}

@Composable
private fun OptionDialog(option: AgentOption, onClose: () -> Unit, onPick: (String) -> Unit) {
    var filter by remember { mutableStateOf(TextFieldValue()) }
    val words = filter.text.split(' ').filter { it.isNotEmpty() }
    val found = remember(option, filter.text) {
        option.choices.filter { choice ->
            words.all { word ->
                choice.name.contains(word, ignoreCase = true) || choice.value.contains(word, ignoreCase = true) ||
                    choice.group?.contains(word, ignoreCase = true) == true
            }
        }
    }
    val pick = { value: String ->
        onClose()
        if (value != option.current) onPick(value)
    }
    val colors = LaceTheme.colors
    AlertDialog(
        onDismissRequest = onClose,
        title = { Text(visible(option.name)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (option.choices.size > 8) {
                    QueryField(
                        value = filter,
                        label = R.string.filter_choices,
                        onValueChange = { filter = it },
                        onEnter = { found.singleOrNull()?.let { pick(it.value) } },
                        onKey = { false },
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                LazyColumn(Modifier.fillMaxWidth().heightIn(max = 400.dp)) {
                    items(found) { choice ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable(role = Role.Button) { pick(choice.value) }
                                .heightIn(min = 48.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(Modifier.weight(1f)) {
                                Text(visible(choice.name), color = colors["foreground"])
                                choice.group?.let {
                                    Text(visible(it), color = colors["descriptionForeground"], fontSize = 12.sp)
                                }
                            }
                            if (choice.value == option.current) Glyph(Codicon.Check, stringResource(R.string.chosen))
                        }
                    }
                }
            }
        },
        confirmButton = { TextAction(R.string.cancel, onClick = onClose) },
    )
}

/** What the agent is doing, or why it does nothing and what helps. */
@Composable
private fun StatusRow(workbench: Workbench, agents: Agents, session: AgentSession) {
    val transcript = session.transcript
    val colors = LaceTheme.colors
    if (!session.isLoaded) {
        if (session.isSending) {
            Text(
                text = stringResource(R.string.agent_starts),
                modifier = Modifier.padding(horizontal = 16.dp),
                color = colors["descriptionForeground"],
                fontSize = 12.sp,
            )
        }
        return
    }
    val state = if (session.isWaking && transcript.state != AgentState.Ready) AgentState.Starting else transcript.state
    val hasKeys = workbench.services.all.isNotEmpty()
    val text = when (state) {
        AgentState.Starting -> R.string.agent_starts
        AgentState.Ready -> if (session.isRunning) R.string.agent_works else null
        AgentState.Stopped -> when (transcript.code) {
            "not_reacting" -> R.string.turn_not_reacting
            "ended" -> R.string.turn_agent_ended
            else -> R.string.agent_is_stopped
        }
        AgentState.Failed -> when (transcript.code) {
            "tool_missing" -> R.string.agent_missing
            "auth_required" -> when {
                !session.isBuiltIn -> R.string.agent_needs_sign_in
                hasKeys -> R.string.agent_key_failed
                else -> R.string.agent_needs_key
            }
            "cannot_resume" -> R.string.agent_cannot_resume
            else -> R.string.agent_did_not_start
        }
    }
    val used = transcript.contextUsed?.let { (it * 100).toInt() }
    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp)) {
        if (text != null || used != null) {
            Text(
                text = listOfNotNull(
                    text?.let { stringResource(it) },
                    used?.let { stringResource(R.string.context_used, it) },
                ).joinToString("  "),
                color = colors[if (state == AgentState.Failed) "errorForeground" else "descriptionForeground"],
                fontSize = 12.sp,
            )
        }
        if (state != AgentState.Failed) return@Column
        if (session.isBuiltIn && transcript.code == "auth_required") {
            if (hasKeys) transcript.stateMessage?.let { ScrollingCode(visible(it)) }
            Row {
                TextAction(R.string.enter_api_key) { workbench.isKeysOpen = true }
                if (hasKeys) TextAction(R.string.try_again) { agents.resume(session) }
            }
            return@Column
        }
        transcript.stateMessage?.takeIf { it.isNotBlank() }?.let { ScrollingCode(visible(it)) }
        val known = knownAgent(session.entry.command)
        known?.install?.takeIf { transcript.code == "tool_missing" }?.let { line ->
            TextAction(R.string.install_in_terminal) { agents.runInTerminal(line) }
        }
        known?.signIn?.takeIf { transcript.code == "auth_required" }?.let { line ->
            TextAction(R.string.sign_in_in_terminal) { agents.runInTerminal(line) }
        }
        for (method in transcript.signIns) {
            method.description?.let {
                Text(visibleProse(it), color = colors["descriptionForeground"], fontSize = 12.sp)
            }
            Text(
                text = visible(method.name),
                modifier = Modifier
                    .clickable(role = Role.Button) { agents.signIn(session, method) }
                    .heightIn(min = 48.dp)
                    .padding(vertical = 14.dp),
                color = colors["textLink.foreground"],
            )
        }
        TextAction(R.string.try_again) { agents.resume(session) }
    }
}

@Composable
private fun Composer(workbench: Workbench, project: Project, session: AgentSession, onSent: () -> Unit) {
    val agents = project.agents
    val colors = LaceTheme.colors
    val draft = session.draft
    val isBusy = session.isRunning || session.isSending
    val name = stringResource(R.string.ask_agent)
    val send = {
        onSent()
        agents.send(session)
    }
    CommandList(session)
    FileList(workbench, project, session)
    Column(
        Modifier
            .fillMaxWidth()
            .padding(8.dp)
            .border(1.dp, colors["input.border"], MaterialTheme.shapes.medium)
            .background(colors["input.background"], MaterialTheme.shapes.medium),
    ) {
        ContextChips(agents)
        BasicTextField(
            value = draft,
            onValueChange = {
                session.draft = it
                if (it.text.isNotBlank()) agents.prepare(session)
            },
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 12.dp, end = 12.dp, top = 12.dp, bottom = 4.dp)
                .onPreviewKeyEvent { event ->
                    val isSend = event.isCtrlPressed && event.key == Key.Enter
                    if (isSend && event.type == KeyEventType.KeyDown && !isBusy) send()
                    isSend
                }
                .semantics { contentDescription = name },
            textStyle = TextStyle(color = colors["input.foreground"], fontSize = 14.sp),
            cursorBrush = SolidColor(colors["editorCursor.foreground"]),
            minLines = 2,
            maxLines = 8,
            decorationBox = { field ->
                Box {
                    if (draft.text.isEmpty()) Text(name, color = colors["descriptionForeground"], maxLines = 1)
                    field()
                }
            },
        )
        Row(verticalAlignment = Alignment.CenterVertically) {
            AddContext(workbench, session)
            Pickers(workbench, agents, session, Modifier.weight(1f))
            if (isBusy) {
                IconAction(Codicon.Stop, R.string.stop, color = colors["errorForeground"]) { agents.cancel(session) }
            } else {
                val canSend = draft.text.isNotBlank()
                IconAction(
                    icon = Codicon.Send,
                    label = R.string.send,
                    enabled = canSend,
                    color = colors[if (canSend) "textLink.foreground" else "descriptionForeground"],
                    onClick = send,
                )
            }
        }
    }
}

/** The commands of the agent, while the name of one is being typed. */
@Composable
private fun CommandList(session: AgentSession) {
    val typed = session.draft.text
    if (!typed.startsWith('/') || typed.any { it.isWhitespace() }) return
    val found = session.transcript.commands.filter { it.name.startsWith(typed.drop(1), ignoreCase = true) }
    if (found.isEmpty()) return
    val colors = LaceTheme.colors
    LazyColumn(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp)
            .background(colors["editorWidget.background"], MaterialTheme.shapes.small)
            .heightIn(max = 200.dp),
    ) {
        items(found) { command ->
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable(role = Role.Button) {
                        val text = "/${command.name} "
                        session.draft = TextFieldValue(text, TextRange(text.length))
                    }
                    .heightIn(min = 48.dp)
                    .padding(horizontal = 12.dp, vertical = 4.dp),
                verticalArrangement = Arrangement.Center,
            ) {
                Text("/" + visible(command.name), color = colors["foreground"])
                if (command.description.isNotBlank()) {
                    Text(
                        text = visibleProse(command.description),
                        color = colors["descriptionForeground"],
                        fontSize = 12.sp,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}

/** What goes with the next message. */
@Composable
private fun ContextChips(agents: Agents) {
    if (agents.context.isEmpty()) return
    val colors = LaceTheme.colors
    Row(
        modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 12.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        for (item in agents.context) {
            Row(
                modifier = Modifier
                    .border(1.dp, colors["input.border"], MaterialTheme.shapes.small)
                    .padding(start = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = visible(item.name),
                    modifier = Modifier.widthIn(max = 200.dp),
                    color = colors["foreground"],
                    fontSize = 12.sp,
                    maxLines = 1,
                    overflow = TextOverflow.StartEllipsis,
                )
                IconAction(Codicon.Close, R.string.remove_context, width = 40.dp) { agents.detach(item) }
            }
        }
    }
}

@Composable
private fun AddContext(workbench: Workbench, session: AgentSession) {
    var isOpen by remember { mutableStateOf(false) }
    Box {
        IconAction(Codicon.Add, R.string.add_context, width = 40.dp) { isOpen = true }
        DropdownMenu(expanded = isOpen, onDismissRequest = { isOpen = false }) {
            val entry = @Composable { label: Int, isEnabled: Boolean, run: () -> Unit ->
                DropdownMenuItem(
                    text = { Text(stringResource(label)) },
                    onClick = {
                        isOpen = false
                        run()
                    },
                    enabled = isEnabled,
                )
            }
            entry(R.string.context_file, workbench.activeFile != null, workbench::askAgentAboutFile)
            entry(R.string.context_selection, workbench.hasEditorSelection, workbench::askAgentAboutSelection)
            entry(R.string.context_terminal, workbench.hasTerminalSelection, workbench::askAgentAboutTerminal)
            entry(R.string.context_image, session.transcript.takesImages) {
                workbench.transfers.system?.pickImages()
            }
        }
    }
}

/** Files of the project, while a name is being typed after an `@`. */
@Composable
private fun FileList(workbench: Workbench, project: Project, session: AgentSession) {
    val draft = session.draft
    val mention = if (draft.selection.collapsed) mentionAt(draft.text, draft.selection.end) else null
    if (mention == null) return
    var found by remember { mutableStateOf(emptyList<FoundFile>()) }
    var isListed by remember { mutableStateOf(false) }
    LaunchedEffect(mention.query) {
        delay(100)
        try {
            found = workbench.host.search.files(project.root, mention.query, 30, refresh = !isListed)
            isListed = true
        } catch (_: HostException) {
            found = emptyList()
        }
    }
    if (found.isEmpty()) return
    val colors = LaceTheme.colors
    LazyColumn(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp)
            .background(colors["editorWidget.background"], MaterialTheme.shapes.small)
            .heightIn(max = 200.dp),
    ) {
        items(found) { file ->
            val shown = HostText.display(file.path.relativeTo(project.root))
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable(role = Role.Button) {
                        val before = draft.text.substring(0, mention.start) + "@$shown "
                        val after = draft.text.substring(draft.selection.end)
                        session.draft = TextFieldValue(before + after, TextRange(before.length))
                        project.agents.attach(FileContext(file.path))
                    }
                    .heightIn(min = 48.dp)
                    .padding(horizontal = 12.dp, vertical = 4.dp),
                contentAlignment = Alignment.CenterStart,
            ) {
                Text(
                    text = visible(shown),
                    color = colors["foreground"],
                    maxLines = 1,
                    overflow = TextOverflow.StartEllipsis,
                )
            }
        }
    }
}
