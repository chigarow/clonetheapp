package com.clonetheapp.adapters

import java.io.File
import java.io.IOException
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
 * process-wide monitor, so separate instances over the same file serialize and
 * see each other's writes. Writes go to a unique temp file in the same
 * directory and are renamed into place; the first write of an instance sweeps
 * stale `clone-history-*.tmp` files. A corrupt or partial file reads as empty
 * and the next write replaces it. Timestamps are stored exactly as supplied.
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
            lastInstall = when {
                existing == null -> e.lastInstall
                existing.lastInstall == "failed" -> "none"
                else -> existing.lastInstall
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
        return runCatching {
            LinkedHashMap<String, HistoryEntry>().apply {
                for (r in records) {
                    val entry = HistoryEntry(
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
                    )
                    put(entry.clonePackage, entry)
                }
            }
        }.getOrElse { LinkedHashMap() }
    }

    private fun save(entries: Collection<HistoryEntry>) {
        val dir = file.parentFile ?: File(".")
        dir.mkdirs()
        if (!sweptTemps) {
            dir.listFiles().orEmpty()
                .filter { it.name.startsWith("clone-history-") && it.name.endsWith(".tmp") }
                .forEach { it.delete() }
            sweptTemps = true
        }
        val tmp = File(dir, "clone-history-${System.nanoTime()}.tmp")
        try {
            tmp.writeText(HistoryJson.write(entries))
            Files.move(tmp.toPath(), file.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
        } catch (e: IOException) {
            tmp.delete()
            throw e
        }
    }

    companion object {
        /** Shared so every instance over any file serializes on the same monitor. */
        private val LOCK = Any()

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
                append('}')
            }
        }

    fun read(text: String): List<Map<String, Any?>> = Reader(text).readArray()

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

        fun readArray(): List<Map<String, Any?>> {
            val value = readValue()
            ws()
            require(pos == text.length) { "trailing data" }
            @Suppress("UNCHECKED_CAST")
            return value as? List<Map<String, Any?>> ?: throw IllegalArgumentException("root is not an array")
        }

        private fun readValue(): Any? {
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
                    else -> out.append(c)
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
