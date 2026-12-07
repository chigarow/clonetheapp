package com.clonemyapp.core.container

import com.clonemyapp.core.axml.AxmlDocument
import com.clonemyapp.core.error.CloneException
import com.clonemyapp.core.error.ErrorCode
import com.clonemyapp.core.zip.RebuildLimits
import com.clonemyapp.core.zip.StreamLimiter
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.util.zip.ZipFile

/** One central-directory record: the name plus the flags readers care about. */
internal data class CdEntry(val name: String, val encrypted: Boolean)

/**
 * Structural central-directory scan run BEFORE java.util.zip sees the file:
 * truncated/garbage archives are typed CORRUPT_ARCHIVE, unsafe paths and
 * duplicate names are rejected with the offending entry as member.
 */
internal fun scanCentralDirectory(file: File): List<CdEntry> =
    RandomAccessFile(file, "r").use { raf ->
        val len = raf.length()
        fun u16(at: Long): Int {
            raf.seek(at)
            return raf.readUnsignedByte() or (raf.readUnsignedByte() shl 8)
        }
        fun u32(at: Long): Long {
            raf.seek(at)
            var v = 0L
            repeat(4) { v = v or (raf.readUnsignedByte().toLong() shl (8 * it)) }
            return v
        }
        fun corrupt(detail: String): Nothing =
            throw CloneException(ErrorCode.CORRUPT_ARCHIVE, detail = detail)

        if (len < 22) corrupt("archive smaller than an end-of-central-directory record")
        // EOCD must sit exactly at the end (signature + declared comment length).
        var eocd = -1L
        var i = len - 22
        val stop = maxOf(0L, len - 65557L)
        while (i >= stop) {
            if (u32(i) == 0x06054b50L && i + 22 + u16(i + 20) == len) {
                eocd = i
                break
            }
            i--
        }
        if (eocd < 0) corrupt("end of central directory not found")
        val count = u16(eocd + 10)
        val cdSize = u32(eocd + 12)
        val cdOffset = u32(eocd + 16)
        // ponytail: zip64 inputs are rejected here (typed); upgrade = parse the zip64 EOCD.
        if (count == 0xFFFF || cdSize == 0xFFFFFFFFL || cdOffset == 0xFFFFFFFFL) {
            corrupt("zip64 archives are unsupported")
        }
        if (cdOffset + cdSize > eocd) corrupt("central directory exceeds end record")
        val seen = HashSet<String>()
        val entries = ArrayList<CdEntry>(count)
        var at = cdOffset
        repeat(count) {
            if (u32(at) != 0x02014b50L) corrupt("central record signature missing at $at")
            val flags = u16(at + 8)
            val nameLen = u16(at + 28)
            val extraLen = u16(at + 30)
            val commentLen = u16(at + 32)
            if (at + 46L + nameLen + extraLen + commentLen > cdOffset + cdSize) {
                corrupt("central record exceeds directory")
            }
            raf.seek(at + 46)
            val nameBytes = ByteArray(nameLen)
            raf.readFully(nameBytes)
            val name = String(nameBytes, Charsets.UTF_8)
            if (unsafeArchivePath(name)) throw CloneException(ErrorCode.UNSAFE_ARCHIVE_PATH, member = name)
            if (!seen.add(name)) throw CloneException(ErrorCode.DUPLICATE_ARCHIVE_ENTRY, member = name)
            entries.add(CdEntry(name, flags and 1 != 0))
            at += 46L + nameLen + extraLen + commentLen
        }
        entries
    }

/** Absolute paths, drive letters, backslash separators and `..` segments never extract. */
internal fun unsafeArchivePath(name: String): Boolean {
    if (name.isEmpty() || name.startsWith("/") || name.startsWith("\\")) return true
    if (name.contains('\\')) return true
    if (name.length >= 2 && name[1] == ':') return true
    return name.split('/').any { it == ".." }
}

/** Schema files and toc.pb are small; reads are capped so hostile sizes stay typed. */
internal const val SCHEMA_LIMIT = 8 * 1024 * 1024
internal const val TOC_LIMIT = 32 * 1024 * 1024

/** Reads one schema entry fully into memory under [limit]; missing entries are corrupt. */
internal fun readEntry(
    zip: ZipFile,
    name: String,
    limit: Int = SCHEMA_LIMIT,
    code: ErrorCode = ErrorCode.UNSUPPORTED_CONTAINER_SCHEMA,
): ByteArray {
    val entry = zip.getEntry(name)
        ?: throw CloneException(ErrorCode.CORRUPT_ARCHIVE, member = name, detail = "entry missing")
    return zip.getInputStream(entry).use { readBounded(it, limit, name, code) }
}

/** Extracts one listed member under workDir, re-checking the path before touching disk. */
internal fun extractEntry(zip: ZipFile, name: String, dest: File, limiter: StreamLimiter): File {
    if (unsafeArchivePath(name)) throw CloneException(ErrorCode.UNSAFE_ARCHIVE_PATH, member = name)
    val entry = zip.getEntry(name)
        ?: throw CloneException(ErrorCode.CORRUPT_ARCHIVE, member = name, detail = "listed member missing")
    dest.parentFile?.mkdirs()
    limiter.beginEntry(name)
    zip.getInputStream(entry).use { input ->
        dest.outputStream().use { output ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                limiter.onBytes(count, name)
                output.write(buffer, 0, count)
            }
        }
    }
    // Council B2: the expansion ratio caps zip bombs at extraction, not just rebuild.
    limiter.endEntry(entry.compressedSize, name)
    return dest
}

class ContainerReader(
    private val inspector: MemberInspector = MemberInspector(),
    private val limits: RebuildLimits = RebuildLimits(),
) {
    fun open(source: ApkSource, workDir: File, device: DeviceProfile): ApkSet = try {
        when (source) {
            is ApkSource.FileSource -> openFile(source.file, workDir, device)
            is ApkSource.DirectorySource -> openDirectory(source.dir, workDir, device)
            is ApkSource.InstalledAppSource -> openInstalled(source, workDir, device)
        }
    } catch (e: CloneException) {
        throw e
    } catch (e: Exception) {
        throw CloneException(ErrorCode.CORRUPT_ARCHIVE, detail = "unreadable container: ${e.message}")
    }

    private fun openFile(file: File, workDir: File, device: DeviceProfile): ApkSet {
        if (!file.isFile) {
            throw CloneException(ErrorCode.INPUT_UNREADABLE, member = file.name, detail = "not a readable file")
        }
        val entries = scanCentralDirectory(file)
        // Encrypted members are rejected before java.util.zip ever opens the archive;
        // only the APKM format has its own typed refusal.
        val flagged = entries.firstOrNull { it.encrypted }
        if (flagged != null) {
            if (entries.any { it.name == "info.json" }) {
                throw CloneException(ErrorCode.ENCRYPTED_APKM_UNSUPPORTED, member = flagged.name)
            }
            throw CloneException(ErrorCode.ENCRYPTED_ARCHIVE_UNSUPPORTED, member = flagged.name)
        }
        // toc.pb (bundletool) is decisive and comes first: its variant selection needs the device.
        if (entries.any { it.name == "toc.pb" }) {
            val members = ZipFile(file).use { zip -> ApksReader(limits).bundletool(zip, workDir, device) }
            return assemble(members, ContainerKind.BUNDLETOOL_APKS, device)
        }
        // Sentinel names are matched before the root-manifest fallback.
        if (entries.any { it.name == "info.json" }) {
            val members = ZipFile(file).use { zip -> ApkmReader(limits).members(zip, entries, workDir) }
            return assemble(members, ContainerKind.APKM, device)
        }
        if (entries.any { it.name == "manifest.json" }) {
            val members = ZipFile(file).use { zip -> XapkReader(limits).members(zip, entries, workDir) }
            return assemble(members, ContainerKind.XAPK, device)
        }
        val topApks = entries.filter { '/' !in it.name && it.name.endsWith(".apk") }
        val hasRootManifest = entries.any { it.name == "AndroidManifest.xml" }
        return when {
            // Pinned precedence: two or more top-level apks is a flat set even when a
            // root manifest is also present.
            topApks.size >= 2 -> assemble(extractFlat(file, topApks, workDir), ContainerKind.FLAT_APKS, device)
            hasRootManifest -> {
                val facts = PlainApkReader(inspector).read(file)
                SetValidator.validate(listOf(facts), device)
                ApkSet(listOf(file), listOf(facts), ContainerKind.PLAIN_APK)
            }
            topApks.size == 1 -> {
                val kind = probeSingleApk(file, topApks[0].name)
                assemble(extractFlat(file, topApks, workDir), kind, device)
            }
            else -> throw CloneException(ErrorCode.UNKNOWN_CONTAINER_LAYOUT, detail = "no AndroidManifest.xml or known sentinel")
        }
    }

    private fun openDirectory(dir: File, workDir: File, device: DeviceProfile): ApkSet {
        if (!dir.isDirectory) {
            throw CloneException(ErrorCode.INPUT_UNREADABLE, member = dir.name, detail = "not a directory")
        }
        val apks = (dir.listFiles { f -> f.isFile && f.name.endsWith(".apk") } ?: emptyArray())
            .sortedBy { it.name }
        return assemble(apks, ContainerKind.DIRECTORY, device)
    }

    private fun openInstalled(source: ApkSource.InstalledAppSource, workDir: File, device: DeviceProfile): ApkSet {
        val missing = source.files.firstOrNull { !it.isFile }
        if (missing != null) {
            throw CloneException(ErrorCode.INPUT_UNREADABLE, member = missing.name, detail = "member file missing")
        }
        return assemble(source.files, ContainerKind.INSTALLED_APP, device)
    }

    private fun extractFlat(file: File, topApks: List<CdEntry>, workDir: File): List<File> =
        ZipFile(file).use { zip -> ApksReader(limits).flat(zip, topApks, workDir) }

    /**
     * One top-level apk with no root manifest: a wrapper zip around a single apk.
     * The inner manifest decides the kind - a declared split means flat layout,
     * a plain base means the wrapper itself was the apk's container.
     */
    private fun probeSingleApk(file: File, name: String): ContainerKind = try {
        ZipFile(file).use { zip ->
            val entry = zip.getEntry(name)
                ?: throw CloneException(ErrorCode.CORRUPT_ARCHIVE, member = name, detail = "entry missing")
            zip.getInputStream(entry).use { outer ->
                java.util.zip.ZipInputStream(outer).use { inner ->
                    var current = inner.nextEntry
                    while (current != null) {
                        if (current.name == "AndroidManifest.xml") {
                            val doc = AxmlDocument.parse(readBounded(inner, MANIFEST_LIMIT, name))
                            return if (splitDeclared(doc)) ContainerKind.FLAT_APKS else ContainerKind.PLAIN_APK
                        }
                        current = inner.nextEntry
                    }
                    throw CloneException(ErrorCode.INVALID_APK, member = name, detail = "no AndroidManifest.xml")
                }
            }
        }
    } catch (e: CloneException) {
        throw if (e.member == null) CloneException(e.code, name, e.detail) else e
    } catch (e: IOException) {
        throw CloneException(ErrorCode.INVALID_APK, member = name, detail = e.message)
    }

    private fun splitDeclared(doc: AxmlDocument): Boolean {
        val pool = doc.stringPool
        val root = doc.elements.firstOrNull { pool[it.name] == "manifest" } ?: return false
        val attr = root.attributes.firstOrNull { pool[it.name] == "split" || pool[it.name] == "splitName" }
            ?: return false
        val value = when (attr.value.type) {
            3 -> pool[attr.value.data]
            else -> if (attr.rawValue != -1) pool[attr.rawValue] else null
        }
        return !value.isNullOrBlank()
    }

    private fun assemble(members: List<File>, kind: ContainerKind, device: DeviceProfile): ApkSet {
        val facts = members.map { inspector.inspect(it) }
        SetValidator.validate(facts, device)
        return ApkSet(members, facts, kind)
    }
}
