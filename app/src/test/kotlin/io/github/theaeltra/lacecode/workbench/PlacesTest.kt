package io.github.theaeltra.lacecode.workbench

import io.github.theaeltra.lacecode.host.HostPath
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PlacesTest {
    private val places = Places()

    private fun at(name: String, line: Int) = Place(HostPath("/p/$name"), line, 1)

    @Test
    fun smallMovesAreTheSamePlace() {
        places.visit(at("a", 1))
        places.visit(at("a", 9))
        assertFalse(places.canGoBack)
        places.visit(at("a", 200))
        assertEquals(at("a", 9), places.back())
        assertNull(places.back())
        assertTrue(places.canGoForward)
        assertEquals(at("a", 200), places.forward())
        assertNull(places.forward())
    }

    @Test
    fun goingBackIsNoNewPlace() {
        places.visit(at("a", 500))
        places.visit(at("b", 1))
        places.back()
        // The file has become shorter.
        places.visit(at("a", 100))
        assertTrue(places.canGoForward)
        assertEquals(at("b", 1), places.forward())
    }

    @Test
    fun aNewJumpForgetsWhatWasAhead() {
        places.visit(at("a", 1))
        places.visit(at("b", 1))
        places.back()
        places.visit(at("a", 1))
        places.visit(at("c", 1))
        assertFalse(places.canGoForward)
        assertEquals(at("a", 1), places.back())
    }

    @Test
    fun onlyTheLastOnesAreKept() {
        for (line in 1..100) places.visit(at("a", line * 100))
        assertEquals(49, generateSequence { places.back() }.count())
        assertTrue(places.canGoForward)
    }

    @Test
    fun followsRenamesAndDropsDeletedFiles() {
        places.visit(at("a", 1))
        places.visit(at("b", 1))
        places.visit(at("c", 1))
        places.onMoved(HostPath("/p/a"), HostPath("/p/d"))
        places.onDeleted(HostPath("/p/b"))
        assertEquals(at("d", 1), places.back())
        assertEquals(at("c", 1), places.forward())
        places.onDeleted(HostPath("/p"))
        assertFalse(places.canGoBack || places.canGoForward)
        places.visit(at("e", 1))
        assertFalse(places.canGoBack)
    }
}
