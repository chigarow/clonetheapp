package com.clonemyapp.core.output

import com.clonemyapp.core.error.CloneException
import com.clonemyapp.core.error.ErrorCode.*
import com.clonemyapp.core.zip.RebuildLimits
import com.clonemyapp.core.zip.StreamLimiter
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** Flat single-set export of already signed members. Never signs or rebuilds its inputs. */
class ApksWriter(
    private val limits: RebuildLimits = RebuildLimits(),
    private val maxOutputOffset: Long = com.clonemyapp.core.zip.ZIP32_OUTPUT_CEILING,
) {
    fun write(members: List<ApksMember>, meta: CloneMeta, out: File) {
        val seen = HashSet<String>()
        for (member in members) {
            val expected = member.splitName?.let { "split_$it.apk" } ?: "base.apk"
            if (member.name != expected || member.name.any { it == '/' || it == '\\' || it.code < 32 })
                throw CloneException(UNSAFE_ARCHIVE_PATH, member.name, "expected flat manifest-derived name $expected")
            if (!seen.add(member.name)) throw CloneException(DUPLICATE_ARCHIVE_ENTRY, member.name)
        }
        val bytes = meta.jsonBytes()
        Zip32Budget(maxOutputOffset = maxOutputOffset).check(
            members.map { it.file.length() } + bytes.size.toLong(),
            members.map { it.name } + "clone_meta.json",
        )
        val temporary = Files.createTempFile(out.absoluteFile.parentFile.toPath(), ".apks-", ".tmp")
        try {
            val limiter = StreamLimiter(limits)
            val copyLimiter = StreamLimiter(limits)
            ZipOutputStream(Files.newOutputStream(temporary).buffered()).use { zip ->
                for (member in members) {
                    val crc = CRC32()
                    var size = 0L
                    limiter.beginEntry(member.name)
                    member.file.inputStream().use { input ->
                        val buffer = ByteArray(64 * 1024)
                        while (true) {
                            val count = input.read(buffer)
                            if (count < 0) break
                            limiter.onBytes(count, member.name)
                            crc.update(buffer, 0, count)
                            size += count
                        }
                    }
                    limiter.endEntry(size, member.name)
                    zip.putNextEntry(storedEntry(member.name, size, crc.value))
                    copyLimiter.beginEntry(member.name)
                    member.file.inputStream().use { input ->
                        val buffer = ByteArray(64 * 1024)
                        while (true) {
                            val count = input.read(buffer)
                            if (count < 0) break
                            copyLimiter.onBytes(count, member.name)
                            zip.write(buffer, 0, count)
                        }
                    }
                    copyLimiter.endEntry(size, member.name)
                    zip.closeEntry()
                }
                copyLimiter.beginEntry("clone_meta.json")
                copyLimiter.onBytes(bytes.size, "clone_meta.json")
                copyLimiter.endEntry(bytes.size.toLong(), "clone_meta.json")
                zip.putNextEntry(storedEntry("clone_meta.json", bytes.size.toLong(), CRC32().apply { update(bytes) }.value))
                zip.write(bytes)
                zip.closeEntry()
            }
            // STORED records have no descriptors, comments or extras, so EOCD is exactly 22 bytes.
            if (Files.size(temporary) - 22 >= maxOutputOffset)
                throw CloneException(EXPORT_ZIP32_LIMIT_EXCEEDED, out.name, "central directory end exceeds output ceiling")
            Files.move(temporary, out.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
        } finally {
            Files.deleteIfExists(temporary)
        }
    }

    private fun storedEntry(name: String, size: Long, checksum: Long) = ZipEntry(name).apply {
        method = ZipEntry.STORED
        this.size = size
        crc = checksum
        // January 2, 1980 stays inside DOS time range in every time zone (no timestamp extras).
        time = 315619200000L
    }
}
