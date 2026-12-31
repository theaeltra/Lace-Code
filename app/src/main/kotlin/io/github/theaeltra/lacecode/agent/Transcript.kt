package io.github.theaeltra.lacecode.agent

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import io.github.theaeltra.lacecode.host.HostText
import java.net.URLDecoder
import org.json.JSONArray
import org.json.JSONObject

/** One thing to do in the browser. [key] is the number of its event, and [at] the time in milliseconds. */
internal class BrowserStep(val key: Long, val at: Long, val params: JSONObject)

/**
 * The conversation with an agent, built from the events that the host stores.
 * Agents may send kinds and fields that Lace does not know. Those are left out.
 */
internal class Transcript {
    private val list = mutableStateListOf<AgentItem>()
    val items: List<AgentItem> get() = list

    var state by mutableStateOf(AgentState.Starting)
        private set
    var code by mutableStateOf<String?>(null)
        private set
    var stateMessage by mutableStateOf<String?>(null)
        private set
    var signIns by mutableStateOf(emptyList<SignIn>())
        private set
    var agentName by mutableStateOf<String?>(null)
        private set
    var takesImages by mutableStateOf(false)
        private set
    var takesFiles by mutableStateOf(false)
        private set
    /** The agent can go back to before a message. */
    var canRewind by mutableStateOf(false)
        private set
    var options by mutableStateOf(emptyList<AgentOption>())
        private set
    var commands by mutableStateOf(emptyList<SlashCommand>())
        private set
    var title by mutableStateOf<String?>(null)
        private set
    var isRunning by mutableStateOf(false)
        private set

    /** When the last turn began, by the clock of the host in milliseconds. */
    var began by mutableLongStateOf(0)
        private set

    /** Share of the context window that is in use, from 0 to 1. */
    var contextUsed by mutableStateOf<Float?>(null)
        private set

    /** What all requests of the conversation used, when the agent tells it. */
    var tokensIn by mutableLongStateOf(0)
        private set
    var tokensOut by mutableLongStateOf(0)
        private set

    /** Number of the newest event. */
    var last by mutableLongStateOf(0)
        private set

    val waiting: List<AgentRequest> get() = list.filterIsInstance<AgentRequest>().filter { it.answer == null }

    private val wanted = LinkedHashMap<Long, BrowserStep>()

    /** What the agent waits for the app to do in the browser. The user has nothing to answer there. */
    val steps: List<BrowserStep> get() = wanted.values.toList()

    private val tools = HashMap<String, Int>()
    private var plan: Int? = null

    /** Text of the last entry while it grows. Joining strings for each word would be slow. */
    private val growing = StringBuilder()
    private var hasGrown = false

    fun apply(events: List<JSONObject>) {
        for (event in events) {
            val number = event.optLong("n")
            if (number <= last) continue
            apply(number, event)
            last = number
        }
        settle()
    }

    private fun apply(number: Long, event: JSONObject) {
        when (event.text("kind")) {
            "state" -> onState(event)
            "agent" -> {
                agentName = event.optJSONObject("info")?.run { text("title") ?: text("name") }
                val capabilities = event.optJSONObject("capabilities")
                val prompts = capabilities?.optJSONObject("promptCapabilities")
                takesImages = prompts?.optBoolean("image") == true
                takesFiles = prompts?.optBoolean("embeddedContext") == true
                canRewind = capabilities?.let(::ownFields)?.optBoolean("rewind") == true
            }
            "options" -> options = optionsOf(event)
            "prompt" -> onPrompt(number, event)
            "update" -> event.optJSONObject("update")?.let { onUpdate(number, it) }
            "request" -> onRequest(number, event)
            "answered" -> onAnswered(event)
            "turn_end" -> onTurnEnd(number, event)
            "rewound" -> onRewound(event.optLong("turn"))
            "changes" -> add(changesOf(number, event))
            "baseline" -> add(Unrecorded(number, event.optJSONObject("error")?.text("message").orEmpty()))
            "fault" -> add(Note(number, NoteLevel.Error, null, event.text("message").orEmpty()))
        }
    }

    private fun onState(event: JSONObject) {
        state = when (event.text("state")) {
            "starting" -> AgentState.Starting
            "ready" -> AgentState.Ready
            "failed" -> AgentState.Failed
            else -> AgentState.Stopped
        }
        code = event.text("code")
        stateMessage = event.text("message")
        signIns = event.objects("auth_methods").mapNotNull { method ->
            val id = method.text("id") ?: return@mapNotNull null
            val args = if (method.text("type") == "terminal") {
                method.optJSONArray("args").items<String>()
            } else {
                null
            }
            SignIn(id, method.text("name") ?: id, method.text("description"), args)
        }
    }

    private fun onPrompt(number: Long, event: JSONObject) {
        val blocks = event.objects("prompt")
        val text = blocks.filter { it.text("type") == "text" }.joinToString("\n") { it.text("text").orEmpty() }
        val attached = blocks.filter { it.text("type") != "text" }.map { StoredContext(nameOf(it), it) }
        // Images are large, so they are only kept when they can be used.
        add(UserMessage(number, text, attached.map { it.name }, if (canRewind) attached else emptyList()))
        tools.clear()
        plan = null
        isRunning = true
        began = event.optLong("at")
    }

    private fun onUpdate(number: Long, update: JSONObject) {
        when (update.text("sessionUpdate")) {
            "agent_message_chunk" -> onText(number, update, isThought = false)
            "agent_thought_chunk" -> onText(number, update, isThought = true)
            "tool_call", "tool_call_update" -> onTool(number, update)
            "plan" -> onPlan(number, update)
            "available_commands_update" -> commands = update.objects("availableCommands").mapNotNull { command ->
                command.text("name")?.let { SlashCommand(it, command.text("description").orEmpty()) }
            }
            "config_option_update" -> options = configOptions(update.optJSONArray("configOptions"))
            "current_mode_update" -> update.text("currentModeId")?.let { mode ->
                options = options.map { if (it.category == MODE) it.copy(current = mode) else it }
            }
            "session_info_update" -> if (update.has("title")) title = update.text("title")
            "usage_update" -> {
                val size = update.optDouble("size", 0.0)
                contextUsed = if (size > 0) (update.optDouble("used", 0.0) / size).toFloat() else null
                ownFields(update)?.let {
                    tokensIn += it.optLong("input")
                    tokensOut += it.optLong("output")
                }
            }
            "notice" -> {
                val level = when (update.text("severity")) {
                    "error" -> NoteLevel.Error
                    "warning" -> NoteLevel.Warning
                    else -> NoteLevel.Info
                }
                add(Note(number, level, update.text("title").orEmpty(), update.text("description").orEmpty()))
            }
        }
    }

    private fun onText(number: Long, update: JSONObject, isThought: Boolean) {
        val text = update.optJSONObject("content")?.let(::textOf) ?: return
        val id = update.text("messageId")
        val current = list.lastOrNull() as? AgentText
        if (current != null && current.isThought == isThought && (id == null || id == current.id)) {
            growing.append(text)
            hasGrown = true
        } else if (text.isNotEmpty()) {
            add(AgentText(number, id, text, isThought))
            growing.append(text)
        }
    }

    private fun onTool(number: Long, update: JSONObject) {
        val id = update.text("toolCallId") ?: return
        val index = tools[id]
        if (index == null) {
            add(merge(ToolCall(number, id), update))
            tools[id] = list.lastIndex
        } else {
            list[index] = merge(list[index] as ToolCall, update)
        }
    }

    private fun onPlan(number: Long, update: JSONObject) {
        val entries = update.objects("entries").map { entry ->
            val status = when (entry.text("status")) {
                "completed" -> PlanStatus.Done
                "in_progress" -> PlanStatus.Running
                else -> PlanStatus.Waiting
            }
            PlanEntry(entry.text("content").orEmpty(), status)
        }
        val index = plan
        if (index != null) {
            list[index] = (list[index] as Plan).copy(entries = entries)
        } else if (entries.isNotEmpty()) {
            add(Plan(number, entries))
            plan = list.lastIndex
        }
    }

    private fun onRequest(number: Long, event: JSONObject) {
        val params = event.optJSONObject("params") ?: return
        when (event.text("method")) {
            "session/request_permission" -> {
                val call = params.optJSONObject("toolCall") ?: JSONObject()
                val id = call.text("toolCallId").orEmpty()
                val known = tools[id]?.let { list[it] as ToolCall } ?: ToolCall(number, id)
                val options = params.objects("options").mapNotNull { option ->
                    val optionId = option.text("optionId") ?: return@mapNotNull null
                    val kind = option.text("kind").orEmpty()
                    PermissionOption(
                        id = optionId,
                        name = option.text("name") ?: optionId,
                        isAllowing = if (kind.startsWith("allow")) true else if (kind.startsWith("reject")) false else null,
                        isLasting = if (kind.endsWith("always")) true else if (kind.endsWith("once")) false else null,
                    )
                }
                add(Permission(number, merge(known, call), options))
            }
            "elicitation/create" -> {
                add(Question(number, params.text("message").orEmpty(), fieldsOf(params.optJSONObject("requestedSchema"))))
            }
            "_lace/browser" -> wanted[number] = BrowserStep(number, event.optLong("at"), params)
        }
    }

    private fun onAnswered(event: JSONObject) {
        val request = event.optLong("request")
        if (wanted.remove(request) != null) return
        val index = list.indexOfLast { it.key == request && it is AgentRequest }
        if (index < 0) return
        val result = event.optJSONObject("result")
        when (val item = list[index]) {
            is Permission -> {
                val choice = result?.optJSONObject("outcome")?.text("optionId")
                list[index] = item.copy(answer = Answer(item.options.firstOrNull { it.id == choice }?.name ?: choice))
            }
            is Question -> list[index] = item.copy(answer = Answer(result?.text("action")))
            else -> Unit
        }
    }

    private fun onTurnEnd(number: Long, event: JSONObject) {
        isRunning = false
        wanted.clear()
        for (index in tools.values) {
            val tool = list[index] as ToolCall
            if (tool.status == ToolStatus.Waiting || tool.status == ToolStatus.Running) {
                list[index] = tool.copy(status = ToolStatus.Stopped)
            }
        }
        val error = event.optJSONObject("error")
        val reason = error?.text("code") ?: event.text("stop_reason").orEmpty()
        if (error != null || reason != "end_turn") add(TurnEnd(number, reason, error?.text("message")))
    }

    /** The agent forgot the message with the number [turn] and everything after it. */
    private fun onRewound(turn: Long) {
        settle()
        list.removeAll { it.key >= turn }
        wanted.clear()
        tools.clear()
        plan = null
        growing.setLength(0)
        (list.lastOrNull() as? AgentText)?.let { growing.append(it.text) }
    }

    private fun add(item: AgentItem) {
        settle()
        growing.setLength(0)
        list += item
    }

    private fun settle() {
        if (!hasGrown) return
        list[list.lastIndex] = (list.last() as AgentText).copy(text = growing.toString())
        hasGrown = false
    }
}

private const val MODE = "mode"

/** What the built-in agent adds to the protocol. */
private fun ownFields(json: JSONObject): JSONObject? = json.optJSONObject("_meta")?.optJSONObject("lace")

/** Only the fields that [update] has are changed. */
private fun merge(tool: ToolCall, update: JSONObject): ToolCall {
    val content = when {
        update.optJSONArray("content") != null -> update.objects("content").mapNotNull(::contentOf)
        tool.content.isEmpty() -> update.optJSONObject("rawOutput")?.text("output")
            ?.takeIf { it.isNotBlank() }
            ?.let { listOf(ToolContent.Text(it)) }
        else -> null
    }
    return tool.copy(
        title = update.text("title") ?: tool.title,
        kind = when (update.text("kind")) {
            null -> tool.kind
            "read" -> ToolKind.Read
            "edit" -> ToolKind.Edit
            "delete" -> ToolKind.Delete
            "move" -> ToolKind.Move
            "search" -> ToolKind.Search
            "execute" -> ToolKind.Execute
            "think" -> ToolKind.Think
            "fetch" -> ToolKind.Fetch
            "switch_mode" -> ToolKind.Mode
            else -> ToolKind.Other
        },
        status = when (update.text("status")) {
            "pending" -> ToolStatus.Waiting
            "in_progress" -> ToolStatus.Running
            "completed" -> ToolStatus.Done
            "failed" -> ToolStatus.Failed
            else -> tool.status
        },
        places = if (update.optJSONArray("locations") == null) {
            tool.places
        } else {
            update.objects("locations").mapNotNull { place ->
                place.text("path")?.let { ToolPlace(it, (place.opt("line") as? Number)?.toInt()) }
            }
        },
        content = content ?: tool.content,
        input = update.optJSONObject("rawInput") ?: tool.input,
    )
}

private fun contentOf(item: JSONObject): ToolContent? = when (item.text("type")) {
    "content" -> item.optJSONObject("content")?.let(::textOf)?.takeIf { it.isNotBlank() }?.let(ToolContent::Text)
    "diff" -> item.text("path")?.let {
        ToolContent.Diff(it, item.text("oldText"), item.text("newText").orEmpty())
    }
    else -> null
}

private fun textOf(block: JSONObject): String? = when (block.text("type")) {
    "text" -> block.text("text")
    null -> null
    else -> "[${nameOf(block)}]"
}

/** Name of something that is not plain text, such as a file. */
/** The percent signs of an address are resolved. */
private fun decoded(text: String): String = try {
    URLDecoder.decode(text.replace("+", "%2B"), "UTF-8")
} catch (_: IllegalArgumentException) {
    text
}

private fun nameOf(block: JSONObject): String {
    val resource = block.optJSONObject("resource") ?: block
    val name = block.text("name") ?: resource.text("uri")?.trimEnd('/')?.substringAfterLast('/')?.let(::decoded)
    return name?.takeIf { it.isNotBlank() } ?: block.text("type") ?: "?"
}

private fun optionsOf(event: JSONObject): List<AgentOption> {
    val options = configOptions(event.optJSONArray("config_options"))
    if (options.isNotEmpty()) return options
    val modes = event.optJSONObject("modes") ?: return emptyList()
    val choices = modes.objects("availableModes").mapNotNull { mode ->
        mode.text("id")?.let { Choice(it, mode.text("name") ?: it, description = mode.text("description")) }
    }
    return listOf(AgentOption(MODE, "Mode", MODE, modes.text("currentModeId").orEmpty(), choices, isSwitch = false))
}

private fun configOptions(options: JSONArray?) = options.items<JSONObject>().mapNotNull { option ->
    val id = option.text("id") ?: return@mapNotNull null
    val isSwitch = option.text("type") == "boolean"
    if (!isSwitch && option.text("type") != "select") return@mapNotNull null
    AgentOption(
        id = id,
        name = option.text("name") ?: id,
        category = option.text("category"),
        current = option.opt("currentValue")?.toString().orEmpty(),
        choices = option.objects("options").flatMap { choice ->
            val group = choice.text("group")
            if (group == null) {
                listOfNotNull(choiceOf(choice, null))
            } else {
                choice.objects("options").mapNotNull { choiceOf(it, choice.text("name") ?: group) }
            }
        },
        isSwitch = isSwitch,
    )
}

private fun choiceOf(choice: JSONObject, group: String?) =
    choice.text("value")?.let { Choice(it, choice.text("name") ?: it, group, choice.text("description")) }

/** Fields of a form, from the small part of JSON Schema that agents may use. */
private fun fieldsOf(schema: JSONObject?): List<Field> {
    val properties = schema?.optJSONObject("properties") ?: return emptyList()
    val required = schema.optJSONArray("required").items<String>()
    return properties.keys().asSequence().toList().mapNotNull { name ->
        val property = properties.optJSONObject(name) ?: return@mapNotNull null
        val isList = property.text("type") == "array"
        val choices = choicesOf(if (isList) property.optJSONObject("items") ?: JSONObject() else property)
        val type = when (property.text("type")) {
            "boolean" -> FieldType.Switch
            "integer" -> FieldType.Integer
            "number" -> FieldType.Number
            "array" -> FieldType.Choices
            else -> if (choices.isEmpty()) FieldType.Text else FieldType.Choice
        }
        Field(
            name = name,
            title = property.text("title") ?: name,
            description = property.text("description"),
            type = type,
            choices = choices,
            isRequired = name in required,
            initial = property.opt("default")?.takeIf { it != JSONObject.NULL },
        )
    }
}

private fun choicesOf(schema: JSONObject): List<Choice> {
    val titled = schema.objects("oneOf") + schema.objects("anyOf")
    if (titled.isNotEmpty()) {
        return titled.mapNotNull { choice ->
            choice.text("const")?.let { Choice(it, choice.text("title") ?: it) }
        }
    }
    val names = schema.optJSONArray("enumNames").items<String>()
    return schema.optJSONArray("enum").items<String>().mapIndexed { index, value ->
        Choice(value, names.getOrNull(index) ?: value)
    }
}

private fun changesOf(number: Long, event: JSONObject): Changes {
    val files = event.objects("files").mapNotNull { file ->
        ChangedFile(
            path = HostText.fromJson(file.opt("path") ?: return@mapNotNull null),
            kind = when (file.text("change")) {
                "created" -> ChangeKind.Created
                "deleted" -> ChangeKind.Deleted
                else -> ChangeKind.Changed
            },
            added = (file.opt("added") as? Number)?.toInt(),
            removed = (file.opt("removed") as? Number)?.toInt(),
            canRevert = file.optBoolean("can_revert"),
        )
    }
    return Changes(
        key = number,
        turn = event.optLong("turn"),
        files = files,
        count = event.optInt("count", files.size),
        isIncomplete = event.optBoolean("incomplete"),
        isLate = event.optBoolean("late"),
    )
}
