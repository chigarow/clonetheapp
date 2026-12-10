package com.clonetheapp.ui

import com.clonetheapp.adapters.HistoryEntry
import com.clonetheapp.adapters.HistoryStatus
import org.junit.Assert.assertEquals
import org.junit.Test

/** Task 4: pure row builder; live versions gate the badge, stored history never does. */
class HistoryRowModelTest {

    private fun entry(
        clone: String = "com.foo2",
        original: String = "com.foo",
        originalLabel: String = "Original",
        labelLiteral: String? = "Clone 2",
        kind: String = "installed",
        lastInstall: String = "none",
    ) = HistoryEntry(
        clonePackage = clone,
        originalPackage = original,
        originalLabel = originalLabel,
        labelLiteral = labelLiteral,
        keepOriginalLabel = labelLiteral == null,
        sourceKind = kind,
        sourceVersionCode = 1L,
        createdAtMs = 1L,
        updatedAtMs = 1L,
        lastInstall = lastInstall,
    )

    private fun rows(
        entry: HistoryEntry,
        sourceInstalled: Set<String> = setOf("com.foo"),
        sourceVersion: Long? = 9L,
        cloneInstalled: Set<String> = setOf("com.foo2"),
        cloneVersion: Long? = 7L,
    ): List<HistoryRowModel> = buildRows(
        entries = listOf(entry),
        sourceInstalled = sourceInstalled,
        sourceVersionOf = { sourceVersion },
        cloneInstalled = cloneInstalled,
        cloneVersionOf = { cloneVersion },
    )

    @Test fun `a newer installed source offers an update`() {
        val row = rows(entry()).single()
        assertEquals(HistoryStatus.UpdateAvailable, row.status)
        assertEquals(9L, row.sourceVersionCode)
    }

    @Test fun `equal or older source versions are up to date`() {
        assertEquals(HistoryStatus.UpToDate, rows(entry(), sourceVersion = 7L).single().status)
        assertEquals(HistoryStatus.UpToDate, rows(entry(), sourceVersion = 6L).single().status)
    }

    @Test fun `a missing clone is not installed`() {
        val row = rows(entry(), cloneInstalled = emptySet()).single()
        assertEquals(HistoryStatus.NotInstalled, row.status)
    }

    @Test fun `a missing source is reported as source missing`() {
        val row = rows(entry(), sourceInstalled = emptySet()).single()
        assertEquals(HistoryStatus.SourceMissing, row.status)
    }

    @Test fun `a file source entry is not updatable`() {
        val row = rows(entry(kind = "file")).single()
        assertEquals(HistoryStatus.NotUpdatable, row.status)
    }

    @Test fun `a null live source version is not updatable`() {
        val row = rows(entry(), sourceVersion = null).single()
        assertEquals(HistoryStatus.NotUpdatable, row.status)
    }

    @Test fun `a null live clone version is not updatable`() {
        val row = rows(entry(), cloneVersion = null).single()
        assertEquals(HistoryStatus.NotUpdatable, row.status)
    }

    @Test fun `keep original entries show the stored original label`() {
        val row = rows(entry(labelLiteral = null, originalLabel = "Original")).single()
        assertEquals("Original", row.displayLabel)
    }

    @Test fun `a custom label wins over the original label`() {
        val row = rows(entry(labelLiteral = "Clone 2", originalLabel = "Original")).single()
        assertEquals("Clone 2", row.displayLabel)
    }

    @Test fun `a failed install never hides a live update`() {
        val row = rows(entry(lastInstall = "failed"), sourceVersion = 9L).single()
        assertEquals("the badge is live-only, not install-status gated", HistoryStatus.UpdateAvailable, row.status)
    }

    @Test fun `entries keep their store order`() {
        val built = buildRows(
            entries = listOf(
                entry(clone = "com.a1", original = "com.a"),
                entry(clone = "com.b1", original = "com.b"),
                entry(clone = "com.c1", original = "com.c"),
            ),
            sourceInstalled = setOf("com.a", "com.b", "com.c"),
            sourceVersionOf = { 9L },
            cloneInstalled = setOf("com.a1", "com.b1", "com.c1"),
            cloneVersionOf = { 7L },
        )
        assertEquals(listOf("com.a1", "com.b1", "com.c1"), built.map { it.entry.clonePackage })
    }
}
