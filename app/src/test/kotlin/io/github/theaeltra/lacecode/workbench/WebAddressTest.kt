package io.github.theaeltra.lacecode.workbench

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WebAddressTest {
    @Test
    fun whatTheUserEntersBecomesAnAddress() {
        val addresses = mapOf(
            " localhost:3000 " to "http://localhost:3000",
            "5173" to "http://localhost:5173",
            "0.0.0.0:8000/a" to "http://localhost:8000/a",
            "http://0.0.0.0" to "http://localhost",
            "https://localhost/a?b=[1|2]#c" to "https://localhost/a?b=[1|2]#c",
            "127.0.0.1:80/?to=http://a.b" to "http://127.0.0.1:80/?to=http://a.b",
        )
        for ((entered, address) in addresses) {
            assertEquals(address, addressOf(entered))
            assertTrue(address, isLocal(address))
        }
    }

    @Test
    fun otherPlacesAreNotLocal() {
        val addresses = listOf(
            "example.com",
            "https://example.com/localhost",
            "http://localhost.example.com",
            "http://localhost@example.com",
            "http://localhost:80@example.com",
            "http://localhost\\@example.com",
            "http://127.0.0.1.example.com",
            "0.0.0.0.example.com",
            "file:///localhost",
            "javascript://localhost/%0aalert(1)",
            "",
        )
        for (address in addresses) assertFalse(address, isLocal(addressOf(address)))
    }
}
