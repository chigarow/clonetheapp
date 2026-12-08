package com.clonetheapp.core.axml

import org.junit.Assert.*
import org.junit.Test

class StringPoolTest {
    @Test fun encodingsLengthsAndEdits() {
        for (utf8 in listOf(true, false)) for (sorted in listOf(true, false)) {
            val strings = listOf("", "a".repeat(127), "b".repeat(128), "c".repeat(255), "d".repeat(256), "é東京🌍", "x".repeat(if (utf8) 32767 else 32768))
            val bytes = poolBytes(strings, utf8, sorted)
            val pool = StringPool.parse(bytes)
            assertEquals(strings, pool.strings)
            assertEquals(utf8, pool.utf8)
            assertEquals(sorted, pool.sorted)
            assertArrayEquals(bytes, pool.encode())
            pool.replace(2, "nouveau 🌍")
            val reparsed = StringPool.parse(pool.encode())
            assertEquals("nouveau 🌍", reparsed[2])
            assertEquals(strings[3], reparsed[3])
            assertFalse(reparsed.sorted)
        }
    }
    @Test fun stylesSurvivePoolRebuild() {
        val base = poolBytes(listOf("styled", "b"))
        val styleStart = base.size + 4
        val styled = base.copyOfRange(0, 28) + le(0, 0, -1) + base.copyOfRange(36, base.size) + le(1, 0, 5, -1)
        styled.putInt(4, styled.size).putInt(12, 1).putInt(20, 40).putInt(24, styleStart)
        val pool = StringPool.parse(styled)
        assertArrayEquals(styled, pool.encode())
        pool.replace(0, "changed")
        val again = StringPool.parse(pool.encode())
        assertTrue(again.hasStyles)
        assertEquals("changed", again[0])
    }
}
