package com.clonemyapp.core.container

import com.clonemyapp.core.error.CloneException
import com.clonemyapp.core.error.ErrorCode
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.Random

/**
 * Fuzz hardening at the reader boundary: deliberate truncations and seeded byte
 * flips (plus hand-built malformed archives) must end in either a fully
 * validated [ApkSet] or a typed [CloneException]. Every call is bounded: inputs
 * stay small, and a single open may not exceed 2 seconds.
 */
class TruncationFuzzTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val device = DeviceProfile(listOf("arm64-v8a"), 35, 420)
    private val seeds = listOf(0x5EEDL, 0x0C0FFEEL, 0x20261207L, 777L, 42424242L)

    /** Small synthetic containers, one per format; flips and truncations sample them. */
    private val smallFixtures: Map<String, ByteArray> by lazy {
        mapOf(
            "plain.apk" to signedApk(
                File(tmp.root, "fz-plain.apk"),
                listOf("AndroidManifest.xml" to manifestBytes(), "classes.dex" to byteArrayOf(1, 2, 3)),
            ).readBytes(),
            "xapk" to xapkBytes(tmp.root),
            "apkm" to apkmBytes(tmp.root),
            "bundletool.apks" to bundletoolApksBytes(tmp.root),
        )
    }

    private fun write(name: String, bytes: ByteArray): File {
        val file = File(tmp.newFolder(), name)
        file.writeBytes(bytes)
        return file
    }

    /** Runs one open with the fuzz contract; returns the typed failure or null on clean accept. */
    private fun openBounded(label: String, bytes: ByteArray): CloneException? {
        val file = write(label, bytes)
        val started = System.nanoTime()
        val result = try {
            ContainerReader().open(ApkSource.FileSource(file), tmp.newFolder(), device)
            null
        } catch (e: CloneException) {
            e
        } catch (t: Throwable) {
            fail("$label escaped the reader boundary: ${t.javaClass.name}: ${t.message}")
            null
        }
        val millis = (System.nanoTime() - started) / 1_000_000
        assertTrue("$label took ${millis}ms (limit 2000)", millis < 2000)
        return result
    }

    @Test
    fun deliberateTruncationsAlwaysFailTyped() {
        val real = checkNotNull(javaClass.getResource("/bundletool-fixture.apks")) { "fixture missing" }.readBytes()
        val fixtures = smallFixtures + ("real-bundletool.apks" to real)
        for ((name, bytes) in fixtures) {
            for (percent in listOf(10, 30, 50, 90)) {
                val cut = bytes.copyOf(bytes.size * percent / 100)
                val failure = openBounded("$name@$percent%", cut)
                    ?: run {
                        fail("$name truncated to $percent% was accepted as a valid container")
                        error("unreachable")
                    }
                check(failure.code.name.isNotEmpty()) { "code missing" }
            }
        }
    }

    @Test
    fun seededByteFlipsYieldValidSetOrTypedFailureOnly() {
        val random = Random(seeds.first())
        for (seed in seeds) {
            random.setSeed(seed)
            for ((name, bytes) in smallFixtures) {
                repeat(15) { round ->
                    val mutated = flip(bytes, random)
                    openBounded("$name#seed$seed-$round", mutated)
                }
            }
        }
    }

    /** Same contract, but the typed failure is rethrown for exact-code assertions. */
    private fun openThrowing(label: String, bytes: ByteArray) {
        openBounded(label, bytes)?.let { throw it }
    }

    @Test
    fun malformedHandBuiltInputsAreTyped() {
        expectClone(ErrorCode.CORRUPT_ARCHIVE) {
            openThrowing("empty", ByteArray(0))
        }
        expectClone(ErrorCode.CORRUPT_ARCHIVE) {
            openThrowing("random", ByteArray(64) { (it * 31 + 7).toByte() })
        }
        expectClone(ErrorCode.UNKNOWN_CONTAINER_LAYOUT) {
            openThrowing("eocd-only", byteArrayOf(0x50, 0x4B, 5, 6) + ByteArray(18))
        }
        expectClone(ErrorCode.UNSAFE_ARCHIVE_PATH) {
            val evil = File(tmp.root, "evil.zip")
            buildZip(evil, listOf("../escape.apk" to byteArrayOf(1)))
            openThrowing("unsafe-path", evil.readBytes())
        }
        // A zip that carries a garbage AndroidManifest.xml is a typed failure, never a crash.
        val garbageManifest = File(tmp.root, "garbage-manifest.apk")
        buildZip(garbageManifest, listOf("AndroidManifest.xml" to ByteArray(100) { 0x41 }))
        val code = openBounded("garbage-manifest", garbageManifest.readBytes())?.code
            ?: run { fail("garbage manifest was accepted"); error("unreachable") }
        assertTrue(
            "unexpected code $code",
            code in setOf(ErrorCode.MALFORMED_AXML, ErrorCode.INVALID_APK, ErrorCode.INVALID_SOURCE_SIGNATURE),
        )
    }

    /** Bounded mutation: flip 1..16 bytes, never grow the input. */
    private fun flip(bytes: ByteArray, random: Random): ByteArray {
        val copy = bytes.copyOf()
        if (copy.isEmpty()) return copy
        repeat(1 + random.nextInt(16)) {
            val at = random.nextInt(copy.size)
            copy[at] = (copy[at].toInt() xor (1 shl random.nextInt(8))).toByte()
        }
        return copy
    }
}
