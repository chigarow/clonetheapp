package com.clonetheapp.core.output

import com.clonetheapp.core.error.CloneException
import com.clonetheapp.core.error.ErrorCode
import org.junit.Assert.*
import org.junit.Assume.assumeFalse
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions
import java.util.zip.ZipEntry
import java.util.zip.ZipFile

class ApksWriterTest {
    @get:Rule val temp = TemporaryFolder()
    private val meta = CloneMeta("com.original", 42, "com.clone", "key-id", 123456789)
    private fun members() = listOf(
        ApksMember(temp.newFile("random-input.bin").apply { writeBytes(byteArrayOf(1, 2, 3)) }, "base.apk", null),
        ApksMember(temp.newFile("other.bin").apply { writeBytes(byteArrayOf(4, 5)) }, "split_config.en.apk", "config.en"),
    )

    @Test fun `flat archive uses supplied names and stored central directory methods without toc`() {
        val out = File(temp.root, "clone.apks")
        ApksWriter().write(members(), meta, out)
        ZipFile(out).use { zip ->
            val entries = zip.entries().toList()
            assertEquals(listOf("base.apk", "split_config.en.apk", "clone_meta.json"), entries.map { it.name })
            assertTrue(entries.all { it.method == ZipEntry.STORED })
            assertNull(zip.getEntry("toc.pb"))
        }
    }

    @Test fun `read only directory never publishes a partial output`() {
        val inputs = members()
        val dir = temp.newFolder("readonly")
        Files.setPosixFilePermissions(dir.toPath(), PosixFilePermissions.fromString("r-xr-xr-x"))
        try {
            assumeFalse("privileged host bypasses permission checks", dir.canWrite())
            val out = File(dir, "clone.apks")
            val failure = assertThrows(CloneException::class.java) { ApksWriter().write(inputs, meta, out) }
            assertEquals(ErrorCode.OUTPUT_WRITE_FAILED, failure.code)
            assertEquals("clone.apks", failure.member)
            assertFalse(out.exists())
            assertTrue(dir.listFiles()!!.isEmpty())
        } finally {
            Files.setPosixFilePermissions(dir.toPath(), PosixFilePermissions.fromString("rwx------"))
        }
    }

    @Test fun `missing member preserves an existing export and cleans temporary files`() {
        val out = temp.newFile("clone.apks").apply { writeText("previous export") }
        val missing = ApksMember(File(temp.root, "missing.apk"), "base.apk", null)
        val failure = assertThrows(CloneException::class.java) { ApksWriter().write(listOf(missing), meta, out) }
        assertEquals(ErrorCode.INPUT_UNREADABLE, failure.code)
        assertEquals("base.apk", failure.member)
        assertEquals("previous export", out.readText())
        assertEquals(listOf("clone.apks"), temp.root.list()!!.toList())
    }

    @Test fun `mid read failures translate to input unreadable with the member name`() {
        val failure = assertThrows(CloneException::class.java) {
            ApksWriter().pump("split_config.en.apk", object : java.io.InputStream() {
                override fun read(): Int = throw java.io.IOException("device failure mid-read")
            }) { _, _ -> }
        }
        assertEquals(ErrorCode.INPUT_UNREADABLE, failure.code)
        assertEquals("split_config.en.apk", failure.member)
    }

    @Test fun `output failures split storage exhaustion from other write errors`() {
        val writer = ApksWriter()
        val enospc = writer.outputFailure(
            java.nio.file.FileSystemException("clone.apks", null, "No space left on device"), "clone.apks")
        assertEquals(ErrorCode.INSUFFICIENT_STORAGE, enospc.code)
        assertEquals("clone.apks", enospc.member)
        val quota = writer.outputFailure(
            java.nio.file.FileSystemException("clone.apks", null, "Disk quota exceeded"), "clone.apks")
        assertEquals(ErrorCode.INSUFFICIENT_STORAGE, quota.code)
        val denied = writer.outputFailure(java.nio.file.AccessDeniedException("clone.apks"), "clone.apks")
        assertEquals(ErrorCode.OUTPUT_WRITE_FAILED, denied.code)
        assertEquals("clone.apks", denied.member)
        val generic = writer.outputFailure(java.io.IOException("disk I/O error"), "clone.apks")
        assertEquals(ErrorCode.OUTPUT_WRITE_FAILED, generic.code)
        assertEquals("clone.apks", generic.member)
    }

    @Test fun `unsafe and non manifest derived member names are rejected`() {
        val file = temp.newFile("input")
        for (name in listOf("../base.apk", "nested/base.apk", "anything.apk", "split_x\\evil.apk")) {
            val failure = assertThrows(CloneException::class.java) {
                ApksWriter().write(listOf(ApksMember(file, name, null)), meta, File(temp.root, "out.apks"))
            }
            assertEquals(ErrorCode.UNSAFE_ARCHIVE_PATH, failure.code)
            assertEquals(name, failure.member)
        }
    }

    @Test fun `stream limits count metadata and failures after member writes leave no partial export`() {
        val inputs = members()
        val out = File(temp.root, "clone.apks")
        val failure = assertThrows(CloneException::class.java) {
            ApksWriter(com.clonetheapp.core.zip.RebuildLimits(maxTotalBytes = 5))
                .write(inputs, meta, out)
        }
        assertEquals(ErrorCode.ARCHIVE_LIMIT_EXCEEDED, failure.code)
        assertEquals("clone_meta.json", failure.member)
        assertFalse(out.exists())
        assertFalse(temp.root.list()!!.any { it.endsWith(".tmp") })
    }

    @Test fun `access denial never classifies as storage exhaustion regardless of path`() {
        val writer = ApksWriter()
        val denied = writer.outputFailure(
            java.nio.file.AccessDeniedException("/tmp/workspace/export.apks", null, null), "export.apks")
        assertEquals(ErrorCode.OUTPUT_WRITE_FAILED, denied.code)
        assertEquals("export.apks", denied.member)
        val reasonDenied = writer.outputFailure(
            java.nio.file.FileSystemException("/tmp/workspace/export.apks", null, "Permission denied"), "export.apks")
        assertEquals(ErrorCode.OUTPUT_WRITE_FAILED, reasonDenied.code)
    }

    @Test fun `close failures keep input unreadable attribution with the member name`() {
        val failure = assertThrows(CloneException::class.java) {
            ApksWriter().pump("base.apk", object : java.io.InputStream() {
                override fun read(): Int = -1
                override fun close() {
                    throw java.io.IOException("close failure")
                }
            }) { _, _ -> }
        }
        assertEquals(ErrorCode.INPUT_UNREADABLE, failure.code)
        assertEquals("base.apk", failure.member)
    }

    @Test fun `metadata parses with all five fields and escaped text`() {
        val metadata = CloneMeta("original\"\\\n", Long.MAX_VALUE, "clone\t\u0000", "key-é-😀", 9876543210)
        val out = File(temp.root, "clone.apks")
        ApksWriter().write(members(), metadata, out)
        ZipFile(out).use { zip ->
            val parsed = com.clonetheapp.core.container.MiniJson.parse(
                zip.getInputStream(zip.getEntry("clone_meta.json")).bufferedReader().use { it.readText() }
            )
            assertEquals(mapOf(
                "originalPackage" to metadata.originalPackage,
                "originalVersionCode" to Long.MAX_VALUE,
                "clonePackage" to metadata.clonePackage,
                "keyId" to metadata.keyId,
                "createdAtEpochMs" to 9876543210L,
            ), parsed)
        }
    }

    @Test fun `signed member sha256 survives export and flat reimport unchanged`() {
        val key = com.clonetheapp.core.keys.MiniCert.generate()
        val signer = com.clonetheapp.core.sign.ApkSignerService()
        val inputs = listOf("base.apk", "split_config.en.apk").mapIndexed { index, name ->
            val unsigned = File(temp.root, "unsigned$index.apk")
            com.clonetheapp.core.zip.buildApk(unsigned, listOf(
                com.clonetheapp.core.zip.deflated("AndroidManifest.xml", "synthetic manifest".toByteArray()),
                com.clonetheapp.core.zip.stored("classes.dex", ByteArray(8192) { (it + index).toByte() }),
            ))
            val signed = File(temp.root, "signed$index.apk")
            signer.sign(unsigned, signed, key, includeV1 = true)
            ApksMember(signed, name, if (index == 0) null else "config.en")
        }
        val out = File(temp.root, "clone.apks")
        ApksWriter().write(inputs, meta, out)
        ZipFile(out).use { zip ->
            val entries = com.clonetheapp.core.container.scanCentralDirectory(out)
            val restored = com.clonetheapp.core.container.ApksReader().flat(
                zip,
                entries.filter { '/' !in it.name && it.name.endsWith(".apk") }.map { it.name },
                temp.newFolder("import"),
            )
            for (member in inputs) {
                val saved = restored.single { it.name == member.name }
                val digest = java.security.MessageDigest.getInstance("SHA-256")
                assertArrayEquals(digest.digest(member.file.readBytes()), digest.digest(saved.readBytes()))
                assertEquals(signer.verify(member.file), signer.verify(saved))
            }
        }
    }

    @Test fun `writer guards actual central directory end at injected ceiling`() {
        val inputs = members()
        val probe = File(temp.root, "probe.apks")
        ApksWriter().write(inputs, meta, probe)
        val end = probe.length() - 22
        val accepted = File(temp.root, "accepted.apks")
        ApksWriter(maxOutputOffset = end + 1).write(inputs, meta, accepted)
        assertTrue(accepted.exists())
        val rejected = File(temp.root, "rejected.apks")
        val failure = assertThrows(CloneException::class.java) {
            ApksWriter(maxOutputOffset = end).write(inputs, meta, rejected)
        }
        assertEquals(ErrorCode.EXPORT_ZIP32_LIMIT_EXCEEDED, failure.code)
        assertNull("preflight rejection", failure.member)
        val underestimated = inputs.map { member ->
            member.copy(file = object : File(member.file.path) {
                override fun length(): Long = 0
            })
        }
        val actualFailure = assertThrows(CloneException::class.java) {
            ApksWriter(maxOutputOffset = end).write(underestimated, meta, rejected)
        }
        assertEquals(ErrorCode.EXPORT_ZIP32_LIMIT_EXCEEDED, actualFailure.code)
        assertEquals(rejected.name, actualFailure.member)
        ApksWriter(maxOutputOffset = end + 1).write(underestimated, meta, accepted)
        assertEquals(end, accepted.length() - 22)
        assertFalse(rejected.exists())
        assertFalse(temp.root.list()!!.any { it.endsWith(".tmp") })
    }

    @Test fun `post write guard never relaxes shared ceiling`() {
        val ceiling = com.clonetheapp.core.zip.ZIP32_OUTPUT_CEILING
        val writer = ApksWriter(maxOutputOffset = Long.MAX_VALUE)
        writer.guardOutputEnd(ceiling - 1, "clone.apks")
        val failure = assertThrows(CloneException::class.java) {
            writer.guardOutputEnd(ceiling, "clone.apks")
        }
        assertEquals(ErrorCode.EXPORT_ZIP32_LIMIT_EXCEEDED, failure.code)
        assertEquals("clone.apks", failure.member)
    }

    @Test fun `duplicate member names are rejected without output`() {
        val input = members().first()
        val out = File(temp.root, "out.apks")
        val failure = assertThrows(CloneException::class.java) { ApksWriter().write(listOf(input, input), meta, out) }
        assertEquals(ErrorCode.DUPLICATE_ARCHIVE_ENTRY, failure.code)
        assertEquals("base.apk", failure.member)
        assertFalse(out.exists())
    }
}
