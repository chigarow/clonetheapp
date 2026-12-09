package com.clonetheapp.core.axml

import org.junit.Assert.*
import org.junit.Test

class AxmlRoundTripTest {
    @Test fun fiveWriterManifestsAreByteStable() {
        repeat(5) { variant ->
            val bytes = writerManifest(variant)
            val doc = AxmlDocument.parse(bytes)
            assertEquals("test.pkg", doc.packageName)
            assertEquals(2, doc.namespaces.size)
            assertArrayEquals(intArrayOf(0, 0x01010000), doc.resourceMap!!.ids)
            assertArrayEquals(bytes, doc.encode())
            assertArrayEquals(doc.encode(), AxmlDocument.parse(doc.encode()).encode())
        }
    }
    @Test fun isolatedSharedStringsAndStructuralEdits() {
        val doc = AxmlDocument.parse(writerManifest())
        val app = doc.elements[1]
        val first = app.attributes[0]
        val duplicate = AxmlAttribute(first.namespace, first.name, first.rawValue, first.value)
        doc.addAttribute(app, duplicate)
        doc.setString(first, "only one 🌍")
        assertEquals("shared", doc.stringPool[duplicate.value.data])
        assertEquals("only one 🌍", doc.stringPool[first.value.data])
        doc.removeAttribute(app, duplicate)
        val child = doc.addElement(app, "meta-data")
        doc.addAttribute(child, AxmlAttribute(-1, doc.stringPool.intern("value"), -1, TypedValue(0x10, 42)))
        val again = AxmlDocument.parse(doc.encode())
        assertEquals(3, again.elements.size)
        assertEquals(42, again.elements.last().attributes.single().value.data)
        assertEquals(1, again.chunks.filterIsInstance<UnknownChunk>().size)
        assertEquals(listOf("label", "flag"), again.elements[1].attributes.map { again.stringPool[it.name] })
    }
    @Test fun absentLabelCanBeAddedWithResourceMapping() {
        val doc = AxmlDocument.parse(writerManifest(1))
        val app = doc.elements[1]
        doc.removeAttribute(app, app.attributes.first())
        val name = doc.ensureResourceId("newLabel", 0x01010001)
        doc.addAttribute(app, AxmlAttribute(7, name, -1, TypedValue(3, doc.stringPool.intern("Added label"))))
        val again = AxmlDocument.parse(doc.encode())
        assertEquals(0x01010001, again.resourceMap!!.ids[name])
        assertEquals("Added label", again.stringPool[again.elements[1].attributes.last().value.data])
        assertEquals(0x01010000, again.resourceMap!!.ids[1])
    }
    @Test fun allTypedValuesRetainBitsAndRawReferences() {
        val doc = AxmlDocument.parse(writerManifest())
        val attr = doc.elements[1].attributes[1]
        for (type in listOf(0, 1, 2, 3, 4, 5, 6, 0x10, 0x11, 0x12, 0x1c)) {
            attr.value = TypedValue(type, if (type == 3) 5 else 0x87654321.toInt())
            assertEquals(attr.value, AxmlDocument.parse(doc.encode()).elements[1].attributes[1].value)
        }
    }
}
