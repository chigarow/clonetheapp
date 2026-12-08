package com.clonetheapp.core.container

import com.clonetheapp.core.error.ErrorCode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class ApksReaderTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val device = DeviceProfile(listOf("arm64-v8a"), 35, 420)

    private fun open(file: File): ApkSet =
        ContainerReader().open(ApkSource.FileSource(file), tmp.newFolder(), device)

    @Test
    fun flatZipOfApksOpensAsFlatApks() {
        val base = plainApk(File(tmp.root, "f-base.apk"))
        val config = plainApk(File(tmp.root, "f-config.apk"), manifestBytes(split = "config.arm64_v8a"))
        val flat = File(tmp.root, "flat.apks")
        buildZip(
            flat,
            listOf(
                "base.apk" to base.readBytes(),
                "config.arm64_v8a.apk" to config.readBytes(),
            ),
        )
        val set = open(flat)
        assertEquals(ContainerKind.FLAT_APKS, set.kind)
        assertEquals(2, set.members.size)
        assertTrue(set.members.all { it.parentFile.name == "flat" })
        assertEquals(null, set.facts.first { it.fileName == "base.apk" }.splitName)
        assertEquals("config.arm64_v8a", set.facts.first { it.fileName != "base.apk" }.splitName)
    }

    @Test
    fun singleNormalApkZipOpensAsPlainSet() {
        val inner = plainApk(File(tmp.root, "inner-normal.apk"))
        val wrapper = File(tmp.root, "wrapper.zip")
        buildZip(wrapper, listOf("wrapper.apk" to inner.readBytes()))
        val set = open(wrapper)
        assertEquals(ContainerKind.PLAIN_APK, set.kind)
        assertEquals(1, set.members.size)
        assertNotEquals(wrapper, set.members.single())
        assertEquals("com.clonetheapp.fixture", set.facts.single().packageName)
    }

    @Test
    fun zeroMemberZipIsUnknownLayout() {
        val empty = File(tmp.root, "empty.zip")
        buildZip(empty, emptyList())
        expectClone(ErrorCode.UNKNOWN_CONTAINER_LAYOUT) { open(empty) }
    }

    @Test
    fun duplicateEntryNamesAreRejectedBeforeReading() {
        val zip = File(tmp.root, "dup.zip")
        buildZip(
            zip,
            listOf(
                "dup-a.apk" to byteArrayOf(1),
                "dup-b.apk" to byteArrayOf(2),
            ),
        )
        renameArchiveEntry(zip, "dup-b.apk", "dup-a.apk")
        expectClone(ErrorCode.DUPLICATE_ARCHIVE_ENTRY, "dup-a.apk") { open(zip) }
    }

    @Test
    fun singleSplitDeclaredApkZipIsFlatThenMissingBase() {
        val inner = plainApk(File(tmp.root, "probe-split.apk"), manifestBytes(split = "config.en"))
        val wrapper = File(tmp.root, "probe-wrapper.zip")
        buildZip(wrapper, listOf("config.en.apk" to inner.readBytes()))
        // Detection lands on FLAT_APKS (split declared); validation then reports the missing base.
        expectClone(ErrorCode.MISSING_BASE) { open(wrapper) }
    }

    @Test
    fun syntheticTocDrivesBundletoolMemberSelection() {
        val apk = plainApk(File(tmp.root, "bt-base.apk"))
        val toc = syntheticToc(
            listOf(SyntheticVariant(number = 0, sdkMins = listOf(26), paths = listOf("splits/base-master.apk"))),
        )
        val apks = File(tmp.root, "bt.apks")
        buildZip(apks, listOf("toc.pb" to toc, "splits/base-master.apk" to apk.readBytes()))
        val set = open(apks)
        assertEquals(ContainerKind.BUNDLETOOL_APKS, set.kind)
        assertEquals(listOf("base-master.apk"), set.members.map { it.name })
        assertEquals("com.clonetheapp.fixture", set.facts.single().packageName)
    }

    @Test
    fun realBundletoolFixtureOpensWithRecordedPaths() {
        val url = checkNotNull(javaClass.getResource("/bundletool-fixture.apks")) { "fixture missing" }
        val fixture = File(tmp.root, "fixture.apks")
        url.openStream().use { input ->
            fixture.outputStream().use { output -> input.copyTo(output) }
        }
        val set = open(fixture)
        assertEquals(ContainerKind.BUNDLETOOL_APKS, set.kind)
        assertEquals(listOf("base-master_2.apk"), set.members.map { it.name })
        val facts = set.facts.single()
        assertEquals("com.clonetheapp", facts.packageName)
        assertEquals(1L, facts.versionCode)
        assertEquals(26, facts.minSdk)
        assertEquals(36, facts.targetSdk)
        assertTrue(facts.requiredSplitTypes.isEmpty())
    }
}
