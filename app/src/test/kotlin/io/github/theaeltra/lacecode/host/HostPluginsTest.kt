package io.github.theaeltra.lacecode.host

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class HostPluginsTest {
    @Test
    fun readsWhatIsInstalled() {
        val list = pluginList(
            JSONObject(
                """{"program": "/x/main.mjs", "storage": "/x/s", "plugins": [
                    {"id": "a.b", "version": "1.0.0", "folder": "/x/a.b", "linked": true, "manifest": {}},
                    {"id": "c.d", "version": "2.0.0", "folder": "/x/c.d", "linked": false, "manifest": {}, "names": {}}
                ]}""",
            ),
        )
        assertEquals(HostPath("/x/main.mjs"), list.program)
        assertEquals(listOf("a.b", "c.d"), list.plugins.map { it.id })
        assertEquals(listOf(true, false), list.plugins.map { it.isLinked })
        assertNull(list.plugins[0].names)
        assertEquals("{}", list.plugins[1].names)
    }
}
