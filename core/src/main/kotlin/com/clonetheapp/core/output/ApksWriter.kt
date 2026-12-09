package com.clonetheapp.core.output

import com.clonetheapp.core.error.CloneException
import com.clonetheapp.core.error.ErrorCode.DUPLICATE_ARCHIVE_ENTRY
import com.clonetheapp.core.error.ErrorCode.EXPORT_ZIP32_LIMIT_EXCEEDED
import com.clonetheapp.core.error.ErrorCode.INPUT_UNREADABLE
import com.clonetheapp.core.error.ErrorCode.INSUFFICIENT_STORAGE
import com.clonetheapp.core.error.ErrorCode.OUTPUT_WRITE_FAILED
import com.clonetheapp.core.error.ErrorCode.UNSAFE_ARCHIVE_PATH
import com.clonetheapp.core.zip.RebuildLimits
import com.clonetheapp.core.zip.StreamLimiter
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.io.InputStream
import java.nio.file.AccessDeniedException
import java.nio.file.FileSystemException
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.util.Locale
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** Flat single-set export of already signed members. Never signs or rebuilds its inputs. */
class ApksWriter(
    private val limits: RebuildLimits = RebuildLimits(),
    private val maxOutputOffset: Long = com.clonetheapp.core.zip.ZIP32_OUTPUT_CEILING,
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
        val target = out.absoluteFile.path
        val temporary = try {
            Files.createTempFile(out.absoluteFile.parentFile.toPath(), ".apks-", ".tmp")
        } catch (e: IOException) {
            throw outputFailure(e, target)
        }
        try {
            val limiter = StreamLimiter(limits)
            val copyLimiter = StreamLimiter(limits)
            ZipOutputStream(Files.newOutputStream(temporary).buffered()).use { zip ->
                for (member in members) {
                    limiter.beginEntry(member.name)
                    val crc = CRC32()
                    val size = pump(member.name, open(member)) { buffer, count ->
                        limiter.onBytes(count, member.name)
                        crc.update(buffer, 0, count)
                    }
                    limiter.endEntry(size, member.name)
                    zip.putNextEntry(storedEntry(member.name, size, crc.value))
                    copyLimiter.beginEntry(member.name)
                    val copied = pump(member.name, open(member)) { buffer, count ->
                        copyLimiter.onBytes(count, member.name)
                        zip.write(buffer, 0, count)
                    }
                    copyLimiter.endEntry(copied, member.name)
                    zip.closeEntry()
                }
                copyLimiter.beginEntry("clone_meta.json")
                copyLimiter.onBytes(bytes.size, "clone_meta.json")
                copyLimiter.endEntry(bytes.size.toLong(), "clone_meta.json")
                zip.putNextEntry(storedEntry("clone_meta.json", bytes.size.toLong(), CRC32().apply { update(bytes) }.value))
                zip.write(bytes)
                zip.closeEntry()
            }
            guardOutputEnd(Files.size(temporary) - 22, out.name)
            Files.move(temporary, out.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
        } catch (e: CloneException) {
            throw e
        } catch (e: IOException) {
            throw outputFailure(e, target)
        } finally {
            try {
                Files.deleteIfExists(temporary)
            } catch (ignored: IOException) {
                // Best effort: a successful move leaves nothing to delete, and a secondary
                // cleanup failure must not mask the typed primary failure.
            }
        }
    }

    /**
     * Post-write backstop for sizes preflight could not see, unified with the
     * preflight ceiling through the shared ZIP32 margin.
     */
    internal fun guardOutputEnd(end: Long, member: String) {
        if (end >= minOf(maxOutputOffset, com.clonetheapp.core.zip.ZIP32_OUTPUT_CEILING))
            throw CloneException(EXPORT_ZIP32_LIMIT_EXCEEDED, member, "central directory end exceeds output ceiling")
    }

    /**
     * The single translated member-read path shared by both passes. Open and read
     * failures become INPUT_UNREADABLE with the archive member's name, close failures
     * likewise (they belong to the member, never the output); limit errors thrown by
     * [onChunk] and output-side write failures pass through for output classification.
     */
    internal fun pump(name: String, source: InputStream, onChunk: (ByteArray, Int) -> Unit): Long {
        val buffer = ByteArray(64 * 1024)
        var total = 0L
        try {
            while (true) {
                val count = try {
                    source.read(buffer)
                } catch (e: IOException) {
                    throw CloneException(INPUT_UNREADABLE, name, "${e.javaClass.simpleName} reading $name: ${e.message}")
                }
                if (count < 0) break
                onChunk(buffer, count)
                total += count
            }
        } finally {
            try {
                source.close()
            } catch (e: IOException) {
                throw CloneException(INPUT_UNREADABLE, name, "${e.javaClass.simpleName} closing $name: ${e.message}")
            }
        }
        return total
    }

    private fun open(member: ApksMember): InputStream = try {
        member.file.inputStream()
    } catch (e: FileNotFoundException) {
        throw CloneException(INPUT_UNREADABLE, member.name, e.message)
    } catch (e: IOException) {
        throw CloneException(INPUT_UNREADABLE, member.name, "${e.javaClass.simpleName} opening ${member.file.path}: ${e.message}")
    }

    /** ENOSPC/EDQUOT map to INSUFFICIENT_STORAGE; every other output failure is OUTPUT_WRITE_FAILED. */
    internal fun outputFailure(e: IOException, target: String): CloneException =
        if (e is AccessDeniedException || !storageExhausted(e))
            CloneException(OUTPUT_WRITE_FAILED, outName(target), "${e.javaClass.simpleName} writing $target: ${e.message}")
        else
            CloneException(INSUFFICIENT_STORAGE, outName(target), "${e.javaClass.simpleName}: ${e.message}")

    private fun outName(target: String) = File(target).name

    private fun storageExhausted(e: IOException): Boolean {
        // The reason string alone decides: file paths and outer messages may carry
        // "space"/"quota" without any storage problem.
        // ponytail: strerror matching ("No space left on device", "Disk quota exceeded")
        // because java.nio does not expose errno; revisit if a JDK ever surfaces it.
        val reason = (e as? FileSystemException)?.reason?.lowercase(Locale.US) ?: return false
        return "space" in reason || "quota" in reason
    }

    private fun storedEntry(name: String, size: Long, checksum: Long) = ZipEntry(name).apply {
        method = ZipEntry.STORED
        this.size = size
        crc = checksum
        // January 2, 1980 stays inside DOS time range in every time zone (no timestamp extras).
        time = 315619200000L
    }
}
