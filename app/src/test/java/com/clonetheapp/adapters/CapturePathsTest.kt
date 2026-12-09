package com.clonetheapp.adapters

import com.clonetheapp.core.error.CloneException
import com.clonetheapp.core.error.ErrorCode.SOURCE_CHANGED_DURING_CAPTURE
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Typed capture fix (plan Task 3 Step 5, RED first): a package that vanished
 * between the picker listing and the run must surface as
 * SOURCE_CHANGED_DURING_CAPTURE, never a raw NameNotFoundException.
 */
class CapturePathsTest {

    @Test
    fun `missing package fails typed`() {
        val error = try {
            capturePaths("com.missing.app") { null }
            null
        } catch (e: Exception) {
            e
        }
        assertTrue("expected CloneException, got $error", error is CloneException)
        assertEquals(SOURCE_CHANGED_DURING_CAPTURE, (error as CloneException).code)
        assertEquals("com.missing.app", error.member)
    }

    @Test
    fun `lookup receives the requested package`() {
        val seen = mutableListOf<String>()
        try {
            capturePaths("com.probe") { seen += it; null }
        } catch (e: CloneException) {
            // expected: the probe package is absent
        }
        assertEquals(listOf("com.probe"), seen)
    }
}
