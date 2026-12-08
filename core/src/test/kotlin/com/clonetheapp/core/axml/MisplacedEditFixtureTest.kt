package com.clonetheapp.core.axml

import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

/** Task 10 fix-round-1 fixture: the clone label edit applied to the WRONG element
 *  (activity instead of application); every other edit is correctly in place.
 *  The host oracle's misplaced-edit bad control must reject this artifact; a naive
 *  whole-dump substring diff would accept it. Regenerated like PatchedGoldenTest. */
class MisplacedEditFixtureTest {
    private val old = "com.clonetheapp.golden"
    private val new = "com.clonetheapp.golden.clone"
    private val output = File("../build/oracle-outputs")

    @Test fun misplacedEditArtifact() {
        output.mkdirs()
        val source = File(javaClass.getResource("/golden/golden.apk")!!.toURI())
        val goldenManifest = ZipFile(source).use { it.getInputStream(it.getEntry("AndroidManifest.xml")).readBytes() }
        val patched = AxmlDocument.parse(
            ManifestPatcher.patch(goldenManifest, RewritePlan(old, new, mapOf("$old.data" to "$new.data"), emptyMap(), "Golden Clone"), "golden.apk"))
        val pool = patched.stringPool
        val app = patched.elements.single { pool[it.name] == "application" }
        val activity = patched.elements.single { pool[it.name] == "activity" }
        val label = app.attributes.single { pool[it.name] == "label" }
        patched.removeAttribute(app, label)
        patched.addAttribute(activity, label)
        val misplaced = patched.encode()
        ZipFile(source).use { zip -> ZipOutputStream(File(output, "misplaced-golden.apk").outputStream()).use { out ->
            zip.entries().asSequence().forEach { entry ->
                out.putNextEntry(ZipEntry(entry.name))
                out.write(if (entry.name == "AndroidManifest.xml") misplaced else zip.getInputStream(entry).use { it.readBytes() })
                out.closeEntry()
            }
        } }
        val again = AxmlDocument.parse(misplaced)
        val pool2 = again.stringPool
        val moved = again.elements.single { pool2[it.name] == "activity" }
            .attributes.single { pool2[it.name] == "label" }
        assertEquals("Golden Clone", pool2[moved.value.data])
        assertTrue("application must have no label",
            again.elements.none { pool2[it.name] == "application" && it.attributes.any { a -> pool2[a.name] == "label" } })
    }
}
