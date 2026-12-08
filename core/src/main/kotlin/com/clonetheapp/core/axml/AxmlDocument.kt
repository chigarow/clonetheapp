package com.clonetheapp.core.axml

/** Small self-contained Android binary XML codec. Unknown chunks and extension bytes
 * remain opaque. Only codec-mechanical failures are classified here. */
class AxmlDocument private constructor(private val nodes: MutableList<AxmlChunk>, private val header: ByteArray) {
    val chunks: List<AxmlChunk> get() = nodes.toList()
    val elements: List<StartElement> get() = nodes.filterIsInstance<StartElement>()
    val namespaces: List<NamespaceChunk> get() = nodes.filterIsInstance<NamespaceChunk>()
    val resourceMap: ResourceMap? get() = nodes.filterIsInstance<ResourceMap>().singleOrNull()
    val stringPool: StringPool get() = nodes.filterIsInstance<StringPool>().single()
    val packageName: String get() {
        val root = elements.firstOrNull { stringPool[it.name] == "manifest" } ?: malformed("No manifest element")
        val attr = root.attributes.firstOrNull { it.namespace == -1 && stringPool[it.name] == "package" } ?: malformed("No package attribute")
        return when { attr.value.type == 3 -> stringPool[attr.value.data]; attr.rawValue != -1 -> stringPool[attr.rawValue]; else -> malformed("Package is not a string") }
    }
    fun encode(): ByteArray {
        val body = java.io.ByteArrayOutputStream()
        nodes.forEach { body.write(it.encode()) }
        val result = (header + body.toByteArray()).apply { put32(4, size) }
        // Validate edits at the trust boundary too, including caller-supplied typed references.
        parse(result)
        return result
    }
    /** Isolated mutation. Never replaces the shared pool index; stale raw values are updated too. */
    fun setString(attribute: AxmlAttribute, value: String) {
        axmlCheck(elements.any { attribute in it.attributes }, "Attribute is not in this document")
        val index = stringPool.intern(value)
        attribute.value = TypedValue(3, index)
        if (attribute.rawValue != -1) attribute.rawValue = index
    }
    /** Adds a resource-name index without moving any existing string or map entry. */
    fun ensureResourceId(name: String, id: Int): Int {
        val map = resourceMap
        val existing = map?.ids?.indices?.firstOrNull { map.ids[it] == id && stringPool[it] == name }
        if (existing != null) return existing
        // A dedicated index avoids assigning a resource ID to an unrelated shared name.
        val index = stringPool.append(name)
        val ids = (map?.ids ?: intArrayOf()).copyOf(index + 1)
        ids[index] = id
        val replacement = ResourceMap(ids)
        if (map == null) nodes.add(nodes.indexOf(stringPool) + 1, replacement)
        else nodes[nodes.indexOf(map)] = replacement
        return index
    }
    fun addAttribute(element: StartElement, attribute: AxmlAttribute) {
        axmlCheck(element in elements, "Element is not in this document")
        element.attributes.add(attribute)
    }
    fun removeAttribute(element: StartElement, attribute: AxmlAttribute) {
        axmlCheck(element in elements && attribute in element.attributes, "Attribute is not in this element")
        element.attributes.remove(attribute)
    }
    fun addElement(parent: StartElement, name: String): StartElement {
        axmlCheck(parent in elements, "Parent is not in this document")
        val index = stringPool.intern(name)
        val start = StartElement(-1, index)
        val end = EndElement(-1, index, makeChunk(0x103, 16, words(0, -1, -1, index)))
        start.end = end
        val at = nodes.indexOf(parent.end ?: malformed("Missing parent end"))
        axmlCheck(at >= 0, "Missing parent end")
        nodes.add(at, start); nodes.add(at + 1, end); parent.childNodes.add(start)
        return start
    }
    companion object {
        fun parse(bytes: ByteArray): AxmlDocument {
            val (type, header) = chunkHeader(bytes)
            axmlCheck(type == 3, "Not an XML document")
            val nodes = mutableListOf<AxmlChunk>()
            var pool: StringPool? = null
            var mapSeen = false
            val stack = mutableListOf<StartElement>()
            val namespaceStack = mutableListOf<Pair<Int, Int>>()
            var roots = 0
            fun ref(index: Int, optional: Boolean = false) {
                if (!(optional && index == -1)) { val p = pool ?: malformed("String pool must precede nodes"); p[index] }
            }
            var at = header
            while (at < bytes.size) {
                bytes.range(at, 8)
                val size = bytes.i32(at + 4)
                axmlCheck(size >= 8 && size <= bytes.size - at, "Chunk exceeds document")
                val b = bytes.copyOfRange(at, at + size)
                val (kind, h) = chunkHeader(b)
                fun node(minimum: Int) {
                    axmlCheck(h >= 16 && b.size - h >= minimum, "Truncated XML node")
                    ref(b.i32(12), true)
                }
                val parsed: AxmlChunk = when (kind) {
                    1 -> {
                        axmlCheck(pool == null && nodes.isEmpty(), "Duplicate or misplaced string pool")
                        StringPool.parse(b).also { pool = it }
                    }
                    0x180 -> {
                        axmlCheck(pool != null && !mapSeen && roots == 0 && (b.size - h) % 4 == 0, "Invalid resource map")
                        mapSeen = true
                        val ids = IntArray((b.size - h) / 4) { b.i32(h + it * 4) }
                        axmlCheck(ids.size <= (pool ?: malformed("Missing string pool")).strings.size, "Resource map exceeds string pool")
                        ResourceMap(ids, b.copyOf(h))
                    }
                    0x100, 0x101 -> {
                        node(8)
                        val prefix = b.i32(h); val uri = b.i32(h + 4)
                        ref(prefix, true); ref(uri)
                        val pair = prefix to uri
                        if (kind == 0x100) namespaceStack.add(pair)
                        else { axmlCheck(namespaceStack.lastOrNull() == pair, "Unbalanced namespace"); namespaceStack.removeAt(namespaceStack.lastIndex) }
                        NamespaceChunk(kind == 0x100, prefix, uri, b)
                    }
                    0x102 -> {
                        node(20)
                        val ns = b.i32(h); val name = b.i32(h + 4)
                        ref(ns, true); ref(name)
                        val offset = b.u16(h + 8); val stride = b.u16(h + 10); val count = b.u16(h + 12)
                        axmlCheck(offset >= 20 && stride >= 20 && offset.toLong() + count.toLong() * stride <= b.size - h, "Invalid attribute layout")
                        for (o in listOf(14, 16, 18)) axmlCheck(b.u16(h + o) <= count, "Invalid special attribute index")
                        val attrs = MutableList(count) { i ->
                            val p = h + offset + i * stride
                            val ans = b.i32(p); val aname = b.i32(p + 4); val raw = b.i32(p + 8)
                            ref(ans, true); ref(aname); ref(raw, true)
                            axmlCheck(b.u16(p + 12) >= 8 && b.u16(p + 12) <= stride - 12, "Invalid Res_value size")
                            val value = TypedValue(b[p + 15].toInt() and 255, b.i32(p + 16))
                            if (value.type == 3) ref(value.data)
                            AxmlAttribute(ans, aname, raw, value, b.copyOfRange(p, p + stride))
                        }
                        val element = StartElement(ns, name, attrs, b)
                        if (stack.isEmpty()) roots++ else stack.last().childNodes.add(element)
                        axmlCheck(roots <= 1, "Multiple XML roots")
                        stack.add(element)
                        element
                    }
                    0x103 -> {
                        node(8)
                        val ns = b.i32(h); val name = b.i32(h + 4)
                        ref(ns, true); ref(name)
                        val start = stack.lastOrNull() ?: malformed("Unmatched end tag")
                        axmlCheck(start.namespace == ns && start.name == name, "Mismatched end tag")
                        stack.removeAt(stack.lastIndex)
                        EndElement(ns, name, b).also { start.end = it }
                    }
                    0x104 -> {
                        node(12); ref(b.i32(h))
                        axmlCheck(b.u16(h + 4) >= 8 && b.u16(h + 4) <= b.size - h - 4, "Invalid text value")
                        if ((b[h + 7].toInt() and 255) == 3) ref(b.i32(h + 8))
                        UnknownChunk(b)
                    }
                    else -> UnknownChunk(b)
                }
                nodes.add(parsed)
                at += size
            }
            axmlCheck(pool != null && roots == 1 && stack.isEmpty() && namespaceStack.isEmpty(), "Incomplete XML document")
            return AxmlDocument(nodes, bytes.copyOf(header))
        }
    }
}
