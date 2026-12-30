package io.github.theaeltra.lacecode.host

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class HostCopilotTest {
    @Test
    fun theStateIsRead() {
        val json = JSONObject("""{"supported": true, "installed": false, "download": 111855795}""")
        assertEquals(CopilotEngine(true, isInstalled = false, download = 111_855_795), copilotEngine(json))
    }

    @Test
    fun progressIsReadAndOtherLinesAreLeftOut() {
        assertEquals(5L to 9L, copilotProgress("""{"done": 5, "total": 9}"""))
        assertNull(copilotProgress("""{"done": 5}"""))
        assertNull(copilotProgress("tar: hello"))
    }
}
