package com.clonetheapp.adapters

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Installed-app picker filter (plan Task 3 Step 1, RED first): the query is a
 * literal, case-insensitive substring over label and package name. Blank and
 * whitespace-only queries restore the full list in its original order; the
 * query is never regex-compiled.
 */
class InstalledAppsFilterTest {

    private fun entry(label: String, pkg: String) =
        AppEntry(label = label, packageName = pkg, isSplit = false, versionName = null)

    private val entries = listOf(
        entry("Coffee", "com.github.muellerma.coffee"),
        entry("Tailscale", "com.tailscale.ipn"),
        entry("ÁPP", "com.example.uppercase"),
        entry("a.b", "com.example.metachar"),
        entry("aXb", "com.example.decoy"),
        entry("(x", "com.example.paren"),
        entry("*", "com.example.star"),
    )

    @Test
    fun `blank query returns all`() {
        assertEquals(entries, filterAppEntries(entries, ""))
    }

    @Test
    fun `whitespace-only query behaves exactly like blank`() {
        assertEquals(entries, filterAppEntries(entries, "   \t\n"))
    }

    @Test
    fun `case-insensitive label match`() {
        assertEquals(listOf(entries[0]), filterAppEntries(entries, "coff"))
    }

    @Test
    fun `case-insensitive package match`() {
        assertEquals(listOf(entries[0]), filterAppEntries(entries, "mUeLLeRMa"))
    }

    @Test
    fun `mixed-case query matches label and package`() {
        assertEquals(listOf(entries[1]), filterAppEntries(entries, "tAiLsCaLe"))
    }

    @Test
    fun `uppercase non-ASCII query matches`() {
        assertEquals(listOf(entries[2]), filterAppEntries(entries, "ápp"))
    }

    @Test
    fun `metachar dot is literal`() {
        assertEquals(listOf(entries[3]), filterAppEntries(entries, "a.b"))
    }

    @Test
    fun `metachar paren and star never compile as regex`() {
        assertEquals(listOf(entries[5]), filterAppEntries(entries, "(x"))
        assertEquals(listOf(entries[6]), filterAppEntries(entries, "*"))
    }

    @Test
    fun `order is preserved`() {
        assertEquals(entries.subList(2, 7), filterAppEntries(entries, "com.example"))
    }

    @Test
    fun `no match returns empty`() {
        assertTrue(filterAppEntries(entries, "zzz-no-such-app").isEmpty())
    }
}
