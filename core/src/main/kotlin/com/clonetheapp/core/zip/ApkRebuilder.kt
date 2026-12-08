package com.clonetheapp.core.zip

import com.android.tools.build.apkzlib.zip.AlignmentRules
import com.android.tools.build.apkzlib.zip.ZFile
import com.android.tools.build.apkzlib.zip.ZFileOptions
import com.clonetheapp.core.error.CloneException
import com.clonetheapp.core.error.ErrorCode.ARCHIVE_LIMIT_EXCEEDED
import com.clonetheapp.core.error.ErrorCode.CORRUPT_ARCHIVE
import com.clonetheapp.core.error.ErrorCode.DUPLICATE_ARCHIVE_ENTRY
import com.clonetheapp.core.error.ErrorCode.INPUT_UNREADABLE
import com.clonetheapp.core.error.ErrorCode.UNSAFE_ARCHIVE_PATH
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileNotFoundException
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.io.RandomAccessFile
import java.util.Locale
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

/** ZIP32 limit with a 64 KiB margin kept free for headers, filenames and alignment padding. */
const val ZIP32_OUTPUT_CEILING: Long = 0xFFFFFFFFL - 0x10000L

private const val ARSC_ENTRY = "resources.arsc"
private const val MANIFEST_ENTRY = "AndroidManifest.xml"
private const val DATA_DESCRIPTOR_FLAG = 0x0008
private val SIGNATURE_EXTENSIONS = listOf(".SF", ".RSA", ".DSA", ".EC")

/**
 * Writes an unsigned rebuilt APK: compression methods preserved through a Guava-free
 * native copy; resources.arsc forced STORED; STORED entries realigned to 4 bytes and
 * native libraries to 16384 through apkzlib; optional replacement manifest; v1 signature
 * files and v2/v3 signing blocks absent from output; [RebuildLimits] enforced on bytes
 * actually streamed; final output kept under the ZIP32 ceiling. Output is always ZIP32.
 */
open class ApkRebuilder(
    private val limits: RebuildLimits = RebuildLimits(),
    private val maxOutputOffset: Long = ZIP32_OUTPUT_CEILING,
) {
    open fun rebuild(input: File, output: File, replacementManifest: ByteArray? = null) {
        try {
            copyEntries(input, output)
            replaceManifestAndRealign(output, replacementManifest)
            normalizeLocalHeaders(output)
            guardOutputCeiling(output)
        } catch (e: CloneException) {
            output.delete()
            throw e
        } catch (e: FileNotFoundException) {
            output.delete()
            throw CloneException(INPUT_UNREADABLE, input.name, e.message)
        } catch (e: IOException) {
            output.delete()
            throw CloneException(CORRUPT_ARCHIVE, input.name, "${e.javaClass.simpleName} while rebuilding: ${e.message}")
        }
    }

    private fun copyEntries(input: File, output: File) {
        val limiter = StreamLimiter(limits)
        ZipFile(input).use { zip ->
            val entries = zip.entries().toList()
            for (entry in entries) checkPath(entry.name)
            val seen = HashSet<String>()
            for (entry in entries) if (!seen.add(entry.name))
                throw CloneException(DUPLICATE_ARCHIVE_ENTRY, entry.name)
            ZipOutputStream(BufferedOutputStream(FileOutputStream(output))).use { out ->
                for (entry in entries) {
                    if (isSignatureFile(entry.name)) continue
                    writeEntry(zip, entry, out, limiter)
                }
            }
        }
    }

    private fun writeEntry(zip: ZipFile, entry: ZipEntry, out: ZipOutputStream, limiter: StreamLimiter) {
        val member = entry.name
        limiter.beginEntry(member)
        val stored = entry.method == ZipEntry.STORED || member == ARSC_ENTRY
        val target = ZipEntry(member).apply {
            time = entry.time
            method = if (stored) ZipEntry.STORED else ZipEntry.DEFLATED
        }
        if (stored && entry.method != ZipEntry.STORED) {
            // STORED requires the size and crc up front: buffer once to learn them.
            val bytes = readAll(zip.getInputStream(entry), limiter, member)
            target.size = bytes.size.toLong()
            target.crc = CRC32().apply { update(bytes) }.value
            out.putNextEntry(target)
            out.write(bytes)
        } else {
            if (stored) {
                target.size = entry.size
                target.crc = entry.crc
            }
            out.putNextEntry(target)
            pump(zip.getInputStream(entry), out, limiter, member)
        }
        out.closeEntry()
        limiter.endEntry(entry.compressedSize, member)
    }

    private fun pump(source: InputStream, sink: OutputStream, limiter: StreamLimiter, member: String) {
        val chunk = ByteArray(64 * 1024)
        source.use { input ->
            while (true) {
                val read = input.read(chunk)
                if (read < 0) return
                limiter.onBytes(read, member)
                sink.write(chunk, 0, read)
            }
        }
    }

    private fun readAll(source: InputStream, limiter: StreamLimiter, member: String): ByteArray {
        val buffer = ByteArrayOutputStream()
        pump(source, buffer, limiter, member)
        return buffer.toByteArray()
    }

    private fun checkPath(name: String) {
        // A backslash is a path separator in the writer's danger model, and drive or
        // UNC prefixes are absolute elsewhere even when this host is POSIX.
        val normalized = name.replace('\\', '/')
        val driveLetter = normalized.length >= 2 && normalized[0].isLetter() && normalized[1] == ':'
        if (normalized.startsWith('/') || driveLetter || normalized.split('/').any { it == ".." })
            throw CloneException(UNSAFE_ARCHIVE_PATH, name, "entry path escapes the archive root")
    }

    private fun isSignatureFile(name: String): Boolean {
        if (!name.startsWith("META-INF/")) return false
        val leaf = name.substring("META-INF/".length)
        if (leaf.contains('/')) return false
        val upper = leaf.uppercase(Locale.US)
        return upper == "MANIFEST.MF" || SIGNATURE_EXTENSIONS.any(upper::endsWith)
    }

    private fun replaceManifestAndRealign(output: File, replacementManifest: ByteArray?) {
        ZFile(output, ZFileOptions().apply {
            alignmentRule = AlignmentRules.compose(
                AlignmentRules.constantForSuffix(".so", 16384),
                AlignmentRules.constant(4),
            )
        }).use { zip ->
            if (replacementManifest != null) {
                zip.get(MANIFEST_ENTRY)?.delete()
                zip.add(MANIFEST_ENTRY, replacementManifest.inputStream(), false)
            }
            zip.realign()
        }
    }

    private fun guardOutputCeiling(output: File) {
        val end = endOfCentralDirectory(output)
        if (end >= maxOutputOffset)
            throw CloneException(ARCHIVE_LIMIT_EXCEEDED, output.name,
                "rebuilt archive ends at offset $end, over the $maxOutputOffset output ceiling")
    }

    private fun endOfCentralDirectory(file: File): Long =
        RandomAccessFile(file, "r").use { endOfCentralDirectory(it) }

    private fun endOfCentralDirectory(input: RandomAccessFile): Long {
        var position = input.length() - 22
        val floor = maxOf(0L, input.length() - 22 - 0xFFFF)
        while (position >= floor) {
            input.seek(position)
            if (readLeInt(input) == 0x06054b50L) return position
            position--
        }
        throw CloneException(CORRUPT_ARCHIVE, "output", "no end of central directory in rebuilt output")
    }

    /**
     * The JDK writer flags DEFLATED entries as data-descriptor records with zeroed local
     * sizes, while apkzlib's rewritten central directory drops that flag; apksig and the
     * platform reject the mismatch. Copy each central record's flags, CRC and sizes into
     * its local header so both views agree without descriptors.
     */
    private fun normalizeLocalHeaders(file: File) {
        RandomAccessFile(file, "rw").use { input ->
            val eocd = endOfCentralDirectory(input)
            input.seek(eocd + 10)
            val count = readLeShort(input)
            input.seek(eocd + 16)
            var central = readLeInt(input)
            repeat(count) {
                input.seek(central + 8)
                val flags = readLeShort(input)
                input.seek(central + 16)
                val crc = readLeInt(input)
                val compressedSize = readLeInt(input)
                val uncompressedSize = readLeInt(input)
                input.seek(central + 28)
                val nameLength = readLeShort(input)
                val extraLength = readLeShort(input)
                val commentLength = readLeShort(input)
                input.seek(central + 42)
                val local = readLeInt(input)
                central += 46 + nameLength + extraLength + commentLength
                input.seek(local + 6)
                val localFlags = readLeShort(input)
                input.seek(local + 6)
                writeLeShort(input, localFlags and DATA_DESCRIPTOR_FLAG.inv())
                input.seek(local + 14)
                writeLeInt(input, crc)
                writeLeInt(input, compressedSize)
                writeLeInt(input, uncompressedSize)
            }
        }
    }

    private fun readLeShort(input: RandomAccessFile): Int {
        var value = 0
        for (shift in 0 until 16 step 8) value = value or (input.readUnsignedByte() shl shift)
        return value
    }

    private fun writeLeShort(input: RandomAccessFile, value: Int) {
        for (shift in 0 until 16 step 8) input.write((value ushr shift) and 0xFF)
    }

    private fun writeLeInt(input: RandomAccessFile, value: Long) {
        for (shift in 0 until 32 step 8) input.write(((value ushr shift) and 0xFFL).toInt())
    }

    private fun readLeInt(input: RandomAccessFile): Long {
        var value = 0L
        for (shift in 0 until 32 step 8) value = value or (input.readUnsignedByte().toLong() shl shift)
        return value
    }
}
