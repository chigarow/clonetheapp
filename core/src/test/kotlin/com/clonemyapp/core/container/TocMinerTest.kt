package com.clonemyapp.core.container

import com.clonemyapp.core.error.ErrorCode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.zip.ZipInputStream

class TocMinerTest {
    /** toc.pb straight out of the committed real .apks fixture. */
    private fun fixtureToc(): ByteArray {
        val url = checkNotNull(javaClass.getResource("/bundletool-fixture.apks")) { "fixture missing" }
        return url.openStream().use { input ->
            ZipInputStream(input).use { zip ->
                var entry = zip.nextEntry
                while (entry != null) {
                    if (entry.name == "toc.pb") return@use zip.readBytes()
                    entry = zip.nextEntry
                }
                error("toc.pb missing from fixture")
            }
        }
    }

    /** The `paths` fenced block under the section whose heading contains [header]. */
    private fun pathsFor(header: String): List<String> {
        val text = javaClass.getResource("/bundletool-fixture-expected.md")!!.readText()
        val section = text.split("## ").first { header in it }
        val block = Regex("```text\\n(.*?)```", RegexOption.DOT_MATCHES_ALL)
            .find(section)?.groupValues?.get(1) ?: error("no paths block for $header")
        return block.lines().map { it.trim() }.filter { it.isNotEmpty() }
    }

    @Test
    fun fixtureSelectsBundletoolPathsForBothProfiles() {
        val toc = fixtureToc()
        val arm64 = TocMiner.selectVariant(toc, DeviceProfile(listOf("arm64-v8a"), 35, 420))
        assertEquals(pathsFor("arm64-v8a"), arm64.map { it.substringAfterLast('/') })
        val v7a = TocMiner.selectVariant(toc, DeviceProfile(listOf("armeabi-v7a"), 26, 320))
        assertEquals(pathsFor("armeabi-v7a"), v7a.map { it.substringAfterLast('/') })
    }

    @Test
    fun garbageTocIsInvalidToc() {
        expectClone(ErrorCode.INVALID_TOC) {
            TocMiner.selectVariant(byteArrayOf(0xFF.toByte(), 0xFF.toByte()), DeviceProfile(listOf("arm64-v8a"), 35, 420))
        }
        expectClone(ErrorCode.INVALID_TOC) {
            TocMiner.selectVariant(ByteArray(0), DeviceProfile(listOf("arm64-v8a"), 35, 420))
        }
    }

    @Test
    fun absentAbiYieldsNoCompatibleVariant() {
        val toc = syntheticToc(
            listOf(SyntheticVariant(number = 0, abis = listOf(4), sdkMins = listOf(26), paths = listOf("x.apk"))),
        )
        expectClone(ErrorCode.NO_COMPATIBLE_VARIANT) {
            TocMiner.selectVariant(toc, DeviceProfile(listOf("arm64-v8a"), 35, 420))
        }
    }

    @Test
    fun onDemandDeliveryIsUnsupportedTargeting() {
        val toc = syntheticToc(
            listOf(SyntheticVariant(number = 0, sdkMins = listOf(26), delivery = 3, paths = listOf("x.apk"))),
        )
        expectClone(ErrorCode.UNSUPPORTED_TARGETING_OR_DELIVERY) {
            TocMiner.selectVariant(toc, DeviceProfile(listOf("arm64-v8a"), 35, 420))
        }
    }

    @Test
    fun unknownTcfTargetingIsUnsupported() {
        val toc = syntheticToc(
            listOf(SyntheticVariant(number = 0, sdkMins = listOf(26), tcf = true, paths = listOf("x.apk"))),
        )
        expectClone(ErrorCode.UNSUPPORTED_TARGETING_OR_DELIVERY) {
            TocMiner.selectVariant(toc, DeviceProfile(listOf("arm64-v8a"), 35, 420))
        }
    }

    @Test
    fun densityMatchesByBucketNotExactDpi() {
        // Device is 420 dpi (XXHDPI); the bundle carries XHDPI and XXHDPI variants.
        val toc = syntheticToc(
            listOf(
                SyntheticVariant(number = 0, sdkMins = listOf(26), dpiValues = listOf(320), paths = listOf("xhdpi.apk")),
                SyntheticVariant(number = 1, sdkMins = listOf(26), dpiValues = listOf(480), paths = listOf("xxhdpi.apk")),
            ),
        )
        val paths = TocMiner.selectVariant(toc, DeviceProfile(listOf("arm64-v8a"), 35, 420))
        assertEquals(listOf("xxhdpi.apk"), paths)
    }
}
