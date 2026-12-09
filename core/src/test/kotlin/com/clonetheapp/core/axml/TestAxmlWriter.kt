package com.clonetheapp.core.axml

import java.io.ByteArrayOutputStream

internal fun le(vararg values: Int): ByteArray = ByteArrayOutputStream().apply {
    values.forEach { v -> repeat(4) { write(v ushr (8 * it)) } }
}.toByteArray()
internal fun chunk(type: Int, header: Int, body: ByteArray): ByteArray =
    le(type or (header shl 16), body.size + 8) + body
internal fun poolBytes(strings: List<String>, utf8: Boolean = true, sorted: Boolean = false): ByteArray {
    val data = ByteArrayOutputStream()
    val offsets = strings.map { s ->
        val offset = data.size()
        fun len(n: Int) {
            if (utf8) { if (n > 127) data.write((n ushr 8) or 128); data.write(n) }
            else { if (n > 32767) { data.write(n ushr 16); data.write(128) }; data.write(n); data.write(n ushr 8) }
        }
        if (utf8) { val b = s.toByteArray(Charsets.UTF_8); len(s.length); len(b.size); data.write(b); data.write(0) }
        else { len(s.length); data.write(s.toByteArray(Charsets.UTF_16LE)); data.write(byteArrayOf(0, 0)) }
        offset
    }
    while (data.size() % 4 != 0) data.write(0)
    return chunk(1, 28, le(strings.size, 0, (if (utf8) 256 else 0) or (if (sorted) 1 else 0), 28 + 4 * strings.size, 0) + le(*offsets.toIntArray()) + data.toByteArray())
}
internal fun writerManifest(variant: Int = 0): ByteArray {
    val strings = listOf("manifest", "package", "test.pkg", "application", "label", "shared", "android", "http://schemas.android.com/apk/res/android", "flag")
    fun node(type: Int, bytes: ByteArray) = chunk(type, 16, le(1, -1) + bytes)
    fun start(name: Int, attrs: List<ByteArray>) = node(0x102, le(-1, name) + le(20 or (20 shl 16), attrs.size, 0) + attrs.fold(byteArrayOf()) { a, b -> a + b })
    fun attr(ns: Int, name: Int, raw: Int, type: Int, value: Int) = le(ns, name, raw, 8 or (type shl 24), value)
    val types = listOf(0x12, 4, 5, 6, 0x11)
    val content = poolBytes(strings, variant % 2 == 0) + chunk(0x180, 8, le(0, 0x01010000)) +
        node(0x100, le(6, 7)) + start(0, listOf(attr(-1, 1, 2, 3, 2))) +
        start(3, listOf(attr(7, 4, 5, 3, 5), attr(7, 8, -1, types[variant], 0x12345678))) +
        node(0x103, le(-1, 3)) + node(0x103, le(-1, 0)) + node(0x101, le(6, 7)) + chunk(0x7777, 8, le(42))
    return chunk(3, 8, content)
}
internal fun ByteArray.putInt(offset: Int, value: Int): ByteArray = apply { le(value).copyInto(this, offset) }
internal fun golden(): ByteArray = object {}.javaClass.getResourceAsStream("/golden/manifest.xml")!!.readBytes()
