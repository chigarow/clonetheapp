package com.clonetheapp.adapters

import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING

/** Badge outcome for one history row; provenance only, it never gates an update. */
enum class HistoryStatus { UpdateAvailable, UpToDate, NotInstalled, SourceMissing, NotUpdatable }

/**
 * One clone this device produced. [sourceVersionCode] and [lastInstall] are
 * provenance only (never gate the badge); [labelLiteral] is null when the clone
 * kept the original label.
 */
data class HistoryEntry(
    val clonePackage: String,
    val originalPackage: String,
    val originalLabel: String,
    val labelLiteral: String?,
    val keepOriginalLabel: Boolean,
    val sourceKind: String,
    val sourceVersionCode: Long?,
    val createdAtMs: Long,
    val updatedAtMs: Long,
    val lastInstall: String,
    val artifactFile: String? = null,
)

/** VM seam so tests can inject a fake store. */
interface HistoryStore {
    fun list(): List<HistoryEntry>
    fun upsert(e: HistoryEntry)
    fun markInstall(clonePackage: String, status: String)
    fun remove(clonePackage: String)
    fun clear()
}

/**
 * File-backed [HistoryStore]. Every operation re-reads the file under one
 * process-wide monitor; that monitor is PROCESS-LOCAL serialization (one
 * process today; cross-process writes are out of contract), so separate
 * instances in this process serialize and see each other's writes. Writes go
 * to a unique temp file in the same directory and are renamed into place; the
 * first write of an instance sweeps only `clone-history-*.tmp` files older
 * than 10 minutes, so another instance's in-flight temp is never swept. A
 * corrupt file reads as empty; an unterminated string is a structural break
 * that voids the WHOLE file (whole-file corruption), while a record that
 * fails to decode on its own is skipped and the valid records survive.
 * Timestamps are stored exactly as supplied.
 */
class CloneHistoryStore(private val file: File) : HistoryStore {
    /** First write of this instance sweeps temps a killed write left behind. */
    private var sweptTemps = false

    override fun list(): List<HistoryEntry> = synchronized(LOCK) {
        load().values.sortedByDescending { it.updatedAtMs }
    }

    override fun upsert(e: HistoryEntry) = synchronized(LOCK) {
        val entries = load()
        val existing = entries[e.clonePackage]
        entries[e.clonePackage] = e.copy(
            createdAtMs = if (existing != null && existing.originalPackage == e.originalPackage) {
                existing.createdAtMs
            } else {
                e.createdAtMs
            },
            // A pending episode survives a re-upsert; any other stale outcome
            // (failed, installed) resets to the incoming value ("none").
            lastInstall = when {
                existing == null -> e.lastInstall
                existing.lastInstall == "pending" -> "pending"
                else -> e.lastInstall
            },
        )
        save(entries.values)
    }

    override fun markInstall(clonePackage: String, status: String) = synchronized(LOCK) {
        val entries = load()
        val existing = entries[clonePackage] ?: return@synchronized
        entries[clonePackage] = existing.copy(lastInstall = status)
        save(entries.values)
    }

    override fun remove(clonePackage: String) = synchronized(LOCK) {
        val entries = load()
        if (entries.remove(clonePackage) != null) save(entries.values)
    }

    override fun clear() = synchronized(LOCK) {
        save(emptyList())
    }

    private fun load(): LinkedHashMap<String, HistoryEntry> {
        val text = runCatching { file.readText() }.getOrElse { return LinkedHashMap() }
        val records = runCatching { HistoryJson.read(text) }.getOrElse { return LinkedHashMap() }
        val entries = LinkedHashMap<String, HistoryEntry>()
        for (r in records) {
            // One malformed RECORD is skipped; the rest of the store survives.
            // Whole-file corruption already took the empty path above.
            val entry = runCatching {
                HistoryEntry(
                    clonePackage = r["clonePackage"] as String,
                    originalPackage = r["originalPackage"] as String,
                    originalLabel = r["originalLabel"] as String,
                    labelLiteral = r["labelLiteral"] as String?,
                    keepOriginalLabel = r["keepOriginalLabel"] as Boolean,
                    sourceKind = r["sourceKind"] as String,
                    sourceVersionCode = (r["sourceVersionCode"] as Number?)?.toLong(),
                    createdAtMs = (r["createdAtMs"] as Number).toLong(),
                    updatedAtMs = (r["updatedAtMs"] as Number).toLong(),
                    lastInstall = r["lastInstall"] as String,
                    artifactFile = r["artifactFile"] as String?,
                )
            }.getOrNull() ?: continue
            // Duplicate keys resolve last-wins by design (plain map overwrite).
            entries[entry.clonePackage] = entry
        }
        return entries
    }

    private fun save(entries: Collection<HistoryEntry>) {
        val dir = file.parentFile ?: File(".")
        dir.mkdirs()
        if (!sweptTemps) {
            val cutoff = System.currentTimeMillis() - STALE_TEMP_AGE_MS
            dir.listFiles().orEmpty()
                .filter { it.name.startsWith("clone-history-") && it.name.endsWith(".tmp") && it.lastModified() < cutoff }
                .forEach { runCatching { it.delete() } } // a failed sweep must never fail the write
            sweptTemps = true
        }
        // Random token: two writers can share a nanoTime tick, and the sweep skips
        // fresh temps, so a collision would corrupt an in-flight write.
        val tmp = File(dir, "clone-history-${System.nanoTime()}-${java.util.UUID.randomUUID()}.tmp")
        try {
            tmp.writeText(HistoryJson.write(entries))
            Files.move(tmp.toPath(), file.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
        } catch (e: Exception) {
            // UnsupportedOperationException (ATOMIC_MOVE) and SecurityException land
            // here too; never leave the temp file behind on a failed write.
            tmp.delete()
            throw e
        }
    }

    companion object {
        /** Shared so every instance over any file serializes on the same monitor. */
        private val LOCK = Any()

        /** In-flight temps younger than this may belong to another writer; only older ones are swept. */
        private const val STALE_TEMP_AGE_MS = 600_000L

        fun fileFor(filesDir: File) = File(filesDir, "clone-history.json")
    }
}

/** Hand-rolled flat JSON, quote-aware in both directions: labels may contain commas, quotes, backslashes, newlines and `},{`. */
private object HistoryJson {
    fun write(entries: Collection<HistoryEntry>): String =
        entries.joinToString(separator = ",", prefix = "[", postfix = "]") { entry ->
            buildString {
                append("{\"clonePackage\":").append(quote(entry.clonePackage))
                append(",\"originalPackage\":").append(quote(entry.originalPackage))
                append(",\"originalLabel\":").append(quote(entry.originalLabel))
                append(",\"labelLiteral\":").append(entry.labelLiteral?.let(::quote) ?: "null")
                append(",\"keepOriginalLabel\":").append(entry.keepOriginalLabel)
                append(",\"sourceKind\":").append(quote(entry.sourceKind))
                append(",\"sourceVersionCode\":").append(entry.sourceVersionCode?.toString() ?: "null")
                append(",\"createdAtMs\":").append(entry.createdAtMs)
                append(",\"updatedAtMs\":").append(entry.updatedAtMs)
                append(",\"lastInstall\":").append(quote(entry.lastInstall))
                append(",\"artifactFile\":").append(entry.artifactFile?.let(::quote) ?: "null")
                append('}')
            }
        }

    fun read(text: String): List<Map<String, Any?>> =
        splitRecords(text).mapNotNull { raw -> runCatching { readRecord(raw) }.getOrNull() }

    private fun readRecord(raw: String): Map<String, Any?> {
        val reader = Reader(raw)
        val value = reader.readValue()
        reader.requireEnd()
        @Suppress("UNCHECKED_CAST")
        return value as? Map<String, Any?> ?: throw IllegalArgumentException("record is not an object")
    }

    /**
     * Quote- and escape-aware split of the top-level array into record slices, so
     * one malformed record cannot poison the rest. A raw control character inside
     * a string stays in its slice; the per-record reader then rejects it.
     */
    private fun splitRecords(text: String): List<String> {
        var pos = 0
        while (pos < text.length && text[pos].isWhitespace()) pos++
        require(pos < text.length && text[pos] == '[') { "root is not an array" }
        pos++
        val records = ArrayList<String>()
        var start = pos
        var depth = 1
        var inString = false
        var escaped = false
        while (pos < text.length) {
            val c = text[pos]
            if (inString) {
                when {
                    escaped -> escaped = false
                    c == '\\' -> escaped = true
                    c == '"' -> inString = false
                }
            } else when (c) {
                '"' -> inString = true
                '{', '[' -> depth++
                '}', ']' -> {
                    depth--
                    if (depth == 0) {
                        require(c == ']') { "root is not an array" }
                        if (text.substring(start, pos).isNotBlank()) records.add(text.substring(start, pos))
                        pos++
                        while (pos < text.length && text[pos].isWhitespace()) pos++
                        require(pos == text.length) { "trailing data" }
                        return records
                    }
                }
                ',' -> if (depth == 1) {
                    records.add(text.substring(start, pos))
                    start = pos + 1
                }
            }
            pos++
        }
        throw IllegalArgumentException("unterminated array")
    }

    private fun quote(s: String): String = buildString(s.length + 2) {
        append('"')
        for (c in s) {
            when (c) {
                '"' -> append("\\\"")
                '\\' -> append("\\\\")
                ',' -> append("\\u002c")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                '\t' -> append("\\t")
                else -> if (c < ' ') append("\\u").append(c.code.toString(16).padStart(4, '0')) else append(c)
            }
        }
        append('"')
    }

    private class Reader(private val text: String) {
        private var pos = 0

        fun requireEnd() {
            ws()
            require(pos == text.length) { "trailing data" }
        }

        fun readValue(): Any? {
            ws()
            return when (peek()) {
                '{' -> readObject()
                '[' -> readElements()
                '"' -> readString()
                't' -> {
                    expect("true")
                    true
                }
                'f' -> {
                    expect("false")
                    false
                }
                'n' -> {
                    expect("null")
                    null
                }
                else -> readNumber()
            }
        }

        private fun readObject(): Map<String, Any?> {
            expect("{")
            val out = LinkedHashMap<String, Any?>()
            ws()
            if (peek() == '}') {
                pos++
                return out
            }
            while (true) {
                ws()
                val key = readString()
                ws()
                expect(":")
                out[key] = readValue()
                ws()
                when (peek()) {
                    ',' -> pos++
                    '}' -> {
                        pos++
                        return out
                    }
                    else -> throw IllegalArgumentException("bad object at $pos")
                }
            }
        }

        private fun readElements(): List<Any?> {
            expect("[")
            val out = ArrayList<Any?>()
            ws()
            if (peek() == ']') {
                pos++
                return out
            }
            while (true) {
                out.add(readValue())
                ws()
                when (peek()) {
                    ',' -> pos++
                    ']' -> {
                        pos++
                        return out
                    }
                    else -> throw IllegalArgumentException("bad array at $pos")
                }
            }
        }

        private fun readString(): String {
            expect("\"")
            val out = StringBuilder()
            while (true) {
                when (val c = next()) {
                    '"' -> return out.toString()
                    '\\' -> when (next()) {
                        '"' -> out.append('"')
                        '\\' -> out.append('\\')
                        '/' -> out.append('/')
                        'b' -> out.append('\b')
                        'f' -> out.append('\u000C')
                        'n' -> out.append('\n')
                        'r' -> out.append('\r')
                        't' -> out.append('\t')
                        'u' -> {
                            require(pos + 4 <= text.length) { "short unicode escape" }
                            out.append(text.substring(pos, pos + 4).toInt(16).toChar())
                            pos += 4
                        }
                        else -> throw IllegalArgumentException("bad escape at $pos")
                    }
                    // The writer escapes every control character; a raw one means
                    // the record is malformed (skip it, never resurrect it).
                    else -> if (c < ' ') throw IllegalArgumentException("raw control at $pos") else out.append(c)
                }
            }
        }

        private fun readNumber(): Long {
            val start = pos
            while (pos < text.length && text[pos] in "-+.eE0123456789") pos++
            require(pos > start) { "no number at $start" }
            return text.substring(start, pos).toLong()
        }

        private fun expect(literal: String) {
            require(text.startsWith(literal, pos)) { "expected $literal at $pos" }
            pos += literal.length
        }

        private fun ws() {
            while (pos < text.length && text[pos] in " \t\r\n") pos++
        }

        private fun peek(): Char = if (pos < text.length) text[pos] else '\u0000'

        private fun next(): Char {
            require(pos < text.length) { "unexpected end at $pos" }
            return text[pos++]
        }
    }
}
