package com.clonemyapp.core.container

import com.clonemyapp.core.error.CloneException
import com.clonemyapp.core.error.ErrorCode
import com.clonemyapp.core.zip.RebuildLimits
import com.clonemyapp.core.zip.StreamLimiter
import java.io.File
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
                                else -> throw Malformed("expected ',' or ']' at $pos")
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
 * Schema-pinned XAPK v2: manifest.json must carry `split_configs` (string array)
 * and `split_apks` (objects with a `file` string); those names are the members.
 */
internal class XapkReader(private val limits: RebuildLimits = RebuildLimits()) {
    fun members(zip: ZipFile, entries: List<CdEntry>, workDir: File): List<File> {
        val obb = entries.firstOrNull { it.name.endsWith(".obb") || it.name.startsWith("Android/obb/") }
        if (obb != null) throw CloneException(ErrorCode.OBB_UNSUPPORTED, member = obb.name)
        val names = memberNames(readEntry(zip, "manifest.json"))
        val dir = File(workDir, "xapk")
        val limiter = StreamLimiter(limits)
        return names.map { name -> extractEntry(zip, name, File(dir, name), limiter) }
    }

    private fun memberNames(json: ByteArray): List<String> {
        fun schema(detail: String): Nothing =
            throw CloneException(ErrorCode.UNSUPPORTED_CONTAINER_SCHEMA, member = "manifest.json", detail = detail)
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
}
