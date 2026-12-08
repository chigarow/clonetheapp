package com.clonetheapp.core.axml

import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

class GoldenManifestTest {
    @Test fun goldenModelAndApkOracle() {
        val bytes = golden()
        val doc = AxmlDocument.parse(bytes)
        assertEquals("com.clonetheapp.golden", doc.packageName)
        assertEquals(6, doc.elements.size)
        val app = doc.elements.single { doc.stringPool[it.name] == "application" }
        val label = app.attributes.single { doc.stringPool[it.name] == "label" }
        assertEquals("Clône 🌍", doc.stringPool[label.value.data])
        val version = doc.elements.first().attributes.single { doc.stringPool[it.name] == "versionCode" }
        assertEquals(0x10, version.value.type)
        assertEquals(7, version.value.data)
        assertEquals(0x0101021b, doc.resourceMap!!.ids[version.name])
        assertArrayEquals(bytes, doc.encode())
        val source = File(javaClass.getResource("/golden/golden.apk")!!.toURI())
        val copy = File.createTempFile("axml-oracle", ".apk")
        try {
            ZipFile(source).use { zip -> ZipOutputStream(copy.outputStream()).use { out ->
                zip.entries().asSequence().forEach { entry ->
                    out.putNextEntry(ZipEntry(entry.name))
                    out.write(if (entry.name == "AndroidManifest.xml") doc.encode() else zip.getInputStream(entry).use { it.readBytes() })
                    out.closeEntry()
                }
            } }
            val dump = Aapt2DumpOracle.dump(copy)
            if (dump.isNotEmpty()) assertTrue(dump.contains("com.clonetheapp.golden"))
        } finally { copy.delete() }
    }
}
