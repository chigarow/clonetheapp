package com.clonetheapp.core.axml

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction

/** Indices never move. replace() deliberately changes all users of an index;
 * document.setString() instead interns a separate string for an isolated edit.
 * Style offsets/spans are opaque preserved data; semantic style decisions belong to the patcher. */
class StringPool private constructor(
    private val values: MutableList<String>,
    val utf8: Boolean,
    private val original: ByteArray,
    private val header: Int,
    private val styleOffsets: IntArray,
    private val styleData: ByteArray,
) : AxmlChunk {
    private val initial = values.toList()
    val strings: List<String> get() = values.toList()
    val sorted: Boolean get() = original.i32(16) and 1 != 0 && values == initial
    val hasStyles: Boolean get() = styleOffsets.isNotEmpty()
    operator fun get(index: Int): String { axmlCheck(index in values.indices, "Invalid string index $index"); return values[index] }
    fun replace(index: Int, value: String) { get(index); validateString(value); values[index] = value }
    fun intern(value: String): Int {
        validateString(value)
        // Never reuse a styled index for a new plain attribute value.
        val found = values.indices.firstOrNull { values[it] == value && (it >= styleOffsets.size || styleOffsets[it] == -1) }
        if (found != null) return found
        return append(value)
    }
    internal fun append(value: String): Int { validateString(value); values.add(value); return values.lastIndex }
    override fun encode(): ByteArray {
        if (values == initial) return original.clone()
        val data = ByteArrayOutputStream()
        val offsets = values.map { value ->
            val at = data.size()
            if (utf8) {
                val bytes = value.toByteArray(Charsets.UTF_8)
                axmlCheck(value.length <= 32767 && bytes.size <= 32767, "UTF-8 pool string exceeds length encoding")
                writeLength8(data, value.length); writeLength8(data, bytes.size); data.write(bytes); data.write(0)
            } else {
                writeLength16(data, value.length); data.write(value.toByteArray(Charsets.UTF_16LE)); data.write(0); data.write(0)
            }
            at
        }
        while (data.size() % 4 != 0) data.write(0)
        val start = header + 4 * (values.size + styleOffsets.size)
        val prefix = original.copyOf(header).apply {
            put32(8, values.size); put32(16, original.i32(16) and 1.inv())
            put32(20, start); put32(24, if (hasStyles) start + data.size() else 0)
        }
        return (prefix + words(*offsets.toIntArray()) + words(*styleOffsets) + data.toByteArray() + styleData).apply { put32(4, size) }
    }
    companion object {
        fun parse(bytes: ByteArray): StringPool {
            val (type, header) = chunkHeader(bytes)
            axmlCheck(type == 1 && header >= 28, "Invalid string pool header")
            val count = bytes.i32(8)
            val styles = bytes.i32(12)
            axmlCheck(count >= 0 && styles in 0..count && (count.toLong() + styles) * 4 <= bytes.size - header, "Invalid pool counts")
            val start = bytes.i32(20)
            val styleStart = bytes.i32(24)
            axmlCheck(start >= header + (count + styles) * 4 && start <= bytes.size, "Invalid strings offset")
            axmlCheck(if (styles == 0) styleStart == 0 else styleStart in start..bytes.size && styleStart % 4 == 0, "Invalid styles offset")
            val limit = if (styles == 0) bytes.size else styleStart
            val utf8 = bytes.i32(16) and 256 != 0
            val values = MutableList(count) { index ->
                val offset = bytes.i32(header + index * 4)
                axmlCheck(offset >= 0 && offset < limit - start, "Invalid string offset")
                var p = start + offset
                fun read8(): Int { axmlCheck(p < limit, "Truncated string length"); return bytes[p++].toInt() and 255 }
                fun read16(): Int { val a = read8(); return a or (read8() shl 8) }
                fun length8(): Int { val a = read8(); return if (a and 128 == 0) a else ((a and 127) shl 8) or read8() }
                fun length16(): Int { val a = read16(); return if (a and 32768 == 0) a else ((a and 32767) shl 16) or read16() }
                val chars = if (utf8) length8() else length16()
                val length = if (utf8) length8() else {
                    axmlCheck(chars >= 0 && chars <= (limit - p) / 2, "Invalid UTF-16 length"); chars * 2
                }
                val terminator = if (utf8) 1 else 2
                axmlCheck(length >= 0 && length <= limit - p - terminator, "Truncated pool string")
                axmlCheck(bytes[p + length].toInt() == 0 && (utf8 || bytes[p + length + 1].toInt() == 0), "Missing string terminator")
                val decoder = (if (utf8) Charsets.UTF_8 else Charsets.UTF_16LE).newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT)
                val value = try { decoder.decode(ByteBuffer.wrap(bytes, p, length)).toString() }
                    catch (_: java.nio.charset.CharacterCodingException) { malformed("Invalid string encoding") }
                axmlCheck(value.length == chars, "String length mismatch")
                value
            }
            val offsets = IntArray(styles) { bytes.i32(header + count * 4 + it * 4) }
            for (offset in offsets) if (offset != -1) {
                axmlCheck(offset >= 0 && offset % 4 == 0 && offset <= bytes.size - styleStart - 4, "Invalid style offset")
                var p = styleStart + offset
                while (true) {
                    val name = bytes.i32(p)
                    if (name == -1) break
                    axmlCheck(name in values.indices, "Invalid style name")
                    bytes.range(p, 12)
                    axmlCheck(bytes.i32(p + 4) >= 0 && bytes.i32(p + 8) >= bytes.i32(p + 4), "Invalid style span")
                    p += 12
                }
            }
            return StringPool(values, utf8, bytes.clone(), header, offsets, if (styles == 0) byteArrayOf() else bytes.copyOfRange(styleStart, bytes.size))
        }
        private fun writeLength8(out: ByteArrayOutputStream, n: Int) { if (n > 127) out.write((n ushr 8) or 128); out.write(n) }
        private fun writeLength16(out: ByteArrayOutputStream, n: Int) {
            if (n > 32767) { val high = (n ushr 16) or 32768; out.write(high); out.write(high ushr 8) }
            out.write(n); out.write(n ushr 8)
        }
        private fun validateString(value: String) {
            var i = 0
            while (i < value.length) {
                val c = value[i++]
                if (c.isHighSurrogate()) { axmlCheck(i < value.length && value[i].isLowSurrogate(), "Unpaired surrogate"); i++ }
                else axmlCheck(!c.isLowSurrogate(), "Unpaired surrogate")
            }
        }
    }
}
