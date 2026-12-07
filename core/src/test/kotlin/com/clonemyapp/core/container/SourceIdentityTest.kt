package com.clonemyapp.core.container

import com.clonemyapp.core.error.ErrorCode
import com.clonemyapp.core.zip.RebuildLimits
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * Council B1 (task 14): a SAF pick's identity comes from the MANIFEST package,
 * never from the picked file name (the name is only the label fallback). The
 * miner must be typed fail-closed: no manifest -> INPUT_UNREADABLE, no filename
 * fallback. Fix round 2 (F1/F2): the miner shares the reader's layout dispatch
 * (every accepted layout, root-manifest-vs-flat precedence included), and the
 * nested-member scan is bounded + typed.
 */
class SourceIdentityTest {
    @get:Rule val temp = TemporaryFolder()

    private val device = DeviceProfile(listOf("arm64-v8a"), 35, 420)
    private val limits = RebuildLimits()

    private fun zip(name: String, entries: List<Pair<String, ByteArray>>): File =
        File(temp.root, name).also { buildZip(it, entries) }

    private fun pkg(file: File, limits: RebuildLimits = this.limits): String =
        containerManifestPackage(file, device, limits)

    @Test
    fun `container file named unlike the manifest yields the manifest package`() {
        val inner = zip("gen-base.apk", listOf("AndroidManifest.xml" to manifestBytes(packageName = "com.real.pkg")))
        val file = zip("Photos.apks", listOf("base.apk" to inner.readBytes()))
        assertEquals("com.real.pkg", pkg(file))
    }

    @Test
    fun `plain apk file named unlike the manifest yields the manifest package`() {
        val file = zip(
            "Photos.apk",
            listOf(
                "AndroidManifest.xml" to manifestBytes(packageName = "com.real.pkg"),
                "classes.dex" to byteArrayOf(0x64, 0x65, 0x78),
            ),
        )
        assertEquals("com.real.pkg", pkg(file))
    }

    @Test
    fun `nested member without a manifest falls through to the next top-level apk`() {
        val junk = zip("gen-junk.apk", listOf("junk.bin" to ByteArray(8)))
        val inner = zip("gen-base.apk", listOf("AndroidManifest.xml" to manifestBytes(packageName = "com.real.pkg")))
        val file = zip("Photos.apks", listOf("aaa junk.apk" to junk.readBytes(), "base.apk" to inner.readBytes()))
        assertEquals("com.real.pkg", pkg(file))
    }

    @Test
    fun `a container without any manifest is a typed unreadable, not a name`() {
        val file = zip("Photos.apks", listOf("junk.bin" to ByteArray(16)))
        expectClone(ErrorCode.INPUT_UNREADABLE, "Photos.apks") { pkg(file) }
    }

    @Test
    fun `an unreadable archive is typed, not a name`() {
        val file = File(temp.root, "Photos.apks").apply { writeBytes(byteArrayOf(1, 2, 3, 4)) }
        expectClone(ErrorCode.INPUT_UNREADABLE, "Photos.apks") { pkg(file) }
    }

    // --- Fix round 2, F1: the miner identifies every layout the reader accepts ---

    @Test
    fun `bundletool splits layout is identified`() {
        val file = File(temp.root, "Photos.apks").apply { writeBytes(bundletoolApksBytes(temp.newFolder())) }
        assertEquals("com.clonemyapp.fixture", pkg(file))
    }

    @Test
    fun `xapk members under a directory prefix are identified`() {
        val base = zip("gen-base.apk", listOf("AndroidManifest.xml" to manifestBytes(packageName = "com.real.pkg")))
        val config = zip("gen-config.apk", listOf("AndroidManifest.xml" to manifestBytes(packageName = "com.real.pkg", split = "config.en")))
        val manifest = """
            {"xapk_version":2,"package_name":"com.real.pkg","split_configs":["config.en"],
             "split_apks":[{"id":"base","file":"com.real.pkg/base.apk"},
                           {"id":"config.en","file":"com.real.pkg/config.en.apk"}]}
        """.trimIndent()
        val file = zip(
            "Photos.xapk",
            listOf(
                "manifest.json" to manifest.toByteArray(),
                "com.real.pkg/base.apk" to base.readBytes(),
                "com.real.pkg/config.en.apk" to config.readBytes(),
            ),
        )
        assertEquals("com.real.pkg", pkg(file))
    }

    @Test
    fun `flat set beats a root manifest, mirroring the reader precedence`() {
        val base = zip("gen-base.apk", listOf("AndroidManifest.xml" to manifestBytes(packageName = "com.real.pkg")))
        val config = zip("gen-config.apk", listOf("AndroidManifest.xml" to manifestBytes(packageName = "com.real.pkg", split = "config.en")))
        val file = zip(
            "Photos.apks",
            listOf(
                "AndroidManifest.xml" to manifestBytes(packageName = "com.wrong.root"),
                "base.apk" to base.readBytes(),
                "config.en.apk" to config.readBytes(),
            ),
        )
        assertEquals("com.real.pkg", pkg(file))
    }

    @Test
    fun `apkm info json layout is identified`() {
        val dir = temp.newFolder()
        val file = File(temp.root, "Photos.apkm").apply { writeBytes(apkmBytes(dir)) }
        assertEquals("com.clonemyapp.fixture", pkg(file))
    }

    // --- Fix round 2, F1: encrypted-container refusals propagate typed at pick ---

    @Test
    fun `encrypted archive refusal propagates from the shared dispatch`() {
        val inner = zip("gen-base.apk", listOf("AndroidManifest.xml" to manifestBytes()))
        val file = zip("Photos.apks", listOf("base.apk" to inner.readBytes()))
        flagEncrypted(file, "base.apk")
        expectClone(ErrorCode.ENCRYPTED_ARCHIVE_UNSUPPORTED, "base.apk") { pkg(file) }
    }

    // --- Fix round 2, F2: the nested scan is bounded, not an unbounded drain ---

    @Test
    fun `huge preceding member entry fails typed without draining`() {
        val huge = ByteArray(4 * 1024 * 1024).let { content ->
            zip("gen-base.apk", listOf("assets/junk.bin" to content, "AndroidManifest.xml" to manifestBytes(packageName = "com.real.pkg")))
        }
        val config = zip("gen-config.apk", listOf("AndroidManifest.xml" to manifestBytes(split = "config.en")))
        val file = zip("Photos.apks", listOf("base.apk" to huge.readBytes(), "config.en.apk" to config.readBytes()))
        expectClone(ErrorCode.ARCHIVE_LIMIT_EXCEEDED) {
            pkg(file, RebuildLimits(maxEntryBytes = 1L shl 20))
        }
    }
}
