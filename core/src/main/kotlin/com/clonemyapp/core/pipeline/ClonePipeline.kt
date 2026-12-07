package com.clonemyapp.core.pipeline

import com.clonemyapp.core.axml.AxmlDocument
import com.clonemyapp.core.axml.ManifestPatcher
import com.clonemyapp.core.axml.RewritePlanBuilder
import com.clonemyapp.core.container.ApkSource
import com.clonemyapp.core.container.CloneArtifact
import com.clonemyapp.core.container.ContainerReader
import com.clonemyapp.core.container.DeviceProfile
import com.clonemyapp.core.container.MemberFacts
import com.clonemyapp.core.error.CloneException
import com.clonemyapp.core.error.ErrorCode.INVALID_APK
import com.clonemyapp.core.error.ErrorCode.REBUILD_VALIDATION_FAILED
import com.clonemyapp.core.keys.CloneKeyHandle
import com.clonemyapp.core.output.ApksMember
import com.clonemyapp.core.output.ApksWriter
import com.clonemyapp.core.output.CloneMeta
import com.clonemyapp.core.sign.ApkSignerService
import com.clonemyapp.core.zip.ApkRebuilder
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.util.zip.ZipFile

/**
 * Wires the completed components into the pinned clone sequence; it owns no
 * transformation logic of its own beyond the pinned structural and alignment
 * checks. Component CloneExceptions propagate unchanged.
 */
class ClonePipeline(
    private val reader: ContainerReader = ContainerReader(),
    private val planBuilder: RewritePlanBuilder = RewritePlanBuilder(),
    private val patcher: ManifestPatcher = ManifestPatcher,
    private val rebuilder: ApkRebuilder = ApkRebuilder(),
    private val signer: ApkSignerService = ApkSignerService(),
    // CloneKeyStore bound to its directory by the caller (object + filesDir); the
    // pipeline owns no key state and invokes this exactly at its pinned step 6,
    // so a failing clone never mints an identity.
    private val keyStore: () -> CloneKeyHandle,
    private val apksWriter: ApksWriter = ApksWriter(),
) {
    fun run(source: ApkSource, spec: CloneSpec, workDir: File, outDir: File, device: DeviceProfile): CloneArtifact {
        val scratch = File(workDir, "clone-pipeline")
        try {
            // 1. Open + inspect + validate (T7); device-variant selection is inside.
            val set = reader.open(source, workDir, device)
            // 2. Total, collision-checked set-wide plan (T4b).
            val manifests = set.members.mapIndexed { index, file -> readManifest(file, set.facts[index].fileName) }
            val base = set.facts.first { it.splitName == null }
            val plan = planBuilder.build(
                set.facts, manifests, spec.originalPackage, spec.clonePackage, spec.labelLiteral, spec.keepOriginalLabel,
            )
            // 3. Patch each member manifest (T4).
            val patched = manifests.mapIndexed { index, bytes -> patcher.patch(bytes, plan, set.facts[index].fileName) }
            // 4. Rebuild each member with its replacement manifest (T5).
            val rebuilt = patched.mapIndexed { index, bytes ->
                File(scratch, "rebuilt-$index.apk").also { output ->
                    output.parentFile.mkdirs()
                    rebuilder.rebuild(set.members[index], output, bytes)
                }
            }
            // 5. Pipeline-owned structural check; the code's pinned throw site.
            rebuilt.forEachIndexed { index, file -> requireRebuiltManifest(file, spec.clonePackage, set.facts[index].fileName) }
            // 6. Key identity (T6), loaded only after members rebuild cleanly.
            val key = keyStore()
            // 7. v1 is a set-wide decision from the member SDK facts (T6 policy).
            val includeV1 = set.facts.any { signer.requiresV1(it.minSdk) }
            // 8. Sign every member, verify, and re-read alignment post-signing.
            val signed = rebuilt.mapIndexed { index, file ->
                File(scratch, "signed-$index.apk").also { signer.sign(file, it, key, includeV1) }
            }
            signed.forEachIndexed { index, file ->
                signer.verify(file)
                requireSignedAlignment(file, set.facts[index].fileName)
            }
            // 9-10. Assemble: one member is a bare APK; a set goes through the writer
            // and only ApksArchive.members are installable.
            outDir.mkdirs()
            return if (signed.size == 1) publishSingle(signed[0], artifactName(spec), outDir)
            else publishArchive(signed, set.facts, base, spec, key, outDir)
        } catch (e: Throwable) {
            // Best-effort scratch cleanup; it never masks the typed error below.
            scratch.deleteRecursively()
            throw e
        }
    }

    private fun readManifest(file: File, member: String): ByteArray = ZipFile(file).use { zip ->
        val entry = zip.getEntry(MANIFEST_ENTRY)
            ?: throw CloneException(INVALID_APK, member, "AndroidManifest.xml missing")
        zip.getInputStream(entry).use { it.readBytes() }
    }

    private fun requireRebuiltManifest(rebuilt: File, clonePackage: String, member: String) {
        val bytes = try {
            ZipFile(rebuilt).use { zip ->
                val entry = zip.getEntry(MANIFEST_ENTRY)
                    ?: throw validation(member, "rebuilt APK lost its AndroidManifest.xml")
                zip.getInputStream(entry).use { it.readBytes() }
            }
        } catch (e: IOException) {
            throw validation(member, "rebuilt APK is not a readable archive: ${e.message}")
        }
        val parsed = try {
            AxmlDocument.parse(bytes)
        } catch (e: CloneException) {
            throw validation(member, "rebuilt manifest does not re-parse: ${e.message}")
        }
        if (parsed.packageName != clonePackage)
            throw validation(member, "rebuilt package '${parsed.packageName}' is not the clone package")
    }

    private fun validation(member: String, detail: String) =
        CloneException(REBUILD_VALIDATION_FAILED, member, detail)

    /** Post-signing re-read: resources.arsc %4, STORED .so %16384. */
    private fun requireSignedAlignment(signed: File, member: String) {
        RandomAccessFile(signed, "r").use { input ->
            fun u16(): Int = input.readUnsignedByte() or (input.readUnsignedByte() shl 8)
            fun u32(): Long = u16().toLong() or (u16().toLong() shl 16)
            var end = input.length() - 22
            while (end >= maxOf(0L, input.length() - 65557L)) {
                input.seek(end)
                if (u32() == 0x06054b50L) break
                end--
            }
            if (end < 0) throw validation(member, "signed output has no end of central directory")
            input.seek(end + 10)
            val count = u16()
            input.seek(end + 16)
            var central = u32()
            repeat(count) {
                input.seek(central)
                if (u32() != 0x02014b50L) throw validation(member, "signed output central record corrupted")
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
                central += 46 + nameLength + extraLength + commentLength
                input.seek(local + 26)
                val localNameLength = u16()
                val localExtraLength = u16()
                val offset = local + 30 + localNameLength + localExtraLength
                val name = nameBytes.toString(Charsets.UTF_8)
                if (name == ARSC_ENTRY && offset % 4 != 0L)
                    throw validation(member, "resources.arsc data offset $offset is not 4-aligned")
                if (name.endsWith(".so") && method == 0 && offset % 16384 != 0L)
                    throw validation(member, "$name data offset $offset is not 16384-aligned")
            }
        }
    }

    private fun publishSingle(signed: File, name: String, outDir: File): CloneArtifact {
        val final = File(outDir, name)
        val temp = File(outDir, ".$name.tmp")
        try {
            Files.copy(signed.toPath(), temp.toPath(), REPLACE_EXISTING)
            Files.move(temp.toPath(), final.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
        } catch (e: IOException) {
            temp.delete()
            throw apksWriter.outputFailure(e, final.name)
        }
        return CloneArtifact.SingleApk(final)
    }

    private fun publishArchive(
        signed: List<File>,
        facts: List<MemberFacts>,
        base: MemberFacts,
        spec: CloneSpec,
        key: CloneKeyHandle,
        outDir: File,
    ): CloneArtifact {
        val members = signed.mapIndexed { index, file ->
            ApksMember(
                file,
                if (facts[index].splitName == null) "base.apk" else "split_${facts[index].splitName}.apk",
                facts[index].splitName,
            )
        }
        val meta = CloneMeta(
            base.packageName, base.versionCode, spec.clonePackage, key.keyId, System.currentTimeMillis(),
        )
        val outer = File(outDir, artifactName(spec))
        apksWriter.write(members, meta, outer)
        return CloneArtifact.ApksArchive(outer, signed)
    }

    // ponytail: v1 names artifacts after labelLiteral or the original package, never a
    // resolved resources.arsc label (RULING 2); upgrade = resolve the original label for
    // keepOriginalLabel at this naming site.
    private fun artifactName(spec: CloneSpec): String {
        val requested = spec.labelLiteral ?: spec.originalPackage
        val safe = buildString {
            for (char in requested) append(if (char == '/' || char == '\\' || char.code < 32) '_' else char)
        }
        return "${safe.ifEmpty { "app" }}.apk"
    }

    private companion object {
        const val MANIFEST_ENTRY = "AndroidManifest.xml"
        const val ARSC_ENTRY = "resources.arsc"
    }
}
