package com.clonetheapp.core.container

import com.clonetheapp.core.axml.AxmlDocument
import com.clonetheapp.core.error.CloneException
import com.clonetheapp.core.error.ErrorCode
import com.clonetheapp.core.error.ErrorCode.ENCRYPTED_APKM_UNSUPPORTED
import com.clonetheapp.core.error.ErrorCode.ENCRYPTED_ARCHIVE_UNSUPPORTED
import com.clonetheapp.core.error.ErrorCode.INVALID_APK
import com.clonetheapp.core.error.ErrorCode.INVALID_TOC
import com.clonetheapp.core.error.ErrorCode.OBB_UNSUPPORTED
import com.clonetheapp.core.error.ErrorCode.UNSUPPORTED_CONTAINER_SCHEMA
import com.clonetheapp.core.zip.RebuildLimits
import com.clonetheapp.core.zip.StreamLimiter
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipFile

/**
 * Minimal JSON reader for the container schemas (manifest.json, info.json).
 * Hand-written: linear time, depth-capped, so hostile input cannot hang or
 * overflow the stack at the reader boundary.
 */
internal object MiniJson {
    class Malformed(message: String) : Exception(message)

    fun parse(text: String): Any? {
        var pos = 0

        fun ws() {
            while (pos < text.length && text[pos].isWhitespace()) pos++
        }

        fun peek(): Char {
            if (pos >= text.length) throw Malformed("unexpected end of input at $pos")
            return text[pos]
        }

        fun expect(c: Char) {
            if (pos >= text.length || text[pos] != c) throw Malformed("expected '$c' at $pos")
            pos++
        }

        fun parseString(): String {
            expect('"')
            val sb = StringBuilder()
            while (true) {
                if (pos >= text.length) throw Malformed("unterminated string")
                val c = text[pos++]
                when {
                    c == '"' -> return sb.toString()
                    c == '\\' -> {
                        if (pos >= text.length) throw Malformed("truncated escape")
                        when (val e = text[pos++]) {
                            '"', '\\', '/' -> sb.append(e)
                            'b' -> sb.append('\b')
                            'f' -> sb.append(12.toChar())
                            'n' -> sb.append('\n')
                            'r' -> sb.append('\r')
                            't' -> sb.append('\t')
                            'u' -> {
                                if (pos + 4 > text.length) throw Malformed("truncated \\u escape")
                                val hex = text.substring(pos, pos + 4)
                                pos += 4
                                val code = hex.toIntOrNull(16) ?: throw Malformed("bad \\u escape $hex")
                                sb.append(code.toChar())
                            }
                            else -> throw Malformed("bad escape \\$e")
                        }
                    }
                    c.code < 0x20 -> throw Malformed("control character in string")
                    else -> sb.append(c)
                }
            }
        }

        fun parseNumber(): Any {
            val start = pos
            if (pos < text.length && text[pos] == '-') pos++
            var isDouble = false
            while (pos < text.length && (text[pos].isDigit() || text[pos] in ".eE+-")) {
                if (text[pos] in ".eE") isDouble = true
                pos++
            }
            if (pos == start) throw Malformed("unexpected character at $pos")
            val s = text.substring(start, pos)
            if (isDouble) return s.toDoubleOrNull() ?: throw Malformed("bad number $s")
            return s.toLongOrNull() ?: s.toDoubleOrNull() ?: throw Malformed("bad number $s")
        }

        fun literal(word: String, value: Any?): Any? {
            if (!text.startsWith(word, pos)) throw Malformed("bad literal at $pos")
            pos += word.length
            return value
        }

        fun parseValue(depth: Int): Any? {
            if (depth > 64) throw Malformed("nesting deeper than 64 at $pos")
            ws()
            return when (val c = peek()) {
                '{' -> {
                    expect('{')
                    val obj = LinkedHashMap<String, Any?>()
                    ws()
                    if (peek() == '}') {
                        expect('}')
                        obj
                    } else {
                        while (true) {
                            ws()
                            val key = parseString()
                            ws()
                            expect(':')
                            obj[key] = parseValue(depth + 1)
                            ws()
                            when (peek()) {
                                ',' -> expect(',')
                                '}' -> {
                                    expect('}')
                                    return obj
                                }
                                else -> throw Malformed("expected ',' or '}' at $pos")
                            }
                        }
                    }
                }
                '[' -> {
                    expect('[')
                    val arr = ArrayList<Any?>()
                    ws()
                    if (peek() == ']') {
                        expect(']')
                        arr
                    } else {
                        while (true) {
                            arr.add(parseValue(depth + 1))
                            ws()
                            when (peek()) {
                                ',' -> expect(',')
                                ']' -> {
                                    expect(']')
                                    return arr
                                }
                                else -> throw Malformed("expected ',' or '}' at $pos")
                            }
                        }
                    }
                }
                '"' -> parseString()
                't' -> literal("true", true)
                'f' -> literal("false", false)
                'n' -> literal("null", null)
                else -> if (c == '-' || c.isDigit()) parseNumber() else throw Malformed("unexpected '$c' at $pos")
            }
        }

        val result = parseValue(0)
        ws()
        if (pos != text.length) throw Malformed("trailing content at $pos")
        return result
    }
}

/**
 * One resolved container layout: either the file IS the apk (root manifest), or
 * it wraps named members per the pinned dispatch.
 */
internal sealed class LayoutPlan {
    data class Members(val kind: com.clonetheapp.core.container.ContainerKind, val names: List<String>) : LayoutPlan()
    object Plain : LayoutPlan()
}

/**
 * The pinned layout dispatch shared by [ContainerReader] and the pick-time
 * identity miner (council F1, task 14 round 2): ONE rule decides which members
 * make up a container, so the miner identifies exactly the layouts the reader
 * accepts — flat precedence over a root manifest included. Encrypted-container
 * and schema refusals fire here, so both callers get the same typed codes.
 */
internal fun planLayout(file: File, entries: List<CdEntry>, device: DeviceProfile, limits: RebuildLimits): LayoutPlan {
    // Encrypted members are rejected before java.util.zip ever opens the archive;
    // only the APKM format has its own typed refusal.
    val flagged = entries.firstOrNull { it.encrypted }
    if (flagged != null) {
        if (entries.any { it.name == "info.json" }) {
            throw CloneException(ENCRYPTED_APKM_UNSUPPORTED, member = flagged.name)
        }
        throw CloneException(ENCRYPTED_ARCHIVE_UNSUPPORTED, member = flagged.name)
    }
    // toc.pb (bundletool) is decisive and comes first: its variant selection needs the device.
    if (entries.any { it.name == "toc.pb" }) {
        ZipFile(file).use { zip ->
            val names = TocMiner.selectVariant(readEntry(zip, "toc.pb", TOC_LIMIT, INVALID_TOC), device)
            return LayoutPlan.Members(ContainerKind.BUNDLETOOL_APKS, names)
        }
    }
    if (entries.any { it.name == "info.json" }) {
        ZipFile(file).use { zip ->
            return LayoutPlan.Members(ContainerKind.APKM, apkmMemberNames(readEntry(zip, "info.json")))
        }
    }
    if (entries.any { it.name == "manifest.json" }) {
        entries.firstOrNull { it.name.endsWith(".obb") || it.name.startsWith("Android/obb/") }
            ?.let { throw CloneException(OBB_UNSUPPORTED, member = it.name) }
        ZipFile(file).use { zip ->
            return LayoutPlan.Members(ContainerKind.XAPK, xapkMemberNames(readEntry(zip, "manifest.json")))
        }
    }
    val topApks = entries.filter { '/' !in it.name && it.name.endsWith(".apk") }
    val hasRootManifest = entries.any { it.name == "AndroidManifest.xml" }
    return when {
        // Pinned precedence: two or more top-level apks is a flat set even when a
        // root manifest is also present.
        topApks.size >= 2 -> LayoutPlan.Members(ContainerKind.FLAT_APKS, topApks.map { it.name })
        hasRootManifest -> LayoutPlan.Plain
        topApks.size == 1 -> {
            val kind = probeSingleApkKind(file, topApks[0].name, limits)
            LayoutPlan.Members(kind, listOf(topApks[0].name))
        }
        else -> throw CloneException(ErrorCode.UNKNOWN_CONTAINER_LAYOUT, detail = "no AndroidManifest.xml or known sentinel")
    }
}

/** APKM info.json must carry splitApks objects with a file string; those are the members. */
internal fun apkmMemberNames(json: ByteArray): List<String> {
    fun schema(detail: String): Nothing =
        throw CloneException(UNSUPPORTED_CONTAINER_SCHEMA, member = "info.json", detail = detail)
    val root = try {
        MiniJson.parse(String(json, Charsets.UTF_8))
    } catch (e: MiniJson.Malformed) {
        schema(e.message ?: "malformed json")
    }
    val obj = root as? Map<*, *> ?: schema("info.json is not an object")
    val splitApks = obj["splitApks"] as? List<*> ?: schema("splitApks missing")
    if (splitApks.isEmpty()) schema("splitApks empty")
    return splitApks.map { entry ->
        val apk = entry as? Map<*, *> ?: schema("splitApks entries must be objects")
        apk["file"] as? String ?: schema("splitApks entry missing file")
    }
}

/** XAPK manifest.json must carry split_configs (strings) and split_apks objects with a file string. */
internal fun xapkMemberNames(json: ByteArray): List<String> {
    fun schema(detail: String): Nothing =
        throw CloneException(UNSUPPORTED_CONTAINER_SCHEMA, member = "manifest.json", detail = detail)
    val root = try {
        MiniJson.parse(String(json, Charsets.UTF_8))
    } catch (e: MiniJson.Malformed) {
        schema(e.message ?: "malformed json")
    }
    val obj = root as? Map<*, *> ?: schema("manifest.json is not an object")
    val splitConfigs = obj["split_configs"] as? List<*> ?: schema("split_configs missing")
    if (splitConfigs.isEmpty() || splitConfigs.any { it !is String }) schema("split_configs must be strings")
    val splitApks = obj["split_apks"] as? List<*> ?: schema("split_apks missing")
    if (splitApks.isEmpty()) schema("split_apks empty")
    return splitApks.map { entry ->
        val apk = entry as? Map<*, *> ?: schema("split_apks entries must be objects")
        apk["file"] as? String ?: schema("split_apks entry missing file")
    }
}

/**
 * One top-level apk with no root manifest: a wrapper zip around a single apk.
 * The inner manifest decides the kind - a declared split means flat layout,
 * a plain base means the wrapper itself was the apk's container. Skipped inner
 * entries drain through ONE shared limiter with the per-entry, aggregate and
 * expansion-ratio caps enforced (council A2/A1).
 */
internal fun probeSingleApkKind(file: File, name: String, limits: RebuildLimits = RebuildLimits()): ContainerKind = try {
    ZipFile(file).use { zip ->
        val entry = zip.getEntry(name)
            ?: throw CloneException(ErrorCode.CORRUPT_ARCHIVE, member = name, detail = "entry missing")
        zip.getInputStream(entry).use { outer ->
            java.util.zip.ZipInputStream(outer).use { inner ->
                val limiter = StreamLimiter(limits)
                var current = inner.nextEntry
                while (current != null) {
                    if (current.name == "AndroidManifest.xml") {
                        val doc = AxmlDocument.parse(readBounded(inner, MANIFEST_LIMIT, name))
                        return if (splitDeclared(doc)) ContainerKind.FLAT_APKS else ContainerKind.PLAIN_APK
                    }
                    probeDrainBounded(inner, current, limiter, name)
                    current = inner.nextEntry
                }
                throw CloneException(INVALID_APK, member = name, detail = "no AndroidManifest.xml")
            }
        }
    }
} catch (e: CloneException) {
    throw if (e.member == null) CloneException(e.code, name, e.detail) else e
} catch (e: IOException) {
    throw CloneException(INVALID_APK, member = name, detail = e.message)
}

/**
 * Drains one skipped probe entry through the scan's shared limiter and ends it
 * with its compressed size, so the per-entry, aggregate and expansion-ratio
 * caps all apply to skipped entries (council A2/A1).
 */
private fun probeDrainBounded(input: InputStream, entry: ZipEntry, limiter: StreamLimiter, member: String) {
    limiter.beginEntry(member)
    val buffer = ByteArray(64 * 1024)
    while (true) {
        val count = input.read(buffer)
        if (count < 0) break
        limiter.onBytes(count, member)
    }
    limiter.endEntry(entry.compressedSize, member)
}

/** True when the manifest declares a split/splitName attribute: a config member, not the base. */
internal fun splitDeclared(doc: AxmlDocument): Boolean {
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
