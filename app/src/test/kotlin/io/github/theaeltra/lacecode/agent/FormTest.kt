package io.github.theaeltra.lacecode.agent

import org.json.JSONArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class FormTest {
    private fun field(name: String, type: FieldType, isRequired: Boolean = false, initial: Any? = null) =
        Field(name, name, null, type, emptyList(), isRequired, initial)

    @Test
    fun startsWithTheGivenValues() {
        val fields = listOf(
            field("text", FieldType.Text, initial = "a"),
            field("count", FieldType.Integer, initial = 3),
            field("on", FieldType.Switch, initial = true),
            field("many", FieldType.Choices, initial = JSONArray(listOf("x", "y"))),
            field("empty", FieldType.Text),
        )
        val expected = mapOf("text" to "a", "count" to "3", "on" to true, "many" to listOf("x", "y"), "empty" to "")
        assertEquals(expected, startValues(fields))
    }

    @Test
    fun anAnswerNeedsWhatIsRequired() {
        val fields = listOf(field("name", FieldType.Text, isRequired = true), field("note", FieldType.Text))
        assertNull(formAnswer(fields, mapOf("name" to " ", "note" to "")))
        val answer = formAnswer(fields, mapOf("name" to "a", "note" to ""))!!
        assertEquals("a", answer.getString("name"))
        assertFalse(answer.has("note"))
        assertNull(formAnswer(listOf(field("many", FieldType.Choices, isRequired = true)), emptyMap()))
    }

    @Test
    fun numbersAreChecked() {
        val fields = listOf(field("count", FieldType.Integer))
        assertNull(formAnswer(fields, mapOf("count" to "1.5")))
        assertEquals(12L, formAnswer(fields, mapOf("count" to " 12 "))!!.getLong("count"))
        assertNull(formAnswer(listOf(field("x", FieldType.Number)), mapOf("x" to "NaN")))
        assertNotNull(formAnswer(listOf(field("x", FieldType.Number)), mapOf("x" to "1.5")))
    }
}
