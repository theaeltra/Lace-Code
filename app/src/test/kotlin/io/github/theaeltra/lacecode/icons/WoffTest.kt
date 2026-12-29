package io.github.theaeltra.lacecode.icons

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.util.zip.DeflaterOutputStream
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Test

class WoffTest {
    private val large = ByteArray(1_001) { (it % 7).toByte() }
    private val small = byteArrayOf(1, 2, 3)

    private fun pack(content: ByteArray) =
        ByteArrayOutputStream().also { out -> DeflaterOutputStream(out).use { it.write(content) } }.toByteArray()

    private fun woff(): ByteArray {
        val packed = pack(large)
        val start = 44 + 2 * 20
        return ByteBuffer.allocate(start + packed.size + small.size).apply {
            putInt(0x774F4646).putInt(0x00010000).putInt(capacity()).putShort(2)
            position(44)
            putInt(0x676C7966).putInt(start).putInt(packed.size).putInt(large.size).putInt(11)
            putInt(0x68656164).putInt(start + packed.size).putInt(small.size).putInt(small.size).putInt(22)
            put(packed).put(small)
        }.array()
    }

    @Test
    fun theTablesComeBackAsTheyWere() {
        val font = ByteBuffer.wrap(plainFont(woff()))
        assertEquals(0x00010000, font.getInt(0))
        assertEquals(2, font.getShort(4).toInt())
        assertEquals(12 + 32 + 1_004 + 4, font.capacity())
        for ((index, content) in listOf(large, small).withIndex()) {
            val entry = 12 + index * 16
            val offset = font.getInt(entry + 8)
            assertEquals(0, offset % 4)
            assertEquals(content.size, font.getInt(entry + 12))
            assertArrayEquals(content, font.array().copyOfRange(offset, offset + content.size))
        }
    }

    @Test
    fun brokenFontsAreRefused() {
        val file = woff()
        assertThrows(IOException::class.java) { plainFont(file.copyOf(60)) }
        assertThrows(IOException::class.java) { plainFont(file.copyOf(file.size - 1)) }
        assertThrows(IOException::class.java) { plainFont(file.clone().also { it[84] = 0 }) }
        assertThrows(IOException::class.java) { plainFont("wOF2".toByteArray() + ByteArray(60)) }
        val plain = ByteArray(20)
        assertSame(plain, plainFont(plain))
    }
}
