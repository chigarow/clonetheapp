package com.clonetheapp.core.axml

import com.clonetheapp.core.error.CloneException
import com.clonetheapp.core.error.ErrorCode
import java.io.ByteArrayOutputStream

internal fun malformed(detail: String): Nothing = throw CloneException(ErrorCode.MALFORMED_AXML, detail = detail)
internal fun axmlCheck(ok: Boolean, detail: String) { if (!ok) malformed(detail) }
internal fun ByteArray.range(at: Int, count: Int) { axmlCheck(at >= 0 && count >= 0 && at <= size - count, "AXML range $at + $count exceeds $size") }
internal fun ByteArray.u16(at: Int): Int { range(at, 2); return (this[at].toInt() and 255) or ((this[at + 1].toInt() and 255) shl 8) }
internal fun ByteArray.i32(at: Int): Int { range(at, 4); return u16(at) or (u16(at + 2) shl 16) }
internal fun ByteArray.put16(at: Int, value: Int) { range(at, 2); this[at] = value.toByte(); this[at + 1] = (value ushr 8).toByte() }
internal fun ByteArray.put32(at: Int, value: Int) { range(at, 4); repeat(4) { this[at + it] = (value ushr (8 * it)).toByte() } }
internal fun words(vararg values: Int): ByteArray = ByteArray(values.size * 4).apply { values.forEachIndexed { i, v -> put32(i * 4, v) } }
internal fun makeChunk(type: Int, header: Int, body: ByteArray): ByteArray = words(type or (header shl 16), body.size + 8) + body
internal fun chunkHeader(bytes: ByteArray): Pair<Int, Int> {
    val header = bytes.u16(2)
    val size = bytes.i32(4)
    axmlCheck(header >= 8 && size >= header && size == bytes.size && size % 4 == 0, "Invalid chunk header/size")
    return bytes.u16(0) to header
}

/** Android Res_value bits, including reference (1), string (3), float (4), dimension (5),
 * fraction (6), decimal (16), hex (17), boolean (18), null (0), and color types.
 * Data is kept as bits, never converted through a lossy numeric representation. */
data class TypedValue(val type: Int, val data: Int)
class AxmlAttribute(
    val namespace: Int,
    val name: Int,
    var rawValue: Int = -1,
    var value: TypedValue,
    internal val original: ByteArray = ByteArray(20).apply { put16(12, 8) },
) {
    internal fun encode(stride: Int): ByteArray {
        axmlCheck(value.type in 0..255 && stride >= original.size, "Invalid typed attribute")
        return original.copyOf(stride).apply {
            put32(0, namespace); put32(4, name); put32(8, rawValue)
            this[15] = value.type.toByte(); put32(16, value.data)
        }
    }
}
sealed interface AxmlChunk { fun encode(): ByteArray }
class UnknownChunk(bytes: ByteArray) : AxmlChunk {
    private val original = bytes.clone()
    val bytes: ByteArray get() = original.clone()
    override fun encode(): ByteArray = original.clone()
}
class ResourceMap internal constructor(val ids: IntArray, private val header: ByteArray = words(0x00080180, 8)) : AxmlChunk {
    override fun encode(): ByteArray = (header + words(*ids)).apply { put32(4, size) }
}
class NamespaceChunk internal constructor(val start: Boolean, val prefix: Int, val uri: Int, private val original: ByteArray) : AxmlChunk {
    override fun encode(): ByteArray = original.clone()
}
class StartElement internal constructor(
    val namespace: Int,
    val name: Int,
    val attributes: MutableList<AxmlAttribute> = mutableListOf(),
    private val original: ByteArray = makeChunk(0x102, 16, words(0, -1, namespace, name, 20 or (20 shl 16), 0, 0)),
) : AxmlChunk {
    internal var end: EndElement? = null
    val children: List<StartElement> get() = childNodes.toList()
    internal val childNodes = mutableListOf<StartElement>()
    private val headerSize = original.u16(2)
    private val attrStart = original.u16(headerSize + 8)
    private val stride = original.u16(headerSize + 10)
    private val originalAttrs = attributes.toList()
    override fun encode(): ByteArray {
        axmlCheck(attributes.size <= 65535, "Too many attributes")
        val prefixEnd = headerSize + attrStart
        val oldEnd = prefixEnd + original.u16(headerSize + 12) * stride
        val out = ByteArrayOutputStream()
        out.write(original.copyOfRange(0, prefixEnd))
        attributes.forEach { out.write(it.encode(stride)) }
        out.write(original.copyOfRange(oldEnd, original.size))
        return out.toByteArray().apply {
            put32(4, size); put16(headerSize + 12, attributes.size)
            // id/class/style are one-based attribute positions, not pool references.
            for (offset in listOf(14, 16, 18)) {
                val old = original.u16(headerSize + offset)
                val attr = if (old == 0) null else originalAttrs.getOrNull(old - 1)
                put16(headerSize + offset, if (attr == null) 0 else attributes.indexOf(attr).let { if (it < 0) 0 else it + 1 })
            }
        }
    }
}
class EndElement internal constructor(val namespace: Int, val name: Int, private val original: ByteArray) : AxmlChunk {
    override fun encode(): ByteArray = original.clone()
}
