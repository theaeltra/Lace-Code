package io.github.theaeltra.lacecode.workbench

import io.github.theaeltra.lacecode.R
import io.github.theaeltra.lacecode.host.HostPath
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

/** Why a task cannot run, in words for the user. */
internal class TaskProblem(val shown: Message) : Exception()

/** One command of a task. All texts may contain variables such as `${file}`. */
internal data class TaskStep(
    val command: String,
    val folder: String? = null,
    val env: Map<String, String> = emptyMap(),
)

/** A task of `.vscode/tasks.json`. */
internal data class TaskSpec(
    val label: String,
    /** The commands of the tasks it depends on come first. */
    val steps: List<TaskStep>,
    val isBuild: Boolean = false,
    val isDefault: Boolean = false,
    /** The name of a task it depends on and that cannot run here. */
    val missing: String? = null,
)

/** Reads the shell tasks of a `tasks.json`. Throws [TaskProblem] when it is not valid. */
internal fun readTasks(text: String): List<TaskSpec> = try {
    TaskReader(JSONObject(plainJson(text))).read()
} catch (error: JSONException) {
    throw TaskProblem(Message(R.string.tasks_file_is_wrong, error.message.orEmpty()))
}

/** Removes what VS Code allows in its files and JSON does not: comments and trailing commas. */
internal fun plainJson(text: String): String {
    val out = StringBuilder(text.length)
    var at = if (text.startsWith('\uFEFF')) 1 else 0
    // Where a comma stands in the output while no value has followed it.
    var comma = -1
    while (at < text.length) {
        val char = text[at]
        when {
            char == '"' -> {
                var end = at + 1
                while (end < text.length && text[end] != '"') end += if (text[end] == '\\') 2 else 1
                end = minOf(end + 1, text.length)
                out.append(text, at, end)
                at = end
                comma = -1
            }

            text.startsWith("//", at) -> at = text.indexOf('\n', at).takeIf { it >= 0 } ?: text.length

            text.startsWith("/*", at) -> {
                at = text.indexOf("*/", at + 2).takeIf { it >= 0 }?.plus(2) ?: text.length
                out.append(' ')
            }

            else -> {
                if ((char == ']' || char == '}') && comma >= 0) out.setCharAt(comma, ' ')
                if (char == ',') comma = out.length else if (!char.isWhitespace()) comma = -1
                out.append(char)
                at++
            }
        }
    }
    return out.toString()
}

private class TaskReader(private val file: JSONObject) {
    private val tasks = LinkedHashMap<String, JSONObject>()

    fun read(): List<TaskSpec> {
        for (task in file.optJSONArray("tasks").items()) {
            if (task is JSONObject) nameOf(task)?.let { tasks.putIfAbsent(it, task) }
        }
        return tasks.filterValues { it.opt("hide") != true && isKnown(it) }.mapNotNull { (name, task) ->
            val steps = mutableListOf<TaskStep>()
            val missing = collect(name, task, mutableSetOf(), steps)
            val group = task.opt("group")
            val kind = if (group is JSONObject) group.opt("kind") else group
            TaskSpec(
                label = name,
                steps = steps,
                isBuild = kind == "build",
                isDefault = group is JSONObject && group.opt("isDefault") == true,
                missing = missing,
            ).takeIf { steps.isNotEmpty() || missing != null }
        }
    }

    /** Adds the steps of a task behind those it depends on. Returns the name of one that cannot run. */
    private fun collect(
        name: String,
        task: JSONObject,
        visited: MutableSet<String>,
        steps: MutableList<TaskStep>,
    ): String? {
        if (!visited.add(name)) return null
        for (needed in dependencies(task)) {
            val other = tasks[needed] ?: return needed
            // A background task never ends, so nothing would come after it.
            if (!isKnown(other) || other.opt("isBackground") == true) return needed
            collect(needed, other, visited, steps)?.let { return it }
        }
        commandOf(task)?.let { steps += TaskStep(it, folderOf(task), envOf(task)) }
        return null
    }

    private fun dependencies(task: JSONObject): List<String> {
        val needed = task.opt("dependsOn")
        return (if (needed is JSONArray) needed.items() else listOf(needed)).mapNotNull {
            if (it is JSONObject) it.text("task") else it as? String
        }
    }

    private fun typeOf(task: JSONObject) = task.text("type") ?: "shell"

    private fun isKnown(task: JSONObject) = typeOf(task) in TYPES

    private fun nameOf(task: JSONObject): String? = task.text("label")
        ?: task.text("taskName")
        ?: task.text("script")?.takeIf { typeOf(task) == "npm" }?.let { "npm: $it" }
        ?: commandOf(task)

    /** The value for Linux comes before the general one. */
    private fun value(task: JSONObject, name: String): Any? =
        task.optJSONObject("linux")?.opt(name) ?: task.opt(name)

    private fun commandOf(task: JSONObject): String? {
        if (typeOf(task) == "npm") {
            val script = task.text("script") ?: return null
            return if (script == "install") "npm install" else "npm run ${quoteTemplate(script)}"
        }
        val isProcess = typeOf(task) == "process"
        val command = value(task, "command") ?: return null
        val first = if (command is String && !isProcess) command.trim() else word(command, isProcess)
        if (first.isNullOrEmpty()) return null
        val rest = (value(task, "args") as? JSONArray).items().mapNotNull { word(it, isProcess) }
        return (listOf(first) + rest).joinToString(" ")
    }

    /** One word of a command line: a text, or a text with the way to quote it. */
    private fun word(value: Any?, isProcess: Boolean): String? = when (value) {
        is String -> when {
            isProcess -> quoteTemplate(value)
            value.isEmpty() -> "''"
            isQuoted(value) || value.none { it.isWhitespace() || it == '"' || it == '\'' } -> value
            else -> quoteTemplate(value)
        }

        is JSONObject -> {
            val inner = value.opt("value")
            val text = if (inner is JSONArray) inner.items().joinToString(" ") else inner as? String
            if (value.opt("quoting") == "weak") {
                text?.let { "\"${it.replace("\"", "\\\"")}\"" }
            } else {
                text?.let(::quoteTemplate)
            }
        }

        is Number, is Boolean -> value.toString()
        else -> null
    }

    private fun isQuoted(text: String) =
        text.length > 1 && (text.first() == '"' || text.first() == '\'') && text.last() == text.first()

    private fun options(task: JSONObject): List<JSONObject> = listOf(file, task).flatMap {
        listOfNotNull(it.optJSONObject("options"), it.optJSONObject("linux")?.optJSONObject("options"))
    }

    private fun folderOf(task: JSONObject): String? {
        val folder = task.text("path")?.takeIf { typeOf(task) == "npm" }
            ?: options(task).mapNotNull { it.text("cwd") }.lastOrNull()
        return folder?.takeIf { it !in ROOT_FOLDERS }
    }

    private fun envOf(task: JSONObject): Map<String, String> = buildMap {
        for (options in options(task)) {
            val env = options.optJSONObject("env") ?: continue
            for (name in env.keys()) {
                if (!env.isNull(name) && ENV_NAME.matches(name)) put(name, env.get(name).toString())
            }
        }
    }

    private companion object {
        val TYPES = setOf("shell", "process", "npm")
        val ROOT_FOLDERS = setOf("\${workspaceFolder}", "\${workspaceRoot}", "\${cwd}", ".", "./")
        val ENV_NAME = Regex("[A-Za-z_][A-Za-z0-9_]*")
    }
}

private fun JSONArray?.items(): List<Any?> = if (this == null) emptyList() else List(length()) { opt(it) }

private fun JSONObject.text(name: String): String? = (opt(name) as? String)?.takeIf { it.isNotBlank() }

private val SAFE = Regex("[A-Za-z0-9_@%+:,./-]+")

/** Makes one word of the shell out of [text]. */
internal fun quote(text: String): String = if (SAFE.matches(text)) text else quoteTemplate(text)

private fun quoteTemplate(text: String) =
    if (SAFE.matches(text)) text else "'${text.replace("'", "'\\''")}'"

/** What the variables of a task stand for at the moment it is started. */
internal class TaskValues(
    private val root: HostPath,
    private val home: HostPath?,
    private val file: HostPath?,
    private val line: Int,
) {
    /** Returns null for a name that is no variable of VS Code. */
    fun get(name: String): String? = when (name) {
        "workspaceFolder", "workspaceRoot", "cwd" -> root.text
        "workspaceFolderBasename" -> root.name
        "userHome" -> home?.text ?: throw unsupported(name)
        "pathSeparator" -> "/"
        "file" -> file().text
        "relativeFile" -> file().relativeTo(root)
        "relativeFileDirname" -> if (parent() == root) "." else parent().relativeTo(root)
        "fileDirname" -> parent().text
        "fileBasename" -> file().name
        "fileBasenameNoExtension" -> file().name.take(extensionStart())
        "fileExtname" -> file().name.drop(extensionStart())
        "lineNumber" -> {
            file()
            line.toString()
        }

        "selectedText", "execPath", "defaultBuildTask" -> throw unsupported(name)
        else -> null
    }

    private fun file() = file ?: throw TaskProblem(Message(R.string.task_needs_file))

    private fun parent() = file().parent ?: file()

    private fun extensionStart(): Int {
        val name = file().name
        return name.lastIndexOf('.').takeIf { it > 0 } ?: name.length
    }
}

private fun unsupported(name: String) = TaskProblem(Message(R.string.task_variable_unsupported, name))

private enum class Quoting { Plain, Command, Double, Single }

private val VARIABLE = Regex("""\$\{([A-Za-z_][A-Za-z0-9_]*)(?::([^{}]*))?\}""")
private val EXPANSION = Regex("""\$\{[^{}"'`\\$]*\}""")
private val CASE = Regex("""\bcase\b""")

/**
 * Puts values in the place of the variables. A value is quoted as its place in the command needs it,
 * so that a file name with blanks or quotes stays one word and does not become a command.
 */
internal fun substitute(template: String, values: TaskValues): String {
    val out = StringBuilder()
    val frames = ArrayDeque(listOf(Quoting.Plain))
    // Set when the quoting is no longer certain. Then only harmless values are put in.
    var isUncertain = CASE.containsMatchIn(template)
    var at = 0

    fun insert(value: String) {
        if (value.any { it < ' ' || it == '\u007F' }) throw TaskProblem(Message(R.string.task_one_line))
        val isSafe = SAFE.matches(value)
        if (isUncertain && !isSafe) throw TaskProblem(Message(R.string.task_too_complicated))
        out.append(
            when {
                isSafe -> value
                frames.last() == Quoting.Single -> value.replace("'", "'\\''")
                // Outside of the double quotes, because `!` and `$` keep a meaning inside.
                frames.last() == Quoting.Double -> "\"${quote(value)}\""
                else -> quote(value)
            },
        )
    }

    while (at < template.length) {
        val char = template[at]
        val quoting = frames.last()
        val variable = if (char == '$') VARIABLE.matchAt(template, at) else null
        if (variable != null) {
            val name = variable.groupValues[1]
            val argument = variable.groups[2]?.value
            val value = if (argument == null) values.get(name) else null
            when {
                value != null -> insert(value)

                name == "env" && argument != null -> {
                    if (isUncertain) throw TaskProblem(Message(R.string.task_too_complicated))
                    out.append(
                        when (quoting) {
                            Quoting.Double -> "\${$argument}"
                            Quoting.Single -> "'\"\${$argument}\"'"
                            else -> "\"\${$argument}\""
                        },
                    )
                }

                argument != null && (name in UNSUPPORTED || name.startsWith("workspaceFolder")) ->
                    throw unsupported(variable.value.drop(2).dropLast(1))

                else -> {
                    if (quoting != Quoting.Single && !EXPANSION.matches(variable.value)) isUncertain = true
                    out.append(variable.value)
                }
            }
            at = variable.range.last + 1
            continue
        }

        if (quoting == Quoting.Single) {
            if (char == '\'') frames.removeLast()
            out.append(char)
            at++
            continue
        }

        var length = 1
        when {
            char == '\\' -> length = 2
            char == '`' || template.startsWith("$((", at) -> isUncertain = true
            template.startsWith("$(", at) -> {
                frames.addLast(Quoting.Command)
                length = 2
            }

            template.startsWith("\${", at) -> {
                val expansion = EXPANSION.matchAt(template, at)
                if (expansion == null) isUncertain = true else length = expansion.value.length
            }

            char == '"' -> if (quoting == Quoting.Double) frames.removeLast() else frames.addLast(Quoting.Double)
            quoting == Quoting.Double -> Unit
            template.startsWith("$'", at) -> isUncertain = true
            char == '\'' -> frames.addLast(Quoting.Single)
            char == '(' -> frames.addLast(Quoting.Command)
            char == ')' && quoting == Quoting.Command -> frames.removeLast()
        }
        val end = minOf(at + length, template.length)
        out.append(template, at, end)
        at = end
    }
    return out.toString()
}

private val UNSUPPORTED = setOf("input", "config", "command")

/** The line to type in a terminal that is in the project folder. */
internal fun commandLine(task: TaskSpec, values: TaskValues): String {
    if (task.missing != null) throw TaskProblem(Message(R.string.task_missing_dependency, task.missing))
    val only = task.steps.singleOrNull()
    val line = if (only != null && only.folder == null && only.env.isEmpty()) {
        substitute(only.command, values)
    } else {
        task.steps.joinToString(" && ") { step ->
            // In parentheses, so that the folder and the variables do not stay in the terminal.
            val parts = buildList {
                if (step.folder != null) add("cd -- ${substitute(quoteTemplate(step.folder), values)}")
                for ((name, value) in step.env) {
                    add("export $name=${substitute(quoteTemplate(value), values)}")
                }
                add(substitute(step.command, values))
            }
            parts.joinToString(" && ", "(", ")")
        }
    }
    if (line.any { it < ' ' || it == '\u007F' }) throw TaskProblem(Message(R.string.task_one_line))
    return line
}
