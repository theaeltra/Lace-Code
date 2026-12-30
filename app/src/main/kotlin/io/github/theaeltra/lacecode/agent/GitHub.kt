package io.github.theaeltra.lacecode.agent

import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import org.json.JSONException
import org.json.JSONObject

/** Names Lace Code at GitHub. It is no secret. */
private const val CLIENT_ID = "Iv23lizix5RzVtdtYf80"

private const val DEVICE_PAGE = "https://github.com/login/device"

/** The user enters [code] at [page], and GitHub then hands out tokens for [device]. */
internal data class DeviceCode(
    val code: String,
    val page: String,
    val device: String,
    /** How long to wait between two questions, in milliseconds. */
    val pause: Long,
    val lasts: Long,
) {
    override fun toString() = "DeviceCode($page)"
}

internal sealed interface TokenAnswer {
    class Tokens(val access: String, val refresh: String?, val lasts: Long?) : TokenAnswer

    /** The user has not entered the code yet. */
    data object Waiting : TokenAnswer

    data object TooFast : TokenAnswer

    /** [reason] is a word of GitHub, such as `access_denied`. */
    data class Refused(val reason: String) : TokenAnswer
}

/** Signs the user in with the app that Lace Code has at GitHub. Every call blocks and can throw [IOException]. */
internal interface GitHub {
    fun code(): DeviceCode

    fun tokens(device: String): TokenAnswer

    /** Makes [refresh] and the access token that came with it useless. */
    fun renewed(refresh: String): TokenAnswer

    /** The name of the user. */
    fun account(access: String): String
}

internal class GitHubSite : GitHub {
    override fun code(): DeviceCode =
        parsed { deviceCode(post("https://github.com/login/device/code", "client_id" to CLIENT_ID)) }

    override fun tokens(device: String): TokenAnswer = ask(
        "device_code" to device,
        "grant_type" to "urn:ietf:params:oauth:grant-type:device_code",
    )

    override fun renewed(refresh: String): TokenAnswer =
        ask("refresh_token" to refresh, "grant_type" to "refresh_token")

    override fun account(access: String): String = parsed {
        open("https://api.github.com/user") { it.setRequestProperty("Authorization", "Bearer $access") }
            .getString("login")
    }

    private fun ask(vararg fields: Pair<String, String>): TokenAnswer = parsed {
        tokenAnswer(post("https://github.com/login/oauth/access_token", "client_id" to CLIENT_ID, *fields))
    }

    private fun post(address: String, vararg fields: Pair<String, String>): JSONObject {
        val body = fields.joinToString("&") { (name, value) -> "$name=${URLEncoder.encode(value, "UTF-8")}" }
        return open(address) { connection ->
            connection.requestMethod = "POST"
            connection.doOutput = true
            connection.outputStream.use { it.write(body.toByteArray()) }
        }
    }

    private fun open(address: String, prepare: (HttpURLConnection) -> Unit): JSONObject {
        val connection = URL(address).openConnection() as HttpURLConnection
        try {
            connection.connectTimeout = 15_000
            connection.readTimeout = 30_000
            // A token must not follow GitHub to another address.
            connection.instanceFollowRedirects = false
            connection.setRequestProperty("User-Agent", "Lace-Code")
            connection.setRequestProperty("Accept", "application/json")
            prepare(connection)
            val status = connection.responseCode
            if (status >= 500) throw IOException("status $status")
            val source = if (status < 400) connection.inputStream else connection.errorStream
            val text = source?.use { it.readBytes().toString(Charsets.UTF_8) }
            return JSONObject(text ?: throw IOException("status $status"))
        } finally {
            connection.disconnect()
        }
    }

    private fun <T> parsed(read: () -> T): T = try {
        read()
    } catch (error: JSONException) {
        throw IOException("not an answer of GitHub", error)
    }
}

internal fun deviceCode(json: JSONObject) = DeviceCode(
    code = json.getString("user_code"),
    page = json.text("verification_uri")?.takeIf { it.startsWith("https://github.com/") } ?: DEVICE_PAGE,
    device = json.getString("device_code"),
    pause = json.optLong("interval", 5).coerceAtLeast(1) * 1000,
    lasts = json.optLong("expires_in", 900) * 1000,
)

/** GitHub refuses with status 200 and the field `error`. */
internal fun tokenAnswer(json: JSONObject): TokenAnswer = when (val error = json.text("error")) {
    null -> TokenAnswer.Tokens(
        access = json.getString("access_token"),
        refresh = json.text("refresh_token"),
        lasts = json.optLong("expires_in").takeIf { it > 0 }?.let { it * 1000 },
    )
    "authorization_pending" -> TokenAnswer.Waiting
    "slow_down" -> TokenAnswer.TooFast
    else -> TokenAnswer.Refused(error)
}
