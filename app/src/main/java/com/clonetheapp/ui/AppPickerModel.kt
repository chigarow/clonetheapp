package com.clonetheapp.ui

import com.clonetheapp.adapters.AppEntry
import com.clonetheapp.adapters.filterAppEntries

/**
 * JVM-testable state for the installed-app picker. The query is the only
 * mutable state; [visible] is always derived from it, so a click can never
 * select from a stale filtered list.
 */
class AppPickerModel(private val entries: List<AppEntry>) {
    var query: String = ""

    fun visible(): List<AppEntry> = filterAppEntries(entries, query)

    /** The entry at a filtered position, or null when the position is out of range. */
    fun select(position: Int): AppEntry? = visible().getOrNull(position)
}
