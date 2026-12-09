package com.clonetheapp.core.container

import com.clonetheapp.core.error.ErrorCode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class XapkReaderTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val device = DeviceProfile(listOf("arm64-v8a"), 35, 420)

    private fun open(file: File): ApkSet =
        ContainerReader().open(ApkSource.FileSource(file), tmp.newFolder(), device)

    private val schema = """
        {"xapk_version":2,"package_name":"com.clonetheapp.fixture","version_code":1,
         "split_configs":["config.arm64_v8a"],
         "split_apks":[{"id":"base","file":"base.apk"},
                       {"id":"config.arm64_v8a","file":"config.arm64_v8a.apk"}]}
    """.trimIndent()

    private fun buildXapk(extra: List<Pair<String, ByteArray>> = emptyList()): File {
        val base = plainApk(File(tmp.root, "in-base.apk"))
        val config = plainApk(File(tmp.root, "in-config.apk"), manifestBytes(split = "config.arm64_v8a"))
        val xapk = File(tmp.root, "app.xapk")
        buildZip(
            xapk,
            listOf(
                "manifest.json" to schema.toByteArray(),
                "base.apk" to base.readBytes(),
                "config.arm64_v8a.apk" to config.readBytes(),
            ) + extra,
        )
        return xapk
    }

    @Test
    fun xapkOpensSchemaMembersAsXapkSet() {
        val set = open(buildXapk())
        assertEquals(ContainerKind.XAPK, set.kind)
        assertEquals(2, set.members.size)
        assertTrue(set.members.all { it.isFile && it.parentFile.name == "xapk" })
        val baseFacts = set.facts.first { it.splitName == null }
        val splitFacts = set.facts.first { it.splitName == "config.arm64_v8a" }
        assertEquals(baseFacts.packageName, splitFacts.packageName)
        assertEquals(baseFacts.versionCode, splitFacts.versionCode)
        assertEquals(baseFacts.signerCertSha256, splitFacts.signerCertSha256)
    }

    @Test
    fun xapkWithObbPayloadIsRejected() {
        val xapk = buildXapk(
            listOf("Android/obb/com.clonetheapp.fixture/main.obb" to byteArrayOf(1, 2, 3)),
        )
        expectClone(ErrorCode.OBB_UNSUPPORTED, "Android/obb/com.clonetheapp.fixture/main.obb") { open(xapk) }
    }

    @Test
    fun xapkSchemaMismatchIsUnsupportedContainer() {
        val base = plainApk(File(tmp.root, "solo.apk"))
        val bad = File(tmp.root, "bad.xapk")
        buildZip(
            bad,
            listOf(
                "manifest.json" to """{"not":"an xapk"}""".toByteArray(),
                "base.apk" to base.readBytes(),
            ),
        )
        expectClone(ErrorCode.UNSUPPORTED_CONTAINER_SCHEMA, "manifest.json") { open(bad) }
    }

    @Test
    fun xapkMissingListedMemberIsCorruptArchive() {
        val base = plainApk(File(tmp.root, "only-base.apk"))
        val partial = File(tmp.root, "partial.xapk")
        buildZip(
            partial,
            listOf(
                "manifest.json" to schema.toByteArray(),
                "base.apk" to base.readBytes(),
            ),
        )
        expectClone(ErrorCode.CORRUPT_ARCHIVE, "config.arm64_v8a.apk") { open(partial) }
    }
}
