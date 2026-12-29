package io.github.theaeltra.lacecode.agent

import org.json.JSONArray
import org.json.JSONObject

/** What a form shows before the user changes anything: text, a Boolean, or a list of values. */
internal fun startValues(fields: List<Field>): Map<String, Any> = fields.associate { field ->
    val initial = field.initial
    field.name to when (field.type) {
        FieldType.Switch -> initial as? Boolean ?: false
        FieldType.Choices -> (initial as? JSONArray).items<String>()
        else -> initial?.takeIf { it != JSONObject.NULL }?.toString().orEmpty()
    }
}

/** The answer to a form, or null while something is missing or not a number. */
internal fun formAnswer(fields: List<Field>, values: Map<String, Any>): JSONObject? {
    val answer = JSONObject()
    for (field in fields) {
        val value = values[field.name]
        when (field.type) {
            FieldType.Switch -> answer.put(field.name, value as? Boolean ?: false)
            FieldType.Choices -> {
                val chosen = (value as? List<*>).orEmpty()
                if (chosen.isEmpty() && field.isRequired) return null
                if (chosen.isNotEmpty()) answer.put(field.name, JSONArray(chosen))
            }
            else -> {
                val text = (value as? String).orEmpty()
                if (text.isBlank()) {
                    if (field.isRequired) return null
                    continue
                }
                val typed: Any = when (field.type) {
                    FieldType.Integer -> text.trim().toLongOrNull()
                    FieldType.Number -> text.trim().toDoubleOrNull()?.takeIf { it.isFinite() }
                    else -> text
                } ?: return null
                answer.put(field.name, typed)
            }
        }
    }
    return answer
}
