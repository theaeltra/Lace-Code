package io.github.theaeltra.lacecode.agent

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

class ModelServiceTest {
    @Test
    fun servicesSurviveBeingStored() {
        val services = listOf(
            KNOWN_SERVICES.first().service.copy(key = "sk-secret"),
            ModelService("own-1", "Mine", "completions", "http://localhost:8080/v1", model = "small"),
        )
        assertEquals(services, servicesOf(JSONObject(secretOf(services).toString())))
        assertFalse(secretOf(services).getJSONArray("services").getJSONObject(1).has("key"))
        assertFalse(services.toString().contains("sk-secret"))
    }

    @Test
    fun theAgentDoesNotLearnHowToRenewASignIn() {
        val services = listOf(
            COPILOT.copy(key = "ghu-now", refresh = "ghr-next", expires = 1_800_000_000_000, account = "me"),
        )
        assertEquals(services, servicesOf(JSONObject(storedOf(services).toString())))
        val given = secretOf(services).getJSONArray("services").getJSONObject(0)
        assertEquals("ghu-now", given.getString("key"))
        assertEquals(setOf("id", "name", "wire", "url", "key"), given.keys().asSequence().toSet())
        assertFalse(services.toString().contains("ghu-") || services.toString().contains("ghr-"))
    }

    @Test
    fun aKeyOnlyGoesOverAnEncryptedConnection() {
        assertEquals("https://a.example/v1", serviceAddress(" https://a.example/v1/ "))
        assertEquals("http://127.0.0.1:8080/v1", serviceAddress("http://127.0.0.1:8080/v1"))
        assertEquals("http://localhost", serviceAddress("http://localhost"))
        for (wrong in listOf(
            "",
            "a.example/v1",
            "http://a.example/v1",
            "http://localhost.example/v1",
            "https://user@a.example",
            "https://a.example/?key=1",
            "ftp://a.example",
            "https://a b",
        )) {
            assertNull(wrong, serviceAddress(wrong))
        }
        for (known in KNOWN_SERVICES) assertEquals(known.service.url, serviceAddress(known.service.url))
    }
}
