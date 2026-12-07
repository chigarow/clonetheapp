package com.clonemyapp.core.container

import com.clonemyapp.core.error.CloneException
import com.clonemyapp.core.error.ErrorCode
import java.io.ByteArrayOutputStream

/**
 * Selects the install-time variant for a device from bundletool's toc.pb
 * (BuildApksResult). A hand-rolled wire-format reader: bundletool never enters
 * the classpath, and only the fields that decision needs are decoded.
 *
 * Selection, per the pinned device-spec semantics:
 * - ABIs are tried in the device's preference order (specific variant containing
 *   that ABI first), then ABI-neutral variants;
 * - a variant must satisfy every declared dimension (sdkVersion via value ranges,
 *   screen density as dpi/anydpi), and only INSTALL_TIME module deliveries are
 *   offline-installable;
 * - among matches, the highest max sdkVersion wins, then the highest
 *   variant_number (bundletool's priority ordering).
 */
internal object TocMiner {
    private val ABI_ALIAS = mapOf(
        "armeabi" to 1, "armeabi-v7a" to 2, "arm64-v8a" to 3,
        "x86" to 4, "x86_64" to 5, "mips" to 6, "mips64" to 7, "riscv64" to 8,
    )

    private const val DELIVERY_INSTALL_TIME = 1

    fun selectVariant(tocBytes: ByteArray, device: DeviceProfile): List<String> {
        val variants = try {
            parseToc(tocBytes)
        } catch (e: TocInvalid) {
            throw CloneException(ErrorCode.INVALID_TOC, detail = e.message)
        }
        if (variants.isEmpty()) throw CloneException(ErrorCode.INVALID_TOC, detail = "no variants in toc.pb")

        for (abi in device.abis) {
            val alias = ABI_ALIAS[abi] ?: continue
            val best = pick(variants, device, abiAlias = alias) ?: continue
            return pathsOf(best)
        }
        val neutral = pick(variants, device, abiAlias = null)
        if (neutral != null) return pathsOf(neutral)
        throw CloneException(
            ErrorCode.NO_COMPATIBLE_VARIANT,
            detail = "no variant matches sdk ${device.sdk}, abis ${device.abis}, density ${device.density}",
        )
    }

    private fun pathsOf(variant: Variant): List<String> {
        if (variant.paths.isEmpty()) {
            // ponytail: delivery-gated app modules only; upgrade = walk conditional_module targets.
            throw CloneException(
                ErrorCode.UNSUPPORTED_TARGETING_OR_DELIVERY,
                detail = "selected variant delivers no APKs (variant ${variant.number})",
            )
        }
        if (variant.deliveries.any { it != DELIVERY_INSTALL_TIME }) {
            throw CloneException(
                ErrorCode.UNSUPPORTED_TARGETING_OR_DELIVERY,
                detail = "selected variant has non-install-time delivery ${variant.deliveries}",
            )
        }
        return variant.paths
    }

    private fun pick(variants: List<Variant>, device: DeviceProfile, abiAlias: Int?): Variant? {
        var best: Variant? = null
        for (variant in variants) {
            if (!matches(variant, device, abiAlias)) continue
            if (variant.hasMultiAbi || variant.hasTcf) {
                // Unknown/day-one targeting dimensions are never guessed at.
                throw CloneException(
                    ErrorCode.UNSUPPORTED_TARGETING_OR_DELIVERY,
                    detail = "variant ${variant.number} uses unsupported targeting (multiAbi=${variant.hasMultiAbi}, tcf=${variant.hasTcf})",
                )
            }
            if (best == null || rank(variant) > rank(best)) best = variant
        }
        return best
    }

    private fun rank(variant: Variant): Long =
        ((variant.sdkMins.maxOrNull() ?: 0).toLong() shl 32) or (variant.number.toLong() and 0xFFFFFFFFL)

    private fun matches(variant: Variant, device: DeviceProfile, abiAlias: Int?): Boolean {
        if (abiAlias != null) {
            if (variant.abis.isEmpty() || abiAlias !in variant.abis) return false
        } else if (variant.abis.isNotEmpty()) {
            return false
        }
        if (variant.sdkMins.isNotEmpty() && variant.sdkMins.none { device.sdk >= it }) return false
        if (variant.densities.isNotEmpty() && variant.densities.none { it.matches(device.density) }) return false
        return true
    }

    // ---- wire format -------------------------------------------------------

    private class TocInvalid(message: String) : Exception(message)

    private class Variant(
        val number: Int,
        val sdkMins: List<Int>,
        val abis: List<Int>,
        val densities: List<Density>,
        val hasMultiAbi: Boolean,
        val hasTcf: Boolean,
        val deliveries: List<Int>,
        val paths: List<String>,
    )

    /** Density aliases follow bundletool's bucket mapping; the device spec fixes one dpi. */
    private class Density(private val dpi: Int, private val any: Boolean) {
        fun matches(deviceDensity: Int): Boolean = any || dpi <= 0 || bucket(dpi) == bucket(deviceDensity)

        companion object {
            private fun bucket(dpi: Int): Int = when {
                dpi <= 120 -> 2 // LDPI
                dpi <= 160 -> 3 // MDPI
                dpi <= 213 -> 4 // TVDPI
                dpi <= 240 -> 5 // HDPI
                dpi <= 320 -> 6 // XHDPI
                dpi <= 480 -> 7 // XXHDPI
                else -> 8 // XXXHDPI
            }
        }
    }

    private class Wire(private val bytes: ByteArray) {
        private var pos = 0

        fun has(): Boolean = pos < bytes.size

        fun varint(): Long {
            var result = 0L
            var shift = 0
            repeat(10) {
                if (pos >= bytes.size) throw TocInvalid("truncated varint")
                val b = bytes[pos++].toInt() and 0xFF
                if (shift == 63 && b > 1) throw TocInvalid("varint overflow")
                result = result or ((b and 0x7F).toLong() shl shift)
                if (b and 0x80 == 0) return result
                shift += 7
            }
            throw TocInvalid("varint longer than 10 bytes")
        }

        fun tag(): Pair<Int, Int> {
            val v = varint()
            val field = (v ushr 3).toInt()
            val wire = (v and 7).toInt()
            if (field <= 0) throw TocInvalid("zero field number")
            return field to wire
        }

        fun bytesPayload(): ByteArray {
            val len = varint()
            if (len < 0 || len > bytes.size - pos) throw TocInvalid("length $len exceeds remaining input")
            val slice = bytes.copyOfRange(pos, pos + len.toInt())
            pos += len.toInt()
            return slice
        }

        fun skip(wire: Int) {
            when (wire) {
                0 -> varint()
                1 -> advance(8)
                2 -> advance(varint())
                5 -> advance(4)
                else -> throw TocInvalid("unsupported wire type $wire")
            }
        }

        private fun advance(n: Long) {
            if (n < 0 || n > bytes.size - pos) throw TocInvalid("truncated field")
            pos += n.toInt()
        }
    }

    private fun parseToc(tocBytes: ByteArray): List<Variant> {
        val wire = Wire(tocBytes)
        val variants = ArrayList<Variant>()
        while (wire.has()) {
            val (field, wireType) = wire.tag()
            if (field == 1 && wireType == 2) {
                variants.add(parseVariant(wire.bytesPayload()))
            } else {
                wire.skip(wireType)
            }
        }
        return variants
    }

    private fun parseVariant(payload: ByteArray): Variant {
        val wire = Wire(payload)
        var number = 0
        var sdkMins = emptyList<Int>()
        var abis = emptyList<Int>()
        var densities = emptyList<Density>()
        var hasMultiAbi = false
        var hasTcf = false
        val deliveries = ArrayList<Int>()
        val paths = ArrayList<String>()
        while (wire.has()) {
            val (field, wireType) = wire.tag()
            when {
                field == 1 && wireType == 2 -> {
                    val targeting = Wire(wire.bytesPayload())
                    while (targeting.has()) {
                        val (tfield, twire) = targeting.tag()
                        when {
                            tfield == 1 && twire == 2 -> sdkMins = parseSdkMins(targeting.bytesPayload())
                            tfield == 2 && twire == 2 -> abis = parseAbis(targeting.bytesPayload())
                            tfield == 3 && twire == 2 -> densities = parseDensities(targeting.bytesPayload())
                            tfield == 4 && twire == 2 -> {
                                hasMultiAbi = true
                                targeting.bytesPayload()
                            }
                            tfield == 5 && twire == 2 -> {
                                hasTcf = true
                                targeting.bytesPayload()
                            }
                            else -> targeting.skip(twire)
                        }
                    }
                }
                field == 2 && wireType == 2 -> parseApkSet(wire.bytesPayload(), deliveries, paths)
                field == 3 && wireType == 0 -> number = wire.varint().toInt()
                else -> wire.skip(wireType)
            }
        }
        return Variant(number, sdkMins, abis, densities, hasMultiAbi, hasTcf, deliveries, paths)
    }

    private fun parseApkSet(payload: ByteArray, deliveries: MutableList<Int>, paths: MutableList<String>) {
        val wire = Wire(payload)
        while (wire.has()) {
            val (field, wireType) = wire.tag()
            when {
                field == 1 && wireType == 2 -> deliveries.add(parseDelivery(wire.bytesPayload()))
                field == 2 && wireType == 2 -> parseApkDescription(wire.bytesPayload(), paths)
                else -> wire.skip(wireType)
            }
        }
    }

    private fun parseDelivery(payload: ByteArray): Int {
        val wire = Wire(payload)
        var delivery = DELIVERY_INSTALL_TIME
        while (wire.has()) {
            val (field, wireType) = wire.tag()
            if (field == 6 && wireType == 0) delivery = wire.varint().toInt() else wire.skip(wireType)
        }
        return delivery
    }

    private fun parseApkDescription(payload: ByteArray, paths: MutableList<String>) {
        val wire = Wire(payload)
        var path: String? = null
        while (wire.has()) {
            val (field, wireType) = wire.tag()
            if (field == 2 && wireType == 2) path = String(wire.bytesPayload(), Charsets.UTF_8)
            else wire.skip(wireType)
        }
        path?.let { paths.add(it) }
    }

    private fun parseSdkMins(payload: ByteArray): List<Int> {
        val wire = Wire(payload)
        val mins = ArrayList<Int>()
        while (wire.has()) {
            val (field, wireType) = wire.tag()
            if (field == 1 && wireType == 2) mins.add(parseSdkVersion(wire.bytesPayload())) else wire.skip(wireType)
        }
        return mins
    }

    private fun parseSdkVersion(payload: ByteArray): Int {
        val wire = Wire(payload)
        var min = 0
        while (wire.has()) {
            val (field, wireType) = wire.tag()
            when {
                // Schema: SdkVersion.min is a google.protobuf.Int32Value message.
                field == 1 && wireType == 2 -> {
                    val wrapped = Wire(wire.bytesPayload())
                    while (wrapped.has()) {
                        val (wfield, wwire) = wrapped.tag()
                        if (wfield == 1 && wwire == 0) min = wrapped.varint().toInt() else wrapped.skip(wwire)
                    }
                }
                field == 1 && wireType == 0 -> min = wire.varint().toInt()
                else -> wire.skip(wireType)
            }
        }
        return min
    }

    private fun parseAbis(payload: ByteArray): List<Int> {
        val wire = Wire(payload)
        val abis = ArrayList<Int>()
        while (wire.has()) {
            val (field, wireType) = wire.tag()
            if (field == 1 && wireType == 2) abis.add(parseAbi(wire.bytesPayload())) else wire.skip(wireType)
        }
        return abis
    }

    private fun parseAbi(payload: ByteArray): Int {
        val wire = Wire(payload)
        var alias = 0
        while (wire.has()) {
            val (field, wireType) = wire.tag()
            if (field == 1 && wireType == 0) alias = wire.varint().toInt() else wire.skip(wireType)
        }
        return alias
    }

    private fun parseDensities(payload: ByteArray): List<Density> {
        val wire = Wire(payload)
        val densities = ArrayList<Density>()
        while (wire.has()) {
            val (field, wireType) = wire.tag()
            if (field == 1 && wireType == 2) densities.add(parseDensity(wire.bytesPayload())) else wire.skip(wireType)
        }
        return densities
    }

    private fun parseDensity(payload: ByteArray): Density {
        val wire = Wire(payload)
        var dpi = 0
        var any = false
        while (wire.has()) {
            val (field, wireType) = wire.tag()
            when {
                field == 1 && wireType == 0 -> any = wire.varint().toInt() == 1
                field == 2 && wireType == 0 -> dpi = wire.varint().toInt()
                else -> wire.skip(wireType)
            }
        }
        return Density(dpi, any)
    }
}
