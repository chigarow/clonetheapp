package com.clonetheapp.core.container

import com.clonetheapp.core.error.ErrorCode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class ContainerReaderTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val device = DeviceProfile(listOf("arm64-v8a"), 35, 420)

    private fun open(file: File, device: DeviceProfile = this.device): ApkSet =
        ContainerReader().open(ApkSource.FileSource(file), tmp.newFolder(), device)

    @Test
    fun plainApkOpensAsSingleBaseSet() {
        val golden = signedGolden(File(tmp.root, "golden.apk"))
        val set = open(golden)
        assertEquals(ContainerKind.PLAIN_APK, set.kind)
        assertEquals(listOf(golden), set.members)
        val facts = set.facts.single()
        assertEquals("com.clonetheapp.golden", facts.packageName)
        assertEquals(7L, facts.versionCode)
        assertEquals(26, facts.minSdk)
        assertEquals(36, facts.targetSdk)
        assertTrue(facts.hasUsesSdk)
        assertNull(facts.splitName)
        assertNull(facts.configForSplit)
        assertFalse(facts.isFeatureSplit)
        assertTrue(facts.requiredSplitTypes.isEmpty())
        assertEquals(FixtureKeys.handle.keyId, facts.signerCertSha256)
    }

    @Test
    fun zipWithoutManifestIsInvalidApk() {
        val zip = File(tmp.root, "readme.zip")
        buildZip(zip, listOf("README.txt" to "hello".toByteArray()))
        expectClone(ErrorCode.INVALID_APK, "readme.zip") { PlainApkReader().read(zip) }
    }

    @Test
    fun truncatedCentralDirIsCorruptArchive() {
        val golden = signedGolden(File(tmp.root, "golden.apk"))
        val cut = File(tmp.root, "cut.apk")
        val bytes = golden.readBytes()
        cut.writeBytes(bytes.copyOf(bytes.size / 2))
        expectClone(ErrorCode.CORRUPT_ARCHIVE) { open(cut) }
    }

    @Test
    fun unsignedPlainApkIsInvalidSourceSignature() {
        val apk = File(tmp.root, "unsigned.apk")
        buildZip(apk, listOf("AndroidManifest.xml" to manifestBytes()))
        expectClone(ErrorCode.INVALID_SOURCE_SIGNATURE, "unsigned.apk") { open(apk) }
    }

    @Test
    fun targetSdkPrefersExplicitUsesSdkValue() {
        val apk = signedApk(
            File(tmp.root, "a.apk"),
            listOf("AndroidManifest.xml" to manifestBytes(minSdk = 26, targetSdk = 35)),
        )
        val facts = MemberInspector().inspect(apk)
        assertEquals(35, facts.targetSdk)
        assertEquals(26, facts.minSdk)
        assertTrue(facts.hasUsesSdk)
    }

    @Test
    fun targetSdkFallsBackToMinSdkWhenTargetAbsent() {
        val apk = signedApk(
            File(tmp.root, "b.apk"),
            listOf("AndroidManifest.xml" to manifestBytes(minSdk = 26, targetSdk = null)),
        )
        val facts = MemberInspector().inspect(apk)
        assertEquals(26, facts.targetSdk)
        assertEquals(26, facts.minSdk)
        assertTrue(facts.hasUsesSdk)
    }

    @Test
    fun targetSdkIsOneWhenUsesSdkAbsent() {
        val apk = signedApk(File(tmp.root, "c.apk"), listOf("AndroidManifest.xml" to manifestBytes()))
        val facts = MemberInspector().inspect(apk)
        assertEquals(1, facts.targetSdk)
        assertNull(facts.minSdk)
        assertFalse(facts.hasUsesSdk)
    }

    @Test
    fun emptyUsesSdkElementStillMarksPresence() {
        val apk = signedApk(
            File(tmp.root, "d.apk"),
            listOf("AndroidManifest.xml" to manifestBytes(usesSdk = true)),
        )
        val facts = MemberInspector().inspect(apk)
        assertTrue(facts.hasUsesSdk)
        assertNull(facts.minSdk)
        assertEquals(1, facts.targetSdk)
    }

    @Test
    fun directorySourceOpensAllApksSortedByName() {
        val dir = tmp.newFolder("installed")
        plainApk(File(dir, "b-config.apk"), manifestBytes(split = "config.arm64_v8a"))
        plainApk(File(dir, "a-base.apk"))
        File(dir, "README.txt").writeText("not an apk")
        val set = ContainerReader().open(ApkSource.DirectorySource(dir), tmp.newFolder(), device)
        assertEquals(ContainerKind.DIRECTORY, set.kind)
        assertEquals(listOf("a-base.apk", "b-config.apk"), set.members.map { it.name })
        assertEquals("config.arm64_v8a", set.facts[1].splitName)
    }

    @Test
    fun installedAppSourceOpensListedFiles() {
        val base = plainApk(File(tmp.root, "inst-base.apk"))
        val config = plainApk(File(tmp.root, "inst-config.apk"), manifestBytes(split = "config.en"))
        val set = ContainerReader().open(
            ApkSource.InstalledAppSource(listOf(base, config), "com.clonetheapp.fixture"),
            tmp.newFolder(),
            device,
        )
        assertEquals(ContainerKind.INSTALLED_APP, set.kind)
        assertEquals(listOf(base, config), set.members)
        assertEquals("config.en", set.facts[1].splitName)
    }

    @Test
    fun installedSourceMissingFileIsUnreadable() {
        val base = plainApk(File(tmp.root, "ok.apk"))
        val gone = File(tmp.root, "gone.apk")
        expectClone(ErrorCode.INPUT_UNREADABLE, "gone.apk") {
            ContainerReader().open(
                ApkSource.InstalledAppSource(listOf(base, gone), "com.clonetheapp.fixture"),
                tmp.newFolder(),
                device,
            )
        }
    }
}
