package io.github.theaeltra.lacecode.agent

import org.json.JSONException
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test

class GitHubTest {
    private fun code(page: String) = deviceCode(
        JSONObject()
            .put("device_code", "long-secret")
            .put("user_code", "AB12-CD34")
            .put("verification_uri", page)
            .put("expires_in", 899)
            .put("interval", 5),
    )

    @Test
    fun theUserGetsACodeAndTheAddressForIt() {
        val given = code("https://github.com/login/device")
        assertEquals(DeviceCode("AB12-CD34", "https://github.com/login/device", "long-secret", 5_000, 899_000), given)
        assertFalse(given.toString().contains("secret") || given.toString().contains("AB12"))
    }

    @Test
    fun onlyGitHubIsOpenedForTheCode() {
        for (page in listOf("https://github.com.example/login", "http://github.com/login/device", "javascript:1")) {
            assertEquals("https://github.com/login/device", code(page).page)
        }
    }

    @Test
    fun answersToTheQuestionForATokenAreTold() {
        fun answer(json: String) = tokenAnswer(JSONObject(json))
        assertEquals(TokenAnswer.Waiting, answer("""{"error": "authorization_pending", "error_description": "x"}"""))
        assertEquals(TokenAnswer.TooFast, answer("""{"error": "slow_down", "interval": 10}"""))
        assertEquals(TokenAnswer.Refused("access_denied"), answer("""{"error": "access_denied"}"""))
        val tokens = answer("""{"access_token": "ghu", "refresh_token": "ghr", "expires_in": 28800}""")
            as TokenAnswer.Tokens
        assertEquals(listOf("ghu", "ghr", 28_800_000L), listOf(tokens.access, tokens.refresh, tokens.lasts))
        val lasting = answer("""{"access_token": "ghu"}""") as TokenAnswer.Tokens
        assertNull(lasting.refresh)
        assertNull(lasting.lasts)
        assertThrows(JSONException::class.java) { answer("{}") }
    }
}
