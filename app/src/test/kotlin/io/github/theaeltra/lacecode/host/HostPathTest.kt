package io.github.theaeltra.lacecode.host

import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HostPathTest {
    @Test
    fun knowsItsParts() {
        val path = HostPath("/home/a/b.txt")
        assertEquals("b.txt", path.name)
        assertEquals(HostPath("/home/a"), path.parent)
        assertEquals(HostPath("/"), HostPath("/home").parent)
        assertNull(HostPath("/").parent)
        assertEquals("/", HostPath("/").name)
        assertEquals(HostPath("/home"), HostPath("/").child("home"))
        assertEquals(path, HostPath("/home/a").child("b.txt"))
    }

    @Test
    fun knowsWhatIsInsideIt() {
        val folder = HostPath("/home/a")
        assertTrue(folder.isIn(folder))
        assertTrue(folder.child("b").isIn(folder))
        assertTrue(folder.isIn(HostPath("/")))
        assertFalse(HostPath("/home/ab").isIn(folder))
        assertEquals("b/c", HostPath("/home/a/b/c").relativeTo(folder))
        assertEquals("home", HostPath("/home").relativeTo(HostPath("/")))
        assertEquals("/other", HostPath("/other").relativeTo(folder))
    }

    @Test
    fun followsAMove() {
        val from = HostPath("/home/a")
        val to = HostPath("/home/z")
        assertEquals(to, from.moved(from, to))
        assertEquals(HostPath("/home/z/b"), HostPath("/home/a/b").moved(from, to))
        assertEquals(HostPath("/home/ab"), HostPath("/home/ab").moved(from, to))
    }

    @Test
    fun shortensTheHomeFolder() {
        val home = HostPath("/data/home")
        assertEquals("~", home.display(home))
        assertEquals("~/a", home.child("a").display(home))
        assertEquals("/data/homes", HostPath("/data/homes").display(home))
        assertEquals("/data/home", home.display(null))
    }

    @Test
    fun keepsBytesThatAreNotText() {
        val samples = listOf(
            byteArrayOf(0x61, -1, 0x62),
            byteArrayOf(-1, -2),
            byteArrayOf(0x61, 0xE2.toByte(), 0x82.toByte()),
            // Surrogates written as UTF-8 are not valid either.
            byteArrayOf(0xED.toByte(), 0xB2.toByte(), 0x80.toByte()),
            "é 👨‍👩‍👧".toByteArray(),
        )
        for (bytes in samples) {
            val text = HostText.decode(bytes)
            assertArrayEquals(bytes, HostText.encode(text))
            assertEquals(text, HostText.fromJson(HostText.json(text)))
        }
        assertEquals("a\uFFFDb", HostText.display(HostText.decode(samples[0])))
    }

    @Test
    fun sendsPlainNamesAsText() {
        assertEquals("/a/é👍", HostPath("/a/é👍").json())
        assertEquals("61ff", (HostText.json("a\uDCFF") as JSONObject).getString("raw"))
    }
}
