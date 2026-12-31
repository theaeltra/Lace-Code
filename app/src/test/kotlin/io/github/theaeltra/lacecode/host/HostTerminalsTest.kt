package io.github.theaeltra.lacecode.host

import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Test

class HostTerminalsTest {
    @Test
    fun theStartIsSplitFromTheOutputWhereverThePartsEnd() {
        val stream = ByteBuffer.allocate(19).order(ByteOrder.LITTLE_ENDIAN)
            .putLong(5_000_000_000).putLong(7).put("abc".toByteArray()).array()
        for (size in 1..stream.size) {
            val log = StringBuilder()
            val start = OutputStart({ from, seen -> log.append("$from $seen ") }, { log.append(String(it)) })
            for (from in stream.indices step size) {
                start.take(stream.copyOfRange(from, minOf(from + size, stream.size)))
            }
            assertEquals("5000000000 7 abc", log.toString())
        }
    }

    @Test
    fun readsWhyATerminalEnded() {
        assertEquals(TerminalEnd.Replaced, terminalEnd(JSONObject("""{"end": "replaced"}""")))
        assertEquals(TerminalEnd.Behind, terminalEnd(JSONObject("""{"end": "behind"}""")))
        val exited = JSONObject("""{"end": "exited", "code": null, "signal": 9}""")
        assertEquals(TerminalEnd.Exited(null, 9), terminalEnd(exited))
    }

    @Test
    fun readsTheListOfTerminals() {
        val answer = JSONObject(
            """{"terminals": [
                {"id": "1", "folder": "/p", "process": "vim", "directory": "/p/src", "busy": true, "exit": null},
                {"id": "2", "folder": "/p", "process": null, "directory": null, "busy": false, "exit": {"code": 1},
                 "command": "npm run dev"}
            ]}""",
        )
        val folder = HostPath("/p")
        assertEquals(
            listOf(
                TerminalEntry("1", folder, "vim", folder.child("src"), isBusy = true, exit = null),
                TerminalEntry(
                    id = "2",
                    folder = folder,
                    process = null,
                    directory = null,
                    isBusy = false,
                    exit = TerminalEnd.Exited(1, null),
                    command = "npm run dev",
                ),
            ),
            terminalEntries(answer),
        )
    }
}
