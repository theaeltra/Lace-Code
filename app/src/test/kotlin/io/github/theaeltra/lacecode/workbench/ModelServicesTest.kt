package io.github.theaeltra.lacecode.workbench

import io.github.theaeltra.lacecode.agent.KNOWN_SERVICES
import java.io.File
import java.security.GeneralSecurityException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ModelServicesTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val file by lazy { File(folder.root, "services") }
    private val claude = KNOWN_SERVICES.first().service.copy(key = "sk-secret")
    private var changes = 0

    /** Not a cipher, but the content is not readable, and another key cannot open it. */
    private class FakeSeal(private val key: Int) : Seal {
        var isBroken = false

        override fun close(content: ByteArray): ByteArray {
            if (isBroken) throw GeneralSecurityException()
            return byteArrayOf(key.toByte()) + content.map { (it.toInt() xor key).toByte() }
        }

        override fun open(sealed: ByteArray): ByteArray {
            if (sealed[0] != key.toByte()) throw GeneralSecurityException()
            return ByteArray(sealed.size - 1) { (sealed[it + 1].toInt() xor key).toByte() }
        }
    }

    private fun CoroutineScope.services(seal: Seal) = ModelServices(this, Dispatchers.IO, file, seal) { changes++ }

    @Test
    fun keysAreStoredSealedAndCanBeDeleted() = runBlocking {
        val services = services(FakeSeal(7))
        assertNull(services.secret())
        assertTrue(services.save(claude))
        assertFalse(file.readText().contains("sk-secret"))

        val later = services(FakeSeal(7))
        assertEquals("sk-secret", later.secret()!!.getJSONArray("services").getJSONObject(0).getString("key"))
        assertEquals(listOf(claude), later.all)
        assertTrue(later.save(claude.copy(key = "sk-new")))
        assertEquals(1, later.all.size)
        assertTrue(later.remove("claude"))
        assertNull(later.secret())
        assertFalse(file.exists())
        assertEquals(3, changes)
    }

    @Test
    fun aLostKeyOfAndroidIsNoticedAndNewKeysCanBeEntered() = runBlocking {
        services(FakeSeal(7)).save(claude)
        val services = services(FakeSeal(8))
        assertNull(services.secret())
        assertTrue(services.isDamaged)
        assertTrue(services.save(claude))
        assertFalse(services.isDamaged)
    }

    @Test
    fun nothingChangesWhenStoringFails() = runBlocking {
        val seal = FakeSeal(7)
        val services = services(seal)
        services.save(claude)
        seal.isBroken = true
        assertFalse(services.save(claude.copy(key = "sk-new")))
        assertEquals(listOf(claude), services.all)
        assertEquals(1, changes)
    }
}
