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

    @Test fun `material dark theme maps every pinned color role`() {
        val colors = values("colors.xml")
        val theme = values("themes.xml")
        assertTrue(theme.contains("""parent="Theme.Material3.Dark.NoActionBar""""))
        val roles = mapOf(
            "colorPrimary" to ("accent" to "#2DD4BE"),
            "colorOnPrimary" to ("on_primary" to "#06201C"),
            "colorPrimaryContainer" to ("primary_container" to "#17453E"),
            "colorOnPrimaryContainer" to ("on_primary_container" to "#9CF2E4"),
            "colorSecondary" to ("secondary" to "#A855F7"),
            "colorOnSecondary" to ("on_secondary" to "#1B0630"),
            "colorSecondaryContainer" to ("secondary_container" to "#4C2A73"),
            "colorOnSecondaryContainer" to ("on_secondary_container" to "#E8D3FF"),
            "colorSurface" to ("background" to "#0B0F14"),
            "colorOnSurface" to ("on_surface" to "#E6EAF0"),
            "colorSurfaceContainer" to ("surface_container" to "#1C2430"),
            "colorSurfaceContainerHigh" to ("surface_container_high" to "#232C39"),
            "colorOnSurfaceVariant" to ("on_surface_variant" to "#9AA6B2"),
            "colorOutline" to ("outline" to "#6E7A86"),
            "colorOutlineVariant" to ("outline_variant" to "#3A4450"),
            "colorError" to ("error" to "#F87171"),
            "colorOnError" to ("on_error" to "#3B0A0A"),
            "colorErrorContainer" to ("error_container" to "#4A1519"),
            "colorOnErrorContainer" to ("on_error_container" to "#FFDAD6"),
            "android:windowBackground" to ("background" to "#0B0F14"),
        )
        for ((attribute, role) in roles) {
            val (resource, hex) = role
            assertTrue("$resource must be $hex", colors.contains("""<color name="$resource">$hex</color>"""))
            assertTrue("theme must map $attribute to $resource",
                theme.contains("""<item name="$attribute">@color/$resource</item>"""))
        }
        assertTrue(colors.contains("""<color name="surface">#151B23</color>"""))
        for (attribute in listOf("android:windowLightStatusBar", "android:windowLightNavigationBar")) {
            assertTrue(theme.contains("""<item name="$attribute">false</item>"""))
        }
        for (attribute in listOf("android:statusBarColor", "android:navigationBarColor")) {
            assertTrue(theme.contains("""<item name="$attribute">@color/background</item>"""))
        }
    }

    @Test fun `legacy widgets and dialogs use dark contrast roles`() {
        val theme = values("themes.xml")
        fun style(name: String) = Regex("""<style name="$name"[^>]*>(.*?)</style>""", RegexOption.DOT_MATCHES_ALL)
            .find(theme)?.groupValues?.get(1) ?: error("Missing style $name")
        fun maps(styleName: String, attribute: String, value: String) {
            assertTrue("$styleName must map $attribute to $value",
                style(styleName).contains("""<item name="$attribute">$value</item>"""))
        }
        for (name in listOf("AppTheme", "AppTheme.FrameworkDialog")) {
            maps(name, "android:textColorPrimary", "@color/on_surface")
            maps(name, "android:textColorSecondary", "@color/on_surface_variant")
            maps(name, "android:textColorHint", "@color/on_surface_variant")
            maps(name, "android:windowLightNavigationBar", "false")
            maps(name, "android:navigationBarColor", "@color/background")
        }
        maps("AppTheme", "android:borderlessButtonStyle", "@style/AppTextButton")
        maps("AppTheme", "borderlessButtonStyle", "@style/AppTextButton")
        maps("AppTheme", "android:alertDialogTheme", "@style/AppTheme.FrameworkDialog")
        maps("AppTextButton", "android:textColor", "@color/on_surface")
        maps("AppTheme.FrameworkDialog", "android:colorBackground", "@color/surface_container_high")
        maps("AppTheme.FrameworkDialog", "android:buttonBarButtonStyle", "@style/AppFrameworkTextButton")
        maps("AppFrameworkTextButton", "android:textColor", "@color/on_surface")
    }

    @Test fun `pinned screen layouts exist`() {
        for (name in listOf("screen_sources", "screen_form", "screen_result", "dialog_key_backup")) {
            assertTrue("layout $name.xml missing", File(resDir, "layout/$name.xml").isFile)
        }
    }
}
