package com.clonetheapp.ui

import com.clonetheapp.adapters.HistoryEntry
import com.clonetheapp.adapters.HistoryStatus

/** One rendered history row: the stored entry plus its LIVE status and versions. */
data class HistoryRowModel(
    val entry: HistoryEntry,
    val status: HistoryStatus,
    val displayLabel: String,
    val sourceVersionCode: Long?,
)

/**
 * Pure status derivation, first match wins: a file-kind entry can never be
 * updated; clone/source presence and both versions are LIVE `packageFacts`
 * results, never the stored provenance. Entries keep store order.
 */
fun buildRows(
    entries: List<HistoryEntry>,
    sourceInstalled: Set<String>,
    sourceVersionOf: (String) -> Long?,
    cloneInstalled: Set<String>,
    cloneVersionOf: (String) -> Long?,
): List<HistoryRowModel> = entries.map { entry ->
    val installedKind = entry.sourceKind == "installed"
    val sourceVersion = if (installedKind) sourceVersionOf(entry.originalPackage) else null
    val cloneVersion = if (installedKind && entry.clonePackage in cloneInstalled) {
        cloneVersionOf(entry.clonePackage)
    } else {
        null
    }
    val status = when {
        !installedKind -> HistoryStatus.NotUpdatable
        entry.clonePackage !in cloneInstalled -> HistoryStatus.NotInstalled
        entry.originalPackage !in sourceInstalled -> HistoryStatus.SourceMissing
        sourceVersion == null || cloneVersion == null -> HistoryStatus.NotUpdatable
        sourceVersion > cloneVersion -> HistoryStatus.UpdateAvailable
        else -> HistoryStatus.UpToDate
    }
    HistoryRowModel(
        entry = entry,
        status = status,
        displayLabel = entry.labelLiteral ?: entry.originalLabel,
        sourceVersionCode = sourceVersion,
    )
}

/** Container attr for the status pill, or null for plain statuses. */
fun statusPillAttr(status: HistoryStatus): Int? = when (status) {
    HistoryStatus.NotInstalled -> com.google.android.material.R.attr.colorSecondaryContainer
    HistoryStatus.UpdateAvailable -> com.google.android.material.R.attr.colorPrimaryContainer
    HistoryStatus.UpToDate -> com.google.android.material.R.attr.colorSurfaceVariant
    else -> null
}

/** On-color pill text attr paired with [statusPillAttr], or null for plain statuses. */
fun statusPillTextAttr(status: HistoryStatus): Int? = when (status) {
    HistoryStatus.UpdateAvailable -> com.google.android.material.R.attr.colorOnPrimaryContainer
    HistoryStatus.NotInstalled -> com.google.android.material.R.attr.colorOnSecondaryContainer
    HistoryStatus.UpToDate -> com.google.android.material.R.attr.colorOnSurfaceVariant
    else -> null
}

enum class HistorySort { Recent, Oldest, NameAz, NameZa, Status }

/** Pure search + sort over cached rows; every sort is stable for equal keys. */
fun filterRows(rows: List<HistoryRowModel>, query: String, sort: HistorySort): List<HistoryRowModel> {
    val q = query.trim().lowercase()
    val filtered = if (q.isEmpty()) {
        rows
    } else {
        rows.filter { row ->
            row.displayLabel.lowercase().contains(q) ||
                row.entry.originalLabel.lowercase().contains(q) ||
                row.entry.clonePackage.lowercase().contains(q) ||
                row.entry.originalPackage.lowercase().contains(q)
        }
    }
    return when (sort) {
        HistorySort.Recent -> filtered.sortedByDescending { it.entry.updatedAtMs }
        HistorySort.Oldest -> filtered.sortedBy { it.entry.updatedAtMs }
        HistorySort.NameAz -> filtered.sortedBy { it.displayLabel.lowercase() }
        HistorySort.NameZa -> filtered.sortedByDescending { it.displayLabel.lowercase() }
        HistorySort.Status -> filtered.sortedWith(
            compareBy<HistoryRowModel> { statusPriority(it.status) }
                .thenByDescending { it.entry.updatedAtMs },
        )
    }
}

private fun statusPriority(status: HistoryStatus): Int = when (status) {
    HistoryStatus.NotInstalled -> 0
    HistoryStatus.UpdateAvailable -> 1
    HistoryStatus.SourceMissing -> 2
    HistoryStatus.NotUpdatable -> 3
    HistoryStatus.UpToDate -> 4
}
