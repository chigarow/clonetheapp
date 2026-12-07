package com.clonemyapp.adapters

/** One installed launcher app offered as a clone source. */
data class AppEntry(
    val label: String,
    val packageName: String,
    val isSplit: Boolean,
    val versionName: String?,
)

/** Installed-app source seam (QUERY_ALL_PACKAGES list + capture live in Task 12). */
interface InstalledAppsAdapter {
    fun listInstalled(): List<AppEntry>
}
