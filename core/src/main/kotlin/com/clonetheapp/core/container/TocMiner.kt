package com.clonetheapp.core.container

import com.clonetheapp.core.error.CloneException
import com.clonetheapp.core.error.ErrorCode

/**
 * Selects the install-time variant for a device from bundletool's toc.pb
 * (BuildApksResult). A hand-rolled wire-format reader: bundletool never enters
 * the classpath, and only the fields that decision needs are decoded.
 *
 * Selection mirrors bundletool 1.18.3 device matching:
 * - sdkVersion: the value must fit the device, and no matching alternative with a
 *   higher minimum may exist (that alternative is the better match);
 * - abi: walked in the device's preference order; hitting a value wins, hitting an
 *   alternative first loses, and empty values mean "all but alternatives";
 * - screen density: the best density among value+alternatives under the Android
 *   resource rule must be one of the variant's values; alias and dpi both handled;
 * - per-variant eligibility: multi-ABI, texture-compression and SDK-runtime
 *   variants are skipped, not fatal, so a plain matching variant still wins;
 * - only INSTALL_TIME module deliveries are offline-installable, and an APK set
 *   that declares no delivery at all is rejected rather than assumed install-time;
 * - among eligible matches the highest sdk value wins, then the highest variant_number.
 */
internal object TocMiner {
    private val ABI_ALIAS = mapOf(
        "armeabi" to 1, "armeabi-v7a" to 2, "arm64-v8a" to 3,
        "x86" to 4, "x86_64" to 5, "mips" to 6, "mips64" to 7, "riscv64" to 8,
    )

    private const val DELIVERY_INSTALL_TIME = 1

    // framework density sentinels and the MDPI default used for an unset device density
    private const val DENSITY_MDPI = 160
    private const val DENSITY_ANY = 0xFFFE
    private const val DENSITY_NONE = 0xFFFF

    fun selectVariant(tocBytes: ByteArray, device: DeviceProfile): List<String> {
        val variants = try {
            parseToc(tocBytes)
        } catch (e: TocInvalid) {
            throw CloneException(ErrorCode.INVALID_TOC, detail = e.message)
        }
        if (variants.isEmpty()) throw CloneException(ErrorCode.INVALID_TOC, detail = "no variants in toc.pb")

        val matching = variants.filter { matches(it, device) }
        if (matching.isEmpty()) {
            throw CloneException(
                ErrorCode.NO_COMPATIBLE_VARIANT,
                detail = "no variant matches sdk ${device.sdk}, abis ${device.abis}, density ${device.density}",
            )
        }
        val eligible = matching.filter { unsupportedReason(it) == null }
        if (eligible.isEmpty()) {
            throw CloneException(
                ErrorCode.UNSUPPORTED_TARGETING_OR_DELIVERY,
                detail = unsupportedReason(matching.first()),
            )
        }
        val best = eligible.reduce { a, b -> if (rank(b) > rank(a)) b else a }
        return pathsOf(best)
    }

    private fun pathsOf(variant: Variant): List<String> {
        if (variant.paths.isEmpty()) {
            // ponytail: delivery-gated app modules only; upgrade = walk conditional_module targets.
            throw CloneException(
                ErrorCode.UNSUPPORTED_TARGETING_OR_DELIVERY,
                detail = "selected variant delivers no APKs (variant ${variant.number})",
            )
        }
        // Empty means the toc never declared a delivery type: not installable, not "install-time".
        if (variant.deliveries.isEmpty() || variant.deliveries.any { it != DELIVERY_INSTALL_TIME }) {
            throw CloneException(
                ErrorCode.UNSUPPORTED_TARGETING_OR_DELIVERY,
                detail = "selected variant has non-install-time delivery ${variant.deliveries}",
            )
        }
        return variant.paths
    }

    private fun unsupportedReason(variant: Variant): String? = when {
        variant.hasMultiAbi -> "variant ${variant.number} uses multi-ABI targeting"
        variant.hasTcf -> "variant ${variant.number} uses texture-compression targeting"
        variant.requiresSdkRuntime -> "variant ${variant.number} requires the SDK runtime"
        else -> null
    }

    private fun rank(variant: Variant): Long =
        ((variant.sdkMins.maxOrNull() ?: 0).toLong() shl 32) or (variant.number.toLong() and 0xFFFFFFFFL)

    private fun matches(variant: Variant, device: DeviceProfile): Boolean =
        matchesAbi(variant, device) && matchesSdk(variant, device) && matchesDensity(variant, device)

    private fun matchesAbi(variant: Variant, device: DeviceProfile): Boolean {
        if (variant.abis.isEmpty() && variant.abiAlternatives.isEmpty()) return true
        for (abi in device.abis) {
            val alias = ABI_ALIAS[abi] ?: continue
            if (alias in variant.abis) return true
            if (alias in variant.abiAlternatives) return false
        }
        return variant.abis.isEmpty()
    }

    private fun matchesSdk(variant: Variant, device: DeviceProfile): Boolean {
        if (variant.sdkMins.size > 1) {
            throw unsupported("variant ${variant.number} declares more than one sdk value")
        }
        val valueMin = variant.sdkMins.firstOrNull() ?: 0
        if (valueMin > device.sdk) return false
        return variant.sdkAlternatives.none { it <= device.sdk && it > valueMin }
    }

    private fun matchesDensity(variant: Variant, device: DeviceProfile): Boolean {
        val all = variant.densities + variant.densityAlternatives
        if (all.isEmpty()) return true
        val bestDpi = all.map { it.dpi() }.reduce { a, b -> if (compareDensity(a, b, device.density) >= 0) a else b }
        return variant.densities.any { it.dpi() == bestDpi }
    }

    /**
     * Android's density preference (bundletool ScreenDensityComparator): returns 1 when
     * [dpiA] is the better match for the device, -1 when [dpiB] is, 0 on equality.
     * "Scaling down is 2x better than scaling up" is the quadratic below.
     */
    private fun compareDensity(dpiA: Int, dpiB: Int, deviceDensity: Int): Int {
        if (dpiA == dpiB) return 0
        if (dpiA == DENSITY_ANY) return 1
        if (dpiB == DENSITY_ANY) return -1
        val desired = if (deviceDensity <= 0 || deviceDensity == DENSITY_ANY) DENSITY_MDPI else deviceDensity
        return if (dpiA > dpiB) -compareOrdered(dpiB, dpiA, desired) else compareOrdered(dpiA, dpiB, desired)
    }

    private fun compareOrdered(lowerDpi: Int, higherDpi: Int, desiredDpi: Int): Int {
        if (desiredDpi >= higherDpi) return -1
        if (desiredDpi <= lowerDpi) return 1
        return if (((2 * lowerDpi) - desiredDpi) * higherDpi > desiredDpi * desiredDpi) 1 else -1
    }

    /** DensityAlias values from bundletool 1.18.3 targeting.proto (TVDPI is 4, XXXHDPI is 8). */
    private fun aliasDpi(alias: Int): Int = when (alias) {
        0 -> 0 // DENSITY_UNSPECIFIED: framework default
        1 -> DENSITY_NONE // NODPI
        2 -> 120 // LDPI
        3 -> 160 // MDPI
        4 -> 213 // TVDPI
        5 -> 240 // HDPI
        6 -> 320 // XHDPI
        7 -> 480 // XXHDPI
        8 -> 640 // XXXHDPI
        else -> throw unsupported("unknown density alias $alias")
    }

    private fun unsupported(detail: String): CloneException =
        CloneException(ErrorCode.UNSUPPORTED_TARGETING_OR_DELIVERY, detail = detail)

    // ---- wire format -------------------------------------------------------

    private class TocInvalid(message: String) : Exception(message)

    private class Variant(
        val number: Int,
        val sdkMins: List<Int>,
        val sdkAlternatives: List<Int>,
        val abis: List<Int>,
        val abiAlternatives: List<Int>,
        val densities: List<Density>,
        val densityAlternatives: List<Density>,
        val hasMultiAbi: Boolean,
        val hasTcf: Boolean,
        val requiresSdkRuntime: Boolean,
        val deliveries: List<Int>,
        val paths: List<String>,
    )

    /** ScreenDensity oneof: exactly one of density_alias (1) or density_dpi (2). */
    private class Density(private val dpiValue: Int?, private val alias: Int?) {
        fun dpi(): Int = when {
            alias != null -> aliasDpi(alias)
            dpiValue != null -> dpiValue
            else -> 0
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
        var sdkAlternatives = emptyList<Int>()
        var abis = emptyList<Int>()
        var abiAlternatives = emptyList<Int>()
        var densities = emptyList<Density>()
        var densityAlternatives = emptyList<Density>()
        var hasMultiAbi = false
        var hasTcf = false
        var requiresSdkRuntime = false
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
                            tfield == 1 && twire == 2 -> {
                                val (values, alternatives) = parseSdkTargeting(targeting.bytesPayload())
                                sdkMins = values
                                sdkAlternatives = alternatives
                            }
                            tfield == 2 && twire == 2 -> {
                                val (values, alternatives) = parseAbiTargeting(targeting.bytesPayload())
                                abis = values
                                abiAlternatives = alternatives
                            }
                            tfield == 3 && twire == 2 -> {
                                val (values, alternatives) = parseDensityTargeting(targeting.bytesPayload())
                                densities = values
                                densityAlternatives = alternatives
                            }
                            tfield == 4 && twire == 2 -> {
                                hasMultiAbi = true
                                targeting.bytesPayload()
                            }
                            tfield == 5 && twire == 2 -> {
                                hasTcf = true
                                targeting.bytesPayload()
                            }
                            tfield == 6 && twire == 2 -> requiresSdkRuntime = parseSdkRuntime(targeting.bytesPayload())
                            else -> targeting.skip(twire)
                        }
                    }
                }
                field == 2 && wireType == 2 -> parseApkSet(wire.bytesPayload(), deliveries, paths)
                field == 3 && wireType == 0 -> number = wire.varint().toInt()
                else -> wire.skip(wireType)
            }
        }
        return Variant(
            number, sdkMins, sdkAlternatives, abis, abiAlternatives,
            densities, densityAlternatives, hasMultiAbi, hasTcf, requiresSdkRuntime, deliveries, paths,
        )
    }

    private fun parseSdkRuntime(payload: ByteArray): Boolean {
        val wire = Wire(payload)
        var required = false
        while (wire.has()) {
            val (field, wireType) = wire.tag()
            if (field == 1 && wireType == 0) required = wire.varint() != 0L else wire.skip(wireType)
        }
        return required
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
        var delivery = 0 // UNKNOWN_DELIVERY_TYPE when module_metadata omits the field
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

    private fun parseSdkTargeting(payload: ByteArray): Pair<List<Int>, List<Int>> {
        val wire = Wire(payload)
        val values = ArrayList<Int>()
        val alternatives = ArrayList<Int>()
        while (wire.has()) {
            val (field, wireType) = wire.tag()
            when {
                field == 1 && wireType == 2 -> values.add(parseSdkVersion(wire.bytesPayload()))
                field == 2 && wireType == 2 -> alternatives.add(parseSdkVersion(wire.bytesPayload()))
                else -> wire.skip(wireType)
            }
        }
        return values to alternatives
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

    private fun parseAbiTargeting(payload: ByteArray): Pair<List<Int>, List<Int>> {
        val wire = Wire(payload)
        val values = ArrayList<Int>()
        val alternatives = ArrayList<Int>()
        while (wire.has()) {
            val (field, wireType) = wire.tag()
            when {
                field == 1 && wireType == 2 -> values.add(parseAbi(wire.bytesPayload()))
                field == 2 && wireType == 2 -> alternatives.add(parseAbi(wire.bytesPayload()))
                else -> wire.skip(wireType)
            }
        }
        return values to alternatives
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

    private fun parseDensityTargeting(payload: ByteArray): Pair<List<Density>, List<Density>> {
        val wire = Wire(payload)
        val values = ArrayList<Density>()
        val alternatives = ArrayList<Density>()
        while (wire.has()) {
            val (field, wireType) = wire.tag()
            when {
                field == 1 && wireType == 2 -> values.add(parseDensity(wire.bytesPayload()))
                field == 2 && wireType == 2 -> alternatives.add(parseDensity(wire.bytesPayload()))
                else -> wire.skip(wireType)
            }
        }
        return values to alternatives
    }

    private fun parseDensity(payload: ByteArray): Density {
        val wire = Wire(payload)
        var dpi: Int? = null
        var alias: Int? = null
        while (wire.has()) {
            val (field, wireType) = wire.tag()
            when {
                field == 1 && wireType == 0 -> alias = wire.varint().toInt()
                field == 2 && wireType == 0 -> {
                    val raw = wire.varint()
                    if (raw > Int.MAX_VALUE) throw TocInvalid("density dpi out of range")
                    dpi = raw.toInt()
                }
                else -> wire.skip(wireType)
            }
        }
        return Density(dpi, alias)
    }
}
