package com.clonetheapp.core.axml

import com.clonetheapp.core.error.CloneException
import com.clonetheapp.core.error.ErrorCode
import org.junit.Assert.*
import org.junit.Test

class MalformedAxmlTest {
    private fun malformed(bytes: ByteArray) {
        try { AxmlDocument.parse(bytes); fail("accepted malformed AXML") }
        catch (e: CloneException) { assertEquals(ErrorCode.MALFORMED_AXML, e.code) }
    }
    @Test fun truncatedHeadersSizesOffsetsAndIndices() {
        val valid = writerManifest()
        malformed(valid.copyOf(11).putInt(4, 11))
        malformed(valid.clone().putInt(12, Int.MAX_VALUE))
        malformed(valid.clone().putInt(28, Int.MAX_VALUE))
        malformed(valid.clone().putInt(36, Int.MAX_VALUE))
        val pattern = le(-1, 1, 2, 8 or (3 shl 24), 2)
        val at = valid.indices.first { i -> i + pattern.size <= valid.size && valid.copyOfRange(i, i + pattern.size).contentEquals(pattern) }
        malformed(valid.clone().putInt(at + 16, 9999))
        malformed(valid.copyOf(valid.size - 1))
    }
    @Test fun everyTruncationIsMechanicalFailure() {
        val valid = golden()
        for (end in valid.indices) malformed(valid.copyOf(end))
    }
}
