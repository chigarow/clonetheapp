package com.clonetheapp.ui

import com.clonetheapp.adapters.AppEntry
import com.clonetheapp.adapters.ExportOutcome
import com.clonetheapp.adapters.InstallAdapter
import com.clonetheapp.adapters.InstallIntent
import com.clonetheapp.adapters.InstallOutcome
import com.clonetheapp.adapters.InstalledAppsAdapter
import com.clonetheapp.adapters.InstalledPackageFacts
import com.clonetheapp.adapters.OutputStore
import com.clonetheapp.adapters.SafAdapter
import com.clonetheapp.adapters.artifactInstallFacts
import com.clonetheapp.core.container.ApkSource
import com.clonetheapp.core.container.CloneArtifact
import com.clonetheapp.core.container.DeviceProfile
import com.clonetheapp.core.keys.CloneKeyStore
import com.clonetheapp.core.pipeline.ClonePipeline
import com.clonetheapp.core.pipeline.CloneSpec
import com.clonetheapp.core.sign.ApkSignerService
import com.clonetheapp.domain.CloneState
import java.io.File
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * R3-12 (round 3): the split path must work end to end, not just through a direct
 * [publishDurableArtifact] call. A REAL pipeline run over a real two-member source
 * produces the signed set in scratch; the durable publish copies it out; the
 * scratch is deleted; then the VM's install seam must hand the durable copies to
 * the installer. Also pins the R3-10 cacheDir rooting on a real artifact.
 */
class SplitPipelineIntegrationTest {

    private class FakeSaf : SafAdapter {
        override fun openApk() = Unit
        override fun onPicked(
            uri: Any?,
            onPicked: (com.clonetheapp.adapters.PickDelivery) -> Unit,
            onError: (com.clonetheapp.core.error.CloneException) -> Unit,
        ) = Unit
    }

    @Test
    fun `a real split run installs the durable members after its scratch dies`() {
        val root = Files.createTempDirectory("r3-split").toFile()
        val sourceDir = File(root, "source").apply { mkdirs() }
        val key = CloneKeyStore.loadOrCreate(File(root, "keys"))
        val signer = ApkSignerService()

        fun publishMember(name: String, splitName: String?) {
            val raw = zipOf(manifestBytes(packageName = "com.old", versionCode = 7, split = splitName))
            signer.sign(raw, File(sourceDir, name), key, includeV1 = false, member = name)
            raw.delete()
        }
        publishMember("base.apk", splitName = null)
        publishMember("split_config.arm64_v8a.apk", splitName = "config.arm64_v8a")

        val work = File(root, "work").apply { mkdirs() }
        val out = File(root, "out").apply { mkdirs() }
        val artifact = ClonePipeline(keyStore = { key }).run(
            source = ApkSource.DirectorySource(sourceDir),
            spec = CloneSpec("com.old", "com.old.clone", "Cloned", keepOriginalLabel = false),
            workDir = work,
            outDir = out,
            device = DeviceProfile(listOf("arm64-v8a"), sdk = 34, density = 420),
        )
        assertTrue("the fixture must read as a split set: $artifact", artifact is CloneArtifact.ApksArchive)

        val cache = File(root, "cache").apply { mkdirs() }
        val published = publishDurableArtifact(artifact, newDurableDir(cache)) as CloneArtifact.ApksArchive
        assertEquals("base + one split", 2, published.members.size)
        work.deleteRecursively() // exactly what realRun's finally does
        assertTrue("the scratch must really be gone", !work.exists())
        assertTrue(
            "R3-10: every durable member lives under cacheDir and survived the scratch: ${published.members}",
            published.members.all { it.isFile && it.parentFile?.parentFile == cache },
        )

        val expected = artifactInstallFacts(published)
        assertTrue("the durable base must carry an inspectable identity", expected != null)
        val installedMembers = mutableListOf<List<File>>()
        var installIntent: InstallIntent? = null
        val installed = object : InstalledAppsAdapter {
            override fun listInstalled() = listOf(AppEntry("Old", "com.old", isSplit = false, versionName = "7"))

            override fun packageFacts(packageName: String): InstalledPackageFacts =
                InstalledPackageFacts(expected!!.versionCode, expected.signerKeyId)
        }
        val installer = object : InstallAdapter {
            override fun install(
                members: List<File>,
                clonePackage: String,
                intent: InstallIntent,
                onResult: (InstallOutcome) -> Unit,
            ) {
                installedMembers += members
                installIntent = intent
                onResult(InstallOutcome.Success())
            }
        }
        val store = object : OutputStore {
            override fun keep(artifact: CloneArtifact): List<File> = listOf(
                when (artifact) {
                    is CloneArtifact.SingleApk -> artifact.file
                    is CloneArtifact.ApksArchive -> artifact.file
                },
            )

            override fun export(artifact: CloneArtifact, onResult: (ExportOutcome) -> Unit) =
                onResult(ExportOutcome.Exported)
        }
        val vm = CloneViewModel(
            saf = FakeSaf(),
            installedApps = installed,
            installAdapter = installer,
            output = store,
            runPipeline = { _, _, _, _ -> published }, // the realRun seam, after its durable publish
            ioDispatcher = Dispatchers.Unconfined,
            scope = CoroutineScope(Dispatchers.Unconfined),
        )
        vm.chooseInstalled(AppEntry("Old", "com.old", isSplit = false, versionName = "7"))
        vm.submit("com.old.clone", "Cloned", keepOriginalLabel = false)
        assertTrue("the run seam result reaches Done", vm.state is CloneState.Done)

        vm.install()

        assertEquals("both durable members reach the installer", 2, installedMembers.single().size)
        assertTrue(
            "the installer must get files that still exist after the scratch died: ${installedMembers.single()}",
            installedMembers.single().all { it.isFile },
        )
        assertEquals(InstallIntent.FreshInstall, installIntent)
        assertTrue("a matching reported success stays Done", vm.state is CloneState.Done)
    }

    // --- minimal AXML writer (core's test helpers are not on the app test classpath) ---

    private fun le(vararg values: Int): ByteArray = ByteArrayOutputStream().apply {
        values.forEach { v -> repeat(4) { write(v ushr (8 * it)) } }
    }.toByteArray()

    private fun chunk(type: Int, header: Int, body: ByteArray): ByteArray =
        le(type or (header shl 16), body.size + 8) + body

    private fun poolBytes(strings: List<String>): ByteArray {
        val data = ByteArrayOutputStream()
        val offsets = strings.map { s ->
            val offset = data.size()
            val bytes = s.toByteArray(Charsets.UTF_8)
            data.write(s.length)
            data.write(bytes.size)
            data.write(bytes)
            data.write(0)
            offset
        }
        while (data.size() % 4 != 0) data.write(0)
        return chunk(1, 28, le(strings.size, 0, 256, 28 + 4 * strings.size, 0) + le(*offsets.toIntArray()) + data.toByteArray())
    }

    private fun manifestBytes(packageName: String, versionCode: Int, split: String?): ByteArray {
        val pool = mutableListOf(
            "manifest", "package", packageName,
            "http://schemas.android.com/apk/res/android", "android",
            "uses-sdk", "minSdkVersion", "targetSdkVersion",
            "versionCode", "versionCodeMajor", "split", "isFeatureSplit",
            "configForSplit", "revisionCode", "requiredSplitTypes",
        )
        if (split != null) pool.add(split)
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
            add(intAttr(uri, "versionCode", versionCode))
            if (split != null) add(strAttr(-1, "split", split))
        }
        val usesSdkAttrs = listOf(intAttr(uri, "minSdkVersion", 24), intAttr(uri, "targetSdkVersion", 34))
        val content = poolBytes(pool) +
            node(0x100, le(idx("android"), uri)) +
            start(idx("manifest"), manifestAttrs) +
            start(idx("uses-sdk"), usesSdkAttrs) + end(idx("uses-sdk")) +
            end(idx("manifest")) +
            node(0x101, le(idx("android"), uri))
        return chunk(3, 8, content)
    }

    private fun zipOf(manifest: ByteArray): File = Files.createTempFile("r3-member", ".apk").toFile().apply {
        ZipOutputStream(outputStream()).use { out ->
            out.putNextEntry(ZipEntry("AndroidManifest.xml"))
            out.write(manifest)
            out.closeEntry()
        }
    }
}
