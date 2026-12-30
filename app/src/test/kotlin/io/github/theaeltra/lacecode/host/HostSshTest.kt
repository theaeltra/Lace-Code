package io.github.theaeltra.lacecode.host

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

class HostSshTest {
    @Test
    fun linesArriveInAnyParts() {
        val bytes = "{\"text\":\"kunci é\"}\n\n{\"text\":\"b\"}\n{\"text\":".toByteArray()
        for (size in 1..bytes.size) {
            val texts = mutableListOf<String>()
            val lines = JsonLines { texts += it.getString("text") }
            bytes.toList().chunked(size).forEach { lines.take(it.toByteArray()) }
            assertEquals(listOf("kunci é", "b"), texts)
        }
    }

    @Test
    fun readsTheNamesOfServers() {
        val json = JSONObject("""{"hosts": ["work", "home"], "installed": true}""")
        assertEquals(SshHosts(listOf("work", "home"), isInstalled = true), sshHosts(json))
    }

    @Test
    fun readsWhatSshReports() {
        val question = JSONObject("""{"type": "question", "id": 3, "text": "Password:", "confirm": false}""")
        assertEquals(SshReport.Question(3, "Password:", isConfirmation = false), sshReport(question))
        assertEquals(SshReport.Started, sshReport(JSONObject("""{"type": "started"}""")))
        assertNull(sshReport(JSONObject("""{"type": "later"}""")))
    }

    @Test
    fun readsHowSshEnded() {
        val killed = JSONObject("""{"code": null, "started": true, "words": ""}""")
        assertEquals(SshEnd(null, isStarted = true, words = ""), sshEnd(killed))
        val refused = JSONObject("""{"code": 255, "started": false, "words": "denied"}""")
        assertEquals(SshEnd(255, isStarted = false, words = "denied"), sshEnd(refused))
    }

    @Test
    fun aDeclinedQuestionHasNoText() {
        val answer = JSONObject(String(sshAnswer(1, "a\nb")))
        assertEquals("a\nb", answer.getString("text"))
        assertEquals(1, String(sshAnswer(1, "a\nb")).count { it == '\n' })
        assertFalse(JSONObject(String(sshAnswer(2, null))).has("text"))
    }

    @Test
    fun theEndOfSshTellsTheProblem() {
        fun problem(code: Int?, isStarted: Boolean = true) = Problem.of(SshEnd(code, isStarted, ""))
        assertEquals(Problem.ServerRefused, problem(255, isStarted = false))
        assertEquals(Problem.ServerRefused, problem(255))
        assertEquals(Problem.CannotReachApp, problem(20))
        assertEquals(Problem.DownloadDamaged, problem(21))
        assertEquals(Problem.CannotWrite, problem(22))
        assertEquals(Problem.ServerUnsupported, problem(23))
        assertEquals(Problem.ServerWithoutBash, problem(127))
        assertEquals(Problem.ScriptFailed, problem(null))
    }
}
