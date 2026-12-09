package com.clonetheapp.core.zip

import com.clonetheapp.core.error.CloneException
import com.clonetheapp.core.error.ErrorCode.ARCHIVE_LIMIT_EXCEEDED

/**
 * Enforces [RebuildLimits] against bytes actually streamed, never header claims.
 * Used by the rebuild now and by extraction later.
 */
internal class StreamLimiter(private val limits: RebuildLimits) {
    private var streamedEntries = 0
    private var totalBytes = 0L
    private var entryBytes = 0L

    fun beginEntry(member: String) {
        streamedEntries++
        entryBytes = 0
        if (streamedEntries > limits.maxEntries)
            throw CloneException(ARCHIVE_LIMIT_EXCEEDED, member,
                "entry ${streamedEntries - 1} exceeds the ${limits.maxEntries} entry limit")
    }

    fun onBytes(count: Int, member: String) {
        if (count <= 0) return
        entryBytes += count
        totalBytes += count
        if (entryBytes > limits.maxEntryBytes)
            throw CloneException(ARCHIVE_LIMIT_EXCEEDED, member,
                "streamed $entryBytes entry bytes exceeds the ${limits.maxEntryBytes} per-entry limit")
        if (totalBytes > limits.maxTotalBytes)
            throw CloneException(ARCHIVE_LIMIT_EXCEEDED, member,
                "streamed $totalBytes total bytes exceeds the ${limits.maxTotalBytes} aggregate limit")
    }

    fun endEntry(compressedSize: Long, member: String) {
        val allowed = if (compressedSize > Long.MAX_VALUE / limits.maxExpansionRatio) Long.MAX_VALUE
        else compressedSize * limits.maxExpansionRatio
        if (entryBytes > allowed)
            throw CloneException(ARCHIVE_LIMIT_EXCEEDED, member,
                "streamed $entryBytes bytes from $compressedSize compressed bytes exceeds the ${limits.maxExpansionRatio} ratio limit")
    }
}
