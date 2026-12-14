package com.clonetheapp.core.pipeline

import com.clonetheapp.core.axml.AxmlAttribute
import com.clonetheapp.core.axml.AxmlDocument
import com.clonetheapp.core.axml.ManifestPatcher
import com.clonetheapp.core.axml.RewritePlanBuilder
import com.clonetheapp.core.axml.TypedValue
import com.clonetheapp.core.axml.chunk
import com.clonetheapp.core.axml.le
import com.clonetheapp.core.axml.poolBytes
import com.clonetheapp.core.container.ApkSource
import com.clonetheapp.core.container.CloneArtifact
import com.clonetheapp.core.container.ContainerReader
import com.clonetheapp.core.container.DeviceProfile
import com.clonetheapp.core.container.MANIFEST_LIMIT
import com.clonetheapp.core.container.MiniJson
import com.clonetheapp.core.container.apkmBytes
import com.clonetheapp.core.container.expectClone
import com.clonetheapp.core.container.signFixture
import com.clonetheapp.core.container.signedGolden
import com.clonetheapp.core.error.CloneException
import com.clonetheapp.core.error.ErrorCode
import com.clonetheapp.core.keys.CloneKeyHandle
import com.clonetheapp.core.keys.CloneKeyStore
import com.clonetheapp.core.keys.MiniCert
import com.clonetheapp.core.output.ApksWriter
import com.clonetheapp.core.records
import com.clonetheapp.core.sign.ApkSignerService
import com.clonetheapp.core.zip.ApkRebuilder
import com.clonetheapp.core.zip.buildApk
import com.clonetheapp.core.zip.deflated
import com.clonetheapp.core.zip.noisy
import com.clonetheapp.core.zip.stored
import java.io.File
import java.io.FileOutputStream
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ClonePipelineTest {
    @get:Rule val temp = TemporaryFolder()
    private val device = DeviceProfile(abis = listOf("arm64-v8a"), sdk = 34, density = 480)
    private val signer = ApkSignerService()

    private fun keysDir() = File(temp.root, "keys")

    private fun pipeline(rebuilder: ApkRebuilder = ApkRebuilder()) = ClonePipeline(
        reader = ContainerReader(),
        planBuilder = RewritePlanBuilder(),
        patcher = ManifestPatcher,
        rebuilder = rebuilder,
        signer = signer,
        keyStore = { CloneKeyStore.loadOrCreate(keysDir()) },
        apksWriter = ApksWriter(),
    )

    private val goldenSpec = CloneSpec(
        originalPackage = "com.clonetheapp.golden",
        clonePackage = "com.clonetheapp.golden.clone",
        labelLiteral = "Golden Clone",
        keepOriginalLabel = false,
    )

    private fun goldenSource() = signedGolden(File(temp.root, "golden-source.apk"))

    /** Independent expectation for the artifact-name suffix (full SHA-256 hex, first 8). */
    private fun sha8(value: String): String =
        java.security.MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }.take(8)

    /** Council B1 pin: the pipeline keys identity off the manifest, never the file name. */
    @Test
    fun `pipeline is green with a source file name that differs from the manifest package`() {
        val source = File(temp.root, "Photos.apk")
        check(goldenSource().renameTo(source)) { "rename failed" }
        val artifact = pipeline().run(
            ApkSource.FileSource(source),
            goldenSpec,
            File(temp.root, "work"),
            File(temp.root, "out"),
            device,
        )
        assertTrue(artifact is CloneArtifact.SingleApk)
    }

    private fun manifestOf(file: File): AxmlDocument =
        ZipFile(file).use { zip ->
            AxmlDocument.parse(zip.getInputStream(zip.getEntry("AndroidManifest.xml")).readBytes())
        }

    /** Literal string value of one attribute on the first element with that name. */
    private fun attr(doc: AxmlDocument, element: String, name: String): String? {
        val pool = doc.stringPool
        val e = doc.elements.firstOrNull { pool[it.name] == element } ?: return null
        val a = e.attributes.firstOrNull { pool[it.name] == name } ?: return null
        return when {
            a.value.type == 3 -> pool[a.value.data]
            a.rawValue != -1 -> pool[a.rawValue]
            else -> null
        }
    }

    private fun assertAligned(file: File) {
        val found = records(file)
        found.firstOrNull { it.name == "resources.arsc" }?.let {
            assertEquals("resources.arsc aligned to 4", 0, it.offset % 4)
        }
        for (record in found) {
            if (record.name.endsWith(".so") && record.method == 0)
                assertEquals("${record.name} aligned to 16384", 0, record.offset % 16384)
        }
    }

    /** Signed synthetic member with a stored resources.arsc and an optional stored native library. */
    private fun memberApk(file: File, manifest: ByteArray, native: Boolean = false): File {
        val unsigned = File(file.parentFile, file.name + ".unsigned")
        buildApk(unsigned, buildList {
            add(deflated("AndroidManifest.xml", manifest))
            add(stored("resources.arsc", ByteArray(64) { (it * 3).toByte() }))
            if (native) add(stored("lib/arm64-v8a/libnative.so", noisy(4096)))
        })
        signFixture(unsigned, file)
        unsigned.delete()
        return file
    }

    /**
     * Hand-built binary manifest covering what the pipeline rewrites: package, split,
     * uses-sdk, application label, provider authorities and component names.
     */
    private fun richManifest(
        packageName: String,
        minSdk: Int? = null,
        targetSdkOnly: Boolean = false,
        split: String? = null,
        label: String? = null,
        authority: String? = null,
        activity: String? = null,
    ): ByteArray {
        val pool = mutableListOf(
            "manifest", "package", packageName,
            "http://schemas.android.com/apk/res/android", "android",
            "uses-sdk", "minSdkVersion", "targetSdkVersion", "versionCode", "split",
            "application", "label", "provider", "authorities", "name", "activity",
        )
        for (value in listOf(split, label, authority, activity)) {
            if (value != null && value !in pool) pool.add(value)
        }
        fun idx(s: String): Int = pool.indexOf(s).also { check(it >= 0) { "pool missing $s" } }
        fun node(type: Int, body: ByteArray) = chunk(type, 16, le(1, -1) + body)
        fun start(name: Int, attrs: List<ByteArray>) =
            node(0x102, le(-1, name) + le(20 or (20 shl 16), attrs.size, 0) + attrs.fold(byteArrayOf()) { acc, b -> acc + b })
        fun end(name: Int) = node(0x103, le(-1, name))
        fun strAttr(ns: Int, name: String, value: String): ByteArray {
            val v = if (value in pool) idx(value) else pool.add(value).let { idx(value) }
            return le(ns, idx(name), v, 8 or (3 shl 24), v)
        }
        fun intAttr(ns: Int, name: String, value: Int) = le(ns, idx(name), -1, 8 or (0x10 shl 24), value)
        val uri = idx("http://schemas.android.com/apk/res/android")
        val manifestAttrs = buildList {
            add(strAttr(-1, "package", packageName))
            add(intAttr(uri, "versionCode", 1))
            if (split != null) add(strAttr(-1, "split", split))
        }
        val appAttrs = if (label == null) emptyList() else listOf(strAttr(uri, "label", label))
        val provider = if (authority == null) ByteArray(0)
        else start(idx("provider"), listOf(strAttr(uri, "name", ".DataProvider"), strAttr(uri, "authorities", authority))) +
            end(idx("provider"))
        val activityNode = if (activity == null) ByteArray(0)
        else start(idx("activity"), listOf(strAttr(uri, "name", activity))) + end(idx("activity"))
        val content = poolBytes(pool) +
            node(0x100, le(idx("android"), uri)) +
            start(idx("manifest"), manifestAttrs) +
            (when {
                minSdk != null -> start(idx("uses-sdk"), listOf(intAttr(uri, "minSdkVersion", minSdk))) + end(idx("uses-sdk"))
                targetSdkOnly -> start(idx("uses-sdk"), listOf(intAttr(uri, "targetSdkVersion", 34))) + end(idx("uses-sdk"))
                else -> ByteArray(0)
            }) +
            start(idx("application"), appAttrs) + provider + activityNode + end(idx("application")) +
            end(idx("manifest")) +
            node(0x101, le(idx("android"), uri))
        return chunk(3, 8, content)
    }

    /**
     * Valid binary XML whose manifest element carries no package attribute: parse
     * succeeds, only the packageName getter rejects (fix-2 boundary case).
     */
    private fun packagelessManifest(): ByteArray {
        val pool = listOf(
            "manifest", "http://schemas.android.com/apk/res/android", "android", "versionCode",
        )
        fun idx(s: String): Int = pool.indexOf(s)
        fun node(type: Int, body: ByteArray) = chunk(type, 16, le(1, -1) + body)
        fun start(name: Int, attrs: List<ByteArray>) =
            node(0x102, le(-1, name) + le(20 or (20 shl 16), attrs.size, 0) + attrs.fold(byteArrayOf()) { acc, b -> acc + b })
        fun end(name: Int) = node(0x103, le(-1, name))
        fun intAttr(ns: Int, name: String, value: Int) = le(ns, idx(name), -1, 8 or (0x10 shl 24), value)
        val uri = idx("http://schemas.android.com/apk/res/android")
        val content = poolBytes(pool) +
            node(0x100, le(idx("android"), uri)) +
            start(idx("manifest"), listOf(intAttr(uri, "versionCode", 1))) +
            end(idx("manifest")) +
            node(0x101, le(idx("android"), uri))
        return chunk(3, 8, content)
    }

    private fun splitSet(dir: File, minSdk: Int?, vararg extras: Pair<String, ByteArray>): ApkSource {
        val base = if (minSdk == null) richManifest("com.example") else richManifest("com.example", minSdk = minSdk)
        memberApk(File(dir, "base.apk"), base, native = true)
        for ((name, manifest) in extras) memberApk(File(dir, name), manifest)
        return ApkSource.DirectorySource(dir)
    }

    // ---------------------------------------------------------------- Group 1: plain

    @Test
    fun `plain golden clone publishes single apk with patched manifest`() {
        val outDir = temp.newFolder("out-plain")
        val artifact = pipeline().run(
            ApkSource.FileSource(goldenSource()), goldenSpec, temp.newFolder("work-plain"), outDir, device,
        )
        val single = artifact as CloneArtifact.SingleApk
        assertEquals(File(outDir, "Golden Clone-${sha8("com.clonetheapp.golden.clone")}.apk"), single.file)
        val doc = manifestOf(single.file)
        assertEquals("com.clonetheapp.golden.clone", doc.packageName)
        assertEquals("Golden Clone", attr(doc, "application", "label"))
        assertEquals("com.clonetheapp.golden.MainActivity", attr(doc, "activity", "name"))
        assertEquals("com.clonetheapp.golden.clone.data", attr(doc, "provider", "authorities"))
        val launcher = doc.elements.single { e -> doc.stringPool[e.name] == "activity" && e.attributes.any { doc.stringPool[it.name] == "label" } }
        assertEquals("Golden Clone", doc.stringPool[launcher.attributes.single { doc.stringPool[it.name] == "label" }.value.data])
        assertTrue("output must verify", signer.verify(single.file).schemes.contains(2))
        assertAligned(single.file)
    }

    @Test
    fun `unparseable rebuilt manifest fails validation before signing`() {
        val outDir = temp.newFolder("out-structural")
        val work = temp.newFolder("work-structural")
        val garbage = object : ApkRebuilder() {
            override fun rebuild(input: File, output: File, replacementManifest: ByteArray?) {
                buildApk(output, listOf(deflated("AndroidManifest.xml", "not an axml document".toByteArray())))
            }
        }
        val failure = expectClone(ErrorCode.REBUILD_VALIDATION_FAILED) {
            pipeline(garbage).run(ApkSource.FileSource(goldenSource()), goldenSpec, work, outDir, device)
        }
        assertTrue("failure must name the offending member", failure.member != null)
        assertFalse("scratch must be cleaned on failure", File(work, "clone-pipeline").exists())
        assertEquals("nothing may be published on failure", 0, outDir.listFiles()?.size)
    }

    // ---------------------------------------------------------------- Group 2: split

    @Test
    fun `split set archives three verifiable members with clone metadata`() {
        val src = temp.newFolder("src-split")
        val source = splitSet(
            src, 26,
            "config.en.apk" to richManifest("com.example", minSdk = 26, split = "config.en"),
            "feature.apk" to richManifest("com.example", minSdk = 26, split = "feature"),
        )
        val outDir = temp.newFolder("out-split")
        val spec = CloneSpec("com.example", "com.clone.app", labelLiteral = null, keepOriginalLabel = true)
        val artifact = pipeline().run(source, spec, temp.newFolder("work-split"), outDir, device)
        val archive = artifact as CloneArtifact.ApksArchive
        assertEquals(File(outDir, "com.example-${sha8("com.clone.app")}.apks"), archive.file)
        assertEquals(3, archive.members.size)
        for (member in archive.members) {
            assertTrue("member ${member.name} must verify", signer.verify(member).schemes.contains(2))
        }
        ZipFile(archive.file).use { zip ->
            assertEquals(
                listOf("base.apk", "split_config.en.apk", "split_feature.apk", "clone_meta.json"),
                zip.entries().asSequence().toList().map { it.name },
            )
            val meta = MiniJson.parse(
                zip.getInputStream(zip.getEntry("clone_meta.json")).bufferedReader().readText(),
            ) as Map<*, *>
            assertEquals("com.example", meta["originalPackage"])
            assertEquals(1L, meta["originalVersionCode"])
            assertEquals("com.clone.app", meta["clonePackage"])
            assertEquals(CloneKeyStore.loadOrCreate(keysDir()).keyId, meta["keyId"])
            assertTrue(meta["createdAtEpochMs"] as Long > 0)
        }
        assertAligned(archive.members[0])
        // Task 10 controller ruling: persist this REAL pipeline artifact as host-oracle
        // subjects (archive + members alongside, PatchedGoldenTest's root-relative root);
        // the assert guards persistence so a silent regression fails this suite. Member
        // names mirror the archive entries, the layout the oracle unpacks.
        val oracleDir = File("../build/oracle-outputs/apks")
        oracleDir.mkdirs()
        archive.file.copyTo(File(oracleDir, "clone-set.apks"), overwrite = true)
        val entryNames = ZipFile(archive.file).use { zip ->
            zip.entries().asSequence().filter { it.name.endsWith(".apk") }.map { it.name }.toList()
        }
        archive.members.zip(entryNames).forEach { (member, name) -> member.copyTo(File(oracleDir, name), overwrite = true) }
        assertTrue("oracle subjects must persist",
            File(oracleDir, "clone-set.apks").isFile && entryNames.size == archive.members.size &&
                entryNames.all { File(oracleDir, it).isFile })
    }

    // ---------------------------------------------------------------- Group 3: v1 policy

    @Test
    fun `legacy minSdk forces v1 signatures set wide with alignment intact`() {
        val src = temp.newFolder("src-legacy")
        val source = splitSet(
            src, 21,
            "config.en.apk" to richManifest("com.example", minSdk = 21, split = "config.en"),
        )
        val artifact = pipeline().run(
            source, CloneSpec("com.example", "com.clone.app", null, false),
            temp.newFolder("work-legacy"), temp.newFolder("out-legacy"), device,
        ) as CloneArtifact.ApksArchive
        assertEquals(2, artifact.members.size)
        for (member in artifact.members) {
            ZipFile(member).use { zip -> assertNotNull(zip.getEntry("META-INF/MANIFEST.MF")) }
            assertTrue(signer.verify(member).schemes.contains(1))
            assertAligned(member)
        }
    }

    @Test
    fun `modern minSdk set ships without v1 signatures`() {
        val src = temp.newFolder("src-modern")
        val source = splitSet(
            src, 26,
            "config.en.apk" to richManifest("com.example", minSdk = 26, split = "config.en"),
        )
        val artifact = pipeline().run(
            source, CloneSpec("com.example", "com.clone.app", null, false),
            temp.newFolder("work-modern"), temp.newFolder("out-modern"), device,
        ) as CloneArtifact.ApksArchive
        for (member in artifact.members) {
            ZipFile(member).use { zip -> assertNull(zip.getEntry("META-INF/MANIFEST.MF")) }
            val schemes = signer.verify(member).schemes
            assertFalse(schemes.contains(1))
            assertTrue(schemes.contains(2))
        }
    }

    @Test
    fun `member without uses-sdk forces v1 across the whole set`() {
        val src = temp.newFolder("src-nousesdk")
        val source = splitSet(
            src, 26,
            "config.en.apk" to richManifest("com.example", split = "config.en"), // no uses-sdk element
        )
        val artifact = pipeline().run(
            source, CloneSpec("com.example", "com.clone.app", null, false),
            temp.newFolder("work-nousesdk"), temp.newFolder("out-nousesdk"), device,
        ) as CloneArtifact.ApksArchive
        for (member in artifact.members) {
            ZipFile(member).use { zip -> assertNotNull(zip.getEntry("META-INF/MANIFEST.MF")) }
            assertTrue(signer.verify(member).schemes.contains(1))
        }
    }

    // ---------------------------------------------------------------- Group 4: labels + maps

    @Test
    fun `keepOriginalLabel leaves the resource label untouched and names the file after the package`() {
        val spec = goldenSpec.copy(labelLiteral = null, keepOriginalLabel = true)
        val artifact = pipeline().run(
            ApkSource.FileSource(goldenSource()), spec, temp.newFolder("work-keep"), temp.newFolder("out-keep"), device,
        ) as CloneArtifact.SingleApk
        assertEquals("com.clonetheapp.golden-${sha8("com.clonetheapp.golden.clone")}.apk", artifact.file.name)
        assertEquals("Clône 🌍", attr(manifestOf(artifact.file), "application", "label"))
    }

    @Test
    fun `label literal stays base only and maps stay total across members`() {
        val src = temp.newFolder("src-label")
        memberApk(
            File(src, "base.apk"),
            richManifest("com.example", minSdk = 26, label = "Base Label", authority = "com.example.data", activity = ".Main"),
            native = true,
        )
        memberApk(File(src, "config.en.apk"), richManifest("com.example", minSdk = 26, split = "config.en", label = "Split Label"))
        memberApk(File(src, "feature.apk"), richManifest("com.example", minSdk = 26, split = "feature", authority = "com.example.push"))
        val source = ApkSource.DirectorySource(src)
        val spec = CloneSpec("com.example", "com.clone.app", labelLiteral = "New Label", keepOriginalLabel = false)
        val artifact = pipeline().run(
            source, spec, temp.newFolder("work-label"), temp.newFolder("out-label"), device,
        ) as CloneArtifact.ApksArchive
        val base = manifestOf(artifact.members[0])
        assertEquals("New Label", attr(base, "application", "label"))
        assertEquals("com.clone.app.data", attr(base, "provider", "authorities"))
        assertEquals("com.example.Main", attr(base, "activity", "name"))
        assertEquals("Split Label", attr(manifestOf(artifact.members[1]), "application", "label"))
        assertEquals("com.clone.app.push", attr(manifestOf(artifact.members[2]), "provider", "authorities"))
    }

    @Test
    fun `artifact names are sanitized for the filesystem`() {
        val run = { label: String?, out: String ->
            pipeline().run(
                ApkSource.FileSource(goldenSource()), goldenSpec.copy(labelLiteral = label),
                temp.newFolder("work-name-$out"), temp.newFolder("out-name-$out"), device,
            ) as CloneArtifact.SingleApk
        }
        assertEquals("a_b_c-${sha8(goldenSpec.clonePackage)}.apk", run("a/b\\c", "separators").file.name)
        assertEquals("app-${sha8(goldenSpec.clonePackage)}.apk", run("", "empty").file.name)
    }

    // ---------------------------------------------------------------- Task 3: unique artifact naming

    @Test
    fun `same source label two clone packages publish distinct artifacts without overwrite`() {
        val outDir = temp.newFolder("out-collide")
        val specA = goldenSpec.copy(clonePackage = "com.clonetheapp.golden.clonea")
        val specB = goldenSpec.copy(clonePackage = "com.clonetheapp.golden.cloneb")
        val a = pipeline().run(
            ApkSource.FileSource(goldenSource()), specA, temp.newFolder("work-collide-a"), outDir, device,
        ) as CloneArtifact.SingleApk
        val b = pipeline().run(
            ApkSource.FileSource(goldenSource()), specB, temp.newFolder("work-collide-b"), outDir, device,
        ) as CloneArtifact.SingleApk
        assertEquals("Golden Clone-${sha8(specA.clonePackage)}.apk", a.file.name)
        assertEquals("Golden Clone-${sha8(specB.clonePackage)}.apk", b.file.name)
        assertEquals(2, outDir.listFiles()?.size)
        assertEquals(specA.clonePackage, manifestOf(a.file).packageName)
        assertEquals(specB.clonePackage, manifestOf(b.file).packageName)
    }

    @Test
    fun `any publish order is idempotent`() {
        val outDir = temp.newFolder("out-order")
        val specA = goldenSpec.copy(clonePackage = "com.clonetheapp.golden.clonea")
        val specB = goldenSpec.copy(clonePackage = "com.clonetheapp.golden.cloneb")
        val firstB = pipeline().run(
            ApkSource.FileSource(goldenSource()), specB, temp.newFolder("work-order-b1"), outDir, device,
        ) as CloneArtifact.SingleApk
        val a = pipeline().run(
            ApkSource.FileSource(goldenSource()), specA, temp.newFolder("work-order-a"), outDir, device,
        ) as CloneArtifact.SingleApk
        val aBytes = a.file.readBytes()
        val secondB = pipeline().run(
            ApkSource.FileSource(goldenSource()), specB, temp.newFolder("work-order-b2"), outDir, device,
        ) as CloneArtifact.SingleApk
        assertEquals("re-publishing B keeps B's single suffixed name", firstB.file.name, secondB.file.name)
        assertEquals(2, outDir.listFiles()?.size)
        assertTrue("A's artifact must be untouched by B's re-publish", aBytes.contentEquals(a.file.readBytes()))
        assertEquals(specA.clonePackage, manifestOf(a.file).packageName)
        assertEquals(specB.clonePackage, manifestOf(secondB.file).packageName)
    }

    @Test
    fun `same package re-clone replaces its own suffixed name`() {
        val outDir = temp.newFolder("out-reclone")
        val first = pipeline().run(
            ApkSource.FileSource(goldenSource()), goldenSpec, temp.newFolder("work-reclone-1"), outDir, device,
        ) as CloneArtifact.SingleApk
        val second = pipeline().run(
            ApkSource.FileSource(goldenSource()), goldenSpec, temp.newFolder("work-reclone-2"), outDir, device,
        ) as CloneArtifact.SingleApk
        assertEquals(first.file.name, second.file.name)
        assertEquals("Golden Clone-${sha8(goldenSpec.clonePackage)}.apk", second.file.name)
        assertEquals(1, outDir.listFiles()?.size)
    }

    @Test
    fun `same labeled split sets publish distinct archives without overwrite`() {
        val src = temp.newFolder("src-collide-split")
        val source = splitSet(
            src, 26,
            "config.en.apk" to richManifest("com.example", minSdk = 26, split = "config.en"),
        )
        val outDir = temp.newFolder("out-collide-split")
        val specA = CloneSpec("com.example", "com.clone.a", labelLiteral = null, keepOriginalLabel = true)
        val specB = CloneSpec("com.example", "com.clone.b", labelLiteral = null, keepOriginalLabel = true)
        val a = pipeline().run(source, specA, temp.newFolder("work-collide-split-a"), outDir, device) as CloneArtifact.ApksArchive
        val b = pipeline().run(source, specB, temp.newFolder("work-collide-split-b"), outDir, device) as CloneArtifact.ApksArchive
        assertEquals("com.example-${sha8(specA.clonePackage)}.apks", a.file.name)
        assertEquals("com.example-${sha8(specB.clonePackage)}.apks", b.file.name)
        assertEquals(2, outDir.listFiles()?.size)
    }

    @Test
    fun `resolveArtifactName always suffixes and respects the 255 byte filename limit`() {
        assertEquals("Photos-${sha8("com.foo2")}.apk", resolveArtifactName("Photos.apk", "com.foo2"))
        val resolved = resolveArtifactName("a".repeat(300) + ".apk", "com.foo2")
        assertTrue("result fits 255 bytes", resolved.toByteArray(Charsets.UTF_8).size <= 255)
        assertTrue(resolved.endsWith("-${sha8("com.foo2")}.apk"))
        val emoji = resolveArtifactName("🌍".repeat(100) + ".apks", "com.foo2")
        assertTrue("multi-byte base fits 255 bytes", emoji.toByteArray(Charsets.UTF_8).size <= 255)
        assertTrue(emoji.endsWith("-${sha8("com.foo2")}.apks"))
        assertFalse("truncation must not split a multi-byte character", emoji.contains('\uFFFD'))
    }

    @Test
    fun `resolveArtifactName honors the injected digest seam`() {
        val a = resolveArtifactName("Photos.apk", "com.a") { "deadbeef" }
        val b = resolveArtifactName("Photos.apk", "com.b") { "deadbeef" }
        assertEquals("Photos-deadbeef.apk", a)
        assertEquals("a forced collision yields one shared name", a, b)
    }

    // ---------------------------------------------------------------- Fix round 1

    @Test
    fun `rebuilt manifest without a package attribute fails validation before keys load`() {
        val outDir = temp.newFolder("out-packageless")
        val work = temp.newFolder("work-packageless")
        val packageless = object : ApkRebuilder() {
            override fun rebuild(input: File, output: File, replacementManifest: ByteArray?) {
                buildApk(output, listOf(deflated("AndroidManifest.xml", packagelessManifest())))
            }
        }
        val source = goldenSource()
        val failure = expectClone(ErrorCode.REBUILD_VALIDATION_FAILED) {
            ClonePipeline(rebuilder = packageless, keyStore = { error("keys minted after structural failure") })
                .run(ApkSource.FileSource(source), goldenSpec, work, outDir, device)
        }
        assertEquals(source.name, failure.member)
        assertEquals(0, outDir.listFiles()?.size)
    }

    @Test
    fun `mid pipeline failure cleans reader extractions inside the run scratch`() {
        apkmBytes(temp.root)
        val container = File(temp.root, "gen.apkm")
        val outDir = temp.newFolder("out-cleanup")
        val work = temp.newFolder("work-cleanup")
        val garbage = object : ApkRebuilder() {
            override fun rebuild(input: File, output: File, replacementManifest: ByteArray?) {
                buildApk(output, listOf(deflated("AndroidManifest.xml", "not an axml document".toByteArray())))
            }
        }
        val spec = CloneSpec("com.clonetheapp.fixture", "com.clonetheapp.fixture.clone", null, false)
        val failure = expectClone(ErrorCode.REBUILD_VALIDATION_FAILED) {
            pipeline(garbage).run(ApkSource.FileSource(container), spec, work, outDir, device)
        }
        assertTrue("typed error keeps member attribution", failure.member != null)
        assertEquals("workDir holds nothing after cleanup", 0, work.listFiles()?.size)
        assertEquals(0, outDir.listFiles()?.size)
    }

    @Test
    fun `misaligned signed output fails the alignment re-read through the pipeline`() {
        val outDir = temp.newFolder("out-misaligned")
        val misaligning = object : ApkRebuilder() {
            override fun rebuild(input: File, output: File, replacementManifest: ByteArray?) {
                ZipOutputStream(FileOutputStream(output)).use { out ->
                    // arsc first, local header at 0, one extra byte -> data offset 45, %4 != 0.
                    val arsc = ZipEntry("resources.arsc").apply {
                        method = ZipEntry.STORED
                        size = 8L
                        crc = CRC32().apply { update(ByteArray(8)) }.value
                        extra = byteArrayOf(0)
                    }
                    out.putNextEntry(arsc); out.write(ByteArray(8)); out.closeEntry()
                    out.putNextEntry(ZipEntry("AndroidManifest.xml")); out.write(replacementManifest); out.closeEntry()
                }
            }
        }
        val failure = expectClone(ErrorCode.REBUILD_VALIDATION_FAILED) {
            pipeline(misaligning).run(
                ApkSource.FileSource(goldenSource()), goldenSpec, temp.newFolder("work-misaligned"), outDir, device,
            )
        }
        assertTrue(failure.detail?.contains("4-aligned") == true)
    }

    @Test
    fun `alignment re-read rejects a crafted misaligned archive`() {
        val crafted = File(temp.root, "misaligned.apk")
        ZipOutputStream(FileOutputStream(crafted)).use { out ->
            val arsc = ZipEntry("resources.arsc").apply {
                method = ZipEntry.STORED
                size = 8L
                crc = CRC32().apply { update(ByteArray(8)) }.value
                extra = byteArrayOf(0)
            }
            out.putNextEntry(arsc); out.write(ByteArray(8)); out.closeEntry()
        }
        val failure = assertValidation { pipeline().requireSignedAlignment(crafted, "base.apk") }
        assertTrue(failure.detail?.contains("4-aligned") == true)
    }

    @Test
    fun `alignment re-read rejects a missing end of central directory`() {
        val crafted = File(temp.root, "no-eocd.apk")
        ZipOutputStream(FileOutputStream(crafted)).use { out ->
            out.putNextEntry(ZipEntry("a")); out.write(ByteArray(4)); out.closeEntry()
        }
        val bytes = crafted.readBytes()
        crafted.writeBytes(bytes.copyOfRange(0, bytes.size - 21))
        val failure = assertValidation { pipeline().requireSignedAlignment(crafted, "base.apk") }
        assertTrue(failure.detail?.contains("EOCD signature") == true)
    }

    @Test
    fun `alignment re-read rejects a large archive whose EOCD signature is absent`() {
        val crafted = File(temp.root, "no-eocd-large.apk")
        ZipOutputStream(FileOutputStream(crafted)).use { out ->
            // STORED so the raw payload reaches the archive uncompressed: a DEFLATED
            // zero-filled entry would compress far below the EOCD scan window.
            val filler = ZipEntry("a").apply {
                method = ZipEntry.STORED
                size = 70_000L
                crc = CRC32().apply { update(ByteArray(70_000)) }.value
            }
            out.putNextEntry(filler); out.write(ByteArray(70_000)); out.closeEntry()
        }
        assertTrue("archive must exceed the EOCD scan window", crafted.length() > 65_557)
        val bytes = crafted.readBytes()
        val eocd = bytes.size - 22
        for (shift in 0 until 4) bytes[eocd + shift] = 0x00.toByte() // destroy the signature magic
        crafted.writeBytes(bytes)
        val failure = assertValidation { pipeline().requireSignedAlignment(crafted, "base.apk") }
        assertTrue(failure.detail?.contains("no EOCD signature") == true)
    }

    @Test
    fun `alignment re-read rejects an EOCD comment length that does not match the file`() {
        val crafted = File(temp.root, "bad-comment.apk")
        ZipOutputStream(FileOutputStream(crafted)).use { out ->
            out.putNextEntry(ZipEntry("a")); out.write(ByteArray(4)); out.closeEntry()
        }
        val bytes = crafted.readBytes()
        bytes[bytes.size - 2] = 5.toByte() // declared comment length with no comment bytes present
        crafted.writeBytes(bytes)
        val failure = assertValidation { pipeline().requireSignedAlignment(crafted, "base.apk") }
        assertTrue(failure.detail?.contains("comment") == true)
    }

    @Test
    fun `alignment re-read survives a central directory offset pointing past the file`() {
        val crafted = File(temp.root, "past-eof.apk")
        ZipOutputStream(FileOutputStream(crafted)).use { out ->
            out.putNextEntry(ZipEntry("a")); out.write(ByteArray(4)); out.closeEntry()
        }
        val bytes = crafted.readBytes()
        val eocd = bytes.size - 22
        for (shift in 0 until 4) bytes[eocd + 16 + shift] = 0xFF.toByte() // cd offset -> 0xFFFFFFFF
        crafted.writeBytes(bytes)
        val failure = assertValidation { pipeline().requireSignedAlignment(crafted, "base.apk") }
        assertTrue(failure.member == "base.apk")
    }

    // ---------------------------------------------------------------- Fix round 5

    @Test
    fun `signing failure names the source member, not the scratch file`() {
        // A handle whose certificate does not match its private key fails signing at
        // step 8: a real per-member failure inside the pipeline (apksig rejects the pair).
        val pair = MiniCert.generate()
        val other = MiniCert.generate()
        val mismatched = CloneKeyHandle(
            pair.privateKey,
            other.certificate,
            CloneKeyHandle.keyId(other.certificate),
        )
        val source = goldenSource()
        val failure = try {
            ClonePipeline(keyStore = { mismatched }).run(
                ApkSource.FileSource(source), goldenSpec,
                temp.newFolder("work-member"), temp.newFolder("out-member"), device,
            )
            null
        } catch (e: CloneException) {
            e
        }
        assertNotNull("signing must fail for a mismatched key", failure)
        assertEquals(ErrorCode.INVALID_APK, failure!!.code)
        assertEquals(source.name, failure.member)
    }

    @Test
    fun `step 2 manifest re-read is bounded by MANIFEST_LIMIT`() {
        val oversized = File(temp.root, "oversized-manifest.apk")
        buildApk(oversized, listOf(deflated("AndroidManifest.xml", ByteArray(MANIFEST_LIMIT + 1))))
        val failure = expectClone(ErrorCode.MALFORMED_AXML, member = oversized.name) {
            pipeline().readManifest(oversized, oversized.name)
        }
        assertTrue(failure.detail?.contains("exceeds") == true)
    }

    @Test
    fun `rebuilt manifest re-read is bounded by MANIFEST_LIMIT`() {
        val oversized = File(temp.root, "oversized-rebuilt.apk")
        buildApk(oversized, listOf(deflated("AndroidManifest.xml", ByteArray(MANIFEST_LIMIT + 1))))
        // Step 5 re-reads what the rebuild wrote: a runaway manifest must fail on
        // the bound (MALFORMED_AXML), not parse or OOM after an unbounded readBytes().
        val failure = expectClone(ErrorCode.MALFORMED_AXML, member = "base.apk") {
            pipeline().requireRebuiltManifest(oversized, "com.example.clone", "base.apk", emptySet())
        }
        assertTrue(failure.detail?.contains("exceeds") == true)
    }

    /** Rebuilt manifest carrying one literal (or non-literal) permission declaration. */
    private fun declaredManifest(pkg: String, permission: String, literal: Boolean = true): ByteArray {
        val doc = AxmlDocument.parse(richManifest(pkg))
        val element = doc.addElement(doc.elements.first(), "permission")
        val value = doc.stringPool.intern(permission)
        val android = doc.stringPool.intern("http://schemas.android.com/apk/res/android")
        doc.addAttribute(element, AxmlAttribute(
            android, doc.stringPool.intern("name"), value, TypedValue(if (literal) 3 else 1, value),
        ))
        return doc.encode()
    }

    @Test
    fun `rebuilt manifest with an unmapped literal permission declaration fails closed`() {
        val rebuilt = File(temp.root, "unmapped-permission.apk")
        buildApk(rebuilt, listOf(deflated("AndroidManifest.xml", declaredManifest("com.example.clone", "external.P"))))
        // The plan maps permission names; a declared literal that is not in the mapping is
        // an artifact-level inconsistency, regardless of how the pipeline would have failed.
        assertValidation {
            pipeline().requireRebuiltManifest(rebuilt, "com.example.clone", "base.apk", emptySet())
        }
    }

    @Test
    fun `rebuilt manifest with a non literal permission declaration fails closed`() {
        val rebuilt = File(temp.root, "nonliteral-permission.apk")
        buildApk(rebuilt, listOf(deflated("AndroidManifest.xml",
            declaredManifest("com.example.clone", "external.P", literal = false))))
        // End to end the patcher fails first on a non-literal value; only this direct call
        // can exercise the rebuilt-artifact guard, so the name is deliberately "mapped".
        assertValidation {
            pipeline().requireRebuiltManifest(rebuilt, "com.example.clone", "base.apk", setOf("external.P"))
        }
    }

    @Test
    fun `rebuilt manifest accepts a framework prefixed declaration without a mapping`() {
        val rebuilt = File(temp.root, "framework-permission.apk")
        buildApk(rebuilt, listOf(deflated("AndroidManifest.xml",
            declaredManifest("com.example.clone", "android.permission.X"))))
        pipeline().requireRebuiltManifest(rebuilt, "com.example.clone", "base.apk", emptySet())
    }

    @Test
    fun `uses-sdk without numeric minSdkVersion forces v1 set wide`() {
        val src = temp.newFolder("src-strmin")
        val source = splitSet(
            src, 26,
            "config.en.apk" to richManifest("com.example", targetSdkOnly = true, split = "config.en"),
        )
        val artifact = pipeline().run(
            source, CloneSpec("com.example", "com.clone.app", null, false),
            temp.newFolder("work-strmin"), temp.newFolder("out-strmin"), device,
        ) as CloneArtifact.ApksArchive
        for (member in artifact.members) {
            ZipFile(member).use { zip -> assertNotNull(zip.getEntry("META-INF/MANIFEST.MF")) }
            assertTrue(signer.verify(member).schemes.contains(1))
        }
    }

    // ---------------------------------------------------------------- Task 2: pipeline events

    @Test
    fun `run emits the pinned event trail in order`() {
        val src = temp.newFolder("src-events")
        val source = splitSet(
            src, 26,
            "config.en.apk" to richManifest("com.example", minSdk = 26, split = "config.en"),
        )
        val events = mutableListOf<PipelineEvent>()
        pipeline().run(
            source, CloneSpec("com.example", "com.clone.app", null, false),
            temp.newFolder("work-events"), temp.newFolder("out-events"), device,
        ) { events += it }
        assertEquals(
            listOf(
                PipelineEvent(PipelineStage.OPEN),
                PipelineEvent(PipelineStage.OPEN, detail = "2 member(s)"),
                PipelineEvent(PipelineStage.MANIFESTS),
                PipelineEvent(PipelineStage.PLAN, detail = "0 permission(s) renamed"),
                PipelineEvent(PipelineStage.PATCH, "base.apk"),
                PipelineEvent(PipelineStage.PATCH, "config.en.apk"),
                PipelineEvent(PipelineStage.REBUILD, "base.apk"),
                PipelineEvent(PipelineStage.REBUILD, "config.en.apk"),
                PipelineEvent(PipelineStage.CHECK, "base.apk"),
                PipelineEvent(PipelineStage.CHECK, "config.en.apk"),
                PipelineEvent(PipelineStage.KEYS, detail = CloneKeyStore.loadOrCreate(keysDir()).keyId),
                PipelineEvent(PipelineStage.SIGN, detail = "v2"),
                PipelineEvent(PipelineStage.SIGN, "base.apk", "ok"),
                PipelineEvent(PipelineStage.SIGN, "config.en.apk", "ok"),
                PipelineEvent(PipelineStage.PUBLISH, detail = "com.example-${sha8("com.clone.app")}.apks"),
            ),
            events,
        )
    }

    @Test
    fun `unreadable source emits the leading OPEN before the reader runs and nothing else`() {
        val broken = File(temp.root, "broken.apk").apply { writeText("not a zip") }
        val events = mutableListOf<PipelineEvent>()
        expectClone(ErrorCode.CORRUPT_ARCHIVE) {
            pipeline().run(
                ApkSource.FileSource(broken), goldenSpec,
                temp.newFolder("work-broken"), temp.newFolder("out-broken"), device,
            ) { events += it }
        }
        assertEquals(listOf(PipelineEvent(PipelineStage.OPEN)), events)
    }

    /** Runs a pipeline check that must throw the typed validation failure. */
    private fun assertValidation(block: () -> Unit) = expectClone(ErrorCode.REBUILD_VALIDATION_FAILED, block = block)
}
