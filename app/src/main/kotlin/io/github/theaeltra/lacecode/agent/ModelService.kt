package io.github.theaeltra.lacecode.agent

import java.net.URI
import java.net.URISyntaxException
import org.json.JSONArray
import org.json.JSONObject

/** A provider of models for the built-in agent. */
internal data class ModelService(
    /** Has no slash, because the agent names a model by the service and its own id. */
    val id: String,
    val name: String,
    /** The interface that the service speaks: claude, responses, or completions. */
    val wire: String,
    /** Has no slash at the end. */
    val url: String,
    val key: String? = null,
    /** Offered when the service has no list of its models. */
    val model: String? = null,
) {
    fun json(): JSONObject = JSONObject()
        .put("id", id)
        .put("name", name)
        .put("wire", wire)
        .put("url", url)
        .putOpt("key", key)
        .putOpt("model", model)

    /** Without the key, so that it cannot end up in a log. */
    override fun toString() = "ModelService($id, $url)"
}

/** The user only adds the key to these. [keyPage] is where the provider hands it out. */
internal class KnownService(val service: ModelService, val keyPage: String)

internal val KNOWN_SERVICES = listOf(
    KnownService(
        ModelService("claude", "Claude", "claude", "https://api.anthropic.com/v1"),
        keyPage = "platform.claude.com",
    ),
    KnownService(
        ModelService("openai", "OpenAI", "responses", "https://api.openai.com/v1"),
        keyPage = "platform.openai.com",
    ),
    KnownService(
        ModelService("gemini", "Gemini", "completions", "https://generativelanguage.googleapis.com/v1beta/openai"),
        keyPage = "aistudio.google.com",
    ),
    KnownService(
        ModelService("openrouter", "OpenRouter", "completions", "https://openrouter.ai/api/v1"),
        keyPage = "openrouter.ai/keys",
    ),
    KnownService(
        ModelService("deepseek", "DeepSeek", "completions", "https://api.deepseek.com/v1"),
        keyPage = "platform.deepseek.com",
    ),
    KnownService(
        ModelService("groq", "Groq", "completions", "https://api.groq.com/openai/v1"),
        keyPage = "console.groq.com",
    ),
    KnownService(
        ModelService("xai", "xAI", "completions", "https://api.x.ai/v1"),
        keyPage = "console.x.ai",
    ),
)

internal fun servicesOf(json: JSONObject): List<ModelService> = json.objects("services").map {
    ModelService(
        id = it.getString("id"),
        name = it.getString("name"),
        wire = it.getString("wire"),
        url = it.getString("url"),
        key = it.text("key"),
        model = it.text("model"),
    )
}

/** What the built-in agent takes when it signs in, and what is stored encrypted. */
internal fun secretOf(services: List<ModelService>): JSONObject =
    JSONObject().put("services", JSONArray().also { array -> services.forEach { array.put(it.json()) } })

/** The address as the agent needs it, or null when a key must not be sent there. */
internal fun serviceAddress(text: String): String? {
    val address = text.trim().trimEnd('/')
    val uri = try {
        URI(address)
    } catch (_: URISyntaxException) {
        return null
    }
    val host = uri.host ?: return null
    if (uri.userInfo != null || uri.query != null || uri.fragment != null) return null
    val isLocal = host == "localhost" || host == "127.0.0.1" || host == "[::1]"
    return address.takeIf { uri.scheme == "https" || uri.scheme == "http" && isLocal }
}
