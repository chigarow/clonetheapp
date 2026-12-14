package com.clonetheapp.ui

import com.clonetheapp.core.error.ErrorCode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

/** Task 8: a missing err_<CODE> resource degrades to the code name, never a raw id or a crash. */
class ErrorCodeTextTest {

    @Test fun `lookup returning null falls back to the code name without resolving`() {
        var resolved = false
        val text = errorCodeText("MISSING", lookup = { null }, resolve = { resolved = true; "resolved" })
        assertEquals("MISSING", text)
        assertFalse("resolve must not run when lookup is null", resolved)
    }

    @Test fun `lookup returning zero falls back to the code name and resolve never sees zero`() {
        var resolvedId: Int? = null
        val text = errorCodeText("MISSING", lookup = { 0 }, resolve = { id -> resolvedId = id; "resolved" })
        assertEquals("MISSING", text)
        assertEquals(null, resolvedId)
    }

    @Test fun `real code resolves through a fake lookup keyed by resource name`() {
        val ids = mapOf("err_${ErrorCode.INPUT_UNREADABLE.name}" to 42)
        val text = errorCodeText(ErrorCode.INPUT_UNREADABLE.name, lookup = { ids[it] }, resolve = { id -> "resolved-$id" })
        assertEquals("resolved-42", text)
    }
}
