package com.clonetheapp.core.zip

/** Safety limits enforced against bytes actually streamed through a rebuild. */
data class RebuildLimits(
    val maxEntries: Int = 10_000,
    val maxEntryBytes: Long = 1L shl 30,
    val maxTotalBytes: Long = (1L shl 32) - (1L shl 20),
    val maxExpansionRatio: Long = 100,
)
