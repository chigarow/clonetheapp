package com.clonetheapp.ui

import com.clonetheapp.core.error.ErrorCode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import kotlin.math.pow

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

    /** Every layout directory (base plus config variants). */
    private val layoutDirs: List<File>
        get() = resDir.listFiles().orEmpty().filter { it.isDirectory && it.name.startsWith("layout") }

    private fun idsIn(file: File): Set<String> {
        val android = "http://schemas.android.com/apk/res/android"
        val elements = javax.xml.parsers.DocumentBuilderFactory.newInstance()
            .apply { isNamespaceAware = true }.newDocumentBuilder()
            .parse(file).getElementsByTagName("*")
        return (0 until elements.length).mapNotNull { index ->
            (elements.item(index) as org.w3c.dom.Element).getAttributeNS(android, "id")
                .takeIf { it.startsWith("@+id/") || it.startsWith("@id/") }
                ?.substringAfter('/')
        }.toSet()
    }

    private fun relativeLuminance(hex: String): Double {
        val channels = hex.removePrefix("#").also { assertEquals("expected #RRGGBB: $hex", 6, it.length) }
            .chunked(2).map { channel ->
                val c = channel.toInt(16) / 255.0
                if (c <= 0.03928) c / 12.92 else ((c + 0.055) / 1.055).pow(2.4)
            }
        return 0.2126 * channels[0] + 0.7152 * channels[1] + 0.0722 * channels[2]
    }

    private fun assertContrast(fgHex: String, bgHex: String, minRatio: Double) {
        val (lighter, darker) = listOf(relativeLuminance(fgHex), relativeLuminance(bgHex)).sortedDescending()
        val ratio = (lighter + 0.05) / (darker + 0.05)
        assertTrue("$fgHex on $bgHex is %.2f:1, need $minRatio:1".format(ratio), ratio >= minRatio)
    }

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
        assertTrue(theme.contains("""<style name="AppTheme.Base" parent="Theme.Material3.Dark.NoActionBar">"""))
        val roles = mapOf(
            "colorPrimary" to ("accent" to "#2DD4BE"),
            "colorOnPrimary" to ("on_primary" to "#00382F"),
            "colorPrimaryContainer" to ("primary_container" to "#17453E"),
            "colorOnPrimaryContainer" to ("on_primary_container" to "#A9F0E1"),
            "colorSecondary" to ("secondary" to "#A855F7"),
            // Spec #2A1145 measures 4.20:1 on secondary (<4.5 body gate); kept the
            // previous tone-20 hex #1B0630 (4.76:1) as the same-tone adjustment.
            "colorOnSecondary" to ("on_secondary" to "#1B0630"),
            "colorSecondaryContainer" to ("secondary_container" to "#4A1D77"),
            "colorOnSecondaryContainer" to ("on_secondary_container" to "#E9D5FF"),
            "colorTertiary" to ("tertiary" to "#7DD3FC"),
            "colorOnTertiary" to ("on_tertiary" to "#0C2D40"),
            "colorTertiaryContainer" to ("tertiary_container" to "#164E63"),
            "colorOnTertiaryContainer" to ("on_tertiary_container" to "#BAE6FD"),
            "colorSurface" to ("background" to "#0B0F14"),
            "colorOnSurface" to ("on_surface" to "#E6EAF0"),
            "colorSurfaceDim" to ("surface_dim" to "#0B0F14"),
            "colorSurfaceBright" to ("surface_bright" to "#2A3441"),
            "colorSurfaceContainerLowest" to ("surface_container_lowest" to "#07090C"),
            "colorSurfaceContainerLow" to ("surface_container_low" to "#121820"),
            "colorSurfaceContainer" to ("surface_container" to "#161C25"),
            "colorSurfaceContainerHigh" to ("surface_container_high" to "#1D2530"),
            "colorSurfaceContainerHighest" to ("surface_container_highest" to "#252E3A"),
            "colorSurfaceVariant" to ("surface_variant" to "#3A4450"),
            "colorSurfaceInverse" to ("surface_inverse" to "#E6EAF0"),
            "colorOnSurfaceInverse" to ("on_surface_inverse" to "#0B0F14"),
            "colorPrimaryInverse" to ("primary_inverse" to "#2DD4BE"),
            "colorOnBackground" to ("on_background" to "#E6EAF0"),
            "colorOnSurfaceVariant" to ("on_surface_variant" to "#BFC7D1"),
            "colorOutline" to ("outline" to "#8B95A1"),
            "colorOutlineVariant" to ("outline_variant" to "#3A4450"),
            "colorError" to ("error" to "#F87171"),
            "colorOnError" to ("on_error" to "#3B0A0A"),
            "colorErrorContainer" to ("error_container" to "#5C1616"),
            "colorOnErrorContainer" to ("on_error_container" to "#FFDAD6"),
            "android:windowBackground" to ("background" to "#0B0F14"),
        )
        assertTrue("AppTheme.Base must map 26+ color roles, maps ${roles.size}", roles.size >= 26)
        for ((attribute, role) in roles) {
            val (resource, hex) = role
            assertTrue("$resource must be $hex", colors.contains("""<color name="$resource">$hex</color>"""))
            assertTrue("theme must map $attribute to $resource",
                theme.contains("""<item name="$attribute">@color/$resource</item>"""))
        }
        // Legacy `surface` alias swept in Task 15: nothing referenced @color/surface.
        assertTrue("legacy surface alias must stay deleted", !colors.contains("""<color name="surface">"""))
        for (attribute in listOf("android:windowLightStatusBar", "android:windowLightNavigationBar")) {
            assertTrue(theme.contains(Regex("""<item name="$attribute"(?:\s[^>]*)?>false</item>""")))
        }
        for (attribute in listOf("android:statusBarColor", "android:navigationBarColor")) {
            assertTrue(theme.contains("""<item name="$attribute">@color/background</item>"""))
        }
    }

    @Test fun `drawables contain no theme attributes`() {
        // Concrete-color rule: a ?attr in a drawable crashes when a plain View
        // constructor loads it (theme=null); pin concrete @color refs instead.
        val drawableDir = File(resDir, "drawable")
        val offenders = drawableDir.listFiles().orEmpty().filter { it.extension == "xml" }
            .filter { it.readText().contains("?attr") }.map { it.name }
        assertTrue("drawables must not use ?attr anywhere: $offenders", offenders.isEmpty())
        val android = "http://schemas.android.com/apk/res/android"
        val parser = javax.xml.parsers.DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }
            .newDocumentBuilder()
        fun elements(name: String) = parser.parse(File(drawableDir, name)).getElementsByTagName("*").let { nodes ->
            (0 until nodes.length).map { nodes.item(it) as org.w3c.dom.Element }
        }
        assertEquals("@color/secondary_container",
            elements("bg_status_pill.xml").first { it.tagName == "solid" }.getAttributeNS(android, "color"))
        for (icon in listOf("ic_search.xml", "ic_delete.xml")) {
            assertEquals("$icon tint must be concrete",
                "@color/on_surface_variant", elements(icon).first().getAttributeNS(android, "tint"))
        }
    }

    @Test fun `dark palette contrast pairs meet wcag gates`() {
        val body = 4.5
        val graphic = 3.0
        val pairs = listOf(
            // onSurface on the surface ladder (body text)
            Triple("#E6EAF0", "#07090C", body),
            Triple("#E6EAF0", "#121820", body),
            Triple("#E6EAF0", "#161C25", body),
            Triple("#E6EAF0", "#1D2530", body),
            Triple("#E6EAF0", "#252E3A", body),
            Triple("#E6EAF0", "#0B0F14", body),
            Triple("#E6EAF0", "#2A3441", body),
            Triple("#E6EAF0", "#3A4450", body),
            // onSurfaceVariant on surfaceVariant and the container tones (body text)
            Triple("#BFC7D1", "#3A4450", body),
            Triple("#BFC7D1", "#07090C", body),
            Triple("#BFC7D1", "#121820", body),
            Triple("#BFC7D1", "#161C25", body),
            Triple("#BFC7D1", "#1D2530", body),
            Triple("#BFC7D1", "#252E3A", body),
            Triple("#BFC7D1", "#0B0F14", body),
            Triple("#BFC7D1", "#2A3441", body),
            // Role on-color pairs (body text)
            Triple("#00382F", "#2DD4BE", body),
            Triple("#A9F0E1", "#17453E", body),
            Triple("#1B0630", "#A855F7", body),
            Triple("#E9D5FF", "#4A1D77", body),
            Triple("#0C2D40", "#7DD3FC", body),
            Triple("#BAE6FD", "#164E63", body),
            Triple("#3B0A0A", "#F87171", body),
            Triple("#FFDAD6", "#5C1616", body),
            Triple("#0B0F14", "#E6EAF0", body),
            // Graphics and large elements
            Triple("#2DD4BE", "#3A4450", graphic),
            Triple("#2DD4BE", "#17453E", graphic),
            Triple("#A855F7", "#0B0F14", graphic),
            Triple("#F87171", "#0B0F14", graphic),
            Triple("#7DD3FC", "#0B0F14", graphic),
        )
        for ((fg, bg, minRatio) in pairs) assertContrast(fg, bg, minRatio)
    }

    @Test fun `app theme keeps dark contrast roles`() {
        val theme = values("themes.xml")
        fun style(name: String) = Regex("""<style name="$name"[^>]*>(.*?)</style>""", RegexOption.DOT_MATCHES_ALL)
            .find(theme)?.groupValues?.get(1) ?: error("Missing style $name")
        fun maps(styleName: String, attribute: String, value: String) {
            assertTrue("$styleName must map $attribute to $value",
                style(styleName).contains(Regex("""<item name="$attribute"(?:\s[^>]*)?>${Regex.escape(value)}</item>""")))
        }
        maps("AppTheme.Base", "android:textColorPrimary", "@color/on_surface")
        maps("AppTheme.Base", "android:textColorSecondary", "@color/on_surface_variant")
        maps("AppTheme.Base", "android:textColorHint", "@color/on_surface_variant")
        maps("AppTheme.Base", "android:windowLightNavigationBar", "false")
        maps("AppTheme.Base", "android:navigationBarColor", "@color/background")
        maps("AppTheme.Base", "android:borderlessButtonStyle", "@style/AppTextButton")
        maps("AppTheme.Base", "borderlessButtonStyle", "@style/AppTextButton")
        maps("AppTextButton", "android:textColor", "@color/on_surface")
    }

    @Test fun `dead framework dialog styles stay deleted`() {
        val theme = values("themes.xml")
        for (name in listOf("AppTheme.FrameworkDialog", "AppFrameworkTextButton")) {
            assertTrue("style $name must stay deleted", !theme.contains("""<style name="$name""""))
            assertTrue("nothing may reference $name", !theme.contains("@style/$name"))
        }
        assertTrue("AppTheme must not set android:alertDialogTheme",
            !theme.contains("""<item name="android:alertDialogTheme">"""))
    }

    @Test fun `theme pins small medium and extra large corner sizes`() {
        val theme = values("themes.xml")
        val styles = javax.xml.parsers.DocumentBuilderFactory.newInstance()
            .newDocumentBuilder().parse(File(resDir, "values/themes.xml")).getElementsByTagName("style")
        val appTheme = (0 until styles.length).map { styles.item(it) as org.w3c.dom.Element }
            .first { it.getAttribute("name") == "AppTheme.Base" }
        val items = appTheme.getElementsByTagName("item")
        val itemsByName = (0 until items.length).map { items.item(it) as org.w3c.dom.Element }
            .associate { it.getAttribute("name") to it.textContent.trim() }
        assertEquals("chips use CornerSmall", "8dp", itemsByName["shapeCornerSizeSmall"])
        assertEquals("cards use CornerMedium", "12dp", itemsByName["shapeCornerSizeMedium"])
        assertEquals("dialogs use CornerExtraLarge", "28dp", itemsByName["shapeCornerSizeExtraLarge"])
        for (name in listOf("shapeAppearanceSmallComponent", "shapeAppearanceLargeComponent")) {
            assertTrue("$name must stay inherited from Material",
                !theme.contains("""<item name="$name">"""))
        }
    }

    @Test fun `qualifier themes extend base with only their platform items`() {
        val parser = javax.xml.parsers.DocumentBuilderFactory.newInstance().newDocumentBuilder()
        fun styleIn(path: String, name: String): Pair<String, Map<String, String>> {
            val styles = parser.parse(File(resDir, path)).getElementsByTagName("style")
            val style = (0 until styles.length).map { styles.item(it) as org.w3c.dom.Element }
                .first { it.getAttribute("name") == name }
            val items = style.getElementsByTagName("item")
            val byName = (0 until items.length).map { items.item(it) as org.w3c.dom.Element }
                .associate { it.getAttribute("name") to it.textContent.trim() }
            return style.getAttribute("parent") to byName
        }
        // Qualifier styles REPLACE the default bag, so each AppTheme must extend
        // AppTheme.Base and carry only its extra items; v29 repeats the cutout item.
        assertEquals("AppTheme.Base parent", "Theme.Material3.Dark.NoActionBar",
            styleIn("values/themes.xml", "AppTheme.Base").first)
        val (defaultParent, defaultItems) = styleIn("values/themes.xml", "AppTheme")
        assertEquals("AppTheme.Base", defaultParent)
        assertTrue("default AppTheme carries no items itself: $defaultItems", defaultItems.isEmpty())
        val (v28Parent, v28Items) = styleIn("values-v28/themes.xml", "AppTheme")
        assertEquals("AppTheme.Base", v28Parent)
        assertEquals(mapOf("android:windowLayoutInDisplayCutoutMode" to "shortEdges"), v28Items)
        val (v29Parent, v29Items) = styleIn("values-v29/themes.xml", "AppTheme")
        assertEquals("AppTheme.Base", v29Parent)
        assertEquals(mapOf(
            "android:enforceStatusBarContrast" to "false",
            "android:enforceNavigationBarContrast" to "false",
            "android:windowLayoutInDisplayCutoutMode" to "shortEdges",
        ), v29Items)
    }

    @Test fun `pinned layout IDs remain present`() {
        val inventory = mapOf(
            "screen_picker" to setOf("toolbar_picker", "til_search", "txt_search_picker", "chip_group_source", "chip_mode_apps", "chip_mode_files", "group_file_cards", "card_apk", "card_xapk", "card_apkm", "card_apks", "list_apps", "txt_picker_empty"),
            // D16: screen_home is scroll-only; the shell owns the container and the dock.
            "screen_home" to setOf("home_scroll", "toolbar_home", "card_home_hero", "img_home_brand", "txt_home_hero_title", "txt_home_hero_support", "btn_clone_file", "strip_recent"),
            "activity_shell" to setOf("content_container", "home_dock", "dock_items_row", "dock_indicator", "dock_home", "dock_clone", "dock_history", "dock_settings"),
            "screen_settings" to setOf("toolbar_settings", "settings_output_folder", "settings_key_backup"),
            "row_recent" to setOf("img_recent_icon", "txt_recent_label", "txt_recent_status"),
            "screen_history" to setOf("txt_history_title", "btn_history_clear", "list_history", "txt_history_empty"),
            "row_history" to setOf("txt_history_label", "txt_history_subtitle", "txt_history_status", "btn_history_update"),
            "screen_form" to setOf("txt_form_title", "form_panel", "card_source_summary", "txt_source_name", "txt_source_pkg", "txt_output_dir", "edt_package", "chip_suggest_package", "edt_label", "chip_suggest_label", "swt_keep_label", "txt_form_error", "btn_confirm", "btn_cancel", "progress_panel", "progress_bar", "txt_stage", "btn_cancel_run", "steps_pipeline", "txt_step_0", "txt_step_1", "txt_step_2", "txt_step_3", "txt_step_4", "txt_step_5"),
            "screen_result" to setOf("banner_result_state", "img_result_state", "txt_result_title", "txt_result_artifact", "txt_result_open_hint", "txt_result_block", "txt_result_storage", "progress_install", "btn_open", "btn_install", "btn_keep", "btn_export", "btn_new_clone"),
            "dialog_key_backup" to setOf("edt_export_passphrase", "btn_export_key", "edt_import_passphrase", "btn_import_key"),
            "row_installed_app" to setOf("img_app_icon", "txt_app_label", "txt_app_subtitle", "txt_app_split_badge"),
            "view_log_terminal_panel" to setOf("log_terminal", "log_terminal_scroll"),
        )
        val parser = javax.xml.parsers.DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }
            .newDocumentBuilder()
        for ((layout, pinned) in inventory) {
            val elements = parser.parse(File(resDir, "layout/$layout.xml")).getElementsByTagName("*")
            val actual = (0 until elements.length).mapNotNull { index ->
                (elements.item(index) as org.w3c.dom.Element)
                    .getAttributeNS("http://schemas.android.com/apk/res/android", "id")
                    .takeIf { it.startsWith("@+id/") || it.startsWith("@id/") }
                    ?.substringAfter('/')
            }.toSet()
            assertTrue("$layout missing IDs: ${pinned - actual}", actual.containsAll(pinned))
        }
    }

    @Test fun `layout IDs are scoped to one base layout`() {
        val owners = mutableMapOf<String, MutableSet<String>>()
        for (file in layoutDirs.flatMap { dir -> dir.listFiles().orEmpty().filter { it.extension == "xml" } }) {
            for (id in idsIn(file)) owners.getOrPut(id) { mutableSetOf() }.add(file.nameWithoutExtension)
        }
        val clashes = owners.filterValues { it.size > 1 }
        assertTrue("IDs shared across base layouts: $clashes", clashes.isEmpty())
    }

    @Test fun `layouts contain no literal hex colors`() {
        val literalHex = Regex("android:(textColor|background|tint)=\"#")
        for (file in layoutDirs.flatMap { dir -> dir.listFiles().orEmpty().filter { it.extension == "xml" } }) {
            val hit = literalHex.find(file.readText())
            assertTrue("${file.path} uses a literal hex color: ${hit?.value}", hit == null)
        }
    }

    @Test fun `contrast helper matches WCAG reference pairs`() {
        assertContrast("#FFFFFF", "#000000", 21.0)
        assertContrast("#000000", "#FFFFFF", 21.0)
    }

    @Test fun `form progress indicator contrasts with outline variant track`() {
        assertContrast("#2DD4BE", "#3A4450", 3.0)
        val parser = javax.xml.parsers.DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }
            .newDocumentBuilder()
        val android = "http://schemas.android.com/apk/res/android"
        val app = "http://schemas.android.com/apk/res-auto"
        fun elements(file: File) = parser.parse(file).getElementsByTagName("*").let { nodes ->
            (0 until nodes.length).map { nodes.item(it) as org.w3c.dom.Element }
        }
        val formBar = elements(File(resDir, "layout/screen_form.xml"))
            .first { it.getAttributeNS(android, "id") == "@+id/progress_bar" }
        assertEquals("progress_bar track must be colorOutlineVariant",
            "?attr/colorOutlineVariant", formBar.getAttributeNS(app, "trackColor"))
        val terminalText = elements(File(resDir, "layout/view_log_terminal_panel.xml"))
            .first { it.getAttributeNS(android, "id") == "@+id/log_terminal" }
        assertEquals("log terminal text must be colorOnSurface",
            "?attr/colorOnSurface", terminalText.getAttributeNS(android, "textColor"))
        val shape = elements(File(resDir, "drawable/bg_log_terminal.xml"))
        assertEquals("@color/surface_container_low",
            shape.first { it.tagName == "solid" }.getAttributeNS(android, "color"))
        assertEquals("@color/outline_variant",
            shape.first { it.tagName == "stroke" }.getAttributeNS(android, "color"))
        assertEquals("12dp", shape.first { it.tagName == "corners" }.getAttributeNS(android, "radius"))
    }

    @Test fun `progress panel pipeline step row pins`() {
        val android = "http://schemas.android.com/apk/res/android"
        val parser = javax.xml.parsers.DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }
            .newDocumentBuilder()
        fun elements(file: File) = parser.parse(file).getElementsByTagName("*").let { nodes ->
            (0 until nodes.length).map { nodes.item(it) as org.w3c.dom.Element }
        }
        val form = elements(File(resDir, "layout/screen_form.xml"))
        fun byId(id: String) = form.first { it.getAttributeNS(android, "id") == "@+id/$id" }
        val container = byId("steps_pipeline")
        assertEquals("steps_pipeline is a horizontal row", "LinearLayout", container.tagName)
        assertEquals("horizontal", "horizontal", container.getAttributeNS(android, "orientation"))
        val stepIds = (0..5).map { "txt_step_$it" }
        assertEquals("six step labels in order", stepIds, form.mapNotNull { el ->
            el.getAttributeNS(android, "id").substringAfter('/', "").takeIf { it in stepIds }
        })
        for (id in stepIds) {
            assertEquals("$id is a TextView", "TextView", byId(id).tagName)
            assertEquals("$id starts as todo onSurfaceVariant", "?attr/colorOnSurfaceVariant", byId(id).getAttributeNS(android, "textColor"))
        }
        val stringsDoc = parser.parse(File(resDir, "values/strings.xml"))
        val arrays = stringsDoc.getElementsByTagName("string-array")
        val steps = (0 until arrays.length).map { arrays.item(it) as org.w3c.dom.Element }
            .first { it.getAttribute("name") == "pipeline_steps" }
        val items = steps.getElementsByTagName("item").let { nodes ->
            (0 until nodes.length).map { nodes.item(it).textContent.trim() }
        }
        assertEquals("pipeline_steps truthful order", listOf("Read", "Validate", "Patch", "Rebuild", "Verify", "Sign"), items)
        assertTrue("screen_form includes the log terminal", File(resDir, "layout/screen_form.xml").readText().contains("@layout/view_log_terminal_panel"))
        assertEquals("btn_cancel_run 48dp target", "48dp", byId("btn_cancel_run").getAttributeNS(android, "minHeight"))
    }

    @Test fun `log terminal panel starts gone and joins both host screens`() {
        val parser = javax.xml.parsers.DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }
            .newDocumentBuilder()
        val android = "http://schemas.android.com/apk/res/android"
        val elements = parser.parse(File(resDir, "layout/view_log_terminal_panel.xml")).getElementsByTagName("*")
        val views = (0 until elements.length).map { elements.item(it) as org.w3c.dom.Element }
        val scroll = views.first { it.getAttributeNS(android, "id") == "@+id/log_terminal_scroll" }
        assertEquals("the panel starts hidden", "gone", scroll.getAttributeNS(android, "visibility"))
        for (host in listOf("screen_form", "screen_result")) {
            assertTrue(
                "$host must include the log terminal panel",
                File(resDir, "layout/$host.xml").readText().contains("@layout/view_log_terminal_panel"),
            )
        }
    }

    @Test fun `screen restyle keeps typed controls and ratified action styles`() {
        val parser = javax.xml.parsers.DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }
            .newDocumentBuilder()
        val android = "http://schemas.android.com/apk/res/android"
        val material = "com.google.android.material."
        for ((layout, controls) in mapOf(
            "screen_form" to mapOf("edt_package" to "textfield.TextInputEditText", "edt_label" to "textfield.TextInputEditText", "swt_keep_label" to "materialswitch.MaterialSwitch", "chip_suggest_package" to "chip.Chip", "chip_suggest_label" to "chip.Chip", "card_source_summary" to "card.MaterialCardView"),
            "screen_result" to mapOf("btn_install" to "button.MaterialButton", "btn_keep" to "button.MaterialButton", "btn_export" to "button.MaterialButton"),
        )) {
            val elements = parser.parse(File(resDir, "layout/$layout.xml")).getElementsByTagName("*")
            val views = (0 until elements.length).map { elements.item(it) as org.w3c.dom.Element }
            for ((id, type) in controls) {
                assertEquals(id, material + type, views.first { it.getAttributeNS(android, "id") == "@+id/$id" }.tagName)
            }
            if (layout == "screen_form") {
                for (id in listOf("edt_package", "edt_label")) {
                    val field = views.first { it.getAttributeNS(android, "id") == "@+id/$id" }
                    val container = field.parentNode as org.w3c.dom.Element
                    assertEquals(material + "textfield.TextInputLayout", container.tagName)
                    assertEquals("@style/AppOutlinedTextInput", container.getAttribute("style"))
                    assertTrue("$id must not override the stateful stroke",
                        !container.hasAttributeNS("http://schemas.android.com/apk/res-auto", "boxStrokeColor"))
                }
                val styles = parser.parse(File(resDir, "values/themes.xml")).getElementsByTagName("style")
                val style = (0 until styles.length).map { styles.item(it) as org.w3c.dom.Element }
                    .first { it.getAttribute("name") == "AppOutlinedTextInput" }
                assertEquals("Widget.Material3.TextInputLayout.OutlinedBox", style.getAttribute("parent"))
                val items = style.getElementsByTagName("item")
                assertEquals("Keep error styling inherited from Material", 1, items.length)
                assertEquals("boxStrokeColor", (items.item(0) as org.w3c.dom.Element).getAttribute("name"))
                assertEquals("@color/form_field_stroke", items.item(0).textContent.trim())
                val selector = parser.parse(File(resDir, "color/form_field_stroke.xml"))
                assertEquals("selector", selector.documentElement.tagName)
                val states = selector.getElementsByTagName("item")
                val entries = (0 until states.length).map { states.item(it) as org.w3c.dom.Element }
                assertEquals("?attr/colorPrimary", entries.first { it.getAttributeNS(android, "state_focused") == "true" }
                    .getAttributeNS(android, "color"))
                assertEquals("?attr/colorOutline", entries.last().getAttributeNS(android, "color"))
                assertEquals("Default outline must apply when enabled and unfocused", 1, entries.last().attributes.length)
            }
            for (view in views.filter { it.getAttributeNS(android, "id").substringAfter('/') in setOf("btn_cancel", "btn_cancel_run", "btn_new_clone") }) {
                assertEquals("@style/AppTextButton", view.getAttribute("style"))
            }
        }
    }

    @Test fun `form screen summary card suggestions switch and error pins`() {
        val parser = javax.xml.parsers.DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }
            .newDocumentBuilder()
        val android = "http://schemas.android.com/apk/res/android"
        val elements = parser.parse(File(resDir, "layout/screen_form.xml")).getElementsByTagName("*")
        val views = (0 until elements.length).map { elements.item(it) as org.w3c.dom.Element }
        fun byId(id: String) = views.first { it.getAttributeNS(android, "id") == "@+id/$id" }
        assertEquals("com.google.android.material.card.MaterialCardView", byId("card_source_summary").tagName)
        // The output-dir line lives inside the summary card.
        var ancestor = byId("txt_output_dir").parentNode
        var insideCard = false
        while (ancestor is org.w3c.dom.Element) {
            if (ancestor.getAttributeNS(android, "id") == "@+id/card_source_summary") insideCard = true
            ancestor = ancestor.parentNode
        }
        assertTrue("txt_output_dir must live inside card_source_summary", insideCard)
        assertEquals("com.google.android.material.materialswitch.MaterialSwitch", byId("swt_keep_label").tagName)
        assertEquals("@string/keep_original_label", byId("swt_keep_label").getAttributeNS(android, "text"))
        assertEquals("48dp", byId("swt_keep_label").getAttributeNS(android, "minHeight"))
        assertTrue("chk_keep_label must be gone", views.none { it.getAttributeNS(android, "id") == "@+id/chk_keep_label" })
        for (chip in listOf("chip_suggest_package", "chip_suggest_label")) {
            assertEquals(chip, "com.google.android.material.chip.Chip", byId(chip).tagName)
            assertEquals("$chip 48dp target", "48dp", byId(chip).getAttributeNS(android, "minHeight"))
        }
        assertEquals("@string/suggest_package", byId("chip_suggest_package").getAttributeNS(android, "text"))
        assertEquals("@string/suggest_label", byId("chip_suggest_label").getAttributeNS(android, "text"))
        for (id in listOf("edt_package", "edt_label")) {
            val container = byId(id).parentNode as org.w3c.dom.Element
            assertEquals("$id outlined container", "@style/AppOutlinedTextInput", container.getAttribute("style"))
        }
        assertEquals("?attr/colorError", byId("txt_form_error").getAttributeNS(android, "textColor"))
        for (id in listOf("btn_confirm", "btn_cancel")) {
            assertEquals("$id 48dp CTA", "48dp", byId(id).getAttributeNS(android, "minHeight"))
            assertEquals("$id escapes the 320dp M3 cap", "@null", byId(id).getAttributeNS(android, "maxWidth"))
        }
        val strings = values("strings.xml")
        for (name in listOf("suggest_package", "suggest_label", "output_dir_line")) {
            assertTrue("strings.xml missing $name", strings.contains("name=\"$name\""))
        }
    }

    @Test fun `picker screen chips search list and files cards contract`() {
        val parser = javax.xml.parsers.DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }
            .newDocumentBuilder()
        val android = "http://schemas.android.com/apk/res/android"
        val app = "http://schemas.android.com/apk/res-auto"
        val file = File(resDir, "layout/screen_picker.xml")
        assertTrue("screen_picker.xml missing", file.isFile)
        val doc = parser.parse(file)
        val root = doc.documentElement
        val elements = root.getElementsByTagName("*")
        val views = listOf(root) + (0 until elements.length).map { elements.item(it) as org.w3c.dom.Element }
        fun bareId(view: org.w3c.dom.Element) = view.getAttributeNS(android, "id").removePrefix("@+id/")
        fun byId(id: String) = views.first { bareId(it) == id }
        // Exact ID set for the picker screen.
        assertEquals(setOf(
            "toolbar_picker", "til_search", "txt_search_picker", "chip_group_source",
            "chip_mode_apps", "chip_mode_files", "group_file_cards",
            "card_apk", "card_xapk", "card_apkm", "card_apks", "list_apps", "txt_picker_empty",
        ), views.mapNotNull { it.getAttributeNS(android, "id").takeIf { id -> id.startsWith("@+id/") }?.removePrefix("@+id/") }.toSet())
        val toolbar = byId("toolbar_picker")
        assertEquals("com.google.android.material.appbar.MaterialToolbar", toolbar.tagName)
        // D2: app-namespace title; android:title stays absent.
        assertEquals("@string/picker_title", toolbar.getAttributeNS(app, "title"))
        assertEquals("android:title must stay absent", "", toolbar.getAttributeNS(android, "title"))
        // Scope addition: the dock is the chrome on this screen, so no back arrow.
        assertEquals("picker toolbar must carry NO back navigation icon",
            "", toolbar.getAttributeNS(app, "navigationIcon"))
        assertEquals("toolbar_picker 48dp target", "48dp", toolbar.getAttributeNS(android, "minHeight"))
        // Plain text field search replaces the MDC SearchBar/SearchView pair.
        val til = byId("til_search")
        assertEquals("com.google.android.material.textfield.TextInputLayout", til.tagName)
        assertEquals("clear_text", til.getAttributeNS(app, "endIconMode"))
        assertEquals("@string/search_apps_hint", til.getAttributeNS(android, "hint"))
        val search = byId("txt_search_picker")
        assertEquals("com.google.android.material.textfield.TextInputEditText", search.tagName)
        assertTrue("txt_search_picker must sit inside til_search", search.parentNode == til)
        assertEquals("com.google.android.material.chip.ChipGroup", byId("chip_group_source").tagName)
        assertEquals("true", byId("chip_group_source").getAttributeNS(app, "singleSelection"))
        assertEquals("true", byId("chip_group_source").getAttributeNS(app, "selectionRequired"))
        for (chip in listOf("chip_mode_apps", "chip_mode_files")) {
            assertEquals(chip, "com.google.android.material.chip.Chip", byId(chip).tagName)
            assertEquals("$chip 48dp target", "48dp", byId(chip).getAttributeNS(android, "minHeight"))
        }
        for (id in listOf("card_apk", "card_xapk", "card_apkm", "card_apks")) {
            assertEquals("$id 48dp target", "48dp", byId(id).getAttributeNS(android, "minHeight"))
        }
        for (card in listOf("card_apk", "card_xapk", "card_apkm", "card_apks")) {
            assertEquals(card, "com.google.android.material.card.MaterialCardView", byId(card).tagName)
        }
        // NO ScrollView wrapper: the weighted ListView is the scroller.
        assertTrue("screen_picker must contain no ScrollView", views.none { it.tagName.contains("ScrollView") })
        val list = byId("list_apps")
        assertEquals("ListView", list.tagName)
        assertEquals("0dp", list.getAttributeNS(android, "layout_height"))
        assertEquals("1", list.getAttributeNS(android, "layout_weight"))
        var ancestor = list.parentNode
        while (ancestor is org.w3c.dom.Element) {
            assertTrue("list_apps must not live inside a scroll container", !ancestor.tagName.contains("ScrollView"))
            ancestor = ancestor.parentNode
        }
        // Empty state is present and starts gone.
        assertEquals("gone", byId("txt_picker_empty").getAttributeNS(android, "visibility"))
        assertEquals("@string/picker_empty_apps", byId("txt_picker_empty").getAttributeNS(android, "text"))
        assertTrue("screen_picker must not use literal hex", !Regex("android:(textColor|background|tint)=\"#").containsMatchIn(file.readText()))
        // Zero SearchView tags anywhere in res/**.
        val resSearchView = resDir.walkTopDown().filter { it.isFile }
            .filter { it.readText().contains("SearchView") }
            .map { it.relativeTo(resDir).path }.toList()
        assertTrue("res must not reference SearchView: $resSearchView", resSearchView.isEmpty())
        val strings = values("strings.xml")
        for ((name, text) in listOf(
            "picker_title" to "Clone an app",
            "search_apps_hint" to "Search apps",
            "picker_empty_apps" to "No apps to clone.",
        )) {
            assertTrue("strings.xml pin $name", strings.contains("<string name=\"$name\">$text</string>"))
        }
        // Rows wrap content with a 48dp floor.
        val row = parser.parse(File(resDir, "layout/row_installed_app.xml")).getElementsByTagName("*")
        val rowRoot = (0 until row.length).map { row.item(it) as org.w3c.dom.Element }.first()
        assertEquals("wrap_content", rowRoot.getAttributeNS(android, "layout_height"))
        assertEquals("48dp", rowRoot.getAttributeNS(android, "minHeight"))
        // D14: overflow menu_home is deleted; output folder + key backup live on settings.
        assertTrue("menu_home.xml must stay deleted", !File(resDir, "menu/menu_home.xml").exists())
        // The dialog picker path is deleted.
        assertTrue("dialog_app_picker.xml must stay deleted", !File(resDir, "layout/dialog_app_picker.xml").exists())
        assertTrue("layout-land/dialog_app_picker.xml must stay deleted", !File(resDir, "layout-land/dialog_app_picker.xml").exists())
        val pickerKt = sequenceOf(
            File("src/main/java/com/clonetheapp/ui/InstalledAppPicker.kt"),
            File("app/src/main/java/com/clonetheapp/ui/InstalledAppPicker.kt"),
        ).firstOrNull { it.isFile }
        assertTrue("InstalledAppPicker.kt must stay deleted", pickerKt == null)
    }

    @Test fun `sources and history polish pins`() {
        val parser = javax.xml.parsers.DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }
            .newDocumentBuilder()
        val android = "http://schemas.android.com/apk/res/android"
        fun views(layout: String) = parser.parse(File(resDir, layout)).getElementsByTagName("*").let { elements ->
            (0 until elements.length).map { elements.item(it) as org.w3c.dom.Element }
        }
        fun byId(layout: String, id: String) = views(layout).first { it.getAttributeNS(android, "id") == "@+id/$id" }
        for ((layout, id) in listOf(
            "layout/screen_history.xml" to "btn_history_clear",
            "layout/row_history.xml" to "btn_history_update",
        )) {
            val button = byId(layout, id)
            assertEquals("$id must wrap height for 200% font scale", "wrap_content", button.getAttributeNS(android, "layout_height"))
            assertEquals("$id must keep 48dp touch target", "48dp", button.getAttributeNS(android, "minHeight"))
        }
        for (id in listOf("btn_confirm", "btn_cancel", "btn_cancel_run")) {
            assertEquals("$id must escape the 320dp M3 cap", "@null", byId("layout/screen_form.xml", id).getAttributeNS(android, "maxWidth"))
        }
        assertEquals("@drawable/history_row_bg", views("layout/row_history.xml").first().getAttributeNS(android, "background"))
        val rowBg = File(resDir, "drawable/history_row_bg.xml").readText()
        assertTrue("history_row_bg must use concrete colors only", !rowBg.contains("?attr"))
        assertTrue("history_row_bg default card state is surface_container", rowBg.contains("@color/surface_container"))
        assertTrue("history_row_bg activated card state is secondary_container", rowBg.contains("@color/secondary_container"))
        val headerScroll = views("layout/screen_history.xml").firstOrNull { it.tagName.endsWith("NestedScrollView") }
        assertTrue("screen_history header must sit in a NestedScrollView", headerScroll != null)
        val headerIds = headerScroll!!.getElementsByTagName("*").let { nodes ->
            (0 until nodes.length).mapNotNull { index ->
                (nodes.item(index) as org.w3c.dom.Element)
                    .getAttributeNS(android, "id").removePrefix("@+id/").takeIf { it.isNotEmpty() }
            }.toSet()
        }
        assertTrue(
            "header scroll wraps clear, search and sort controls",
            headerIds.containsAll(setOf("btn_history_clear", "inp_history_search", "spr_history_sort")),
        )
        // Scope addition: the dock is the chrome, so history has no back button up top.
        assertTrue(
            "history must carry NO back button on top (beta rev-9 user order)",
            views("layout/screen_history.xml").none { it.getAttributeNS(android, "id") == "@+id/btn_history_back" },
        )
        val pill = byId("layout/row_history.xml", "txt_history_status")
        assertEquals("status pill must wrap at 200% font (no maxLines cap)", "", pill.getAttributeNS(android, "maxLines"))
        assertEquals("status pill must wrap instead of ellipsizing", "", pill.getAttributeNS(android, "ellipsize"))
        assertEquals(
            "btn_history_update must keep 48dp width",
            "48dp",
            byId("layout/row_history.xml", "btn_history_update").getAttributeNS(android, "minWidth"),
        )
        val list = byId("layout/screen_history.xml", "list_history")
        assertEquals("?attr/colorSurface", list.getAttributeNS(android, "background"))
        assertEquals("0dp", list.getAttributeNS(android, "dividerHeight"))
        val adapter = sequenceOf(
            File("src/main/java/com/clonetheapp/ui/HistoryAdapter.kt"),
            File("app/src/main/java/com/clonetheapp/ui/HistoryAdapter.kt"),
        ).firstOrNull { it.isFile }
        assertTrue("HistoryAdapter.kt must exist for the pill binding scan", adapter != null)
        val adapterText = adapter!!.readText()
        assertTrue("adapter pill text color must come from statusPillTextAttr", adapterText.contains("statusPillTextAttr"))
        assertTrue("adapter pill tint must come from statusPillAttr", adapterText.contains("statusPillAttr"))
        assertTrue("screen_picker colors must go through ?attr only", !File(resDir, "layout/screen_picker.xml").readText().contains("@color/"))
    }

    @Test fun `result banner holds only title and icon and spinner tokens are pinned`() {
        // Task 5: banner contrast gates (on-container on container, 4.5) + spinner indicator/track (3.0).
        assertContrast("#A9F0E1", "#17453E", 4.5)
        assertContrast("#FFDAD6", "#5C1616", 4.5)
        assertContrast("#2DD4BE", "#17453E", 3.0)
        val parser = javax.xml.parsers.DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }
            .newDocumentBuilder()
        val android = "http://schemas.android.com/apk/res/android"
        val app = "http://schemas.android.com/apk/res-auto"
        val elements = parser.parse(File(resDir, "layout/screen_result.xml")).getElementsByTagName("*").let { nodes ->
            (0 until nodes.length).map { nodes.item(it) as org.w3c.dom.Element }
        }
        fun byId(id: String) = elements.first { it.getAttributeNS(android, "id") == "@+id/$id" }
        val banner = byId("banner_result_state")
        // Task 12: the hero IS the card; its default (InstallPending) color is colorSurfaceContainer.
        assertEquals("banner_result_state must be the MaterialCardView hero",
            "com.google.android.material.card.MaterialCardView", banner.tagName)
        assertEquals("hero default card color is the InstallPending tone",
            "?attr/colorSurfaceContainer", banner.getAttributeNS(app, "cardBackgroundColor"))
        val descendantIds = banner.getElementsByTagName("*").let { nodes ->
            (0 until nodes.length).mapNotNull { index ->
                (nodes.item(index) as org.w3c.dom.Element)
                    .getAttributeNS(android, "id").removePrefix("@+id/").takeIf { it.isNotEmpty() }
            }.toSet()
        }
        assertEquals("hero holds ONLY the state title + status icon",
            setOf("img_result_state", "txt_result_title"), descendantIds)
        // Artifact + error lines stay outside the hero (parent chain never enters the banner).
        for (id in listOf("txt_result_artifact")) {
            var ancestor = byId(id).parentNode
            while (ancestor is org.w3c.dom.Element) {
                assertTrue("$id must stay outside banner_result_state",
                    ancestor.getAttributeNS(android, "id") != "@+id/banner_result_state")
                ancestor = ancestor.parentNode
            }
        }
        // renderResult drives the card via setCardBackgroundColor only, mapping the
        // helper's 0 (InstallPending) to colorSurfaceContainer; setBackgroundColor
        // would destroy the card shape and must not appear in renderResult.
        val mainActivity = sequenceOf(
            File("src/main/java/com/clonetheapp/ui/MainActivity.kt"),
            File("app/src/main/java/com/clonetheapp/ui/MainActivity.kt"),
        ).first { it.isFile }.readText()
        val renderResult = mainActivity.substringAfter("private fun renderResult")
            .substringBefore("\n    /** Task 8:")
        assertTrue("renderResult must call setCardBackgroundColor", renderResult.contains("setCardBackgroundColor"))
        assertTrue("renderResult must map the 0 case to colorSurfaceContainer",
            renderResult.contains("colorSurfaceContainer"))
        assertTrue("renderResult must never call setBackgroundColor on the card",
            !renderResult.contains("setBackgroundColor"))
        // Error lines stay outside the banner with error text color (parent chain never enters the banner).
        for (id in listOf("txt_result_block", "txt_result_storage")) {
            var ancestor = byId(id).parentNode
            while (ancestor is org.w3c.dom.Element) {
                assertTrue("$id must stay outside banner_result_state",
                    ancestor.getAttributeNS(android, "id") != "@+id/banner_result_state")
                ancestor = ancestor.parentNode
            }
            assertEquals("$id error text stays colorError", "?attr/colorError",
                byId(id).getAttributeNS(android, "textColor"))
        }
        val spinner = byId("progress_install")
        assertEquals("com.google.android.material.progressindicator.LinearProgressIndicator", spinner.tagName)
        assertEquals("true", spinner.getAttributeNS(android, "indeterminate"))
        assertEquals("?attr/colorPrimary", spinner.getAttributeNS(app, "indicatorColor"))
        assertEquals("?attr/colorPrimaryContainer", spinner.getAttributeNS(app, "trackColor"))
        // Button ladder preserved + all four match_parent result buttons escape the 320dp M3 cap.
        assertEquals("@style/Widget.Material3.Button", byId("btn_install").getAttribute("style"))
        assertEquals("@style/Widget.Material3.Button.TonalButton", byId("btn_keep").getAttribute("style"))
        assertEquals("@style/Widget.Material3.Button.OutlinedButton", byId("btn_export").getAttribute("style"))
        assertEquals("@style/AppTextButton", byId("btn_new_clone").getAttribute("style"))
        for (id in listOf("btn_install", "btn_keep", "btn_export", "btn_new_clone")) {
            assertEquals("$id must escape the 320dp M3 cap", "@null", byId(id).getAttributeNS(android, "maxWidth"))
        }
    }

    @Test fun `install spinner visibility has one conditional writer`() {
        val mainActivity = sequenceOf(
            File("src/main/java/com/clonetheapp/ui/MainActivity.kt"),
            File("app/src/main/java/com/clonetheapp/ui/MainActivity.kt"),
        ).first { it.isFile }
        val writes = mainActivity.readLines().filter { it.contains("installProgress.visibility") }
        assertEquals("progress_install visibility written exactly once:\n${writes.joinToString("\n")}", 1, writes.size)
        assertTrue("the single spinner write must go through installProgressVisible(state): ${writes.single()}",
            writes.single().contains("installProgressVisible(state)"))
    }

    @Test fun `home landing pins nested scroll root hero and recent row`() {
        val parser = javax.xml.parsers.DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }
            .newDocumentBuilder()
        val android = "http://schemas.android.com/apk/res/android"
        val app = "http://schemas.android.com/apk/res-auto"
        val file = File(resDir, "layout/screen_home.xml")
        assertTrue("screen_home.xml missing", file.isFile)
        val doc = parser.parse(file)
        val root = doc.documentElement
        // D16 (supersedes D13): a plain NestedScrollView root; no shell, no dock, no double wrap.
        assertEquals("androidx.core.widget.NestedScrollView", root.tagName)
        assertEquals("home_scroll", root.getAttributeNS(android, "id").removePrefix("@+id/"))
        assertEquals("match_parent", root.getAttributeNS(android, "layout_width"))
        assertEquals("match_parent", root.getAttributeNS(android, "layout_height"))
        val elements = root.getElementsByTagName("*")
        val views = listOf(root) + (0 until elements.length).map { elements.item(it) as org.w3c.dom.Element }
        fun bareId(view: org.w3c.dom.Element) = view.getAttributeNS(android, "id").removePrefix("@+id/")
        fun byId(id: String) = views.first { bareId(it) == id }
        fun isInside(id: String, ancestorId: String): Boolean {
            var node = byId(id).parentNode
            while (node is org.w3c.dom.Element) {
                if (bareId(node) == ancestorId) return true
                node = node.parentNode
            }
            return false
        }
        // The dock moved out to activity_shell; the landing screen carries none of it.
        for (id in listOf("home_dock", "dock_items_row", "dock_indicator", "dock_home", "dock_clone", "dock_history", "dock_settings")) {
            assertTrue("screen_home must not carry the dock id $id", views.none { bareId(it) == id })
        }
        assertTrue("btn_clone_app must be removed (dock is the single clone entry)",
            views.none { bareId(it) == "btn_clone_app" })
        assertTrue("btn_open_history must be removed (dock owns history)",
            views.none { bareId(it) == "btn_open_history" })
        assertEquals("true", root.getAttributeNS(android, "fillViewport"))
        var content: org.w3c.dom.Node? = root.firstChild
        while (content !is org.w3c.dom.Element && content != null) content = content.nextSibling
        // beta rev-8: bottom padding clears the floating dock at 200% font.
        assertEquals("128dp", (content as org.w3c.dom.Element).getAttributeNS(android, "paddingBottom"))
        val toolbar = byId("toolbar_home")
        assertTrue("toolbar_home lives inside the scroll container", isInside("toolbar_home", "home_scroll"))
        assertEquals("com.google.android.material.appbar.MaterialToolbar", toolbar.tagName)
        // D2: AppCompat Toolbar reads the app-namespace title and ignores android:title.
        assertEquals("@string/app_name", toolbar.getAttributeNS(app, "title"))
        assertEquals("android:title must stay absent", "", toolbar.getAttributeNS(android, "title"))
        assertTrue("D14: landing toolbar carries no app:menu in XML", !toolbar.hasAttributeNS(app, "menu"))
        val hero = byId("card_home_hero")
        assertEquals("com.google.android.material.card.MaterialCardView", hero.tagName)
        assertTrue("hero lives inside the scroll container", isInside("card_home_hero", "home_scroll"))
        val brand = byId("img_home_brand")
        assertEquals("ImageView", brand.tagName)
        assertEquals("@mipmap/ic_launcher_foreground", brand.getAttributeNS(android, "src"))
        assertTrue("brand image lives inside the hero card", isInside("img_home_brand", "card_home_hero"))
        assertEquals("@string/home_hero_title", byId("txt_home_hero_title").getAttributeNS(android, "text"))
        assertEquals("@string/home_hero_support", byId("txt_home_hero_support").getAttributeNS(android, "text"))
        assertTrue("hero headline lives inside the hero card", isInside("txt_home_hero_title", "card_home_hero"))
        assertTrue("hero support text lives inside the hero card", isInside("txt_home_hero_support", "card_home_hero"))
        val fileButton = byId("btn_clone_file")
        assertEquals("com.google.android.material.button.MaterialButton", fileButton.tagName)
        assertEquals("@style/Widget.Material3.Button.TonalButton", fileButton.getAttribute("style"))
        assertEquals("48dp", fileButton.getAttributeNS(android, "minHeight"))
        assertEquals("@null", fileButton.getAttributeNS(android, "maxWidth"))
        assertEquals("wrap_content", fileButton.getAttributeNS(android, "layout_height"))
        assertEquals("@string/home_clone_file", fileButton.getAttributeNS(android, "text"))
        assertTrue("From APK file stays inside the scroll container", isInside("btn_clone_file", "home_scroll"))
        val strip = byId("strip_recent")
        assertEquals("LinearLayout", strip.tagName)
        assertEquals("vertical", strip.getAttributeNS(android, "orientation"))
        assertEquals("gone", strip.getAttributeNS(android, "visibility"))
        assertTrue("recent strip stays inside the scroll container", isInside("strip_recent", "home_scroll"))
        val strings = values("strings.xml")
        for ((name, text) in listOf(
            "home_hero_title" to "Clone any app on this device",
            "home_clone_file" to "From APK file",
        )) {
            assertTrue("strings.xml pin $name", strings.contains("<string name=\"$name\">$text</string>"))
        }
        assertTrue("strings.xml missing home_hero_support", strings.contains("name=\"home_hero_support\""))
        val rowFile = File(resDir, "layout/row_recent.xml")
        assertTrue("row_recent.xml missing", rowFile.isFile)
        val rowDoc = parser.parse(rowFile)
        val rowElements = rowDoc.getElementsByTagName("*")
        val rowViews = (0 until rowElements.length).map { rowElements.item(it) as org.w3c.dom.Element }
        fun rowById(id: String) = rowViews.first { bareId(it) == id }
        assertEquals("wrap_content", rowDoc.documentElement.getAttributeNS(android, "layout_height"))
        assertEquals("48dp", rowDoc.documentElement.getAttributeNS(android, "minHeight"))
        assertEquals("?attr/selectableItemBackground", rowDoc.documentElement.getAttributeNS(android, "background"))
        assertEquals("ImageView", rowById("img_recent_icon").tagName)
        assertEquals("TextView", rowById("txt_recent_label").tagName)
        assertEquals("TextView", rowById("txt_recent_status").tagName)
    }

    /** D16/D17/D18: the shell owns the content container, the dock and the pill indicator. */
    @Test fun `activity shell hosts the persistent dock and the pill indicator`() {
        val parser = javax.xml.parsers.DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }
            .newDocumentBuilder()
        val android = "http://schemas.android.com/apk/res/android"
        val app = "http://schemas.android.com/apk/res-auto"
        val file = File(resDir, "layout/activity_shell.xml")
        assertTrue("activity_shell.xml missing", file.isFile)
        val doc = parser.parse(file)
        val root = doc.documentElement
        assertEquals("FrameLayout", root.tagName)
        assertEquals("match_parent", root.getAttributeNS(android, "layout_width"))
        assertEquals("match_parent", root.getAttributeNS(android, "layout_height"))
        val elements = root.getElementsByTagName("*")
        val views = listOf(root) + (0 until elements.length).map { elements.item(it) as org.w3c.dom.Element }
        fun bareId(view: org.w3c.dom.Element) = view.getAttributeNS(android, "id").removePrefix("@+id/")
        fun byId(id: String) = views.first { bareId(it) == id }
        fun isInside(id: String, ancestorId: String): Boolean {
            var node = byId(id).parentNode
            while (node is org.w3c.dom.Element) {
                if (bareId(node) == ancestorId) return true
                node = node.parentNode
            }
            return false
        }
        val pinned = setOf(
            "content_container", "home_dock", "dock_items_row", "dock_indicator",
            "dock_home", "dock_clone", "dock_history", "dock_settings",
        )
        val present = views.mapNotNull {
            it.getAttributeNS(android, "id").takeIf { id -> id.startsWith("@+id/") }?.removePrefix("@+id/")
        }.toSet()
        assertTrue("activity_shell missing IDs: ${pinned - present}", present.containsAll(pinned))
        // Every screen inflates into content_container; the dock floats beside it, never inside it.
        val container = byId("content_container")
        assertEquals("FrameLayout", container.tagName)
        assertEquals("match_parent", container.getAttributeNS(android, "layout_width"))
        assertEquals("match_parent", container.getAttributeNS(android, "layout_height"))
        assertEquals(root, container.parentNode)
        val dock = byId("home_dock")
        assertEquals("com.google.android.material.card.MaterialCardView", dock.tagName)
        assertEquals(root, dock.parentNode)
        assertTrue("the dock must live outside the content container", !isInside("home_dock", "content_container"))
        // The dock keeps its look: bottom anchored, detached margins, elevation, 50% pill corners.
        assertEquals("bottom", dock.getAttributeNS(android, "layout_gravity"))
        assertEquals("16dp", dock.getAttributeNS(android, "layout_marginBottom"))
        assertTrue("dock is detached from side edges",
            dock.getAttributeNS(android, "layout_marginStart").isNotEmpty() &&
                dock.getAttributeNS(android, "layout_marginEnd").isNotEmpty())
        assertEquals("@style/AppDockPill", dock.getAttributeNS(app, "shapeAppearanceOverlay"))
        assertEquals("cardCornerRadius must not replace the 50% pill shape",
            "", dock.getAttributeNS(app, "cardCornerRadius"))
        assertTrue("dock elevates above content", dock.getAttributeNS(app, "cardElevation").isNotEmpty())
        val theme = values("themes.xml")
        val styles = parser.parse(File(resDir, "values/themes.xml")).getElementsByTagName("style")
        val pillStyle = (0 until styles.length).map { styles.item(it) as org.w3c.dom.Element }
            .firstOrNull { it.getAttribute("name") == "AppDockPill" }
        assertTrue("AppDockPill style missing", pillStyle != null)
        val pillItems = pillStyle!!.getElementsByTagName("item")
        val pillMap = (0 until pillItems.length).map { pillItems.item(it) as org.w3c.dom.Element }
            .associate { it.getAttribute("name") to it.textContent.trim() }
        assertEquals("rounded", pillMap["cornerFamily"])
        assertEquals("50%", pillMap["cornerSize"])
        assertTrue("AppDockPill lives in themes.xml", theme.contains("<style name=\"AppDockPill\""))
        // D18: bg_dock_pill moves to the dedicated indicator behind the items row.
        val indicator = byId("dock_indicator")
        assertEquals("View", indicator.tagName)
        assertEquals("@drawable/bg_dock_pill", indicator.getAttributeNS(android, "background"))
        val itemsRow = byId("dock_items_row")
        assertEquals("LinearLayout", itemsRow.tagName)
        assertEquals("horizontal", itemsRow.getAttributeNS(android, "orientation"))
        assertEquals("the indicator shares the items row container", itemsRow.parentNode, indicator.parentNode)
        val wrapperChildren = (0 until itemsRow.parentNode.childNodes.length)
            .map { itemsRow.parentNode.childNodes.item(it) }
            .filterIsInstance<org.w3c.dom.Element>()
        assertEquals("the wrapper holds the indicator and the items row only", 2, wrapperChildren.size)
        assertTrue("the indicator must sit BEHIND the items row",
            wrapperChildren.indexOf(indicator) < wrapperChildren.indexOf(itemsRow))
        // Four equal cells, no per-item background, autoSize labels for 200% font.
        val cellIds = (0 until itemsRow.childNodes.length)
            .map { itemsRow.childNodes.item(it) }
            .filterIsInstance<org.w3c.dom.Element>()
            .map { bareId(it) }
        assertEquals("the items row keeps four cells in order",
            listOf("dock_home", "dock_clone", "dock_history", "dock_settings"), cellIds)
        for (id in cellIds) {
            val cell = byId(id)
            assertEquals("$id is a vertical icon-over-label item", "LinearLayout", cell.tagName)
            assertEquals("vertical", cell.getAttributeNS(android, "orientation"))
            assertEquals("$id keeps an equal-weight cell", "0dp", cell.getAttributeNS(android, "layout_width"))
            assertEquals("$id keeps an equal-weight cell", "1", cell.getAttributeNS(android, "layout_weight"))
            assertEquals("$id 48dp target", "48dp", cell.getAttributeNS(android, "minHeight"))
            assertEquals("true", cell.getAttributeNS(android, "clickable"))
            val bg = cell.getAttributeNS(android, "background")
            assertTrue(
                "$id carries at most its tap ripple; the pill lives on the indicator (bg=$bg)",
                bg.isEmpty() || bg == "?attr/selectableItemBackgroundBorderless",
            )
            val children = (0 until cell.childNodes.length).map { cell.childNodes.item(it) }
                .filterIsInstance<org.w3c.dom.Element>()
            val iconIndex = children.indexOfFirst { it.tagName == "ImageView" }
            val labelIndex = children.indexOfFirst { it.tagName == "TextView" }
            assertTrue("$id needs an ImageView above its label", iconIndex >= 0 && labelIndex > iconIndex)
            val label = children[labelIndex]
            assertEquals("@string/$id", label.getAttributeNS(android, "text"))
            // beta rev-9 Minor 5: labels auto-size so the four cells survive 200% font.
            assertEquals("$id label auto-sizes", "uniform", label.getAttributeNS(android, "autoSizeTextType"))
            assertEquals("$id label floors at 10sp", "10sp", label.getAttributeNS(android, "autoSizeMinTextSize"))
            assertEquals("$id label caps at the current 11sp", "11sp", label.getAttributeNS(android, "autoSizeMaxTextSize"))
        }
        // bg_dock_pill is used by the indicator and by nothing else.
        val pillUses = views.filter { it.getAttributeNS(android, "background") == "@drawable/bg_dock_pill" }
        assertEquals("bg_dock_pill must sit only on the indicator",
            listOf("dock_indicator"), pillUses.map { bareId(it) })
        val pillDrawable = File(resDir, "drawable/bg_dock_pill.xml")
        assertTrue("bg_dock_pill.xml missing", pillDrawable.isFile)
        val pillDrawableText = pillDrawable.readText()
        assertTrue("bg_dock_pill must use concrete colors only", !pillDrawableText.contains("?attr"))
        assertTrue("bg_dock_pill uses primary_container", pillDrawableText.contains("@color/primary_container"))
        for (icon in listOf("ic_dock_home", "ic_dock_clone", "ic_dock_history", "ic_dock_settings")) {
            val iconFile = File(resDir, "drawable/$icon.xml")
            assertTrue("$icon.xml missing", iconFile.isFile)
            assertTrue("$icon must use concrete colors only", !iconFile.readText().contains("?attr"))
        }
        val strings = values("strings.xml")
        for ((name, text) in listOf(
            "dock_home" to "Home",
            "dock_clone" to "Clone",
            "dock_history" to "History",
            "dock_settings" to "Settings",
        )) {
            assertTrue("strings.xml pin $name", strings.contains("<string name=\"$name\">$text</string>"))
        }
        // D18 mechanic, source-scanned: width = itemsRow.width / 4, translationX = index * cellWidth, animated.
        val mainActivity = sequenceOf(
            File("src/main/java/com/clonetheapp/ui/MainActivity.kt"),
            File("app/src/main/java/com/clonetheapp/ui/MainActivity.kt"),
        ).first { it.isFile }.readText()
        assertTrue("the indicator width is measured from the items row",
            mainActivity.contains("itemsRow.width / 4"))
        assertTrue("translationX follows index * cellWidth",
            mainActivity.contains("index * cellWidth"))
        assertTrue("the pill moves with a ViewPropertyAnimator",
            mainActivity.contains(".animate().translationX("))
        assertTrue("the pill animates on a selection change",
            mainActivity.contains("moveDockIndicator(animate = true)"))
        assertTrue("item tints switch with the selection",
            mainActivity.contains("imageTintList"))
    }

    /** D19: picker and history clear the dock exactly like the landing content does. */
    @Test fun `picker and history keep the landing dock clearance and settings keeps none`() {
        val parser = javax.xml.parsers.DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }
            .newDocumentBuilder()
        val android = "http://schemas.android.com/apk/res/android"
        fun root(layout: String) = parser.parse(File(resDir, "layout/$layout.xml")).documentElement
        fun firstElementChild(node: org.w3c.dom.Node): org.w3c.dom.Element? {
            var child = node.firstChild
            while (child != null && child !is org.w3c.dom.Element) child = child.nextSibling
            return child as? org.w3c.dom.Element
        }
        fun views(layout: String): List<org.w3c.dom.Element> {
            val elements = root(layout).getElementsByTagName("*")
            return (0 until elements.length).map { elements.item(it) as org.w3c.dom.Element }
        }
        val clearance = firstElementChild(root("screen_home"))!!.getAttributeNS(android, "paddingBottom")
        assertEquals("landing keeps its dock clearance", "128dp", clearance)
        val pickerContent = views("screen_picker")
            .first { it.getAttributeNS(android, "layout_below").isNotEmpty() }
        assertEquals("picker rows must not rest under the dock", clearance,
            pickerContent.getAttributeNS(android, "paddingBottom"))
        assertEquals("history rows must not rest under the dock", clearance,
            root("screen_history").getAttributeNS(android, "paddingBottom"))
        assertEquals("settings keeps NO extra clearance (beta rev-9 Minor 4)", "",
            root("screen_settings").getAttributeNS(android, "paddingBottom"))
    }

    @Test fun `settings screen pins a title-only toolbar and the two promoted entries`() {
        val parser = javax.xml.parsers.DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }
            .newDocumentBuilder()
        val android = "http://schemas.android.com/apk/res/android"
        val app = "http://schemas.android.com/apk/res-auto"
        val file = File(resDir, "layout/screen_settings.xml")
        assertTrue("screen_settings.xml missing", file.isFile)
        val doc = parser.parse(file)
        val root = doc.documentElement
        assertEquals("LinearLayout", root.tagName)
        assertEquals("vertical", root.getAttributeNS(android, "orientation"))
        val elements = root.getElementsByTagName("*")
        val views = listOf(root) + (0 until elements.length).map { elements.item(it) as org.w3c.dom.Element }
        fun bareId(view: org.w3c.dom.Element) = view.getAttributeNS(android, "id").removePrefix("@+id/")
        fun byId(id: String) = views.first { bareId(it) == id }
        assertEquals(
            setOf("toolbar_settings", "settings_output_folder", "settings_key_backup"),
            views.mapNotNull { it.getAttributeNS(android, "id").takeIf { id -> id.startsWith("@+id/") }?.removePrefix("@+id/") }.toSet(),
        )
        val toolbar = byId("toolbar_settings")
        assertEquals("com.google.android.material.appbar.MaterialToolbar", toolbar.tagName)
        assertEquals("@string/settings_title", toolbar.getAttributeNS(app, "title"))
        assertEquals("android:title must stay absent", "", toolbar.getAttributeNS(android, "title"))
        // Scope addition: the dock is the chrome on this screen, so no back arrow.
        assertEquals("settings toolbar must carry NO back navigation icon",
            "", toolbar.getAttributeNS(app, "navigationIcon"))
        assertEquals("48dp", toolbar.getAttributeNS(android, "minHeight"))
        for ((id, label) in mapOf(
            "settings_output_folder" to "@string/settings_output_folder",
            "settings_key_backup" to "@string/settings_key_backup",
        )) {
            val entry = byId(id)
            assertEquals("$id is a clickable MaterialCardView entry",
                "com.google.android.material.card.MaterialCardView", entry.tagName)
            assertEquals("true", entry.getAttributeNS(android, "clickable"))
            assertEquals("true", entry.getAttributeNS(android, "focusable"))
            assertEquals("48dp", entry.getAttributeNS(android, "minHeight"))
            assertEquals("?attr/selectableItemBackground", entry.getAttributeNS(android, "foreground"))
            val texts = entry.getElementsByTagName("TextView")
            assertTrue("$id holds its label", (0 until texts.length).any {
                (texts.item(it) as org.w3c.dom.Element).getAttributeNS(android, "text") == label
            })
        }
        val strings = values("strings.xml")
        for ((name, text) in listOf(
            "settings_title" to "Settings",
            "settings_output_folder" to "Output folder",
            "settings_key_backup" to "Key backup",
        )) {
            assertTrue("strings.xml pin $name", strings.contains("<string name=\"$name\">$text</string>"))
        }
    }

    @Test fun `SearchView is banned from src main sources and resources`() {
        val mainDir = sequenceOf(File("src/main"), File("app/src/main")).first { it.isDirectory }
        val offenders = mainDir.walkTopDown().filter { it.isFile }
            .filter { it.readText().contains("SearchView") }
            .map { it.relativeTo(mainDir).path }.toList()
        assertTrue("SearchView must not be referenced anywhere in src/main: $offenders", offenders.isEmpty())
    }

    @Test fun `pinned screen layouts exist`() {
        for (name in listOf("screen_home", "row_recent", "screen_picker", "screen_settings", "screen_form", "screen_result", "dialog_key_backup")) {
            assertTrue("layout $name.xml missing", File(resDir, "layout/$name.xml").isFile)
        }
        assertTrue("screen_sources.xml must stay deleted", !File(resDir, "layout/screen_sources.xml").isFile)
    }

    @Test fun `key backup dialog uses material fields buttons and split badge tokens`() {
        val parser = javax.xml.parsers.DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }
            .newDocumentBuilder()
        val android = "http://schemas.android.com/apk/res/android"
        val app = "http://schemas.android.com/apk/res-auto"
        fun views(file: File) = parser.parse(file).getElementsByTagName("*").let { nodes ->
            (0 until nodes.length).map { nodes.item(it) as org.w3c.dom.Element }
        }
        fun bareId(view: org.w3c.dom.Element) = view.getAttributeNS(android, "id").removePrefix("@+id/")

        val dialogFile = File(resDir, "layout/dialog_key_backup.xml")
        val dialog = views(dialogFile)
        // Whole dialog scrolls: NestedScrollView root, wrap_content height, so
        // 200% font or landscape never clips the import card below the dialog.
        assertEquals("androidx.core.widget.NestedScrollView", dialog.first().tagName)
        assertEquals("wrap_content", dialog.first().getAttributeNS(android, "layout_height"))
        // Exact-tag parse: framework tags only, never a substring match that
        // would also hit TextInputEditText / MaterialButton subclass tags.
        assertTrue("no framework EditText tag", dialog.none { it.tagName == "EditText" })
        assertTrue("no framework Button tag", dialog.none { it.tagName == "Button" })
        val fields = dialog.filter { it.tagName == "com.google.android.material.textfield.TextInputEditText" }
        assertEquals(2, fields.size)
        assertEquals(setOf("edt_export_passphrase", "edt_import_passphrase"), fields.map { bareId(it) }.toSet())
        val containers = dialog.filter { it.tagName == "com.google.android.material.textfield.TextInputLayout" }
        assertEquals(2, containers.size)
        for (container in containers) {
            assertEquals("@style/AppOutlinedTextInput", container.getAttribute("style"))
            assertEquals("password toggle shown", "password_toggle", container.getAttributeNS(app, "endIconMode"))
        }
        for (field in fields) {
            val container = field.parentNode as org.w3c.dom.Element
            assertEquals("com.google.android.material.textfield.TextInputLayout", container.tagName)
            assertEquals("@style/AppOutlinedTextInput", container.getAttribute("style"))
        }
        assertTrue("no hard-coded 13sp", !dialogFile.readText().contains("13sp"))
        val hint = dialog.first { it.getAttributeNS(android, "text") == "@string/key_backup_hint" }
        assertEquals("?attr/textAppearanceBodySmall", hint.getAttributeNS(android, "textAppearance"))
        // Two security cards, each holding its own field + button.
        val cards = dialog.filter { it.tagName == "com.google.android.material.card.MaterialCardView" }
        assertEquals(setOf("card_key_export", "card_key_import"), cards.map { bareId(it) }.toSet())
        for (card in cards) {
            val descendantIds = (0 until card.getElementsByTagName("*").length).mapNotNull { index ->
                (card.getElementsByTagName("*").item(index) as org.w3c.dom.Element)
                    .getAttributeNS(android, "id").takeIf { it.startsWith("@+id/") }?.removePrefix("@+id/")
            }.toSet()
            if (bareId(card) == "card_key_export") {
                assertTrue("export card holds field+button: $descendantIds",
                    descendantIds.containsAll(setOf("edt_export_passphrase", "btn_export_key")))
            } else {
                assertTrue("import card holds field+button: $descendantIds",
                    descendantIds.containsAll(setOf("edt_import_passphrase", "btn_import_key")))
            }
        }
        val buttons = dialog.filter { it.tagName == "com.google.android.material.button.MaterialButton" }
        assertEquals(setOf("btn_export_key", "btn_import_key"), buttons.map { bareId(it) }.toSet())
        val buttonStyles = buttons.associate { bareId(it) to it.getAttribute("style") }
        assertEquals("@style/Widget.Material3.Button", buttonStyles["btn_export_key"])
        assertEquals("@style/Widget.Material3.Button.TonalButton", buttonStyles["btn_import_key"])
        for (button in buttons) {
            assertEquals("${bareId(button)} must escape the 320dp M3 cap", "@null", button.getAttributeNS(android, "maxWidth"))
        }

        val rowFile = File(resDir, "layout/row_installed_app.xml")
        val row = views(rowFile)
        assertEquals("?attr/selectableItemBackground", row.first().getAttributeNS(android, "background"))
        val badge = row.first { it.getAttributeNS(android, "id") == "@+id/txt_app_split_badge" }
        assertEquals("@drawable/bg_split_badge", badge.getAttributeNS(android, "background"))
        assertEquals("?attr/colorOnSecondaryContainer", badge.getAttributeNS(android, "textColor"))
        val badgeFile = File(resDir, "drawable/bg_split_badge.xml")
        assertTrue("bg_split_badge.xml missing", badgeFile.isFile)
        val shape = views(badgeFile)
        assertEquals("@color/secondary_container", shape.first { it.tagName == "solid" }.getAttributeNS(android, "color"))
        assertEquals("8dp", shape.first { it.tagName == "corners" }.getAttributeNS(android, "radius"))

        val picker = sequenceOf(
            File("src/main/java/com/clonetheapp/ui/MainActivity.kt"),
            File("app/src/main/java/com/clonetheapp/ui/MainActivity.kt"),
        ).first { it.isFile }.readText()
        assertTrue("home adapter tile resolves via theme attr",
            picker.contains("MaterialColors.getColor(view, com.google.android.material.R.attr.colorSurfaceContainer)"))
        assertTrue("home adapter tile must not read the raw color resource", !picker.contains("R.color.surface_container"))
        assertTrue("home adapter tile corner is 8dp", picker.contains("8 * context.resources.displayMetrics.density"))
    }
}
