package io.github.theaeltra.lacecode.agent

import java.util.Locale
import org.json.JSONArray
import org.json.JSONObject

/** One entry of a conversation, in the order it happened. */
internal sealed interface AgentItem {
    /** Number of the event that started it. */
    val key: Long
}

internal data class UserMessage(
    override val key: Long,
    val text: String,
    val attachments: List<String>,
    /** The attachments themselves, when the message can be sent again. */
    val stored: List<StoredContext> = emptyList(),
) : AgentItem

internal data class AgentText(
    override val key: Long,
    val id: String?,
    val text: String,
    val isThought: Boolean,
) : AgentItem

internal enum class ToolKind { Read, Edit, Delete, Move, Search, Execute, Think, Fetch, Mode, Other }

internal enum class ToolStatus { Waiting, Running, Done, Failed, Stopped }

internal data class ToolPlace(val path: String, val line: Int?)

internal sealed interface ToolContent {
    data class Text(val text: String) : ToolContent

    /** [old] is null for a new file. */
    data class Diff(val path: String, val old: String?, val new: String) : ToolContent
}

internal data class ToolCall(
    override val key: Long,
    val id: String,
    val title: String = "",
    val kind: ToolKind = ToolKind.Other,
    val status: ToolStatus = ToolStatus.Waiting,
    val places: List<ToolPlace> = emptyList(),
    val content: List<ToolContent> = emptyList(),
    val input: JSONObject? = null,
) : AgentItem {
    val command: String?
        get() = when (val command = input?.opt("command")) {
            is String -> command
            is JSONArray -> command.items<Any>().joinToString(" ")
            else -> null
        }?.takeIf { it.isNotBlank() }

    val diffs get() = content.filterIsInstance<ToolContent.Diff>()

    /** Every path it names, each once. */
    val paths get() = (places.map { it.path } + diffs.map { it.path }).distinct()
}

internal enum class PlanStatus { Waiting, Running, Done }

internal data class PlanEntry(val text: String, val status: PlanStatus)

internal data class Plan(override val key: Long, val entries: List<PlanEntry>) : AgentItem

/** [isAllowing] and [isLasting] are null when the agent used a kind that Lace does not know. */
internal data class PermissionOption(
    val id: String,
    val name: String,
    val isAllowing: Boolean?,
    val isLasting: Boolean?,
)

/** A request of the agent that stays open until it has an answer. */
internal sealed interface AgentRequest : AgentItem {
    val answer: Answer?
}

/** [choice] is what was picked, or null when the request was withdrawn. */
internal data class Answer(val choice: String?)

internal data class Permission(
    override val key: Long,
    val tool: ToolCall,
    val options: List<PermissionOption>,
    override val answer: Answer? = null,
) : AgentRequest

internal enum class FieldType { Text, Number, Integer, Switch, Choice, Choices }

internal data class Choice(
    val value: String,
    val name: String,
    val group: String? = null,
    val description: String? = null,
)

internal data class Field(
    val name: String,
    val title: String,
    val description: String?,
    val type: FieldType,
    val choices: List<Choice>,
    val isRequired: Boolean,
    val initial: Any?,
)

internal data class Question(
    override val key: Long,
    val message: String,
    val fields: List<Field>,
    override val answer: Answer? = null,
) : AgentRequest

internal enum class NoteLevel { Info, Warning, Error }

/** [title] is null for output that the agent should not have written. */
internal data class Note(
    override val key: Long,
    val level: NoteLevel,
    val title: String?,
    val text: String,
) : AgentItem

internal enum class ChangeKind { Created, Changed, Deleted }

/** [path] is relative to the project. The line counts are null when it is no text or too large. */
internal data class ChangedFile(
    val path: String,
    val kind: ChangeKind,
    val added: Int?,
    val removed: Int?,
    val canRevert: Boolean,
)

/** The files that differ from before a turn. Anyone may have changed them, not only the agent. */
internal data class Changes(
    override val key: Long,
    val turn: Long,
    val files: List<ChangedFile>,
    /** Can be more than are listed. */
    val count: Int,
    /** The folder was too large to know every file. */
    val isIncomplete: Boolean,
    /** Compared only after a restart of the host, so later changes can be in it. */
    val isLate: Boolean,
) : AgentItem

/** The changes of a turn cannot be shown or reverted. */
internal data class Unrecorded(override val key: Long, val reason: String) : AgentItem

/** A turn that ended in another way than by being finished. */
internal data class TurnEnd(
    override val key: Long,
    val reason: String,
    val message: String?,
) : AgentItem

internal enum class AgentState { Starting, Ready, Stopped, Failed }

/** A setting that the agent offers, such as the model. */
internal data class AgentOption(
    val id: String,
    val name: String,
    val category: String?,
    val current: String,
    /** Empty for a switch. */
    val choices: List<Choice>,
    val isSwitch: Boolean,
) {
    val currentName get() = choices.firstOrNull { it.value == current }?.name ?: current
}

/** Whether it belongs to the model, such as how long it thinks. */
internal val AgentOption.isAboutModel get() = category == "model" || category == "thought_level"

internal data class SlashCommand(val name: String, val description: String)

internal data class SignIn(val id: String, val name: String, val description: String?, val args: List<String>?)

/** A count that fits into a line, such as 34.5k. */
internal fun shortNumber(count: Long): String = when {
    count < 1_000 -> count.toString()
    count < 100_000 -> String.format(Locale.ROOT, "%.1fk", count / 1_000.0)
    count < 1_000_000 -> "${count / 1_000}k"
    else -> String.format(Locale.ROOT, "%.1fM", count / 1_000_000.0)
}

/** Text of the field. Android's `optString` gives the word "null" for a JSON null. */
internal fun JSONObject.text(name: String) = opt(name) as? String

internal inline fun <reified T> JSONArray?.items(): List<T> {
    if (this == null) return emptyList()
    return (0 until length()).mapNotNull { opt(it) as? T }
}

internal fun JSONObject.objects(name: String) = optJSONArray(name).items<JSONObject>()
