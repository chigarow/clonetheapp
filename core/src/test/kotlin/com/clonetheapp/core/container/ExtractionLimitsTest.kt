package com.clonetheapp.core.container

import com.clonetheapp.core.error.ErrorCode
import com.clonetheapp.core.zip.RebuildLimits
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * Council B2 (task 14): extraction before rebuild is bounded by the same
 * StreamLimiter caps as the rebuild; exceeding is typed ARCHIVE_LIMIT_EXCEEDED
 * without filling the disk.
 */
class ExtractionLimitsTest {
    @get:Rule val temp = TemporaryFolder()
    private val device = DeviceProfile(listOf("arm64-v8a"), 35, 420)

    /** Two top-level apk entries of highly compressible zeros (small on disk, huge inflated). */
    private fun flatZip(name: String, firstBytes: Long, secondBytes: Long): File {
        val file = File(temp.root, name)
        ZipOutputStream(file.outputStream()).use { out ->
            for ((entryName, size) in listOf("base.apk" to firstBytes, "config.en.apk" to secondBytes)) {
                out.putNextEntry(ZipEntry(entryName).apply { method = ZipEntry.DEFLATED })
                val chunk = ByteArray(64 * 1024)
                var written = 0L
                while (written < size) {
                    out.write(chunk, 0, (size - written).coerceAtMost(chunk.size.toLong()).toInt())
                    written += chunk.size
                }
                out.closeEntry()
            }
        }
        return file
    }

    @Test
    fun `oversized entry extraction fails typed without filling the disk`() {
        val zip = flatZip("big.apks", firstBytes = 4L * 1024 * 1024, secondBytes = 0)
        val reader = ContainerReader(limits = RebuildLimits(maxEntryBytes = 1L shl 20))
        expectClone(ErrorCode.ARCHIVE_LIMIT_EXCEEDED) {
            reader.open(ApkSource.FileSource(zip), File(temp.root, "work"), device)
        }
    }

    @Test
    fun `aggregate cap spans multiple extracted entries`() {
        val zip = flatZip("sum.apks", firstBytes = 768 * 1024, secondBytes = 768 * 1024)
        val reader = ContainerReader(
            limits = RebuildLimits(maxEntryBytes = 1L shl 20, maxTotalBytes = 1L shl 20),
        )
        expectClone(ErrorCode.ARCHIVE_LIMIT_EXCEEDED) {
            reader.open(ApkSource.FileSource(zip), File(temp.root, "work"), device)
        }
    }

    @Test
    fun `default caps still pass a normal small set`() {
        val inner = File(temp.root, "gen-base.apk").also {
            buildZip(it, listOf("AndroidManifest.xml" to manifestBytes(split = null)))
        }
        val config = File(temp.root, "gen-config.apk").also {
            buildZip(it, listOf("AndroidManifest.xml" to manifestBytes(split = "config.en")))
        }
        val flat = File(temp.root, "flat.apks").also {
            buildZip(it, listOf("base.apk" to inner.readBytes(), "config.en.apk" to config.readBytes()))
        }
        // The members are unsigned, so inspection fails typed; the point is that
        // extraction itself never trips a limit under the default caps:
        // INVALID_SOURCE_SIGNATURE proves the run got PAST extraction.
        expectClone(ErrorCode.INVALID_SOURCE_SIGNATURE) {
            ContainerReader().open(ApkSource.FileSource(flat), File(temp.root, "work"), device)
        }
    }
}
