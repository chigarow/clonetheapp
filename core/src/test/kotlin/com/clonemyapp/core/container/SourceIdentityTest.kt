package com.clonemyapp.core.container

import com.clonemyapp.core.error.ErrorCode
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * Council B1 (task 14): a SAF pick's identity comes from the MANIFEST package,
 * never from the picked file name (the name is only the label fallback). The
 * miner must be typed fail-closed: no manifest -> INPUT_UNREADABLE, no filename
 * fallback.
 */
class SourceIdentityTest {
    @get:Rule val temp = TemporaryFolder()

    private fun zip(name: String, entries: List<Pair<String, ByteArray>>): File =
        File(temp.root, name).also { buildZip(it, entries) }

    @Test
    fun `container file named unlike the manifest yields the manifest package`() {
        val inner = zip("gen-base.apk", listOf("AndroidManifest.xml" to manifestBytes(packageName = "com.real.pkg")))
        val file = zip("Photos.apks", listOf("base.apk" to inner.readBytes()))
        assertEquals("com.real.pkg", containerManifestPackage(file))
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
        assertEquals("com.real.pkg", containerManifestPackage(file))
    }

    @Test
    fun `nested member without a manifest falls through to the next top-level apk`() {
        val junk = zip("gen-junk.apk", listOf("junk.bin" to ByteArray(8)))
        val inner = zip("gen-base.apk", listOf("AndroidManifest.xml" to manifestBytes(packageName = "com.real.pkg")))
        val file = zip("Photos.apks", listOf("aaa junk.apk" to junk.readBytes(), "base.apk" to inner.readBytes()))
        assertEquals("com.real.pkg", containerManifestPackage(file))
    }

    @Test
    fun `a container without any manifest is a typed unreadable, not a name`() {
        val file = zip("Photos.apks", listOf("junk.bin" to ByteArray(16)))
        expectClone(ErrorCode.INPUT_UNREADABLE, "Photos.apks") { containerManifestPackage(file) }
    }

    @Test
    fun `an unreadable archive is typed, not a name`() {
        val file = File(temp.root, "Photos.apks").apply { writeBytes(byteArrayOf(1, 2, 3, 4)) }
        expectClone(ErrorCode.INPUT_UNREADABLE, "Photos.apks") { containerManifestPackage(file) }
    }
}
