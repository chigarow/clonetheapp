package com.clonetheapp.core.container

import java.io.File
import org.junit.Assert.*
import org.junit.Test

class ApkSetTest {
    private val base = MemberFacts(
        fileName = "base.apk", packageName = "com.example", versionCode = 42L,
        versionMajor = 2, splitName = null, isFeatureSplit = false,
        configForSplit = null, minSdk = 23, hasUsesSdk = true, targetSdk = 35,
        revisionCode = 3, requiredSplitTypes = listOf("base__abi"), signerCertSha256 = "abcd",
    )
    private val config = base.copy(
        fileName = "config.arm64.apk", splitName = "config.arm64_v8a",
        configForSplit = "base", minSdk = null, hasUsesSdk = false,
        targetSdk = 1, revisionCode = null, requiredSplitTypes = emptyList(),
    )

    @Test fun `set keeps aligned members and facts and finds base regardless of order`() {
        val files = listOf(File(config.fileName), File(base.fileName))
        val facts = listOf(config, base)
        val set = ApkSet(files, facts, ContainerKind.FLAT_APKS)
        assertEquals(files, set.members)
        assertEquals(facts, set.facts)
        assertEquals(ContainerKind.FLAT_APKS, set.kind)
        assertEquals(File("base.apk"), set.base)
        assertEquals(listOf(File("config.arm64.apk")), set.splits)
        assertNull(set.facts[1].splitName)
        assertFalse(set.facts[0].isFeatureSplit)
        assertEquals("base", set.facts[0].configForSplit)
        assertFalse(set.facts[0].hasUsesSdk)
        assertEquals(1, set.facts[0].targetSdk)
        assertEquals(listOf("base__abi"), set.facts[1].requiredSplitTypes)
        assertEquals(2, set.facts[1].versionMajor)
        assertEquals("abcd", set.facts[1].signerCertSha256)
        val feature = config.copy(splitName = "feature", isFeatureSplit = true, configForSplit = null)
        assertTrue(feature.isFeatureSplit)
        assertNull(feature.configForSplit)
    }

    @Test fun `single base is a valid plain apk set`() {
        val set = apkSet(listOf(base))
        assertEquals(File("base.apk"), set.base)
        assertTrue(set.splits.isEmpty())
    }

    @Test fun `duplicate split names are programmer errors`() {
        assertThrows(IllegalArgumentException::class.java) { apkSet(listOf(base, config, config)) }
    }

    @Test fun `missing multiple and empty bases are programmer errors`() {
        for (facts in listOf(emptyList(), listOf(config), listOf(base, base))) {
            assertThrows(IllegalArgumentException::class.java) { apkSet(facts) }
        }
    }

    @Test fun `misaligned member counts are programmer errors`() {
        assertThrows(IllegalArgumentException::class.java) {
            ApkSet(emptyList(), listOf(base), ContainerKind.PLAIN_APK)
        }
    }

    @Test fun `source variants keep their input files and package identity`() {
        val file = File("base.apk")
        val dir = File("capture")
        val sources: List<ApkSource> = listOf(
            ApkSource.FileSource(file), ApkSource.DirectorySource(dir),
            ApkSource.InstalledAppSource(listOf(file), "com.example"),
        )
        assertEquals(file, (sources[0] as ApkSource.FileSource).file)
        assertEquals(dir, (sources[1] as ApkSource.DirectorySource).dir)
        val installed = sources[2] as ApkSource.InstalledAppSource
        assertEquals(listOf(file), installed.files)
        assertEquals("com.example", installed.packageName)
        assertEquals(
            setOf("PLAIN_APK", "XAPK", "APKM", "FLAT_APKS", "BUNDLETOOL_APKS", "DIRECTORY", "INSTALLED_APP"),
            ContainerKind.entries.map { it.name }.toSet(),
        )
    }

    private fun apkSet(facts: List<MemberFacts>) = ApkSet(
        facts.map { File(it.fileName) }, facts, ContainerKind.PLAIN_APK,
    )
}
