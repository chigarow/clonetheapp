package com.clonetheapp.core.axml

import com.clonetheapp.core.container.MemberFacts
import com.clonetheapp.core.error.CloneException
import com.clonetheapp.core.error.ErrorCode
import org.junit.Assert.*
import org.junit.Test

class RewritePlanBuilderTest {
    private val orig = "test.pkg"
    private val clone = "test.clone"
    private val builder = RewritePlanBuilder()

    private fun facts(fileName: String, split: String?) = MemberFacts(
        fileName = fileName, packageName = orig, versionCode = 1L, versionMajor = 1,
        splitName = split, isFeatureSplit = split != null && !split.startsWith("config"),
        configForSplit = if (split?.startsWith("config") == true) "base" else null,
        minSdk = 26, hasUsesSdk = true, targetSdk = 35, revisionCode = null,
        requiredSplitTypes = emptyList(), signerCertSha256 = null,
    )

    private fun doc(split: String? = null): AxmlDocument {
        val d = AxmlDocument.parse(writerManifest())
        if (split != null) add(d, d.elements.first(), "split", split, ns = false)
        return d
    }

    private fun add(d: AxmlDocument, e: StartElement, name: String, value: String, ns: Boolean = true): AxmlAttribute {
        val i = d.stringPool.intern(value)
        return AxmlAttribute(if (ns) d.stringPool.intern(ANDROID) else -1, d.stringPool.intern(name), i, TypedValue(3, i))
            .also { d.addAttribute(e, it) }
    }

    private fun app(d: AxmlDocument) = d.elements.single { d.stringPool[it.name] == "application" }
    private fun provider(d: AxmlDocument, authorities: String) = add(d, d.addElement(app(d), "provider"), "authorities", authorities)
    private fun declares(d: AxmlDocument, tag: String, name: String) = add(d, d.addElement(d.elements.first(), tag), "name", name)
    private fun usesPermission(d: AxmlDocument, name: String) = add(d, d.addElement(d.elements.first(), "uses-permission"), "name", name)
    private fun value(d: AxmlDocument, e: StartElement, name: String) =
        e.attributes.single { d.stringPool[it.name] == name }.let { d.stringPool[it.value.data] }

    private fun multiMember(): Pair<List<MemberFacts>, List<ByteArray>> {
        val base = doc().apply {
            provider(this, "test.pkg.alpha")
            declares(this, "permission", "test.pkg.P")
            declares(this, "permission-group", "test.pkg.G")
            declares(this, "permission", "external.P")
        }
        val feature = doc("feature").apply {
            provider(this, "beta;test.pkg.gamma")
            declares(this, "permission", "test.pkg.P") // re-declared in a split: same key, no collision
            usesPermission(this, "test.pkg.P") // referenced in split, declared only in base+feature
        }
        val config = doc("config.en").apply {
            provider(this, "test.pkg.delta")
            usesPermission(this, "test.pkg.G")
        }
        val allFacts = listOf(facts("base.apk", null), facts("split_feature.apk", "feature"), facts("split_config.en.apk", "config.en"))
        return allFacts to listOf(base.encode(), feature.encode(), config.encode())
    }

    @Test fun totalPlanAcrossBaseFeatureAndConfigMembers() {
        val (allFacts, allManifests) = multiMember()
        val plan = builder.build(allFacts, allManifests, orig, clone, "Clone", false)
        assertEquals(mapOf(
            "test.pkg.alpha" to "test.clone.alpha",
            "beta" to "test.clone.beta",
            "test.pkg.gamma" to "test.clone.gamma",
            "test.pkg.delta" to "test.clone.delta",
        ), plan.authorityMap)
        assertEquals(mapOf("test.pkg.P" to "test.clone.P", "test.pkg.G" to "test.clone.G"), plan.permissionMap)
        assertFalse("external.P is not app-owned", plan.permissionMap.containsKey("external.P"))
        assertEquals(orig, plan.originalPackage)
        assertEquals(clone, plan.clonePackage)
        assertEquals("Clone", plan.labelLiteral)
        assertFalse(plan.keepOriginalLabel)
        // builder output is consumed by the existing patcher: split references remap through the same key
        val patched = AxmlDocument.parse(ManifestPatcher.patch(allManifests[1], plan, "split_feature.apk"))
        val prov = patched.elements.single { patched.stringPool[it.name] == "provider" }
        assertEquals("test.clone.beta;test.clone.gamma", value(patched, prov, "authorities"))
        val uses = patched.elements.single { patched.stringPool[it.name] == "uses-permission" }
        assertEquals("test.clone.P", value(patched, uses, "name"))
    }

    @Test fun identicalPlansAcrossAnyMemberOrdering() {
        val (allFacts, allManifests) = multiMember()
        val forward = builder.build(allFacts, allManifests, orig, clone, null, true)
        val reversed = builder.build(allFacts.reversed(), allManifests.reversed(), orig, clone, null, true)
        val rotated = builder.build(allFacts.drop(1) + allFacts.take(1), allManifests.drop(1) + allManifests.take(1), orig, clone, null, true)
        assertEquals(forward, reversed)
        assertEquals(forward, rotated)
        assertTrue(forward.authorityMap.isNotEmpty())
        assertTrue(forward.permissionMap.isNotEmpty())
        assertNull(forward.labelLiteral)
        assertTrue(forward.keepOriginalLabel)
    }

    @Test fun derivedCloneNameCollisionIsAttributedToMember() {
        val base = doc().apply { provider(this, "one") }
        val feature = doc("feature").apply { provider(this, "test.pkg.one") } // both derive test.clone.one
        val allFacts = listOf(facts("base.apk", null), facts("split_feature.apk", "feature"))
        try {
            builder.build(allFacts, listOf(base.encode(), feature.encode()), orig, clone, null, false)
            fail("Expected REWRITE_NAME_COLLISION")
        } catch (e: CloneException) {
            assertEquals(ErrorCode.REWRITE_NAME_COLLISION, e.code)
            assertEquals("split_feature.apk", e.member)
            val detail = requireNotNull(e.detail)
            assertTrue(detail, detail.contains("test.pkg.one"))
            assertTrue(detail, detail.contains("test.clone.one"))
        }
    }

    companion object { const val ANDROID = "http://schemas.android.com/apk/res/android" }
}
