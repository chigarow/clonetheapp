package com.clonetheapp.core

import java.io.File
import java.io.RandomAccessFile
import java.util.zip.ZipFile

/** Read local data offsets through the central directory, including signed APKs. */
internal data class ZipRecord(val name: String, val method: Int, val offset: Long, val bytes: List<Byte>)

internal fun records(file: File): List<ZipRecord> = RandomAccessFile(file, "r").use { input ->
    fun u16(): Int = input.readUnsignedByte() or (input.readUnsignedByte() shl 8)
    fun u32(): Long = u16().toLong() or (u16().toLong() shl 16)
    var end = input.length() - 22
    while (end >= maxOf(0, input.length() - 65557)) {
        input.seek(end)
        if (u32() == 0x06054b50L) break
        end--
    }
    check(end >= 0) { "ZIP end record missing" }
    input.seek(end + 10)
    val count = u16()
    input.seek(end + 16)
    var central = u32()
    ZipFile(file).use { zip ->
        List(count) {
            input.seek(central)
            check(u32() == 0x02014b50L)
            input.seek(central + 10)
            val method = u16()
            input.seek(central + 28)
            val nameLength = u16()
            val extraLength = u16()
            val commentLength = u16()
            input.seek(central + 42)
            val local = u32()
            val nameBytes = ByteArray(nameLength)
            input.readFully(nameBytes)
            val name = nameBytes.toString(Charsets.UTF_8)
            central += 46 + nameLength + extraLength + commentLength
            input.seek(local)
            check(u32() == 0x04034b50L)
            input.seek(local + 26)
            val localNameLength = u16()
            val localExtraLength = u16()
            val offset = local + 30 + localNameLength + localExtraLength
            ZipRecord(name, method, offset, zip.getInputStream(zip.getEntry(name)).use { it.readBytes().toList() })
        }
    }
}
