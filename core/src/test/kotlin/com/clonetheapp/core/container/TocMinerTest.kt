package com.clonetheapp.core.container

import com.clonetheapp.core.error.ErrorCode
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
    fun densityDpiVariantsPickTheBestDeviceMatch() {
        // Device is 420 dpi; bundletool's resource-density rule prefers the 480 variant over 160.
        val toc = syntheticToc(
            listOf(
                SyntheticVariant(
                    number = 0,
                    sdkMins = listOf(26),
                    densities = listOf(SyntheticDensity(dpi = 160)),
                    densityAlternatives = listOf(SyntheticDensity(dpi = 480)),
                    paths = listOf("mdpi.apk"),
                ),
                SyntheticVariant(
                    number = 1,
                    sdkMins = listOf(26),
                    densities = listOf(SyntheticDensity(dpi = 480)),
                    densityAlternatives = listOf(SyntheticDensity(dpi = 160)),
                    paths = listOf("xxhdpi.apk"),
                ),
            ),
        )
        assertEquals(listOf("xxhdpi.apk"), TocMiner.selectVariant(toc, DeviceProfile(listOf("arm64-v8a"), 35, 420)))
    }

    @Test
    fun loneDensityVariantMatchesAnyDevice() {
        // bundletool: the best density among values+alternatives is the only candidate, so a bundle
        // shipping just one density variant serves every device (bucket equality would reject this).
        val toc = syntheticToc(
            listOf(
                SyntheticVariant(
                    number = 0,
                    sdkMins = listOf(26),
                    densities = listOf(SyntheticDensity(dpi = 320)),
                    paths = listOf("xhdpi.apk"),
                ),
            ),
        )
        assertEquals(listOf("xhdpi.apk"), TocMiner.selectVariant(toc, DeviceProfile(listOf("arm64-v8a"), 35, 420)))
    }

    @Test
    fun densityAliasVariantsPickTheBestDeviceMatch() {
        // DensityAlias numbers from bundletool 1.18.3 targeting.proto: LDPI=2, XHDPI=6, XXHDPI=7.
        // The correct answer is the LOW variant number, so a wildcard alias cannot pass by rank.
        val toc = syntheticToc(
            listOf(
                SyntheticVariant(
                    number = 0,
                    sdkMins = listOf(26),
                    densities = listOf(SyntheticDensity(alias = 7)),
                    densityAlternatives = listOf(SyntheticDensity(alias = 2)),
                    paths = listOf("xxhdpi.apk"),
                ),
                SyntheticVariant(
                    number = 1,
                    sdkMins = listOf(26),
                    densities = listOf(SyntheticDensity(alias = 2)),
                    densityAlternatives = listOf(SyntheticDensity(alias = 7)),
                    paths = listOf("ldpi.apk"),
                ),
            ),
        )
        assertEquals(listOf("xxhdpi.apk"), TocMiner.selectVariant(toc, DeviceProfile(listOf("arm64-v8a"), 35, 420)))
    }

    @Test
    fun sdkAlternativesRespectTheBestMatch() {
        // Device 35 satisfies value 26, but alternative 29 is a strictly better match, so bundletool
        // hands this device the sibling variant: this one must not be selected.
        val toc = syntheticToc(
            listOf(
                SyntheticVariant(
                    number = 0,
                    sdkMins = listOf(26),
                    sdkAlternatives = listOf(29),
                    paths = listOf("low.apk"),
                ),
            ),
        )
        expectClone(ErrorCode.NO_COMPATIBLE_VARIANT) {
            TocMiner.selectVariant(toc, DeviceProfile(listOf("arm64-v8a"), 35, 420))
        }
    }

    @Test
    fun sdkAlternativesSelectByDeviceLevel() {
        val toc = syntheticToc(
            listOf(
                SyntheticVariant(
                    number = 0,
                    sdkMins = listOf(26),
                    sdkAlternatives = listOf(29),
                    paths = listOf("splits/base-master.apk"),
                ),
                SyntheticVariant(
                    number = 1,
                    sdkMins = listOf(29),
                    sdkAlternatives = listOf(26),
                    paths = listOf("splits/base-master_2.apk"),
                ),
            ),
        )
        val names = { paths: List<String> -> paths.map { it.substringAfterLast('/') } }
        assertEquals(listOf("base-master_2.apk"), names(TocMiner.selectVariant(toc, DeviceProfile(listOf("arm64-v8a"), 35, 420))))
        assertEquals(listOf("base-master.apk"), names(TocMiner.selectVariant(toc, DeviceProfile(listOf("armeabi-v7a"), 26, 320))))
    }

    @Test
    fun unsupportedVariantIsSkippedWhenPlainVariantMatches() {
        // The unsupported variant carries the higher variant number, so only eligibility (not
        // ranking) can make the plain one win.
        val toc = syntheticToc(
            listOf(
                SyntheticVariant(number = 0, sdkMins = listOf(26), paths = listOf("plain.apk")),
                SyntheticVariant(number = 1, sdkMins = listOf(26), tcf = true, paths = listOf("tcf.apk")),
            ),
        )
        assertEquals(listOf("plain.apk"), TocMiner.selectVariant(toc, DeviceProfile(listOf("arm64-v8a"), 35, 420)))
    }

    @Test
    fun sdkRuntimeVariantIsSkippedWhenPlainVariantMatches() {
        val toc = syntheticToc(
            listOf(
                SyntheticVariant(number = 0, sdkMins = listOf(26), paths = listOf("plain.apk")),
                SyntheticVariant(number = 1, sdkMins = listOf(26), requiresSdkRuntime = true, paths = listOf("runtime.apk")),
            ),
        )
        assertEquals(listOf("plain.apk"), TocMiner.selectVariant(toc, DeviceProfile(listOf("arm64-v8a"), 35, 420)))
    }

    @Test
    fun onlyUnsupportedVariantsAreUnsupportedTargeting() {
        val toc = syntheticToc(
            listOf(
                SyntheticVariant(number = 0, sdkMins = listOf(26), multiAbi = true, paths = listOf("multi.apk")),
                SyntheticVariant(number = 1, sdkMins = listOf(26), requiresSdkRuntime = true, paths = listOf("runtime.apk")),
            ),
        )
        expectClone(ErrorCode.UNSUPPORTED_TARGETING_OR_DELIVERY) {
            TocMiner.selectVariant(toc, DeviceProfile(listOf("arm64-v8a"), 35, 420))
        }
    }

    @Test
    fun emptyDeliveryListIsUnsupportedTargeting() {
        val toc = syntheticToc(
            listOf(SyntheticVariant(number = 0, sdkMins = listOf(26), delivery = null, paths = listOf("x.apk"))),
        )
        expectClone(ErrorCode.UNSUPPORTED_TARGETING_OR_DELIVERY) {
            TocMiner.selectVariant(toc, DeviceProfile(listOf("arm64-v8a"), 35, 420))
        }
    }
}
