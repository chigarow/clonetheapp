package com.clonetheapp.core.container

import com.clonetheapp.core.axml.AxmlAttribute
import com.clonetheapp.core.axml.AxmlDocument
import com.clonetheapp.core.error.CloneException
import com.clonetheapp.core.error.ErrorCode
import com.clonetheapp.core.sign.ApkSignerService
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.util.zip.ZipFile

/**
 * Derives one MemberFacts record from an APK's binary manifest plus its source
 * signature. Every failure is attributed to the member file: malformed or missing
 * manifests, absent package, unreadable zip, invalid source signature.
 */
class MemberInspector(private val signer: ApkSignerService = ApkSignerService()) {
    fun inspect(file: File): MemberFacts {
        val doc = try {
            ZipFile(file).use { zip ->
                val entry = zip.getEntry("AndroidManifest.xml")
                    ?: throw CloneException(
                        ErrorCode.INVALID_APK,
                        member = file.name,
                        detail = "no AndroidManifest.xml",
                    )
                zip.getInputStream(entry).use { input ->
                    AxmlDocument.parse(readBounded(input, MANIFEST_LIMIT, file.name))
                }
            }
        } catch (e: CloneException) {
            throw if (e.member == null) CloneException(e.code, file.name, e.detail) else e
        } catch (e: IOException) {
            throw CloneException(ErrorCode.CORRUPT_ARCHIVE, member = file.name, detail = e.message)
        }

        val pool = doc.stringPool
        val root = doc.elements.firstOrNull { pool[it.name] == "manifest" }
            ?: throw CloneException(ErrorCode.MALFORMED_AXML, member = file.name, detail = "no manifest element")
        val packageName = try {
            doc.packageName
        } catch (e: CloneException) {
            throw CloneException(ErrorCode.INVALID_APK, member = file.name, detail = e.detail ?: e.message)
        }

        fun elementAttr(elementName: String, name: String): AxmlAttribute? {
            val element = doc.elements.firstOrNull { pool[it.name] == elementName } ?: return null
            return element.attributes.firstOrNull { pool[it.name] == name }
        }
        fun stringAttr(element: String, name: String): String? {
            val a = elementAttr(element, name) ?: return null
            return when (a.value.type) {
                3 -> pool[a.value.data]
                else -> if (a.rawValue != -1) pool[a.rawValue] else null
            }
        }
        fun intAttr(element: String, name: String): Int? {
            val a = elementAttr(element, name) ?: return null
            return when (a.value.type) {
                0x10, 0x11 -> a.value.data
                3 -> pool[a.value.data].toIntOrNull()
                else -> null
            }
        }
        fun boolAttr(element: String, name: String): Boolean? {
            val a = elementAttr(element, name) ?: return null
            return when (a.value.type) {
                0x12, 0x10, 0x11 -> a.value.data != 0
                else -> null
            }
        }

        val usesSdkPresent = doc.elements.any { pool[it.name] == "uses-sdk" }
        val minSdk = intAttr("uses-sdk", "minSdkVersion")
        val targetSdk = intAttr("uses-sdk", "targetSdkVersion") ?: minSdk ?: 1
        val versionCode = intAttr("manifest", "versionCode")?.toLong() ?: 0L

        val signerCertSha256 = try {
            signer.verify(file).signerCertSha256
        } catch (e: CloneException) {
            throw CloneException(ErrorCode.INVALID_SOURCE_SIGNATURE, member = file.name, detail = e.detail ?: e.message)
        } catch (e: Exception) {
            throw CloneException(ErrorCode.INVALID_SOURCE_SIGNATURE, member = file.name, detail = e.message)
        }

        return MemberFacts(
            fileName = file.name,
            packageName = packageName,
            splitName = stringAttr("manifest", "split") ?: stringAttr("manifest", "splitName"),
            isFeatureSplit = boolAttr("manifest", "isFeatureSplit") ?: false,
            configForSplit = stringAttr("manifest", "configForSplit"),
            requiredSplitTypes = stringAttr("manifest", "requiredSplitTypes")
                ?.split(',')?.map { it.trim() }?.filter { it.isNotEmpty() }
                ?: emptyList(),
            splitTypes = stringAttr("manifest", "splitTypes")
                ?.split(',')?.map { it.trim() }?.filter { it.isNotEmpty() }
                ?: emptyList(),
            versionCode = versionCode,
            versionMajor = intAttr("manifest", "versionCodeMajor"),
            revisionCode = intAttr("manifest", "revisionCode"),
            minSdk = minSdk,
            targetSdk = targetSdk,
            hasUsesSdk = usesSdkPresent,
            signerCertSha256 = signerCertSha256,
        )
    }
}

/** Bounded entry read: a hostile manifest or schema file can never balloon past [limit]. */
internal fun readBounded(
    input: InputStream,
    limit: Int,
    member: String,
    code: ErrorCode = ErrorCode.MALFORMED_AXML,
): ByteArray {
    val out = ByteArrayOutputStream()
    val buffer = ByteArray(8192)
    var total = 0
    while (true) {
        val n = input.read(buffer)
        if (n < 0) break
        total += n
        if (total > limit) {
            throw CloneException(code, member = member, detail = "$member exceeds $limit bytes")
        }
        out.write(buffer, 0, n)
    }
    return out.toByteArray()
}

internal const val MANIFEST_LIMIT = 16 * 1024 * 1024
