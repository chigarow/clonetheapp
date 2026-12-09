package com.clonetheapp.domain

/**
 * Shared summary of a clone source (SAF-picked file or installed app), mined by the
 * adapters. [resolvedLabel] is the installed entry label, else the SAF display name
 * fallback; null when unresolvable, in which case the suggested label starts from the
 * file base and the user edits it.
 */
data class SourceSummary(
    val originalPackage: String,
    val fileBase: String,
    val resolvedLabel: String?,
) {
    /** Label base for suggestions: resolved label when present, else the file base. */
    val labelBase: String get() = resolvedLabel ?: fileBase
}
