package com.clonetheapp.core.container

import com.clonetheapp.core.error.CloneException
import com.clonetheapp.core.error.ErrorCode
import com.clonetheapp.core.zip.RebuildLimits
import com.clonetheapp.core.zip.noisy
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * Council B1 (task 14): a SAF pick's identity comes from the MANIFEST package,
 * never from the picked file name (the name is only the label fallback). The
 * miner must be typed fail-closed: no manifest -> INPUT_UNREADABLE, no filename
 * fallback. Fix round 2 (F1/F2): the miner shares the reader's layout dispatch
 * (every accepted layout, root-manifest-vs-flat precedence included), and the
 * nested-member scan is bounded + typed.
 */
class SourceIdentityTest {
    @get:Rule val temp = TemporaryFolder()

    private val device = DeviceProfile(listOf("arm64-v8a"), 35, 420)
    private val limits = RebuildLimits()

    private fun zip(name: String, entries: List<Pair<String, ByteArray>>): File =
        File(temp.root, name).also { buildZip(it, entries) }

    private fun pkg(file: File, limits: RebuildLimits = this.limits): String =
        containerManifestPackage(file, device, limits)

    @Test
    fun `container file named unlike the manifest yields the manifest package`() {
        val inner = zip("gen-base.apk", listOf("AndroidManifest.xml" to manifestBytes(packageName = "com.real.pkg")))
        val file = zip("Photos.apks", listOf("base.apk" to inner.readBytes()))
        assertEquals("com.real.pkg", pkg(file))
    }

    @Test
    fun `plain apk file named unlike the manifest yields the manifest package`() {
        val file = zip(
            "Photos.apk",
            listOf(
                "AndroidManifest.xml" to manifestBytes(packageName = "com.real.pkg"),
                "classes.dex" to byteArrayOf(0x64, 0x65, 0x78),
            ),
        )
        assertEquals("com.real.pkg", pkg(file))
    }

    @Test
    fun `nested member without a manifest falls through to the next top-level apk`() {
        val junk = zip("gen-junk.apk", listOf("junk.bin" to ByteArray(8)))
        val inner = zip("gen-base.apk", listOf("AndroidManifest.xml" to manifestBytes(packageName = "com.real.pkg")))
        val file = zip("Photos.apks", listOf("aaa junk.apk" to junk.readBytes(), "base.apk" to inner.readBytes()))
        assertEquals("com.real.pkg", pkg(file))
    }

    @Test
    fun `a container without any manifest is a typed unreadable, not a name`() {
        val file = zip("Photos.apks", listOf("junk.bin" to ByteArray(16)))
        expectClone(ErrorCode.INPUT_UNREADABLE, "Photos.apks") { pkg(file) }
    }

    @Test
    fun `an unreadable archive is typed, not a name`() {
        val file = File(temp.root, "Photos.apks").apply { writeBytes(byteArrayOf(1, 2, 3, 4)) }
        expectClone(ErrorCode.INPUT_UNREADABLE, "Photos.apks") { pkg(file) }
    }

    // --- Fix round 2, F1: the miner identifies every layout the reader accepts ---

    @Test
    fun `bundletool splits layout is identified`() {
        val file = File(temp.root, "Photos.apks").apply { writeBytes(bundletoolApksBytes(temp.newFolder())) }
        assertEquals("com.clonetheapp.fixture", pkg(file))
    }

    @Test
    fun `xapk members under a directory prefix are identified`() {
        val base = zip("gen-base.apk", listOf("AndroidManifest.xml" to manifestBytes(packageName = "com.real.pkg")))
        val config = zip("gen-config.apk", listOf("AndroidManifest.xml" to manifestBytes(packageName = "com.real.pkg", split = "config.en")))
        val manifest = """
            {"xapk_version":2,"package_name":"com.real.pkg","split_configs":["config.en"],
             "split_apks":[{"id":"base","file":"com.real.pkg/base.apk"},
                           {"id":"config.en","file":"com.real.pkg/config.en.apk"}]}
        """.trimIndent()
        val file = zip(
            "Photos.xapk",
            listOf(
                "manifest.json" to manifest.toByteArray(),
                "com.real.pkg/base.apk" to base.readBytes(),
                "com.real.pkg/config.en.apk" to config.readBytes(),
            ),
        )
        assertEquals("com.real.pkg", pkg(file))
    }

    @Test
    fun `flat set beats a root manifest, mirroring the reader precedence`() {
        val base = zip("gen-base.apk", listOf("AndroidManifest.xml" to manifestBytes(packageName = "com.real.pkg")))
        val config = zip("gen-config.apk", listOf("AndroidManifest.xml" to manifestBytes(packageName = "com.real.pkg", split = "config.en")))
        val file = zip(
            "Photos.apks",
            listOf(
                "AndroidManifest.xml" to manifestBytes(packageName = "com.wrong.root"),
                "base.apk" to base.readBytes(),
                "config.en.apk" to config.readBytes(),
            ),
        )
        assertEquals("com.real.pkg", pkg(file))
    }

    @Test
    fun `apkm info json layout is identified`() {
        val dir = temp.newFolder()
        val file = File(temp.root, "Photos.apkm").apply { writeBytes(apkmBytes(dir)) }
        assertEquals("com.clonetheapp.fixture", pkg(file))
    }

    // --- Fix round 2, F1: encrypted-container refusals propagate typed at pick ---

    @Test
    fun `encrypted archive refusal propagates from the shared dispatch`() {
        val inner = zip("gen-base.apk", listOf("AndroidManifest.xml" to manifestBytes()))
        val file = zip("Photos.apks", listOf("base.apk" to inner.readBytes()))
        flagEncrypted(file, "base.apk")
        expectClone(ErrorCode.ENCRYPTED_ARCHIVE_UNSUPPORTED, "base.apk") { pkg(file) }
    }

    // --- Fix round 2, F2: the nested scan is bounded, not an unbounded drain ---

    @Test
    fun `huge preceding member entry fails typed without draining`() {
        val huge = ByteArray(4 * 1024 * 1024).let { content ->
            zip("gen-base.apk", listOf("assets/junk.bin" to content, "AndroidManifest.xml" to manifestBytes(packageName = "com.real.pkg")))
        }
        val config = zip("gen-config.apk", listOf("AndroidManifest.xml" to manifestBytes(split = "config.en")))
        val file = zip("Photos.apks", listOf("base.apk" to huge.readBytes(), "config.en.apk" to config.readBytes()))
        expectClone(ErrorCode.ARCHIVE_LIMIT_EXCEEDED) {
            pkg(file, RebuildLimits(maxEntryBytes = 1L shl 20))
        }
    }

    // --- Fix round 3/5, A1: skipped entries drain under ONE shared scan limiter ---

    @Test
    fun `reader-valid archive with cap-under intermediate entries passes pick mining`() {
        // Noisy bytes: incompressible enough that the expansion-ratio cap (100x)
        // stays far from its bound; only the size caps are under test here.
        val junk = noisy(300 * 1024)
        // A1 (round 4): members are SIGNED with the shared fixture key, so the
        // reader's validation path (signature verification included) genuinely
        // accepts the archive; unsigned fixtures proved nothing about parity.
        val base = signedApk(
            File(temp.root, "gen-base.apk"),
            listOf(
                "assets/junk1.bin" to junk,
                "assets/junk2.bin" to junk,
                "AndroidManifest.xml" to manifestBytes(packageName = "com.real.pkg"),
            ),
        )
        val config = signedApk(
            File(temp.root, "gen-config.apk"),
            listOf("AndroidManifest.xml" to manifestBytes(packageName = "com.real.pkg", split = "config.en")),
        )
        // Two 300 KiB entries: each under the 512 KiB per-entry cap while their
        // 600 KiB sum stays under the 1 MiB aggregate cap. One shared limiter
        // enforces BOTH bounds; this fixture stays on the passing side of each.
        val file = zip("Photos.apks", listOf("base.apk" to base.readBytes(), "config.en.apk" to config.readBytes()))
        // Prove reader-valid on the same bytes before parity matters.
        val set = ContainerReader().open(ApkSource.FileSource(file), temp.newFolder(), device)
        assertEquals(ContainerKind.FLAT_APKS, set.kind)
        assertTrue(set.facts.all { it.packageName == "com.real.pkg" })
        assertEquals(
            "com.real.pkg",
            pkg(file, RebuildLimits(maxEntryBytes = 512L * 1024, maxTotalBytes = 1L shl 20)),
        )
        // Counter-assertion: the same cap-under entries exceed a tighter aggregate
        // cap, so the shared limiter rejects the walk.
        expectClone(ErrorCode.ARCHIVE_LIMIT_EXCEEDED) {
            pkg(file, RebuildLimits(maxEntryBytes = 512L * 1024, maxTotalBytes = 500L * 1024))
        }
    }

    @Test
    fun `skipped inner entries over the aggregate cap fail typed before the manifest`() {
        val junk = noisy(300 * 1024)
        val base = zip(
            "gen-base.apk",
            listOf(
                "assets/junk1.bin" to junk,
                "assets/junk2.bin" to junk,
                "assets/junk3.bin" to junk,
                "assets/junk4.bin" to junk,
                "AndroidManifest.xml" to manifestBytes(packageName = "com.real.pkg"),
            ),
        )
        val config = zip("gen-config.apk", listOf("AndroidManifest.xml" to manifestBytes(split = "config.en")))
        val file = zip("Photos.apks", listOf("base.apk" to base.readBytes(), "config.en.apk" to config.readBytes()))
        // Four 300 KiB entries: each under the 512 KiB per-entry cap, together over
        // the 1 MiB aggregate. A fresh limiter per entry would let all four through.
        expectClone(ErrorCode.ARCHIVE_LIMIT_EXCEEDED, "base.apk") {
            pkg(file, RebuildLimits(maxEntryBytes = 512L * 1024, maxTotalBytes = 1L shl 20))
        }
    }

    // --- Fix round 3, A2 (honed in round 4): the single-APK probe drain is capped ---

    /**
     * ponytail: ISOLATION CEILING — the probe and the miner walk the SAME
     * member bytes with the SAME [RebuildLimits] cap, so no fixture can make
     * the probe abort where the miner does not (removal of the probe cap is
     * masked by the miner's identical drain of identical data). Upgrade path:
     * give planLayout's probe its own cap knob (distinct from the member-drain
     * cap) and assert the failure carries the probe's knob — until a real
     * false-pass shows up, this test pins the typed abort and proves its
     * limiter origin instead. The direct probeSingleApkKind tests at the end
     * of this file bypass the miner, so they are NOT masked.
     */
    @Test
    fun `single apk probe with a huge first entry fails typed`() {
        val junk = ByteArray(2 * 1024 * 1024)
        val wrapper = zip(
            "gen-base.apk",
            listOf(
                "assets/junk.bin" to junk,
                "AndroidManifest.xml" to manifestBytes(packageName = "com.real.pkg"),
                "classes.dex" to byteArrayOf(0x64, 0x65, 0x78),
            ),
        )
        // Exactly one top-level apk and no root manifest: the probe path.
        val file = zip("Photos.apks", listOf("base.apk" to wrapper.readBytes()))
        // Counter-assertion: the abort surfaces from a BOUNDED DRAIN (the
        // limiter's per-entry message), not from some unrelated typed path.
        val e = runCatching { pkg(file, RebuildLimits(maxEntryBytes = 1L shl 20)) }.exceptionOrNull()
        assertTrue("typed limit failure expected", e is CloneException && e.code == ErrorCode.ARCHIVE_LIMIT_EXCEEDED)
        assertTrue(
            "abort must come from the bounded drain (limiter per-entry cap), got: ${(e as CloneException).detail}",
            e.detail.orEmpty().contains("per-entry limit"),
        )
    }

    @Test
    fun `single apk probe passes a cap-under wrapper`() {
        val junk = noisy(300 * 1024)
        val wrapper = zip(
            "gen-base.apk",
            listOf(
                "assets/junk.bin" to junk,
                "AndroidManifest.xml" to manifestBytes(packageName = "com.real.pkg"),
                "classes.dex" to byteArrayOf(0x64, 0x65, 0x78),
            ),
        )
        val file = zip("Photos.apks", listOf("base.apk" to wrapper.readBytes()))
        assertEquals("com.real.pkg", pkg(file, RebuildLimits(maxEntryBytes = 512L * 1024)))
    }

    @Test
    fun `single apk probe applies the aggregate cap across skipped entries`() {
        val junk = noisy(300 * 1024)
        val wrapper = zip(
            "gen-base.apk",
            listOf(
                "assets/junk1.bin" to junk,
                "assets/junk2.bin" to junk,
                "assets/junk3.bin" to junk,
                "assets/junk4.bin" to junk,
                "AndroidManifest.xml" to manifestBytes(packageName = "com.real.pkg"),
            ),
        )
        // One top-level apk and no root manifest: the probe drains these entries
        // before the miner ever sees the member. Shared limiter, aggregate over.
        val file = zip("Photos.apks", listOf("base.apk" to wrapper.readBytes()))
        expectClone(ErrorCode.ARCHIVE_LIMIT_EXCEEDED, "base.apk") {
            pkg(file, RebuildLimits(maxEntryBytes = 512L * 1024, maxTotalBytes = 1L shl 20))
        }
    }

    // --- Fix round 6, C1: skipped entries also end under the expansion-ratio cap ---

    @Test
    fun `skipped member entries enforce the expansion ratio before the manifest`() {
        val base = zip(
            "gen-base.apk",
            listOf(
                "assets/zeros.bin" to ByteArray(1024 * 1024),
                "AndroidManifest.xml" to manifestBytes(packageName = "com.real.pkg"),
            ),
        )
        val config = zip("gen-config.apk", listOf("AndroidManifest.xml" to manifestBytes(packageName = "com.real.pkg", split = "config.en")))
        val file = zip("Photos.apks", listOf("base.apk" to base.readBytes(), "config.en.apk" to config.readBytes()))
        // Two top-level apks resolve FLAT, so NO probe runs: the miner's own drain
        // must end the entry and fail on the ratio (default maxExpansionRatio = 100).
        val failure = expectClone(ErrorCode.ARCHIVE_LIMIT_EXCEEDED, "base.apk") { pkg(file) }
        assertTrue("ratio abort expected, got: ${failure.detail}", failure.detail.orEmpty().contains("ratio limit"))
    }

    @Test
    fun `single apk probe enforces the expansion ratio on skipped entries`() {
        val wrapper = zip(
            "gen-base.apk",
            listOf(
                "assets/zeros.bin" to ByteArray(1024 * 1024),
                "AndroidManifest.xml" to manifestBytes(packageName = "com.real.pkg"),
            ),
        )
        val file = zip("Photos.apks", listOf("base.apk" to wrapper.readBytes()))
        // Direct probe call: the miner never runs, so no identical miner limiter
        // can mask a missing probe endEntry.
        val failure = expectClone(ErrorCode.ARCHIVE_LIMIT_EXCEEDED, "base.apk") {
            probeSingleApkKind(file, "base.apk")
        }
        assertTrue("ratio abort expected, got: ${failure.detail}", failure.detail.orEmpty().contains("ratio limit"))
    }

    @Test
    fun `single apk probe enforces the entry cap on skipped entries`() {
        val wrapper = zip(
            "gen-base.apk",
            listOf(
                "assets/junk1.bin" to ByteArray(8),
                "assets/junk2.bin" to ByteArray(8),
                "assets/junk3.bin" to ByteArray(8),
                "assets/junk4.bin" to ByteArray(8),
                "AndroidManifest.xml" to manifestBytes(packageName = "com.real.pkg"),
            ),
        )
        val file = zip("Photos.apks", listOf("base.apk" to wrapper.readBytes()))
        // Direct probe call, probe-only read: four skipped entries with maxEntries = 3.
        val failure = expectClone(ErrorCode.ARCHIVE_LIMIT_EXCEEDED, "base.apk") {
            probeSingleApkKind(file, "base.apk", RebuildLimits(maxEntries = 3))
        }
        assertTrue("entry abort expected, got: ${failure.detail}", failure.detail.orEmpty().contains("entry limit"))
    }
}
