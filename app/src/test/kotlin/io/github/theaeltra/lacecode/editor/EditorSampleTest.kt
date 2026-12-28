package io.github.theaeltra.lacecode.editor

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class EditorSampleTest {
    @Test
    fun theLargeSampleHasTheLinesOfTheTarget() {
        assertEquals(LARGE_LINES, largeRust().count { it == '\n' })
    }

    @Test
    fun everyOtherSampleIsAnAsset() {
        for (sample in EditorSample.entries - EditorSample.Large) {
            assertTrue(sample.fileName, File("src/main/assets/samples/${sample.fileName}").isFile)
        }
    }
}
