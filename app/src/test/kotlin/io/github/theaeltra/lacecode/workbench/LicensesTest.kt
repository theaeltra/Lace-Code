package io.github.theaeltra.lacecode.workbench

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Test

class LicensesTest {
    @Test
    fun everyLicenseFileIsListed() {
        val files = File("src/main/assets/licenses").list().orEmpty().toSet()
        assertEquals(files, LICENSES.map { it.second }.toSet())
    }
}
