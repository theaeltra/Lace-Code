package io.github.theaeltra.lacecode.agent

import java.io.File
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class SkillsTest {
    @Test
    fun theAgentHasTheSameSkills() {
        val folders = File("../crates/lace-agent/skills/pstack/skills").list().orEmpty()
        val names = SKILLS.flatMap { it.skills }.map { it.name }
        assertEquals(folders.filterNot { it.startsWith("principle-") }.sorted(), names.sorted())
    }

    @Test
    fun theAgentLearnsWhatIsOff() {
        val some = JSONObject().withSkills(isOn = true, off = setOf("why", "how"))
        assertEquals("""{"skills":{"off":["how","why"]}}""", some.toString())
        assertFalse(JSONObject().withSkills(isOn = false, off = emptySet()).has("skills"))
    }
}
