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
    /** The interface that the service speaks: claude, responses, completions, or copilot. */
    val wire: String,
    /** Has no slash at the end. */
    val url: String,
    val key: String? = null,
    /** Offered when the service has no list of its models. */
    val model: String? = null,
    /** For a service with a sign-in: gets the next [key]. It works once, and only this app may have it. */
    val refresh: String? = null,
    /** When [key] ends, in milliseconds since 1970. */
    val expires: Long? = null,
    /** Who signed in. */
    val account: String? = null,
) {
    /** What the agent may know. */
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

/** The user signs in here instead of entering a key. The agent reaches it through GitHub's own program. */
internal val COPILOT = ModelService("copilot", "GitHub Copilot", "copilot", "https://github.com")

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
        refresh = it.text("refresh"),
        expires = it.optLong("expires").takeIf { time -> time > 0 },
        account = it.text("account"),
    )
}

/** What the built-in agent takes when it signs in. */
internal fun secretOf(services: List<ModelService>): JSONObject = listed(services.map { it.json() })

/** What is stored encrypted. */
internal fun storedOf(services: List<ModelService>): JSONObject = listed(
    services.map {
        it.json().putOpt("refresh", it.refresh).putOpt("expires", it.expires).putOpt("account", it.account)
    },
)

private fun listed(services: List<JSONObject>) =
    JSONObject().put("services", JSONArray().also { array -> services.forEach(array::put) })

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
