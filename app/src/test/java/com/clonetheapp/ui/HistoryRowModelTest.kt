package com.clonetheapp.ui

import com.clonetheapp.adapters.HistoryEntry
import com.clonetheapp.adapters.HistoryStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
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

    private fun filterRow(
        clone: String,
        original: String = "com.foo",
        originalLabel: String = "Original",
        displayLabel: String = "Clone",
        status: HistoryStatus = HistoryStatus.UpToDate,
        updatedAt: Long = 1L,
    ) = HistoryRowModel(
        entry = HistoryEntry(
            clonePackage = clone,
            originalPackage = original,
            originalLabel = originalLabel,
            labelLiteral = null,
            keepOriginalLabel = true,
            sourceKind = "installed",
            sourceVersionCode = null,
            createdAtMs = updatedAt,
            updatedAtMs = updatedAt,
            lastInstall = "none",
        ),
        status = status,
        displayLabel = displayLabel,
        sourceVersionCode = null,
    )

    @Test fun `filter matches by display label`() {
        val rows = listOf(
            filterRow(clone = "com.a2", displayLabel = "Photos Clone"),
            filterRow(clone = "com.b2", displayLabel = "Music Clone"),
        )
        assertEquals(listOf("com.a2"), filterRows(rows, "photos", HistorySort.Recent).map { it.entry.clonePackage })
    }

    @Test fun `filter matches by clone package`() {
        val rows = listOf(
            filterRow(clone = "com.foo2", displayLabel = "Photos Clone"),
            filterRow(clone = "com.bar2", displayLabel = "Music Clone"),
        )
        assertEquals(listOf("com.foo2"), filterRows(rows, "foo2", HistorySort.Recent).map { it.entry.clonePackage })
    }

    @Test fun `filter match is case-insensitive and trims the query`() {
        val rows = listOf(
            filterRow(clone = "com.a2", displayLabel = "Photos Clone"),
            filterRow(clone = "com.b2", displayLabel = "Music Clone"),
        )
        assertEquals(listOf("com.a2"), filterRows(rows, "  pHoToS  ", HistorySort.Recent).map { it.entry.clonePackage })
    }

    @Test fun `blank query returns all rows`() {
        val rows = listOf(
            filterRow(clone = "com.a2", updatedAt = 3L),
            filterRow(clone = "com.b2", updatedAt = 2L),
            filterRow(clone = "com.c2", updatedAt = 1L),
        )
        assertEquals(rows.map { it.entry.clonePackage }, filterRows(rows, "   ", HistorySort.Recent).map { it.entry.clonePackage })
    }

    @Test fun `query with no matches returns empty`() {
        val rows = listOf(filterRow(clone = "com.a2", displayLabel = "Photos Clone"))
        assertEquals(emptyList<HistoryRowModel>(), filterRows(rows, "zzzz", HistorySort.Recent))
    }

    @Test fun `sort by name ascending`() {
        val rows = listOf(
            filterRow(clone = "com.b2", displayLabel = "banana"),
            filterRow(clone = "com.a2", displayLabel = "Apple"),
            filterRow(clone = "com.c2", displayLabel = "cherry"),
        )
        assertEquals(
            listOf("Apple", "banana", "cherry"),
            filterRows(rows, "", HistorySort.NameAz).map { it.displayLabel },
        )
    }

    @Test fun `sort by name descending`() {
        val rows = listOf(
            filterRow(clone = "com.b2", displayLabel = "banana"),
            filterRow(clone = "com.a2", displayLabel = "Apple"),
            filterRow(clone = "com.c2", displayLabel = "cherry"),
        )
        assertEquals(
            listOf("cherry", "banana", "Apple"),
            filterRows(rows, "", HistorySort.NameZa).map { it.displayLabel },
        )
    }

    @Test fun `sort by oldest first`() {
        val rows = listOf(
            filterRow(clone = "com.a2", updatedAt = 30L),
            filterRow(clone = "com.b2", updatedAt = 10L),
            filterRow(clone = "com.c2", updatedAt = 20L),
        )
        assertEquals(
            listOf("com.b2", "com.c2", "com.a2"),
            filterRows(rows, "", HistorySort.Oldest).map { it.entry.clonePackage },
        )
    }

    @Test fun `sort by status puts not installed first and up to date last`() {
        val rows = listOf(
            filterRow(clone = "com.up2date", status = HistoryStatus.UpToDate, updatedAt = 100L),
            filterRow(clone = "com.notupdatable", status = HistoryStatus.NotUpdatable, updatedAt = 90L),
            filterRow(clone = "com.sourcemissing", status = HistoryStatus.SourceMissing, updatedAt = 80L),
            filterRow(clone = "com.update", status = HistoryStatus.UpdateAvailable, updatedAt = 70L),
            filterRow(clone = "com.notinstalledold", status = HistoryStatus.NotInstalled, updatedAt = 10L),
            filterRow(clone = "com.notinstallednew", status = HistoryStatus.NotInstalled, updatedAt = 20L),
        )
        val sorted = filterRows(rows, "", HistorySort.Status)
        assertEquals(HistoryStatus.NotInstalled, sorted.first().status)
        assertEquals(HistoryStatus.UpToDate, sorted.last().status)
        assertEquals(
            listOf(
                "com.notinstallednew", "com.notinstalledold", "com.update",
                "com.sourcemissing", "com.notupdatable", "com.up2date",
            ),
            sorted.map { it.entry.clonePackage },
        )
    }

    @Test fun `sort by recent orders by updated desc`() {
        val rows = listOf(
            filterRow(clone = "com.a2", updatedAt = 10L),
            filterRow(clone = "com.b2", updatedAt = 30L),
            filterRow(clone = "com.c2", updatedAt = 20L),
        )
        assertEquals(
            listOf("com.b2", "com.c2", "com.a2"),
            filterRows(rows, "", HistorySort.Recent).map { it.entry.clonePackage },
        )
    }

    @Test fun `status pill attr for not installed is secondary container`() {
        assertEquals(
            com.google.android.material.R.attr.colorSecondaryContainer,
            statusPillAttr(HistoryStatus.NotInstalled),
        )
    }

    @Test fun `status pill attr for update available is primary container`() {
        assertEquals(
            com.google.android.material.R.attr.colorPrimaryContainer,
            statusPillAttr(HistoryStatus.UpdateAvailable),
        )
    }

    @Test fun `status pill attr for up to date is surface variant`() {
        assertEquals(
            com.google.android.material.R.attr.colorSurfaceVariant,
            statusPillAttr(HistoryStatus.UpToDate),
        )
    }

    @Test fun `status pill attr for source missing is null`() {
        assertNull(statusPillAttr(HistoryStatus.SourceMissing))
    }

    @Test fun `status pill attr for not updatable is null`() {
        assertNull(statusPillAttr(HistoryStatus.NotUpdatable))
    }

    @Test fun `status pill text attr for update available is on primary container`() {
        assertEquals(
            com.google.android.material.R.attr.colorOnPrimaryContainer,
            statusPillTextAttr(HistoryStatus.UpdateAvailable),
        )
    }

    @Test fun `status pill text attr for up to date is on surface variant`() {
        assertEquals(
            com.google.android.material.R.attr.colorOnSurfaceVariant,
            statusPillTextAttr(HistoryStatus.UpToDate),
        )
    }

    @Test fun `status pill text attr for not installed is on secondary container`() {
        assertEquals(
            com.google.android.material.R.attr.colorOnSecondaryContainer,
            statusPillTextAttr(HistoryStatus.NotInstalled),
        )
    }

    @Test fun `status pill text attr for source missing is null`() {
        assertNull(statusPillTextAttr(HistoryStatus.SourceMissing))
    }

    @Test fun `status pill text attr for not updatable is null`() {
        assertNull(statusPillTextAttr(HistoryStatus.NotUpdatable))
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
