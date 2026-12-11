package com.clonetheapp.core.axml

import com.clonetheapp.core.error.CloneException
import com.clonetheapp.core.error.ErrorCode
import org.junit.Assert.*
import org.junit.Test

class ManifestPatcherTest {
    private val orig = "test.pkg"
    private val clone = "test.clone"
    private fun plan(label: String? = null, keep: Boolean = false) = RewritePlan(
        orig, clone, mapOf("one" to "clone.one", "two" to "clone.two"),
        mapOf("test.pkg.P" to "test.clone.P", "test.pkg.G" to "test.clone.G"), label, keep)
    private fun doc() = AxmlDocument.parse(writerManifest())
    private fun app(d: AxmlDocument) = d.elements.single { d.stringPool[it.name] == "application" }
    private fun add(d: AxmlDocument, e: StartElement, name: String, value: String, ns: Boolean = true): AxmlAttribute {
        val i = d.stringPool.intern(value)
        return AxmlAttribute(if (ns) d.stringPool.intern(ANDROID) else -1, d.stringPool.intern(name), i, TypedValue(3, i)).also { d.addAttribute(e, it) }
    }
    private fun value(d: AxmlDocument, e: StartElement, name: String) = e.attributes.single { d.stringPool[it.name] == name }.let { d.stringPool[it.value.data] }
    private fun patch(d: AxmlDocument, p: RewritePlan = plan()) = AxmlDocument.parse(ManifestPatcher.patch(d.encode(), p, "base.apk"))
    private fun error(code: ErrorCode, d: AxmlDocument) {
        try { patch(d); fail("Expected $code") } catch (e: CloneException) { assertEquals(code, e.code); assertEquals("base.apk", e.member) }
    }

    @Test fun classExpansionTable() {
        val fields = mapOf("application" to listOf("name", "backupAgent", "manageSpaceActivity", "appComponentFactory", "zygotePreloadName"),
            "activity" to listOf("name", "parentActivityName"), "activity-alias" to listOf("name", "targetActivity"),
            "service" to listOf("name"), "receiver" to listOf("name"), "provider" to listOf("name"), "instrumentation" to listOf("name"))
        for ((tag, attrs) in fields) for (input in listOf(".Main", "Main", "external.Main")) {
            val d = doc(); val e = if (tag == "application") app(d) else d.addElement(app(d), tag)
            attrs.forEach { add(d, e, it, input) }
            val out = patch(d); val result = out.elements.single { out.stringPool[it.name] == tag }
            attrs.forEach { assertEquals("$tag/$it/$input", if (input == "external.Main") input else "$orig.Main", value(out, result, it)) }
            assertEquals(clone, out.packageName)
        }
        val d = patch(doc()); assertFalse(app(d).attributes.any { d.stringPool[it.name] == "name" })
    }

    @Test fun permissionReferenceTable() {
        val fields = mapOf("permission" to listOf("name", "permissionGroup"), "permission-group" to listOf("name"),
            "uses-permission" to listOf("name"), "uses-permission-sdk-23" to listOf("name"), "application" to listOf("permission"),
            "activity" to listOf("permission"), "activity-alias" to listOf("permission"), "service" to listOf("permission"),
            "receiver" to listOf("permission"), "provider" to listOf("permission", "readPermission", "writePermission"),
            "path-permission" to listOf("permission", "readPermission", "writePermission"))
        for ((tag, attrs) in fields) for (input in listOf("test.pkg.P", "test.pkg.G", "android.permission.CAMERA", "external.G")) {
            val d = doc(); val e = if (tag == "application") app(d) else d.addElement(app(d), tag)
            attrs.forEach { add(d, e, it, input) }
            val out = patch(d); val result = out.elements.single { out.stringPool[it.name] == tag }
            attrs.forEach { assertEquals(plan().permissionMap[input] ?: input, value(out, result, it)) }
        }
    }

    @Test fun `unprefixed declaration and references rename together`() {
        val unprefixed = RewritePlan(
            orig, clone, emptyMap(), mapOf("external.P" to "test.clone.external.P"), null, false)
        val d = doc()
        add(d, d.addElement(d.elements.first(), "permission"), "name", "external.P")
        add(d, d.addElement(d.elements.first(), "uses-permission"), "name", "external.P")
        val provider = d.addElement(app(d), "provider")
        add(d, provider, "name", ".P"); add(d, provider, "permission", "external.P")
        val out = patch(d, unprefixed)
        val declaration = out.elements.single { out.stringPool[it.name] == "permission" }
        val uses = out.elements.single { out.stringPool[it.name] == "uses-permission" }
        val providerOut = out.elements.single { out.stringPool[it.name] == "provider" }
        assertEquals("test.clone.external.P", value(out, declaration, "name"))
        assertEquals("test.clone.external.P", value(out, uses, "name"))
        assertEquals("test.clone.external.P", value(out, providerOut, "permission"))
    }

    @Test fun authorityEntriesAndMissingKey() {
        val d = doc(); add(d, d.addElement(app(d), "provider"), "authorities", "one;two")
        val out = patch(d); assertEquals("clone.one;clone.two", value(out, out.elements.last(), "authorities"))
        val missing = doc(); add(missing, missing.addElement(app(missing), "provider"), "authorities", "missing")
        error(ErrorCode.REWRITE_NAME_COLLISION, missing)
    }

    @Test fun missingDeclaredPermissionMappingIsDefensiveCollision() {
        for (tag in listOf("permission", "permission-group")) {
            val d = doc(); add(d, d.addElement(d.elements.first(), tag), "name", "$orig.Missing")
            error(ErrorCode.REWRITE_NAME_COLLISION, d)
        }
    }

    @Test fun labelOverrideAndInsertion() {
        for (absent in listOf(false, true)) {
            val d = doc(); val label = app(d).attributes.first { d.stringPool[it.name] == "label" }
            if (absent) d.removeAttribute(app(d), label) else label.value = TypedValue(1, 0x7f010000)
            val out = patch(d, plan("Clône 日本 🌍")); val attr = app(out).attributes.single { out.stringPool[it.name] == "label" }
            assertEquals(3, attr.value.type); assertEquals("Clône 日本 🌍", out.stringPool[attr.value.data])
            if (absent) assertEquals(0x01010001, out.resourceMap!!.ids[attr.name])
        }
        for (reference in listOf(false, true)) {
            val d = doc(); if (reference) app(d).attributes.first().value = TypedValue(1, 0x7f010000)
            val before = app(d).attributes.first().value
            assertEquals(before, app(patch(d, plan("ignored", true))).attributes.first().value)
        }
    }

    @Test fun affinityAndInstrumentationTargets() {
        for (input in listOf(orig, "$orig:sub", "$orig.child", "external", "test.pkgish")) {
            val d = doc(); add(d, app(d), "taskAffinity", input)
            add(d, d.addElement(d.elements.first(), "instrumentation"), "targetPackage", input)
            val out = patch(d)
            assertEquals(if (input == orig || input.startsWith("$orig:") || input.startsWith("$orig.")) clone + input.removePrefix(orig) else input, value(out, app(out), "taskAffinity"))
            assertEquals(if (input == orig) clone else input, value(out, out.elements.last(), "targetPackage"))
        }
    }

    @Test fun unresolvableValueIdentifiesMemberElementAndValue() =
        rejectedValue("taskAffinity", ErrorCode.UNRESOLVABLE_MANIFEST_VALUE)

    @Test fun unsupportedClassIdentifiesMemberElementAndValue() =
        rejectedValue("name", ErrorCode.UNSUPPORTED_REQUIRED_MANIFEST_REWRITE)

    private fun rejectedValue(name: String, code: ErrorCode) {
        val d = doc()
        val a = add(d, app(d), name, "@string/offending")
        a.value = TypedValue(1, 0x7f010000)
        try { patch(d); fail("Expected $code") } catch (e: CloneException) {
            assertEquals(code, e.code)
            assertEquals("base.apk", e.member)
            val detail = requireNotNull(e.detail)
            assertTrue(detail, detail.contains("application/$name"))
            assertTrue(detail, detail.contains("@string/offending"))
            assertTrue(detail, detail.contains("0x7f010000"))
        }
    }

    @Test fun typedRejections() {
        val shared = doc(); add(shared, shared.elements.first(), "sharedUserId", "uid"); error(ErrorCode.SHARED_USER_ID_UNSUPPORTED, shared)
        val tree = doc(); tree.addElement(tree.elements.first(), "permission-tree"); error(ErrorCode.PERMISSION_TREE_UNSUPPORTED, tree)
        for ((tag, name, code) in listOf(Triple("application", "name", ErrorCode.UNSUPPORTED_REQUIRED_MANIFEST_REWRITE),
            Triple("provider", "authorities", ErrorCode.UNRESOLVABLE_MANIFEST_VALUE), Triple("application", "taskAffinity", ErrorCode.UNRESOLVABLE_MANIFEST_VALUE))) {
            for (styled in listOf(false, true)) {
                val d = doc(); val e = if (tag == "application") app(d) else d.addElement(app(d), tag)
                val a = add(d, e, name, if (name == "authorities") "one" else ".Main")
                if (!styled) a.value = TypedValue(1, 0x7f010000)
                val input = if (styled) withStyle(d, a.value.data) else d.encode()
                try { ManifestPatcher.patch(input, plan(), "split_config.arm64_v8a.apk"); fail("Expected $code styled=$styled") } catch (ex: CloneException) { assertEquals(code, ex.code); assertEquals("split_config.arm64_v8a.apk", ex.member) }
            }
        }
    }

    @Test fun launcherEntryLabelFollowsOverride() {
        val d = doc(); launcher(d)
        val out = patch(d, plan("X 2")); val act = out.elements.single { out.stringPool[it.name] == "activity" }
        assertEquals("X 2", value(out, app(out), "label"))
        val label = act.attributes.single { out.stringPool[it.name] == "label" }
        assertEquals(3, label.value.type); assertEquals("X 2", out.stringPool[label.value.data])
    }

    @Test fun launcherEntryWithoutLabelStaysAbsent() {
        val d = doc(); launcher(d, label = null)
        val out = patch(d, plan("X 2"))
        assertEquals("X 2", value(out, app(out), "label"))
        assertFalse(out.elements.single { out.stringPool[it.name] == "activity" }.attributes.any { out.stringPool[it.name] == "label" })
    }

    @Test fun nonLauncherActivitiesKeepTheirLabels() {
        for (split in listOf(false, true)) {
            val d = doc()
            val e = element(d, "activity", "Old")
            if (split) { filter(d, e, listOf(MAIN), emptyList()); filter(d, e, emptyList(), listOf(LAUNCHER)) }
            val out = patch(d, plan("X"))
            assertEquals("Old", value(out, out.elements.single { out.stringPool[it.name] == "activity" }, "label"))
            assertEquals("X", value(out, app(out), "label"))
        }
    }

    @Test fun keepOriginalLabelLeavesLauncherEntryAlone() {
        val d = doc(); launcher(d)
        val out = patch(d, plan("X", keep = true))
        assertEquals("shared", value(out, app(out), "label"))
        assertEquals("Old", value(out, out.elements.single { out.stringPool[it.name] == "activity" }, "label"))
    }

    @Test fun nonBaseMemberLauncherEntryUntouched() {
        val d = doc(); add(d, d.elements.first(), "split", "feature", false); launcher(d)
        val out = patch(d, plan("X"))
        assertEquals("shared", value(out, app(out), "label"))
        assertEquals("Old", value(out, out.elements.single { out.stringPool[it.name] == "activity" }, "label"))
    }

    @Test fun launcherAliasLabelFollowsOverride() {
        val d = doc(); launcher(d, tag = "activity-alias")
        val out = patch(d, plan("X"))
        assertEquals("X", value(out, out.elements.single { out.stringPool[it.name] == "activity-alias" }, "label"))
    }

    @Test fun nonLiteralLauncherNamesAreNotRewritten() {
        for (tag in listOf("action", "category")) {
            val d = doc(); launcher(d)
            val node = d.elements.single { d.stringPool[it.name] == tag }
            node.attributes.single { d.stringPool[it.name] == "name" }.value = TypedValue(1, 0x7f010000)
            val out = patch(d, plan("X"))
            assertEquals("X", value(out, app(out), "label"))
            assertEquals("Old", value(out, out.elements.single { out.stringPool[it.name] == "activity" }, "label"))
        }
    }

    /** Review hardening: an action element outside the manifest namespace is not a launcher marker. */
    @Test fun `namespaced action element is not a launcher marker`() {
        val out = AxmlDocument.parse(ManifestPatcher.patch(namespacedActionManifest(), plan("X"), "base.apk"))
        assertEquals("X", value(out, app(out), "label"))
        assertEquals("Old", value(out, out.elements.single { out.stringPool[it.name] == "activity" }, "label"))
    }

    /**
     * Minimal manifest with a namespaced `action` child: android:name is a literal
     * MAIN, but the element itself sits in "urn:other", so it is not a launcher marker.
     */
    private fun namespacedActionManifest(): ByteArray {
        val strings = listOf(
            "manifest", "package", "test.pkg", "application", "label", "Old", "activity", "name", ".Main",
            "intent-filter", "action", "android.intent.action.MAIN", "category", "android.intent.category.LAUNCHER",
            "urn:other", "android", ANDROID,
        )
        fun start(name: Int, ns: Int, attrs: List<ByteArray>) =
            chunk(0x102, 16, le(1, -1, ns, name) + le(20 or (20 shl 16), attrs.size, 0) + attrs.fold(byteArrayOf()) { a, b -> a + b })
        fun node(kind: Int, ns: Int, name: Int) = chunk(kind, 16, le(1, -1, ns, name))
        fun attr(ns: Int, name: Int, value: Int) = le(ns, name, value, 8 or (3 shl 24), value)
        val content = poolBytes(strings) + node(0x100, 15, 16) +
            start(0, -1, listOf(attr(-1, 1, 2))) +
            start(3, -1, listOf(attr(16, 4, 5))) +
            start(6, -1, listOf(attr(16, 7, 8), attr(16, 4, 5))) +
            start(9, -1, emptyList()) +
            start(10, 14, listOf(attr(16, 7, 11))) + node(0x103, 14, 10) +
            start(12, -1, listOf(attr(16, 7, 13))) + node(0x103, -1, 12) +
            node(0x103, -1, 9) + node(0x103, -1, 6) + node(0x103, -1, 3) + node(0x103, -1, 0) +
            node(0x101, 15, 16)
        return chunk(3, 8, content)
    }

    /** Pinned ceiling: a mixed filter (literal MAIN + referenced LAUNCHER) is not a launcher entry. */
    @Test fun `mixed literal main with referenced launcher stays non-launcher`() {
        val d = doc(); launcher(d)
        val category = d.elements.single { d.stringPool[it.name] == "category" }
        category.attributes.single { d.stringPool[it.name] == "name" }.value = TypedValue(1, 0x7f010000)
        val out = patch(d, plan("X"))
        assertEquals("X", value(out, app(out), "label"))
        assertEquals("Old", value(out, out.elements.single { out.stringPool[it.name] == "activity" }, "label"))
    }

    private fun element(d: AxmlDocument, tag: String, label: String?): StartElement {
        val e = d.addElement(app(d), tag)
        add(d, e, "name", ".Launch")
        if (label != null) add(d, e, "label", label)
        return e
    }
    private fun filter(d: AxmlDocument, e: StartElement, actions: List<String>, categories: List<String>) {
        val f = d.addElement(e, "intent-filter")
        actions.forEach { add(d, d.addElement(f, "action"), "name", it) }
        categories.forEach { add(d, d.addElement(f, "category"), "name", it) }
    }
    private fun launcher(d: AxmlDocument, tag: String = "activity", label: String? = "Old") =
        element(d, tag, label).also { filter(d, it, listOf(MAIN), listOf(LAUNCHER)) }

    @Test fun baseOnlyLabelAndAllowlistIsolation() {
        for (split in listOf(null, "feature", "config.en")) {
            val d = doc(); if (split != null) add(d, d.elements.first(), "split", split, false)
            add(d, app(d), "name", ".App"); add(d, app(d), "metadata", orig)
            add(d, app(d), "name", "foreign", false)
            val provider = d.addElement(app(d), "provider"); add(d, provider, "authorities", "one")
            val flag = app(d).attributes.single { d.stringPool[it.name] == "flag" }.original.clone()
            val out = patch(d, plan("Clone"))
            assertEquals(if (split == null) "Clone" else "shared", value(out, app(out), "label"))
            assertEquals(clone, out.packageName); assertEquals(orig, value(out, app(out), "metadata"))
            assertEquals("$orig.App", out.stringPool[app(out).attributes.single { it.namespace != -1 && out.stringPool[it.name] == "name" }.value.data])
            assertEquals("foreign", out.stringPool[app(out).attributes.single { it.namespace == -1 && out.stringPool[it.name] == "name" }.value.data])
            assertEquals("clone.one", value(out, out.elements.last(), "authorities"))
            assertArrayEquals(flag, app(out).attributes.single { out.stringPool[it.name] == "flag" }.original)
        }
    }

    private fun withStyle(d: AxmlDocument, index: Int): ByteArray {
        val pool = d.stringPool.encode(); val count = pool.i32(8); val start = pool.i32(20)
        val styles = le(*IntArray(count) { if (it == index) 0 else -1 })
        val styled = (pool.copyOfRange(0, start) + styles + pool.copyOfRange(start, pool.size) + le(-1)).apply {
            putInt(4, size); putInt(12, count); putInt(20, start + styles.size); putInt(24, size - 4)
        }
        return chunk(3, 8, d.chunks.fold(byteArrayOf()) { a, c -> a + if (c is StringPool) styled else c.encode() })
    }
    companion object {
        const val ANDROID = "http://schemas.android.com/apk/res/android"
        const val MAIN = "android.intent.action.MAIN"
        const val LAUNCHER = "android.intent.category.LAUNCHER"
    }
}
