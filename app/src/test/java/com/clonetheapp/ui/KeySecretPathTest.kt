package com.clonetheapp.ui

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * R3-1 (round 3): the passphrase reaches the manager as a CharArray read straight
 * from the field; no app-built String copy may exist on either dialog path.
 * The IME/Editable residual stays framework-owned (see the helper KDoc).
 */
class KeySecretPathTest {

    @Test
    fun `a char sequence becomes a fresh char array of its own characters`() {
        val source = "hunter2"
        val chars = source.toSecretChars()
        assertEquals("the helper copies the exact characters", source, String(chars))
        assertEquals("one character per input character", source.length, chars.size)
        chars.fill('\u0000')
        assertEquals("zeroing the copy never touches the source", "hunter2", source)
    }

    @Test
    fun `the dialog builds no passphrase string on either path`() {
        val source = File("src/main/java/com/clonetheapp/ui/KeyBackupDialog.kt")
        assertTrue("the dialog source must be on the test working dir", source.isFile)
        val text = source.readText()
        assertFalse("R3-1: no export path may stringify the passphrase", text.contains("toString().toCharArray()"))
        assertEquals(
            "both actions must hand the field's own characters to the manager",
            2,
            Regex("""\.text\.toSecretChars\(\)""").findAll(text).count(),
        )
    }
}
