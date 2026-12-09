package com.clonetheapp.core.output

import com.clonetheapp.core.error.CloneException
import com.clonetheapp.core.error.ErrorCode.EXPORT_ZIP32_LIMIT_EXCEEDED
import org.junit.Assert.*
import org.junit.Test

class Zip32BudgetTest {
    private fun rejected(budget: Zip32Budget, sizes: List<Long>, names: List<String>): CloneException {
        val failure = assertThrows(CloneException::class.java) { budget.check(sizes, names) }
        assertEquals(EXPORT_ZIP32_LIMIT_EXCEEDED, failure.code)
        return failure
    }

    @Test fun `entry size sentinel is excluded without allocating giant files`() {
        Zip32Budget(maxEntrySize = 10).check(listOf(9), listOf("a"))
        assertEquals("a", rejected(Zip32Budget(maxEntrySize = 10), listOf(10), listOf("a")).member)
        assertEquals("a", rejected(Zip32Budget(), listOf(0xFFFFFFFFL), listOf("a")).member)
    }

    @Test fun `local header offsets include data and utf8 name bytes`() {
        // First local record is 30 + 2 UTF-8 bytes + 3 payload bytes = 35.
        Zip32Budget(maxLocalOffset = 36).check(listOf(3, 0), listOf("é", "b"))
        assertEquals("b", rejected(Zip32Budget(maxLocalOffset = 35), listOf(3, 0), listOf("é", "b")).member)
    }

    @Test fun `central directory size counts fixed headers and utf8 names`() {
        // 46 + 2 = 48 bytes, with no extra fields or comments.
        Zip32Budget(maxCentralDirectorySize = 49).check(listOf(0), listOf("é"))
        rejected(Zip32Budget(maxCentralDirectorySize = 48), listOf(0), listOf("é"))
    }

    @Test fun `central directory offset includes local headers names and payload`() {
        Zip32Budget(maxCentralDirectoryOffset = 36).check(listOf(3), listOf("é"))
        rejected(Zip32Budget(maxCentralDirectoryOffset = 35), listOf(3), listOf("é"))
    }

    @Test fun `output ceiling rejects central directory end at ceiling but accepts one below`() {
        // Local 30 + 1 + 3 = 34; central 46 + 1 = 47; EOCD starts at 81.
        Zip32Budget(maxOutputOffset = 82).check(listOf(3), listOf("a"))
        rejected(Zip32Budget(maxOutputOffset = 81), listOf(3), listOf("a"))
    }

    @Test fun `entry count sentinel is excluded`() {
        Zip32Budget().check(List(65534) { 0L }, List(65534) { "a" })
        rejected(Zip32Budget(), List(65535) { 0L }, List(65535) { "a" })
    }

    @Test fun `invalid sizes arity and oversized encoded names fail closed`() {
        rejected(Zip32Budget(), listOf(-1), listOf("a"))
        rejected(Zip32Budget(), listOf(Long.MAX_VALUE), listOf("a"))
        rejected(Zip32Budget(), listOf(1), emptyList())
        rejected(Zip32Budget(), listOf(0), listOf("é".repeat(32768)))
    }
}
