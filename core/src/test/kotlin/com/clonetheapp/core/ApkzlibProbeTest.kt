package com.clonetheapp.core

import com.android.tools.build.apkzlib.zip.AlignmentRules
import com.android.tools.build.apkzlib.zip.ZFile
import com.android.tools.build.apkzlib.zip.ZFileOptions
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

internal fun alignedOptions() = ZFileOptions().apply {
    alignmentRule = AlignmentRules.compose(
        AlignmentRules.constantForSuffix(".so", 16384),
        AlignmentRules.constant(4)
    )
}

internal fun fixture(file: File) {
    ZFile(file, alignedOptions()).use { zip ->
        zip.add("AndroidManifest.xml", "original manifest".byteInputStream(), false)
        zip.add("assets/compressed.txt", "compressible payload ".repeat(2000).byteInputStream(), true)
        zip.add("assets/stored.bin", ByteArray(37) { it.toByte() }.inputStream(), false)
        zip.add("lib/arm64-v8a/libprobe.so", ByteArray(21000) { (it % 251).toByte() }.inputStream(), false)
    }
}

class ApkzlibProbeTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun preservesMethodsForcesStoredAlignsAndReplaces() {
        val source = File(temp.root, "source.apk")
        val target = File(temp.root, "target.apk")
        fixture(source)
        // Include a DEFLATED entry that would grow when compressed. add(..., true)
        // permits compression, but does not guarantee preserving DEFLATED.
        val tiny = File(temp.root, "tiny.zip")
        ZipOutputStream(tiny.outputStream()).use { zip ->
            zip.putNextEntry(ZipEntry("assets/tiny-deflated.bin"))
            zip.write(7)
            zip.closeEntry()
        }
        val original = records(source) + records(tiny)
        assertEquals(ZipEntry.DEFLATED, original.single { it.name.endsWith("compressed.txt") }.method)
        // Native ZIP copy controls the method explicitly, without Guava-typed APIs.
        ZipOutputStream(target.outputStream()).use { output ->
            for (file in listOf(source, tiny)) ZipFile(file).use { input ->
                for (entry in input.entries()) {
                    val copy = ZipEntry(entry.name).apply {
                        method = entry.method
                        if (method == ZipEntry.STORED) {
                            size = entry.size
                            crc = entry.crc
                        }
                    }
                    output.putNextEntry(copy)
                    input.getInputStream(entry).use { it.copyTo(output) }
                    output.closeEntry()
                }
            }
        }
        ZFile(target, alignedOptions()).use { output ->
            output.add("forced-stored.txt", "compressible ".repeat(2000).byteInputStream(), false)
            output.get("AndroidManifest.xml")!!.delete()
            output.add("AndroidManifest.xml", "patched manifest".byteInputStream(), false)
            output.realign()
        }
        val copied = records(target)
        for (entry in original) {
            val actual = copied.single { it.name == entry.name }
            assertEquals(entry.method, actual.method)
            if (entry.name != "AndroidManifest.xml") assertEquals(entry.bytes, actual.bytes)
        }
        assertEquals(1, copied.count { it.name == "AndroidManifest.xml" })
        assertEquals("patched manifest".toByteArray().toList(), copied.single { it.name == "AndroidManifest.xml" }.bytes)
        assertEquals(ZipEntry.STORED, copied.single { it.name == "forced-stored.txt" }.method)
        copied.filter { it.method == ZipEntry.STORED }.forEach {
            assertEquals(it.name, 0L, it.offset % if (it.name.endsWith(".so")) 16384 else 4)
        }
        println("APKZLIB offsets: " + copied.map { "${it.name}:${it.method}@${it.offset}" })
    }
}
