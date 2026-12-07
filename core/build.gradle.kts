import groovy.json.JsonSlurper
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

plugins { alias(libs.plugins.kotlin.jvm) }
kotlin { jvmToolchain(21) }
dependencies {
    implementation(libs.apksig)
    implementation(libs.apkzlib)
    testImplementation(libs.junit)
}
tasks.test { testLogging { events("passed", "failed"); showStandardStreams = true } }
tasks.register("probeClasspath") {
    doLast { println(configurations.testRuntimeClasspath.get().asPath) }
}

// Host oracle helpers (plan Task 10): independent verification with ANDROID build-tools.
private class Proc(val code: Int, val text: String)

private class AttrRec(val element: String, val attribute: String, val line: String)

private fun ByteArray.indexOfBytes(pattern: ByteArray, from: Int = 0): Int {
    for (i in from..size - pattern.size) {
        var j = 0
        while (j < pattern.size && this[i + j] == pattern[j]) j++
        if (j == pattern.size) return i
    }
    return -1
}

private fun ByteArray.le64(offset: Int): Long {
    var v = 0L
    for (k in 7 downTo 0) v = (v shl 8) or (this[offset + k].toLong() and 0xFF)
    return v
}

@Suppress("UNCHECKED_CAST")
private fun jsonMap(any: Any?): Map<String, Any> = any as Map<String, Any>

@Suppress("UNCHECKED_CAST")
private fun jsonList(any: Any?): List<Map<String, Any>> = any as List<Map<String, Any>>

tasks.register("verifyClonesWithHostTools") {
    dependsOn(tasks.named("test"))
    val oracleRequired = providers.gradleProperty("oracleRequired").orElse("false").get() == "true"
    doLast {
        val androidHome = System.getenv("ANDROID_HOME")
        val buildTools = androidHome?.let { File(it, "build-tools/36.0.0") }
        if (buildTools == null || !buildTools.isDirectory) {
            if (oracleRequired) throw GradleException("oracleRequired=true: delivery gate FAILED, host build-tools 36.0.0 unavailable (ANDROID_HOME=$androidHome)")
            println("gate-pending: ANDROID_HOME/build-tools 36.0.0 absent, host oracle not run")
            return@doLast
        }
        val aapt2 = File(buildTools, "aapt2")
        val apksigner = File(buildTools, "apksigner")
        val zipalign = File(buildTools, "zipalign")
        listOf(aapt2, apksigner, zipalign).forEach { tool ->
            if (!tool.isFile) throw GradleException("host tool missing: ${tool.absolutePath}")
        }
        val outputs = rootProject.layout.buildDirectory.get().asFile.resolve("oracle-outputs")
        val patchNames = listOf("patched-golden.apk", "patched-golden-insert.apk")
        (patchNames + "expected-edits.json").forEach { name ->
            val artifact = File(outputs, name)
            if (!artifact.isFile) throw GradleException("oracle artifact missing: ${artifact.absolutePath} (:core:test must produce it)")
        }
        fun run(vararg cmd: String): Proc {
            val p = ProcessBuilder(*cmd).redirectErrorStream(true).start()
            val text = p.inputStream.bufferedReader().readText()
            return Proc(p.waitFor(), text)
        }
        fun excerpt(text: String, lines: Int = 4): String =
            text.lineSequence().filter { it.isNotBlank() }.take(lines).joinToString("\n") { "  | $it" }
        fun mustPass(label: String, vararg cmd: String): Proc {
            val r = run(*cmd)
            if (r.code != 0) throw GradleException("$label FAILED (exit ${r.code}):\n${excerpt(r.text, 20)}")
            println("PASS $label")
            if (r.text.isNotBlank()) println(excerpt(r.text))
            return r
        }
        fun mustReject(label: String, vararg cmd: String) {
            val r = run(*cmd)
            if (r.code == 0) throw GradleException("BAD CONTROL $label exited 0, rejection not proven")
            println("PASS $label (rejected, exit ${r.code})")
            println(excerpt(r.text))
        }
        println("versions: aapt2 '${run(aapt2.absolutePath, "version").text.trim()}' apksigner '${run(apksigner.absolutePath, "--version").text.trim()}' zipalign '${run(zipalign.absolutePath).text.lineSequence().firstOrNull { it.isNotBlank() } ?: "?"}'")
        val work = File(outputs, "oracle-work").apply { deleteRecursively(); mkdirs() }
        val keystore = File(work, "oracle.keystore")
        mustPass("keytool genkeypair", File(System.getProperty("java.home"), "bin/keytool").absolutePath,
            "-genkeypair", "-keyalg", "RSA", "-keysize", "2048", "-alias", "oracle",
            "-dname", "CN=Host Oracle", "-keystore", keystore.absolutePath,
            "-storepass", "oraclekey", "-keypass", "oraclekey", "-validity", "36500")
        val signed = mutableMapOf<String, File>()
        for (name in patchNames) {
            // Fix round 1: no re-align copy. The T4 fixture bytes are signed AS-IS;
            // apksigner preserves input alignment, so zipalign -c below verifies the
            // FIXTURE's alignment preserved through signing.
            val out = File(work, name.removeSuffix(".apk") + "-signed.apk")
            mustPass("apksigner sign $name (fixture as-is)", apksigner.absolutePath, "sign", "--ks", keystore.absolutePath,
                "--ks-key-alias", "oracle", "--ks-pass", "pass:oraclekey", "--min-sdk-version", "26",
                "--out", out.absolutePath, File(outputs, name).absolutePath)
            mustPass("apksigner verify --print-certs $name", apksigner.absolutePath, "verify", "--print-certs", out.absolutePath)
            mustPass("zipalign -c -P 16 4 $name (fixture alignment preserved through signing)", zipalign.absolutePath, "-c", "-P", "16", "4", out.absolutePath)
            signed[name] = out
        }
        // BAD CONTROL (signatures): flip one byte in the signing block of a signed copy,
        // apksigner must reject. Deterministic: blockStart is the start of the pairs region
        // (the size fields count pairs+footer+magic, excluding themselves); flipping the
        // first pair's length-field low byte breaks the pair walk or the v2 signature.
        val original = signed.getValue("patched-golden.apk")
        val tampered = File(work, "tampered-signed.apk").apply { writeBytes(original.readBytes()) }
        val bytes = tampered.readBytes()
        val magic = "APK Sig Block 42".toByteArray(Charsets.US_ASCII)
        val magicPos = bytes.indexOfBytes(magic)
        if (magicPos < 0) throw GradleException("bad control unavailable: no APK signing block magic in ${original.name}")
        val blockSize = bytes.le64(magicPos - 8)
        val blockStart = magicPos + 16 - blockSize
        if (blockSize < 32 || blockStart < 0 || blockStart + 8 >= magicPos) throw GradleException("bad control unavailable: signing block bounds inconsistent (size=$blockSize start=$blockStart magic=$magicPos)")
        bytes[blockStart.toInt()] = (bytes[blockStart.toInt()].toInt() xor 0xFF).toByte()
        tampered.writeBytes(bytes)
        println("tamper: flipped byte ${blockStart.toInt()} (first pair length field, pairs region [${blockStart}..${magicPos - 24}))")
        mustReject("apksigner verify rejects tampered copy", apksigner.absolutePath, "verify", "--print-certs", tampered.absolutePath)
        // BAD CONTROL (alignment): rewrite resources.arsc first as STORED with a VALID minimal
        // extra field (2-byte ID 0x0000 + 2-byte size 0x0001 + 1 pad byte) so its data offset
        // is 30+14+5 = 49, %4 != 0; rejection cause is provably alignment, not a malformed header.
        val misaligned = File(work, "misaligned-signed.apk")
        ZipFile(original).use { zip ->
            ZipOutputStream(misaligned.outputStream()).use { out ->
                val entries = zip.entries().asSequence().toList()
                val arsc = entries.single { it.name == "resources.arsc" }
                out.putNextEntry(ZipEntry("resources.arsc").apply {
                    method = ZipEntry.STORED; size = arsc.size; crc = arsc.crc; setExtra(byteArrayOf(0, 0, 1, 0, 0))
                })
                zip.getInputStream(arsc).use { it.copyTo(out) }
                out.closeEntry()
                for (e in entries.filter { it.name != "resources.arsc" }) {
                    val copy = ZipEntry(e.name).apply {
                        method = e.method
                        if (e.method == ZipEntry.STORED) { size = e.size; crc = e.crc }
                    }
                    out.putNextEntry(copy)
                    zip.getInputStream(e).use { it.copyTo(out) }
                    out.closeEntry()
                }
            }
        }
        mustReject("zipalign -c -P 16 4 rejects misaligned copy", zipalign.absolutePath, "-c", "-P", "16", "4", misaligned.absolutePath)
        // Fix round 1: element-aware FULL-SET patch diff. aapt2 xmltree output: E: lines
        // scope the following indented A: attribute lines. For EVERY edit record, (a) the
        // edit must exist AT the named element with the named attribute and quoted after
        // value, and (b) the before value must be absent from EVERY element. An empty edit
        // set is itself a violation, so a weakened subset diff cannot pass silently.
        fun parseDump(dump: String): List<AttrRec> {
            val records = mutableListOf<AttrRec>()
            var element: String? = null
            for (raw in dump.lineSequence()) {
                val line = raw.trim()
                when {
                    line.startsWith("E: ") -> element = line.removePrefix("E: ").substringBefore(" (")
                    line.startsWith("A: ") && element != null -> {
                        val name = line.removePrefix("A: ").substringBefore('(').substringBefore('=').substringAfterLast('/')
                        records.add(AttrRec(element, name, line))
                    }
                }
            }
            return records
        }
        fun diffViolations(records: List<AttrRec>, edits: List<Map<String, Any>>): List<String> {
            if (edits.isEmpty()) return listOf("no edit records: full-set diff weakened")
            val violations = mutableListOf<String>()
            for (e in edits) {
                val element = e["element"] as String
                val attribute = e["attribute"] as String
                val after = e["after"] as String
                val before = e["before"]
                if (records.none { it.element == element && it.attribute == attribute && it.line.contains("\"$after\"") })
                    violations.add("$element/$attribute missing after=$after")
                if (before != null && records.any { it.line.contains("\"$before\"") })
                    violations.add("$element/$attribute before=$before still present")
            }
            return violations
        }
        val artifacts = jsonList(jsonMap(JsonSlurper().parse(File(outputs, "expected-edits.json")))["artifacts"])
        for (name in patchNames) {
            val entry = artifacts.singleOrNull { it["apk"] == name } ?: throw GradleException("expected-edits.json lacks an entry for $name")
            val edits = jsonList(entry["edits"])
            val records = parseDump(mustPass("aapt2 dump xmltree $name", aapt2.absolutePath, "dump", "xmltree",
                File(outputs, name).absolutePath, "--file", "AndroidManifest.xml").text)
            val violations = diffViolations(records, edits)
            if (violations.isNotEmpty()) throw GradleException("patch-diff FAILED for $name: ${violations.joinToString("; ")}")
            println("PASS element-aware patch-diff $name (${edits.size} edits at their elements)")
        }
        // BAD CONTROL (patch-diff): the unpatched golden must fail the same diff.
        val golden = rootProject.file("core/src/test/resources/golden/golden.apk")
        if (!golden.isFile) throw GradleException("bad control unavailable: missing ${golden.absolutePath}")
        val goldenRecords = parseDump(mustPass("aapt2 dump xmltree unpatched golden", aapt2.absolutePath, "dump", "xmltree",
            golden.absolutePath, "--file", "AndroidManifest.xml").text)
        val goldenEntry = artifacts.single { it["apk"] == "patched-golden.apk" }
        if (diffViolations(goldenRecords, jsonList(goldenEntry["edits"])).isEmpty())
            throw GradleException("BAD CONTROL unpatched golden passed the patch-diff, rejection not proven")
        println("PASS patch-diff rejects unpatched golden")
        // BAD CONTROL (fix round 1, misplaced edit): the fixture test moves ONLY the label
        // edit (value already patched) from application to the activity element; every other
        // edit is correct, so rejection is attributable to element scoping alone.
        val misplaced = File(outputs, "misplaced-golden.apk")
        if (!misplaced.isFile) throw GradleException("bad control missing: ${misplaced.absolutePath} (:core:test must produce it)")
        val misplacedRecords = parseDump(mustPass("aapt2 dump xmltree misplaced-edit variant", aapt2.absolutePath, "dump", "xmltree",
            misplaced.absolutePath, "--file", "AndroidManifest.xml").text)
        val misplacedViolations = diffViolations(misplacedRecords, jsonList(goldenEntry["edits"]))
        if (misplacedViolations.isEmpty())
            throw GradleException("BAD CONTROL misplaced-edit variant passed the patch-diff, rejection not proven")
        println("PASS patch-diff rejects misplaced-edit variant (${misplacedViolations.size} violation(s): ${misplacedViolations.take(2)})")
        // ApksArchive members: real pipeline subjects are persisted by the Task 8 split-set
        // test under apks/ (controller ruling); ad-hoc archives may sit at the top level.
        val apksArchives = sequenceOf(outputs, File(outputs, "apks"))
            .flatMap { dir -> dir.listFiles { f -> f.isFile && f.name.endsWith(".apks") }?.asSequence() ?: emptySequence() }
            .toList().sortedBy { it.name }
        apksArchives.forEach { apks ->
            ZipFile(apks).use { zip ->
                val members = zip.entries().asSequence().filter { !it.isDirectory && it.name.endsWith(".apk") }.toList()
                println("apks ${apks.name}: ${members.size} member(s)")
                for (m in members) {
                    val member = File(work, "members/${m.name.substringAfterLast('/')}")
                    member.parentFile.mkdirs()
                    zip.getInputStream(m).use { input -> member.outputStream().use { input.copyTo(it) } }
                    // Synthetic pipeline-fixture manifests carry no aapt2 resource map, so
                    // apksigner cannot infer the SDK from them (defaults to min=1 and demands
                    // v1 that real min>=24 apps legitimately lack). Verify as an API-24+
                    // device verifies: v1 optional, but any member without a valid covering
                    // signature still fails. Integrity checking is not weakened.
                    mustPass("apksigner verify --print-certs ${apks.name}/${m.name} (min-sdk 24)", apksigner.absolutePath, "verify", "--print-certs", "--min-sdk-version", "24", member.absolutePath)
                    mustPass("zipalign -c -P 16 4 ${apks.name}/${m.name}", zipalign.absolutePath, "-c", "-P", "16", "4", member.absolutePath)
                }
            }
        }
        work.deleteRecursively()
        println("host oracle complete: signatures, alignment and AXML patch-diff verified with host tools")
    }
}
