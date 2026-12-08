package com.clonetheapp.ui

import com.clonetheapp.core.error.ErrorCode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Config check (labeled as such, not behavior RED): pins the dark palette and
 * the strings.xml error-code message map against core's ErrorCode. Reads the
 * module resources from the repo tree; falls back to the app/-prefixed path
 * when the test working directory is the repo root.
 */
class UiResourceContractTest {

    private val resDir = sequenceOf(File("src/main/res"), File("app/src/main/res"))
        .first { it.isDirectory }

    private fun values(name: String): String = File(resDir, "values/$name").readText()

    @Test fun `error code count is pinned at 42`() {
        assertEquals(42, ErrorCode.entries.size)
    }

    @Test fun `error message map covers all 42 codes`() {
        val strings = values("strings.xml")
        for (code in ErrorCode.entries) {
            assertTrue("strings.xml missing err_${code.name}", strings.contains("name=\"err_${code.name}\""))
        }
    }

    @Test fun `palette pins near-black background, teal accent, violet secondary`() {
        val colors = values("colors.xml")
        assertTrue("background must be #0B0F14", colors.contains("""<color name="background">#0B0F14</color>"""))
        assertTrue("accent must be teal #2DD4BE", colors.contains("""<color name="accent">#2DD4BE</color>"""))
        assertTrue("secondary must be violet #A855F7", colors.contains("""<color name="secondary">#A855F7</color>"""))
    }

    @Test fun `pinned screen layouts exist`() {
        for (name in listOf("screen_sources", "screen_form", "screen_result", "dialog_key_backup")) {
            assertTrue("layout $name.xml missing", File(resDir, "layout/$name.xml").isFile)
        }
    }
}
