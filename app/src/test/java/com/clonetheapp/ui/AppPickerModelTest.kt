package com.clonetheapp.ui

import com.clonetheapp.adapters.AppEntry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Picker state (plan Task 3 Step 2, RED first): visible() derives from the
 * current query and select(position) maps a FILTERED position to the exact
 * entry. The stale-list regression is the pinned bug vector.
 */
class AppPickerModelTest {

    private fun entry(label: String, pkg: String) =
        AppEntry(label = label, packageName = pkg, isSplit = false, versionName = null)

    private val coffee = entry("Coffee", "com.coffee")
    private val tailscale = entry("Tailscale", "com.tail")
    private val zeta = entry("Zeta", "com.zeta")
    private val all = listOf(coffee, tailscale, zeta)

    @Test
    fun `visible filters per query`() {
        val model = AppPickerModel(all)
        assertEquals(all, model.visible())
        model.query = "tail"
        assertEquals(listOf(tailscale), model.visible())
        model.query = ""
        assertEquals(all, model.visible())
    }

    @Test
    fun `select maps the filtered position, not the unfiltered one`() {
        val model = AppPickerModel(all)
        assertEquals(coffee, model.select(0))
        model.query = "z"
        assertEquals(zeta, model.select(0))
    }

    @Test
    fun `select after a query change never returns a stale list entry`() {
        val model = AppPickerModel(all)
        model.query = "a"
        assertEquals(listOf(tailscale, zeta), model.visible())
        assertEquals(zeta, model.select(1))
        model.query = "tail"
        assertEquals(listOf(tailscale), model.visible())
        assertEquals(tailscale, model.select(0))
    }

    @Test
    fun `out-of-range positions are ignored`() {
        val model = AppPickerModel(all)
        assertNull(model.select(-1))
        assertNull(model.select(3))
        model.query = "z"
        assertNull(model.select(1))
    }

    @Test
    fun `non-null versionName survives the picker model`() {
        val versioned = AppEntry(
            label = "Coffee",
            packageName = "com.coffee",
            isSplit = false,
            versionName = "v2.4.1",
        )
        val model = AppPickerModel(listOf(versioned))
        assertEquals("v2.4.1", model.visible().single().versionName)
        assertEquals("v2.4.1", model.select(0)?.versionName)
        model.query = "cof"
        assertEquals("v2.4.1", model.select(0)?.versionName)
    }
}
