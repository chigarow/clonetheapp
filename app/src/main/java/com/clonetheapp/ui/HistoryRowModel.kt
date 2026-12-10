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
