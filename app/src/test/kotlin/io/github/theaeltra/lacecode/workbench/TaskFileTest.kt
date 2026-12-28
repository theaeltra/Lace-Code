package io.github.theaeltra.lacecode.workbench

import io.github.theaeltra.lacecode.R
import io.github.theaeltra.lacecode.host.HostPath
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class TaskFileTest {
    private val root = HostPath("/p")

    private fun values(file: String? = "/p/src/a.test.rs") =
        TaskValues(root, HostPath("/home"), file?.let(::HostPath), line = 7)

    private fun put(template: String, file: String? = "/p/src/a.test.rs") = substitute(template, values(file))

    private fun problem(action: () -> Unit) = assertThrows(TaskProblem::class.java) { action() }.shown.id

    private fun tasks(vararg tasks: String) = readTasks("""{"tasks": [${tasks.joinToString()}]}""")

    private fun line(vararg tasks: String) = commandLine(tasks(*tasks).first(), values())

    @Test
    fun readsWhatVsCodeAllowsInItsFiles() {
        val text = "\uFEFF" + """
            // A comment with "quotes"
            {
                "tasks": [
                    { "label": "a // b", "command": "echo /* no */ ,]", /* a, */ }, // end
                ],
            }
        """
        val task = readTasks(text).single()
        assertEquals("a // b", task.label)
        assertEquals("echo /* no */ ,]", task.steps.single().command)
        assertTrue(readTasks("{}").isEmpty())
        assertEquals(R.string.tasks_file_is_wrong, problem { readTasks("{\"tasks\": [") })
        assertEquals(R.string.tasks_file_is_wrong, problem { readTasks("") })
    }

    @Test
    fun buildsTheCommandFromItsParts() {
        assertEquals("cargo run -- 'a b' 1", line("""{"command": "cargo", "args": ["run", "--", "a b", 1]}"""))
        assertEquals(
            """echo "a b" 'c d'""",
            line("""{"command": "echo", "args": [{"value": "a b", "quoting": "weak"}, {"value": "c d", "quoting": "strong"}]}"""),
        )
        assertEquals("'my tool' '*'", line("""{"type": "process", "command": "my tool", "args": ["*"]}"""))
        assertEquals("ls", line("""{"command": "dir", "linux": {"command": "ls"}}"""))
        assertEquals("(cd -- web && npm run dev)", line("""{"type": "npm", "script": "dev", "path": "web"}"""))
    }

    @Test
    fun leavesOutWhatCannotRun() {
        val found = tasks(
            """{"type": "gulp", "label": "x"}""",
            """{"label": "hidden", "command": "a", "hide": true}""",
            """{"label": "empty"}""",
            """{"label": "build", "command": "b", "group": {"kind": "build", "isDefault": true}}""",
            """{"label": "other", "command": "c", "group": "build"}""",
        )
        assertEquals(listOf("build", "other"), found.map { it.label })
        assertEquals(listOf(true, false), found.map { it.isDefault })
        assertTrue(found.all { it.isBuild })
    }

    @Test
    fun runsTheTasksItDependsOnFirstAndOnce() {
        assertEquals(
            "(d) && (b) && (c) && (a)",
            line(
                """{"label": "a", "command": "a", "dependsOn": ["b", "c"]}""",
                """{"label": "b", "command": "b", "dependsOn": "d"}""",
                """{"label": "c", "command": "c", "dependsOn": ["d", "a"]}""",
                """{"label": "d", "command": "d"}""",
            ),
        )
        assertEquals(
            R.string.task_missing_dependency,
            problem { line("""{"label": "a", "command": "a", "dependsOn": "gone"}""") },
        )
        assertEquals(
            R.string.task_missing_dependency,
            problem {
                line(
                    """{"label": "a", "command": "a", "dependsOn": "w"}""",
                    """{"label": "w", "command": "w", "isBackground": true}""",
                )
            },
        )
    }

    @Test
    fun keepsTheFolderAndTheEnvironmentInsideTheTask() {
        val task = """
            {"command": "make", "options": {"cwd": "${'$'}{workspaceFolder}/my app", "env": {"A": "it's", "B C": "x"}}}
        """
        assertEquals("""(cd -- '/p/my app' && export A='it'\''s' && make)""", line(task))
        assertEquals("make", line("""{"command": "make", "options": {"cwd": "${'$'}{workspaceFolder}"}}"""))
    }

    @Test
    fun fillsInTheVariables() {
        val all = listOf(
            "workspaceFolderBasename" to "p",
            "relativeFile" to "src/a.test.rs",
            "relativeFileDirname" to "src",
            "fileDirname" to "/p/src",
            "fileBasename" to "a.test.rs",
            "fileBasenameNoExtension" to "a.test",
            "fileExtname" to ".rs",
            "lineNumber" to "7",
            "userHome" to "/home",
        )
        for ((name, value) in all) assertEquals(value, put("\${$name}"))
        assertEquals(".", put("\${relativeFileDirname}", "/p/a"))
        assertEquals("\"\${HOME_X}\" ''\"\${A}\"'' \"\${A}\"", put("\${env:HOME_X} '\${env:A}' \"\${env:A}\""))
        assertEquals("echo \${NAME} \${X:-1} \$HOME", put("echo \${NAME} \${X:-1} \$HOME"))
    }

    @Test
    fun aFileNameStaysOneWord() {
        val file = "/p/a b'\$(rm x).rs"
        val quoted = "'/p/a b'\\''\$(rm x).rs'"
        assertEquals("cat $quoted", put("cat \${file}", file))
        assertEquals("cat \"x\"$quoted\"y\"", put("cat \"x\${file}y\"", file))
        assertEquals("cat $quoted", put("cat '\${file}'", file))
        assertEquals("cat \"\$(ls $quoted)\"", put("cat \"\$(ls \${file})\"", file))
        assertEquals("echo \\\" $quoted", put("echo \\\" \${file}", file))
    }

    @Test
    fun refusesWhatItCannotDoSafely() {
        assertEquals(R.string.task_too_complicated, problem { put("echo `cat \${file}`", "/p/a b") })
        assertEquals("echo `cat /p/a`", put("echo `cat \${file}`", "/p/a"))
        assertEquals(R.string.task_one_line, problem { put("cat \${file}", "/p/a\nb") })
        assertEquals(R.string.task_one_line, problem { line("""{"command": "a\nb"}""") })
        assertEquals(R.string.task_needs_file, problem { put("\${file}", null) })
        for (name in listOf("input:x", "config:a.b", "command:c", "selectedText")) {
            assertEquals(R.string.task_variable_unsupported, problem { put("\${$name}") })
        }
    }
}
