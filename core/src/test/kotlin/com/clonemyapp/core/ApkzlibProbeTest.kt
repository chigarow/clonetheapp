package com.clonemyapp.core

import com.android.tools.build.apkzlib.zip.AlignmentRules
import com.android.tools.build.apkzlib.zip.ZFile
import com.android.tools.build.apkzlib.zip.ZFileOptions
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.zip.ZipEntry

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
        val original = records(source)
        assertEquals(ZipEntry.DEFLATED, original.single { it.name.endsWith("compressed.txt") }.method)
        ZFile.openReadOnly(source).use { input ->
            ZFile(target, alignedOptions()).use { output ->
                output.mergeFrom(input) { false }
                output.add("forced-stored.txt", "compressible ".repeat(2000).byteInputStream(), false)
                output.add("AndroidManifest.xml", "patched manifest".byteInputStream(), false)
            }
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
