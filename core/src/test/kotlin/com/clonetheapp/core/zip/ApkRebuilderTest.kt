package com.clonetheapp.core.zip

import com.clonetheapp.core.error.CloneException
import com.clonetheapp.core.error.ErrorCode
import com.clonetheapp.core.error.ErrorCode.ARCHIVE_LIMIT_EXCEEDED
import com.clonetheapp.core.error.ErrorCode.DUPLICATE_ARCHIVE_ENTRY
import com.clonetheapp.core.error.ErrorCode.UNSAFE_ARCHIVE_PATH
import com.clonetheapp.core.records
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipFile

class ApkRebuilderTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun `deflated entries stay deflated including incompressible ones`() {
        val input = File(temp.root, "input.apk")
        buildApk(input, listOf(
            deflated("classes.dex", noisy(5000)),
            deflated("assets/tiny.bin", byteArrayOf(7)),
            stored("res/raw/keep.bin", ByteArray(100) { (it % 7).toByte() }),
        ))
        val output = File(temp.root, "output.apk")
        ApkRebuilder().rebuild(input, output)
        val result = records(output).associateBy { it.name }
        assertEquals(ZipEntry.DEFLATED, result.getValue("classes.dex").method)
        assertEquals(noisy(5000).toList(), result.getValue("classes.dex").bytes)
        assertEquals(ZipEntry.DEFLATED, result.getValue("assets/tiny.bin").method)
        assertEquals(byteArrayOf(7).toList(), result.getValue("assets/tiny.bin").bytes)
        assertEquals(ZipEntry.STORED, result.getValue("res/raw/keep.bin").method)
    }

    @Test fun `stored resources arsc stays stored and four aligned`() {
        val input = File(temp.root, "input.apk")
        buildApk(input, listOf(
            stored("a.bin", ByteArray(3)),
            stored("resources.arsc", ByteArray(64) { (it % 13).toByte() }),
        ))
        val output = File(temp.root, "output.apk")
        ApkRebuilder().rebuild(input, output)
        val arsc = records(output).single { it.name == "resources.arsc" }
        assertEquals(ZipEntry.STORED, arsc.method)
        assertEquals(0L, arsc.offset % 4)
        assertEquals(ByteArray(64) { (it % 13).toByte() }.toList(), arsc.bytes)
    }

    @Test fun `deflated resources arsc is converted to stored and four aligned`() {
        val input = File(temp.root, "input.apk")
        buildApk(input, listOf(
            stored("a.bin", ByteArray(3)),
            deflated("resources.arsc", "arsc-bytes".repeat(200).toByteArray()),
        ))
        val output = File(temp.root, "output.apk")
        ApkRebuilder().rebuild(input, output)
        val arsc = records(output).single { it.name == "resources.arsc" }
        assertEquals(ZipEntry.STORED, arsc.method)
        assertEquals(0L, arsc.offset % 4)
        assertEquals("arsc-bytes".repeat(200).toByteArray().toList(), arsc.bytes)
    }

    @Test fun `stored native libraries are 16k aligned and ordinary stored entries 4 aligned`() {
        val input = File(temp.root, "input.apk")
        buildApk(input, listOf(
            stored("a.bin", ByteArray(3)),
            stored("lib/arm64-v8a/libx.so", ByteArray(21000) { (it % 251).toByte() }),
            stored("res/drawable/icon.png", ByteArray(9) { it.toByte() }),
        ))
        val output = File(temp.root, "output.apk")
        ApkRebuilder().rebuild(input, output)
        val result = records(output).associateBy { it.name }
        assertEquals(0L, result.getValue("lib/arm64-v8a/libx.so").offset % 16384)
        assertEquals(0L, result.getValue("res/drawable/icon.png").offset % 4)
        assertEquals(ByteArray(21000) { (it % 251).toByte() }.toList(),
            result.getValue("lib/arm64-v8a/libx.so").bytes)
    }

    @Test fun `deflated native libraries stay deflated`() {
        val input = File(temp.root, "input.apk")
        buildApk(input, listOf(
            deflated("lib/arm64-v8a/libf.so", noisy(4500)),
        ))
        val output = File(temp.root, "output.apk")
        ApkRebuilder().rebuild(input, output)
        val so = records(output).single { it.name == "lib/arm64-v8a/libf.so" }
        assertEquals(ZipEntry.DEFLATED, so.method)
        assertEquals(noisy(4500).toList(), so.bytes)
    }

    @Test fun `replacement manifest is verbatim while other entries stay byte identical`() {
        val input = File(temp.root, "input.apk")
        val dexPayload = noisy(3000)
        val assetPayload = ByteArray(50) { (it * 3).toByte() }
        buildApk(input, listOf(
            deflated("AndroidManifest.xml", "original manifest".toByteArray()),
            deflated("classes.dex", dexPayload),
            stored("assets/data.bin", assetPayload),
        ))
        val replacement = ByteArray(37) { (it * 17 + 5).toByte() }
        val output = File(temp.root, "output.apk")
        ApkRebuilder().rebuild(input, output, replacement)
        val records = records(output)
        assertEquals(1, records.count { it.name == "AndroidManifest.xml" })
        val manifest = records.single { it.name == "AndroidManifest.xml" }
        assertEquals(replacement.toList(), manifest.bytes)
        assertEquals(ZipEntry.STORED, manifest.method)
        assertEquals(dexPayload.toList(), records.single { it.name == "classes.dex" }.bytes)
        assertEquals(assetPayload.toList(), records.single { it.name == "assets/data.bin" }.bytes)
    }

    @Test fun `v1 signature files are stripped while ordinary meta inf content survives`() {
        val input = File(temp.root, "input.apk")
        buildApk(input, listOf(
            deflated("AndroidManifest.xml", "manifest".toByteArray()),
            stored("META-INF/MANIFEST.MF", "mf".toByteArray()),
            stored("META-INF/CLONE.SF", "sf".toByteArray()),
            stored("META-INF/CLONE.RSA", "rsa".toByteArray()),
            stored("META-INF/CLONE.DSA", "dsa".toByteArray()),
            stored("META-INF/CLONE.EC", "ec".toByteArray()),
            stored("META-INF/services/com.clone.Processor", "service".toByteArray()),
            stored("assets/data.bin", ByteArray(20) { it.toByte() }),
        ))
        val output = File(temp.root, "output.apk")
        ApkRebuilder().rebuild(input, output)
        val names = records(output).map { it.name }
        for (stripped in listOf(
            "META-INF/MANIFEST.MF", "META-INF/CLONE.SF", "META-INF/CLONE.RSA",
            "META-INF/CLONE.DSA", "META-INF/CLONE.EC",
        )) assertFalse(names.contains(stripped))
        val service = records(output).single { it.name == "META-INF/services/com.clone.Processor" }
        assertEquals("service".toByteArray().toList(), service.bytes)
        assertTrue(names.contains("assets/data.bin"))
    }

    @Test fun `v2 and v3 signing blocks are absent from the unsigned rebuild`() {
        val unsigned = File(temp.root, "unsigned.apk")
        buildApk(unsigned, listOf(
            deflated("AndroidManifest.xml", "manifest".toByteArray()),
            deflated("classes.dex", noisy(1200)),
            stored("META-INF/services/com.clone.Processor", "service".toByteArray()),
        ))
        val signed = File(temp.root, "signed.apk")
        signApk(unsigned, signed)
        assertTrue("sanity: input must carry a signing block", containsSigningBlock(signed))
        ZipFile(signed).use { zip ->
            assertNotNull("sanity: input must carry v1 files", zip.getEntry("META-INF/MANIFEST.MF"))
            assertNotNull(zip.getEntry("META-INF/REBUILD.SF"))
        }
        val output = File(temp.root, "output.apk")
        ApkRebuilder().rebuild(signed, output)
        assertFalse(containsSigningBlock(output))
        ZipFile(output).use { zip ->
            assertNull(zip.getEntry("META-INF/MANIFEST.MF"))
            assertNull(zip.getEntry("META-INF/REBUILD.SF"))
            assertNull(zip.getEntry("META-INF/REBUILD.RSA"))
            assertNotNull(zip.getEntry("META-INF/services/com.clone.Processor"))
        }
        val service = records(output).single { it.name == "META-INF/services/com.clone.Processor" }
        assertEquals("service".toByteArray().toList(), service.bytes)
    }

    private fun rebuildExpecting(
        code: ErrorCode,
        member: String,
        input: File,
        output: File = File(temp.root, "output.apk"),
        rebuilder: ApkRebuilder = ApkRebuilder(),
        replacementManifest: ByteArray? = null,
    ) {
        try {
            rebuilder.rebuild(input, output, replacementManifest)
            fail("expected CloneException $code")
        } catch (e: CloneException) {
            assertEquals(code, e.code)
            assertEquals(member, e.member)
        }
    }

    @Test fun `paths escaping the archive root are rejected`() {
        val escaping = File(temp.root, "escaping.apk")
        buildApk(escaping, listOf(stored("../evil.txt", "x".toByteArray())))
        rebuildExpecting(UNSAFE_ARCHIVE_PATH, "../evil.txt", escaping, File(temp.root, "out1.apk"))
        val absolute = File(temp.root, "absolute.apk")
        buildApk(absolute, listOf(stored("/abs.txt", "x".toByteArray())))
        rebuildExpecting(UNSAFE_ARCHIVE_PATH, "/abs.txt", absolute, File(temp.root, "out2.apk"))
    }

    @Test fun `windows separators drive letters and unc forms are rejected`() {
        val hostile = listOf("..\\evil", "foo\\..\\evil", "C:\\evil", "\\\\server\\share\\x")
        for ((index, name) in hostile.withIndex()) {
            val input = File(temp.root, "hostile$index.apk")
            buildApk(input, listOf(stored(name, "x".toByteArray())))
            rebuildExpecting(UNSAFE_ARCHIVE_PATH, name, input, File(temp.root, "hostile-out$index.apk"))
        }
    }

    @Test fun `duplicate entries are rejected`() {
        val input = File(temp.root, "dupes.apk")
        duplicateApk(input)
        rebuildExpecting(DUPLICATE_ARCHIVE_ENTRY, "dupe.bin", input)
    }

    @Test fun `entry count limit is enforced`() {
        val input = File(temp.root, "count.apk")
        buildApk(input, listOf(
            stored("one.bin", "1".toByteArray()),
            stored("two.bin", "2".toByteArray()),
            stored("three.bin", "3".toByteArray()),
        ))
        rebuildExpecting(ARCHIVE_LIMIT_EXCEEDED, "three.bin", input,
            rebuilder = ApkRebuilder(RebuildLimits(maxEntries = 2)))
    }

    @Test fun `per entry limit is enforced on actually streamed bytes`() {
        val input = File(temp.root, "big-entry.apk")
        buildApk(input, listOf(
            stored("assets/huge.bin", ByteArray(1000) { it.toByte() }),
        ))
        rebuildExpecting(ARCHIVE_LIMIT_EXCEEDED, "assets/huge.bin", input,
            rebuilder = ApkRebuilder(RebuildLimits(maxEntryBytes = 100)))
    }

    @Test fun `aggregate limit is enforced on actually streamed bytes`() {
        val input = File(temp.root, "aggregate.apk")
        buildApk(input, listOf(
            stored("a.bin", ByteArray(60) { it.toByte() }),
            stored("b.bin", ByteArray(60) { (it + 1).toByte() }),
        ))
        rebuildExpecting(ARCHIVE_LIMIT_EXCEEDED, "b.bin", input,
            rebuilder = ApkRebuilder(RebuildLimits(maxTotalBytes = 100)))
    }

    @Test fun `expansion ratio limit is enforced`() {
        val input = File(temp.root, "bomb.apk")
        buildApk(input, listOf(
            deflated("assets/zeros.bin", ByteArray(1_000_000)),
        ))
        rebuildExpecting(ARCHIVE_LIMIT_EXCEEDED, "assets/zeros.bin", input)
    }

    @Test fun `output over an injected ceiling is rejected and not left behind`() {
        val input = File(temp.root, "input.apk")
        buildApk(input, listOf(
            stored("a.bin", ByteArray(3)),
            stored("lib/arm64-v8a/libx.so", ByteArray(21000) { (it % 251).toByte() }),
        ))
        val output = File(temp.root, "output.apk")
        rebuildExpecting(ARCHIVE_LIMIT_EXCEEDED, "output.apk", input,
            rebuilder = ApkRebuilder(maxOutputOffset = 4096L))
        assertFalse("failed output must be cleaned up", output.exists())
    }

    @Test fun `zip64 input is readable and rebuilds to zip32`() {
        val input = File(temp.root, "zip64.apk")
        zip64Apk(input)
        ZipFile(input).use { zip ->
            assertEquals("sanity: fixture must parse as zip64 with one entry",
                1, zip.entries().toList().size)
        }
        val output = File(temp.root, "output.apk")
        ApkRebuilder().rebuild(input, output)
        val entry = records(output).single { it.name == "a.txt" }
        assertEquals(ZipEntry.STORED, entry.method)
        assertEquals("zip64 rebuild payload".toByteArray().toList(), entry.bytes)
    }

    @Test fun `sampled entries are byte identical verified from local headers`() {
        val input = File(temp.root, "input.apk")
        buildApk(input, buildList {
            add(deflated("AndroidManifest.xml", noisy(800)))
            add(deflated("classes.dex", noisy(4000)))
            add(deflated("assets/tiny.bin", byteArrayOf(9)))
            add(stored("resources.arsc", ByteArray(200) { (it % 13).toByte() }))
            add(stored("lib/arm64-v8a/libx.so", ByteArray(21000) { (it % 251).toByte() }))
            for (i in 1..20) {
                val payload = if (i % 2 == 0) noisy(300 + i * 40)
                else ByteArray(300 + i * 40) { (it + i).toByte() }
                if (i % 2 == 0) add(deflated("assets/item$i.bin", payload))
                else add(stored("res/raw/item$i.bin", payload))
            }
        })
        val output = File(temp.root, "output.apk")
        ApkRebuilder().rebuild(input, output)
        val inputRecords = records(input).associateBy { it.name }
        val outputRecords = records(output).associateBy { it.name }
        assertEquals("no entries added or lost", inputRecords.size, outputRecords.size)
        val sample = inputRecords.keys.toList().shuffled().take(20)
        for (name in sample) {
            val before = inputRecords.getValue(name)
            val after = outputRecords.getValue(name)
            assertEquals("$name payload byte-identical", before.bytes, after.bytes)
            assertEquals("$name compression method preserved", before.method, after.method)
            assertEquals("$name method confirmed in the local header",
                after.method, localHeaderMethod(output, name))
        }
        assertEquals(ZipEntry.STORED, outputRecords.getValue("resources.arsc").method)
        assertEquals(0L, outputRecords.getValue("resources.arsc").offset % 4)
        assertEquals(0L, outputRecords.getValue("lib/arm64-v8a/libx.so").offset % 16384)
    }
}
