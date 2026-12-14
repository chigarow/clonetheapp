package com.clonetheapp.adapters

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class ReinstallExtractorTest {

    @get:Rule
    val temp = TemporaryFolder()

    @Test
    fun `extracts apk members in zip order skipping non-apk entries`() {
        val baseBytes = byteArrayOf(1, 2, 3, 4)
        val splitBytes = byteArrayOf(5, 6, 7, 8, 9)
        val metaBytes = """{"name":"x"}""".toByteArray()
        val artifact = File(temp.root, "clone.apks")
        ZipOutputStream(artifact.outputStream()).use { zip ->
            zip.putNextEntry(ZipEntry("base.apk"))
            zip.write(baseBytes)
            zip.closeEntry()
            zip.putNextEntry(ZipEntry("splits/config.en.apk"))
            zip.write(splitBytes)
            zip.closeEntry()
            zip.putNextEntry(ZipEntry("meta.json"))
            zip.write(metaBytes)
            zip.closeEntry()
        }
        val workDir = File(temp.root, "work")

        val members = ReinstallExtractor.members(artifact, workDir)

        assertEquals(2, members?.size)
        assertTrue(members!![0].name.startsWith("000-"))
        assertTrue(members[0].name.endsWith("base.apk"))
        assertTrue(members[1].name.startsWith("001-"))
        assertTrue(members[1].name.endsWith("config.en.apk"))
        assertArrayEquals(baseBytes, members[0].readBytes())
        assertArrayEquals(splitBytes, members[1].readBytes())
    }

    @Test
    fun `returns null for corrupt non-zip bytes`() {
        val artifact = File(temp.root, "bad.apks")
        artifact.writeBytes(byteArrayOf(0x50, 0x4b, 0x03, 0x04, 0x1, 0x2))
        val workDir = File(temp.root, "work")

        assertNull(ReinstallExtractor.members(artifact, workDir))
    }

    @Test
    fun `returns null for nonexistent path`() {
        val artifact = File(temp.root, "missing.apks")
        val workDir = File(temp.root, "work")

        assertNull(ReinstallExtractor.members(artifact, workDir))
    }
}
