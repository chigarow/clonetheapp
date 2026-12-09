package com.clonetheapp.core.zip

import com.android.apksig.ApkSigner
import com.clonetheapp.core.records
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.security.KeyStore
import java.security.PrivateKey
import java.security.cert.X509Certificate
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** One synthetic APK entry with an explicit compression method. */
internal data class Spec(val name: String, val data: ByteArray, val method: Int)

internal fun deflated(name: String, data: ByteArray) = Spec(name, data, ZipEntry.DEFLATED)

internal fun stored(name: String, data: ByteArray) = Spec(name, data, ZipEntry.STORED)

/** Deterministic pseudo-random bytes: DEFLATED cannot compress them meaningfully. */
internal fun noisy(size: Int): ByteArray = ByteArray(size) { ((it * 1_103_515_245 + 12_345) shr 16).toByte() }

/** Writes a synthetic APK with the native writer, preserving each entry's method. */
internal fun buildApk(file: File, entries: List<Spec>) {
    ZipOutputStream(FileOutputStream(file)).use { out ->
        for (entry in entries) {
            val written = ZipEntry(entry.name).apply {
                method = entry.method
                if (method == ZipEntry.STORED) {
                    size = entry.data.size.toLong()
                    crc = CRC32().apply { update(entry.data) }.value
                }
            }
            out.putNextEntry(written)
            out.write(entry.data)
            out.closeEntry()
        }
    }
}

/**
 * Compression method read back from the LOCAL header: walks the central directory to
 * find the local-header offset, then reads the local header bytes themselves.
 */
internal fun localHeaderMethod(file: File, name: String): Int =
    RandomAccessFile(file, "r").use { input ->
        fun u16(): Int = input.readUnsignedByte() or (input.readUnsignedByte() shl 8)
        fun u32(): Long = u16().toLong() or (u16().toLong() shl 16)
        val eocd = input.length() - 22
        input.seek(eocd + 10)
        val count = u16()
        input.seek(eocd + 16)
        var central = u32()
        repeat(count) {
            input.seek(central)
            check(u32() == 0x02014b50L) { "central record signature missing" }
            input.seek(central + 28)
            val nameLen = u16()
            val extraLen = u16()
            val commentLen = u16()
            input.seek(central + 42)
            val local = u32()
            input.seek(central + 46)
            val nameBytes = ByteArray(nameLen)
            input.readFully(nameBytes)
            central += 46 + nameLen + extraLen + commentLen
            if (String(nameBytes, Charsets.UTF_8) == name) {
                input.seek(local)
                check(u32() == 0x04034b50L) { "local header signature missing for $name" }
                input.seek(local + 8)
                return u16()
            }
        }
        error("entry $name not found")
    }

internal fun containsSigningBlock(file: File): Boolean =
    String(file.readBytes(), Charsets.ISO_8859_1).contains("APK Sig Block 42")

/** Signs with v1+v2+v3 using a disposable keytool-generated PKCS12 keystore. */
internal fun signApk(unsigned: File, signed: File) {
    val keystore = File(unsigned.parentFile, "rebuild-test.p12")
    val process = ProcessBuilder(
        File(System.getProperty("java.home"), "bin/keytool").path,
        "-genkeypair", "-alias", "rebuild", "-keyalg", "RSA", "-keysize", "2048",
        "-dname", "CN=Rebuild test", "-validity", "3650", "-storetype", "PKCS12",
        "-keystore", keystore.path, "-storepass", "rebuild-password",
        "-keypass", "rebuild-password", "-noprompt"
    ).redirectErrorStream(true).start()
    val keytoolOutput = process.inputStream.bufferedReader().readText()
    check(process.waitFor() == 0) { keytoolOutput }
    val store = KeyStore.getInstance("PKCS12").apply {
        keystore.inputStream().use { load(it, "rebuild-password".toCharArray()) }
    }
    val signer = ApkSigner.SignerConfig.Builder(
        "REBUILD", store.getKey("rebuild", "rebuild-password".toCharArray()) as PrivateKey,
        listOf(store.getCertificate("rebuild") as X509Certificate),
    ).build()
    ApkSigner.Builder(listOf(signer))
        .setInputApk(unsigned).setOutputApk(signed).setMinSdkVersion(26)
        .setV1SigningEnabled(true).setV2SigningEnabled(true)
        .setV3SigningEnabled(true).setV4SigningEnabled(false)
        .build().sign()
}

/** Archive with two central-directory records sharing one name; the JDK writer refuses to build this. */
internal fun duplicateApk(file: File) {
    val out = ByteArrayOutputStream()
    fun le16(v: Int) {
        out.write(v and 0xFF)
        out.write(v shr 8 and 0xFF)
    }
    fun le32(v: Long) {
        for (shift in 0 until 32 step 8) out.write((v shr shift and 0xFFL).toInt())
    }
    val payloads = listOf("dupe.bin" to "one".toByteArray(), "dupe.bin" to "three".toByteArray())
    val locals = mutableListOf<List<Long>>()
    for ((name, data) in payloads) {
        val nameBytes = name.toByteArray()
        val crc = CRC32().apply { update(data) }.value
        val offset = out.size().toLong()
        locals += listOf(offset, crc, data.size.toLong(), nameBytes.size.toLong())
        le32(0x04034b50L)
        le16(20); le16(0); le16(0); le16(0); le16(0)
        le32(crc)
        le32(data.size.toLong()); le32(data.size.toLong())
        le16(nameBytes.size); le16(0)
        out.write(nameBytes)
        out.write(data)
    }
    val centralOffset = out.size()
    for ((index, payload) in payloads.withIndex()) {
        val nameBytes = payload.first.toByteArray()
        val (offset, crc, size, nameLen) = locals[index]
        le32(0x02014b50L)
        le16(20); le16(20); le16(0); le16(0); le16(0); le16(0)
        le32(crc)
        le32(size); le32(size)
        le16(nameLen.toInt()); le16(0); le16(0); le16(0); le16(0)
        le32(0L)
        le32(offset)
        out.write(nameBytes)
    }
    val centralSize = out.size() - centralOffset
    le32(0x06054b50L)
    le16(0); le16(0)
    le16(payloads.size); le16(payloads.size)
    le32(centralSize.toLong()); le32(centralOffset.toLong())
    le16(0)
    file.writeBytes(out.toByteArray())
}

/** Hand-written ZIP64 archive: zip64 extra fields, zip64 EOCD + locator, one STORED entry. */
internal fun zip64Apk(file: File) {
    val data = "zip64 rebuild payload".toByteArray()
    val crc = CRC32().apply { update(data) }.value
    val name = "a.txt".toByteArray()
    val out = ByteArrayOutputStream()
    fun le16(v: Int) {
        out.write(v and 0xFF)
        out.write(v shr 8 and 0xFF)
    }
    fun le32(v: Long) {
        for (shift in 0 until 32 step 8) out.write((v shr shift and 0xFFL).toInt())
    }
    fun le64(v: Long) {
        for (shift in 0 until 64 step 8) out.write((v shr shift and 0xFFL).toInt())
    }

    le32(0x04034b50L)
    le16(45); le16(0); le16(0); le16(0); le16(0)
    le32(crc)
    le32(0xFFFFFFFFL); le32(0xFFFFFFFFL)
    le16(name.size); le16(20)
    out.write(name)
    le16(0x0001); le16(16)
    le64(data.size.toLong()); le64(data.size.toLong())
    out.write(data)

    val centralOffset = out.size()
    le32(0x02014b50L)
    le16(45); le16(45); le16(0); le16(0); le16(0); le16(0)
    le32(crc)
    le32(0xFFFFFFFFL); le32(0xFFFFFFFFL)
    le16(name.size); le16(28); le16(0); le16(0); le16(0)
    le32(0L)
    le32(0xFFFFFFFFL)
    out.write(name)
    le16(0x0001); le16(24)
    le64(data.size.toLong()); le64(data.size.toLong()); le64(0L)

    val centralSize = out.size() - centralOffset
    val zip64EocdOffset = out.size()
    le32(0x06064b50L)
    le64(44L)
    le16(45); le16(45)
    le32(0L); le32(0L)
    le64(1L); le64(1L)
    le64(centralSize.toLong()); le64(centralOffset.toLong())
    le32(0x07064b50L)
    le32(0L)
    le64(zip64EocdOffset.toLong())
    le32(1L)
    le32(0x06054b50L)
    le16(0xFFFF); le16(0xFFFF); le16(0xFFFF); le16(0xFFFF)
    le32(0xFFFFFFFFL); le32(0xFFFFFFFFL)
    le16(0)
    file.writeBytes(out.toByteArray())
}
