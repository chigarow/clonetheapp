package com.clonetheapp.core.container

import com.clonetheapp.core.error.ErrorCode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class ApkmReaderTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val device = DeviceProfile(listOf("arm64-v8a"), 35, 420)

    private fun open(file: File): ApkSet =
        ContainerReader().open(ApkSource.FileSource(file), tmp.newFolder(), device)

    private val info = """
        {"pname":"com.clonetheapp.fixture","versioncode":1,"release_version":"1.0",
         "splitApks":[{"id":"base","file":"base.apk"},{"id":"config.en","file":"split_config.en.apk"}]}
    """.trimIndent()

    @Test
    fun apkmOpensSchemaMembersAsApkmSet() {
        val base = plainApk(File(tmp.root, "in-base.apk"))
        val config = plainApk(File(tmp.root, "in-config.apk"), manifestBytes(split = "config.en"))
        val apkm = File(tmp.root, "app.apkm")
        buildZip(
            apkm,
            listOf(
                "info.json" to info.toByteArray(),
                "base.apk" to base.readBytes(),
                "split_config.en.apk" to config.readBytes(),
            ),
        )
        val set = open(apkm)
        assertEquals(ContainerKind.APKM, set.kind)
        assertEquals(2, set.members.size)
        assertTrue(set.members.all { it.isFile && it.parentFile.name == "apkm" })
        assertEquals("config.en", set.facts.first { it.fileName.startsWith("split_config") }.splitName)
        assertEquals(set.facts[0].signerCertSha256, set.facts[1].signerCertSha256)
    }

    @Test
    fun encryptedApkmEntryIsRejected() {
        val base = plainApk(File(tmp.root, "enc-base.apk"))
        val apkm = File(tmp.root, "enc.apkm")
        buildZip(
            apkm,
            listOf(
                "info.json" to info.toByteArray(),
                "base.apk" to base.readBytes(),
            ),
        )
        flagEncrypted(apkm, "base.apk")
        expectClone(ErrorCode.ENCRYPTED_APKM_UNSUPPORTED, "base.apk") { open(apkm) }
    }

    @Test
    fun encryptedEntryInGenericSetIsRejected() {
        val base = plainApk(File(tmp.root, "g-base.apk"))
        val config = plainApk(File(tmp.root, "g-config.apk"), manifestBytes(split = "config.x"))
        val flat = File(tmp.root, "flat.apks")
        buildZip(
            flat,
            listOf(
                "base.apk" to base.readBytes(),
                "config.x.apk" to config.readBytes(),
            ),
        )
        flagEncrypted(flat, "config.x.apk")
        expectClone(ErrorCode.ENCRYPTED_ARCHIVE_UNSUPPORTED, "config.x.apk") { open(flat) }
    }

    @Test
    fun apkmSchemaMismatchIsUnsupportedContainer() {
        val base = plainApk(File(tmp.root, "solo.apk"))
        val bad = File(tmp.root, "bad.apkm")
        buildZip(
            bad,
            listOf(
                "info.json" to """{"note":"no splitApks here"}""".toByteArray(),
                "base.apk" to base.readBytes(),
            ),
        )
        expectClone(ErrorCode.UNSUPPORTED_CONTAINER_SCHEMA, "info.json") { open(bad) }
    }
}
