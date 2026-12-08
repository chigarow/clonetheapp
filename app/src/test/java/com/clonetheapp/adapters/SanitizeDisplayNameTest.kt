package com.clonetheapp.adapters

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Council round 7: provider display names are untrusted. One sanitization
 * pass at the pick entry feeds displayName, fileBase and the staged path:
 * no path separators, no dot segments, no control characters, and the name
 * portion is byte-capped so the "pick-<uuid>-" prefix keeps the staged file
 * name within the 255-byte filename limit.
 */
class SanitizeDisplayNameTest {
    @Test
    fun `hostile name sanitizes to a safe label and path portion`() {
        val clean = sanitizeDisplayName("../../evil\n\t.apk")
        assertFalse("no path separators", clean.contains('/') || clean.contains('\\'))
        assertFalse("no dot segments survive", clean.contains(".."))
        assertFalse("no control characters", clean.any { it.code < 32 || it.code == 127 })
        assertEquals("evil.apk", clean)
        // A name that is only dots/separators falls back to the default.
        assertEquals("picked.apk", sanitizeDisplayName(".."))
        assertEquals("picked.apk", sanitizeDisplayName("/../"))
    }

    @Test
    fun `long names are byte-capped within the staged filename budget`() {
        val long = "p" + "a".repeat(300) + ".apk"
        val clean = sanitizeDisplayName(long)
        val staged = "pick-${java.util.UUID.randomUUID()}-$clean"
        assertTrue(
            "staged name must stay within the 255-byte filename limit, was ${staged.toByteArray(Charsets.UTF_8).size}",
            staged.toByteArray(Charsets.UTF_8).size <= 255,
        )
    }

    @Test
    fun `ordinary names pass through unchanged`() {
        assertEquals("Photos.apk", sanitizeDisplayName("Photos.apk"))
        assertEquals("Coffee 7.apk", sanitizeDisplayName("Coffee 7.apk"))
    }
}
