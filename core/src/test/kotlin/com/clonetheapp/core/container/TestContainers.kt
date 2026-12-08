package com.clonetheapp.core.container

import com.android.apksig.ApkSigner
import com.clonetheapp.core.axml.chunk
import com.clonetheapp.core.axml.le
import com.clonetheapp.core.axml.poolBytes
import com.clonetheapp.core.error.CloneException
import com.clonetheapp.core.error.ErrorCode
import com.clonetheapp.core.keys.CloneKeyHandle
import com.clonetheapp.core.keys.CloneKeyStore
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.RandomAccessFile
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows

/** One signing identity for every synthetic fixture; no keytool, one key per machine. */
internal object FixtureKeys {
    val handle: CloneKeyHandle by lazy {
        CloneKeyStore.loadOrCreate(File(System.getProperty("java.io.tmpdir"), "clonetheapp-fixture-keys"))
    }
}

/**
 * Hand-built binary AndroidManifest.xml covering the attributes MemberInspector reads.
 * Layout mirrors TestAxmlWriter: headerSize-16 nodes, headerSize-28 string pool,
 * no resource map (AxmlDocument accepts its absence).
 */
internal fun manifestBytes(
    packageName: String = "com.clonetheapp.fixture",
    versionCode: Int = 1,
    versionCodeMajor: Int? = null,
    minSdk: Int? = null,
    targetSdk: Int? = null,
    usesSdk: Boolean = minSdk != null || targetSdk != null,
    split: String? = null,
    isFeatureSplit: Boolean = false,
    configForSplit: String? = null,
    revisionCode: Int? = null,
    requiredSplitTypes: String? = null,
): ByteArray {
    val pool = mutableListOf(
        "manifest", "package", packageName,
        "http://schemas.android.com/apk/res/android", "android",
        "uses-sdk", "minSdkVersion", "targetSdkVersion",
        "versionCode", "versionCodeMajor", "split", "isFeatureSplit",
        "configForSplit", "revisionCode", "requiredSplitTypes",
    )
    for (value in listOf(split, configForSplit, requiredSplitTypes)) {
        if (value != null && value !in pool) pool.add(value)
    }
    fun idx(s: String): Int = pool.indexOf(s).also { check(it >= 0) { "pool missing $s" } }
    fun node(type: Int, body: ByteArray) = chunk(type, 16, le(1, -1) + body)
    fun start(name: Int, attrs: List<ByteArray>) = node(
        0x102, le(-1, name) + le(20 or (20 shl 16), attrs.size, 0) +
            attrs.fold(byteArrayOf()) { acc, b -> acc + b },
    )
    fun end(name: Int) = node(0x103, le(-1, name))
    fun strAttr(ns: Int, name: String, value: String): ByteArray {
        val v = if (value in pool) idx(value) else pool.add(value).let { idx(value) }
        return le(ns, idx(name), v, 8 or (3 shl 24), v)
    }
    fun intAttr(ns: Int, name: String, value: Int) = le(ns, idx(name), -1, 8 or (0x10 shl 24), value)
    fun boolAttr(ns: Int, name: String, value: Boolean) =
        le(ns, idx(name), -1, 8 or (0x12 shl 24), if (value) 1 else 0)

    val uri = idx("http://schemas.android.com/apk/res/android")
    val manifestAttrs = buildList {
        add(strAttr(-1, "package", packageName))
        add(intAttr(uri, "versionCode", versionCode))
        if (versionCodeMajor != null) add(intAttr(uri, "versionCodeMajor", versionCodeMajor))
        if (split != null) add(strAttr(-1, "split", split))
        if (isFeatureSplit) add(boolAttr(uri, "isFeatureSplit", true))
        if (configForSplit != null) add(strAttr(-1, "configForSplit", configForSplit))
        if (revisionCode != null) add(intAttr(uri, "revisionCode", revisionCode))
        if (requiredSplitTypes != null) add(strAttr(uri, "requiredSplitTypes", requiredSplitTypes))
    }
    val usesSdkAttrs = buildList {
        if (minSdk != null) add(intAttr(uri, "minSdkVersion", minSdk))
        if (targetSdk != null) add(intAttr(uri, "targetSdkVersion", targetSdk))
    }
    val content = poolBytes(pool) +
        node(0x100, le(idx("android"), uri)) +
        start(idx("manifest"), manifestAttrs) +
        (if (usesSdk) start(idx("uses-sdk"), usesSdkAttrs) + end(idx("uses-sdk")) else ByteArray(0)) +
        end(idx("manifest")) +
        node(0x101, le(idx("android"), uri))
    return chunk(3, 8, content)
}

internal fun buildZip(file: File, entries: List<Pair<String, ByteArray>>) {
    file.parentFile?.mkdirs()
    ZipOutputStream(file.outputStream()).use { out ->
        for ((name, bytes) in entries) {
            out.putNextEntry(ZipEntry(name))
            out.write(bytes)
            out.closeEntry()
        }
    }
}

/** Signs with the shared fixture key: v2+v3 only, so an unsigned input stays detectable. */
internal fun signFixture(input: File, output: File) {
    val handle = FixtureKeys.handle
    val signer = ApkSigner.SignerConfig.Builder("fixture", handle.privateKey, listOf(handle.certificate)).build()
    ApkSigner.Builder(listOf(signer))
        .setInputApk(input)
        .setOutputApk(output)
        .setMinSdkVersion(24)
        .setV1SigningEnabled(false)
        .setV2SigningEnabled(true)
        .setV3SigningEnabled(true)
        .setV4SigningEnabled(false)
        .build()
        .sign()
}

internal fun signedApk(file: File, entries: List<Pair<String, ByteArray>>): File {
    val unsigned = File(file.parentFile, file.name + ".unsigned")
    buildZip(unsigned, entries)
    signFixture(unsigned, file)
    unsigned.delete()
    return file
}

internal fun plainApk(file: File, manifest: ByteArray = manifestBytes()): File =
    signedApk(file, listOf("AndroidManifest.xml" to manifest, "classes.dex" to byteArrayOf(0x64, 0x65, 0x78)))

/** Signed copy of the retained aapt2 golden.apk; the resource itself is never modified. */
internal fun signedGolden(target: File): File {
    val resource = checkNotNull(ContainerReader::class.java.getResource("/golden/golden.apk")) { "golden.apk missing" }
    val unsigned = File(target.parentFile, "golden.unsigned.apk")
    unsigned.writeBytes(resource.readBytes())
    signFixture(unsigned, target)
    unsigned.delete()
    return target
}

/** Sets the central-directory (and local-header) encryption flag on one entry. */
internal fun flagEncrypted(file: File, entryName: String) {
    RandomAccessFile(file, "rw").use { raf ->
        fun u16(at: Long): Int {
            raf.seek(at)
            return raf.readUnsignedByte() or (raf.readUnsignedByte() shl 8)
        }
        fun u32(at: Long): Long {
            raf.seek(at)
            var v = 0L
            repeat(4) { v = v or (raf.readUnsignedByte().toLong() shl (8 * it)) }
            return v
        }
        val len = raf.length()
        var eocd = -1L
        var i = len - 22
        val stop = maxOf(0L, len - 65557L)
        while (i >= stop) {
            if (u32(i) == 0x06054b50L && i + 22 + u16(i + 20) == len) {
                eocd = i
                break
            }
            i--
        }
        check(eocd >= 0) { "EOCD not found" }
        val count = u16(eocd + 10)
        var at = u32(eocd + 16)
        repeat(count) {
            check(u32(at) == 0x02014b50L) { "central record missing" }
            val nameLen = u16(at + 28)
            val extraLen = u16(at + 30)
            val commentLen = u16(at + 32)
            raf.seek(at + 46)
            val nameBytes = ByteArray(nameLen)
            raf.readFully(nameBytes)
            if (String(nameBytes, Charsets.UTF_8) == entryName) {
                fun patch(at: Long) {
                    val flags = u16(at)
                    raf.seek(at)
                    raf.write((flags or 1) and 0xFF)
                    raf.write(((flags or 1) shr 8) and 0xFF)
                }
                patch(at + 8)
                patch(u32(at + 42) + 6)
                return
            }
            at += 46 + nameLen + extraLen + commentLen
        }
        error("entry $entryName not found")
    }
}

/** Asserts a CloneException with the exact code (and member when given). */
internal fun expectClone(code: ErrorCode, member: String? = null, block: () -> Unit): CloneException {
    val e = assertThrows(CloneException::class.java) { block() }
    assertEquals(code, e.code)
    if (member != null) assertEquals(member, e.member)
    return e
}

/** Wire-format helpers for hand-building toc.pb fixtures (BuildApksResult subset). */internal object Pb {
    fun v(value: Long): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        var u = value
        while (true) {
            val b = (u and 0x7F).toInt()
            u = u ushr 7
            if (u == 0L) {
                out.write(b)
                return out.toByteArray()
            }
            out.write(b or 0x80)
        }
    }

    fun varintField(field: Int, value: Long): ByteArray = v(field.toLong() shl 3) + v(value)

    fun bytesField(field: Int, payload: ByteArray): ByteArray =
        v((field.toLong() shl 3) or 2) + v(payload.size.toLong()) + payload

    fun stringField(field: Int, value: String): ByteArray = bytesField(field, value.toByteArray())

    fun concat(parts: List<ByteArray>): ByteArray = parts.fold(byteArrayOf()) { acc, b -> acc + b }
}

internal data class SyntheticVariant(
    val number: Int? = null,
    val sdkMins: List<Int> = emptyList(),
    val sdkAlternatives: List<Int> = emptyList(),
    val abis: List<Int> = emptyList(),
    val abiAlternatives: List<Int> = emptyList(),
    val densities: List<SyntheticDensity> = emptyList(),
    val densityAlternatives: List<SyntheticDensity> = emptyList(),
    val tcf: Boolean = false,
    val multiAbi: Boolean = false,
    val requiresSdkRuntime: Boolean = false,
    /** null omits module_metadata entirely (an APK set that declares no delivery). */
    val delivery: Int? = 1,
    val paths: List<String>,
)

/** ScreenDensity oneof: exactly one of density_dpi (field 2) or density_alias (field 1). */
internal data class SyntheticDensity(val dpi: Int? = null, val alias: Int? = null)

/** One BuildApksResult with the given variants (field 1 repeated). */
internal fun syntheticToc(variants: List<SyntheticVariant>): ByteArray =
    Pb.concat(variants.map { Pb.bytesField(1, encodeVariant(it)) })

private fun sdkVersionMessage(min: Int): ByteArray = Pb.bytesField(1, Pb.varintField(1, min.toLong()))

private fun densityMessage(d: SyntheticDensity): ByteArray = when {
    d.alias != null -> Pb.varintField(1, d.alias.toLong())
    d.dpi != null -> Pb.varintField(2, d.dpi.toLong())
    else -> byteArrayOf()
}

private fun encodeVariant(v: SyntheticVariant): ByteArray {
    val sdkValues = v.sdkMins.map { Pb.bytesField(1, sdkVersionMessage(it)) }
    val sdkAlts = v.sdkAlternatives.map { Pb.bytesField(2, sdkVersionMessage(it)) }
    val abiValues = v.abis.map { Pb.bytesField(1, Pb.varintField(1, it.toLong())) }
    val abiAlts = v.abiAlternatives.map { Pb.bytesField(2, Pb.varintField(1, it.toLong())) }
    val densityValues = v.densities.map { Pb.bytesField(1, densityMessage(it)) }
    val densityAlts = v.densityAlternatives.map { Pb.bytesField(2, densityMessage(it)) }
    val targeting = Pb.bytesField(
        1,
        Pb.concat(
            listOfNotNull(
                if (sdkValues.isNotEmpty() || sdkAlts.isNotEmpty()) {
                    Pb.bytesField(1, Pb.concat(sdkValues + sdkAlts))
                } else {
                    null
                },
                if (abiValues.isNotEmpty() || abiAlts.isNotEmpty()) {
                    Pb.bytesField(2, Pb.concat(abiValues + abiAlts))
                } else {
                    null
                },
                if (densityValues.isNotEmpty() || densityAlts.isNotEmpty()) {
                    Pb.bytesField(3, Pb.concat(densityValues + densityAlts))
                } else {
                    null
                },
                if (v.multiAbi) Pb.bytesField(4, byteArrayOf()) else null,
                if (v.tcf) Pb.bytesField(5, Pb.varintField(1, 1)) else null,
                if (v.requiresSdkRuntime) Pb.bytesField(6, Pb.varintField(1, 1)) else null,
            ),
        ),
    )
    val moduleMetadata = v.delivery?.let { Pb.bytesField(1, Pb.varintField(6, it.toLong())) } ?: byteArrayOf()
    val descriptions = Pb.concat(v.paths.map { Pb.bytesField(2, Pb.stringField(2, it)) })
    val apkSet = Pb.bytesField(2, moduleMetadata + descriptions)
    val number = v.number?.let { Pb.varintField(3, it.toLong()) } ?: byteArrayOf()
    return targeting + apkSet + number
}

/** A schema-valid XAPK (base + one config split) as raw bytes. */
internal fun xapkBytes(dir: File): ByteArray {
    val base = plainApk(File(dir, "gen-xapk-base.apk"))
    val config = plainApk(File(dir, "gen-xapk-config.apk"), manifestBytes(split = "config.en"))
    val manifest = """
        {"xapk_version":2,"package_name":"com.clonetheapp.fixture","split_configs":["config.en"],
         "split_apks":[{"id":"base","file":"base.apk"},{"id":"config.en","file":"config.en.apk"}]}
    """.trimIndent()
    val out = File(dir, "gen.xapk")
    buildZip(out, listOf("manifest.json" to manifest.toByteArray(), "base.apk" to base.readBytes(), "config.en.apk" to config.readBytes()))
    return out.readBytes()
}

/** A schema-valid APKM (base + one config split) as raw bytes. */
internal fun apkmBytes(dir: File): ByteArray {
    val base = plainApk(File(dir, "gen-apkm-base.apk"))
    val config = plainApk(File(dir, "gen-apkm-config.apk"), manifestBytes(split = "config.en"))
    val info = """{"splitApks":[{"id":"base","file":"base.apk"},{"id":"config.en","file":"config.en.apk"}]}"""
    val out = File(dir, "gen.apkm")
    buildZip(out, listOf("info.json" to info.toByteArray(), "base.apk" to base.readBytes(), "config.en.apk" to config.readBytes()))
    return out.readBytes()
}

/** A bundletool-shaped .apks: synthetic toc.pb plus its listed split. */
internal fun bundletoolApksBytes(dir: File): ByteArray {
    val apk = plainApk(File(dir, "gen-bt-base.apk"))
    val toc = syntheticToc(
        listOf(SyntheticVariant(number = 0, sdkMins = listOf(26), paths = listOf("splits/base-master.apk"))),
    )
    val out = File(dir, "gen.apks")
    buildZip(out, listOf("toc.pb" to toc, "splits/base-master.apk" to apk.readBytes()))
    return out.readBytes()
}

/** Renames one archive entry (equal-length names) in both headers; used to hand-build duplicates. */
internal fun renameArchiveEntry(file: File, from: String, to: String) {
    check(from.length == to.length) { "rename must keep name length ($from -> $to)" }
    val toBytes = to.toByteArray()
    RandomAccessFile(file, "rw").use { raf ->
        val head = ByteArray(raf.length().toInt())
        raf.seek(0)
        raf.readFully(head)
        fun patchIfNamed(nameAt: Int, nameLen: Int) {
            if (nameAt + nameLen > head.size) return
            if (String(head, nameAt, nameLen) != from) return
            raf.seek(nameAt.toLong())
            raf.write(toBytes)
        }
        var i = 0
        while (i + 4 <= head.size) {
            val sig = (head[i].toInt() and 0xFF) shl 24 or ((head[i + 1].toInt() and 0xFF) shl 16) or
                ((head[i + 2].toInt() and 0xFF) shl 8) or (head[i + 3].toInt() and 0xFF)
            if (sig == 0x504B0304 || sig == 0x504B0102) {
                val lenAt = if (sig == 0x504B0304) i + 26 else i + 28
                val nameAt = if (sig == 0x504B0304) i + 30 else i + 46
                if (lenAt + 2 <= head.size) {
                    val nameLen = (head[lenAt].toInt() and 0xFF) or ((head[lenAt + 1].toInt() and 0xFF) shl 8)
                    patchIfNamed(nameAt, nameLen)
                }
            }
            i++
        }
    }
}
