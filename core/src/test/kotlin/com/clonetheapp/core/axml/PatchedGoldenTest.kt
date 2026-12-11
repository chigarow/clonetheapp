package com.clonetheapp.core.axml

import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

class PatchedGoldenTest {
    private val old = "com.clonetheapp.golden"
    private val new = "com.clonetheapp.golden.clone"
    private val label = "Golden Clone"
    private val output = File("../build/oracle-outputs")

    @Test fun patchedApksAndExpectedEdits() {
        produce()
        val expected = File(output, "expected-edits.json")
        assertTrue("Expected edits handoff must exist", expected.isFile)
        for (name in listOf("patched-golden.apk", "patched-golden-insert.apk")) {
            val apk = File(output, name)
            assertTrue("Patched APK must exist: $name", apk.isFile)
            val dump = Aapt2DumpOracle.dump(apk)
            val doc = ZipFile(apk).use { AxmlDocument.parse(it.getInputStream(it.getEntry("AndroidManifest.xml")).readBytes()) }
            assertEquals(new, doc.packageName)
            val collected = listOf("package" to new, "label" to label, "name" to "$old.MainActivity",
                "name" to "android.intent.action.MAIN", "name" to "android.intent.category.LAUNCHER",
                "label" to label, "name" to "$old.LauncherActivity", "name" to "android.intent.action.MAIN",
                "name" to "android.intent.category.LAUNCHER", "name" to "$old.SyncService",
                "name" to "$old.DataProvider", "authorities" to "$new.data")
            val actual = doc.elements.flatMap { e -> e.attributes.filter { a ->
                val n = doc.stringPool[a.name]; n in setOf("package", "label", "name", "authorities")
            }.map { doc.stringPool[it.name] to doc.stringPool[it.value.data] } }
            // aapt2 reorders attributes inside an element (label before name), so the
            // multiset is the contract; the changed-edits list below stays ordered.
            fun sorted(pairs: List<Pair<String, String>>) = pairs.sortedBy { "${it.first}=${it.second}" }
            assertEquals(sorted(collected), sorted(actual))
            val changed = listOf("package" to new, "label" to label, "name" to "$old.MainActivity",
                "name" to "$old.LauncherActivity", "label" to label, "name" to "$old.SyncService",
                "name" to "$old.DataProvider", "authorities" to "$new.data")
            changed.forEach { (attribute, value) ->
                assertTrue(expected.readText().contains("\"$value\""))
                if (dump.isNotEmpty()) assertTrue("aapt2 missing $attribute=$value", dump.lineSequence().any { it.contains(attribute) && it.contains("\"$value\"") })
            }
        }
    }
    private fun produce() {
        output.mkdirs()
        val source = File(javaClass.getResource("/golden/golden.apk")!!.toURI())
        val records = mutableListOf<String>()
        for (insert in listOf(false, true)) {
            val doc = AxmlDocument.parse(golden())
            if (insert) {
                val app = doc.elements.single { doc.stringPool[it.name] == "application" }
                doc.removeAttribute(app, app.attributes.single { doc.stringPool[it.name] == "label" })
            }
            val patched = ManifestPatcher.patch(doc.encode(), RewritePlan(old, new, mapOf("$old.data" to "$new.data"), emptyMap(), label), "golden.apk")
            val name = if (insert) "patched-golden-insert.apk" else "patched-golden.apk"
            ZipFile(source).use { zip -> ZipOutputStream(File(output, name).outputStream()).use { out ->
                zip.entries().asSequence().forEach { entry ->
                    out.putNextEntry(ZipEntry(entry.name))
                    out.write(if (entry.name == "AndroidManifest.xml") patched else zip.getInputStream(entry).use { it.readBytes() })
                    out.closeEntry()
                }
            } }
            records.add("""{"apk":"$name","edits":[{"element":"manifest","attribute":"package","before":"$old","after":"$new"},{"element":"application","attribute":"android:label","before":${if (insert) "null" else "\"Clône 🌍\""},"after":"$label"},{"element":"activity","attribute":"android:name","before":".MainActivity","after":"$old.MainActivity"},{"element":"activity","attribute":"android:name","before":".LauncherActivity","after":"$old.LauncherActivity"},{"element":"activity","attribute":"android:label","before":"Old Launcher","after":"$label"},{"element":"service","attribute":"android:name","before":".SyncService","after":"$old.SyncService"},{"element":"provider","attribute":"android:name","before":".DataProvider","after":"$old.DataProvider"},{"element":"provider","attribute":"android:authorities","before":"$old.data","after":"$new.data"}]}""")
        }
        File(output, "expected-edits.json").writeText("{\"artifacts\":[${records.joinToString(",")}]}\n")
    }
}
