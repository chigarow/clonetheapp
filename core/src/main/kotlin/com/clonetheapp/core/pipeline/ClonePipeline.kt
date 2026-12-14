package com.clonetheapp.core.pipeline

import com.clonetheapp.core.axml.AxmlDocument
import com.clonetheapp.core.axml.ManifestPatcher
import com.clonetheapp.core.axml.RewritePlanBuilder
import com.clonetheapp.core.container.ApkSource
import com.clonetheapp.core.container.CloneArtifact
import com.clonetheapp.core.container.ContainerReader
import com.clonetheapp.core.container.DeviceProfile
import com.clonetheapp.core.container.MANIFEST_LIMIT
import com.clonetheapp.core.container.MemberFacts
import com.clonetheapp.core.container.readBounded
import com.clonetheapp.core.error.CloneException
import com.clonetheapp.core.error.ErrorCode.INPUT_UNREADABLE
import com.clonetheapp.core.error.ErrorCode.INVALID_APK
import com.clonetheapp.core.error.ErrorCode.MALFORMED_AXML
import com.clonetheapp.core.error.ErrorCode.REBUILD_VALIDATION_FAILED
import com.clonetheapp.core.keys.CloneKeyHandle
import com.clonetheapp.core.output.ApksMember
import com.clonetheapp.core.output.ApksWriter
import com.clonetheapp.core.output.CloneMeta
import com.clonetheapp.core.sign.ApkSignerService
import com.clonetheapp.core.zip.ApkRebuilder
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.security.MessageDigest
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.util.zip.ZipFile

/**
 * Wires the completed components into the pinned clone sequence; it owns no
 * transformation logic of its own beyond the pinned structural and alignment
 * checks. Component CloneExceptions propagate unchanged.
 *
 * v1 signing is a set-wide decision: every member's [ApkSignerService.requiresV1]
 * minSdk is consulted and [MemberFacts.minSdk] is null when the manifest has no
 * usable numeric minSdkVersion (missing uses-sdk or literal-only), which the
 * T6 policy treats as v1-required.
 *
 * Artifact lifetime: a [CloneArtifact.SingleApk] is a self-contained copy in
 * outDir. A set's [CloneArtifact.ApksArchive.members] live under the pipeline
 * workDir and remain valid only until that directory is deleted; only the outer
 * archive is published to outDir.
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
    /**
     * Clone one source into a publishable artifact. Lifetime contract: a
     * [CloneArtifact.SingleApk] result is a self-contained copy in outDir; a set's
     * [CloneArtifact.ApksArchive.members] live under workDir and are valid only
     * until that directory is deleted.
     */
    fun run(
        source: ApkSource,
        spec: CloneSpec,
        workDir: File,
        outDir: File,
        device: DeviceProfile,
        onEvent: (PipelineEvent) -> Unit = {},
    ): CloneArtifact {
        // Run-owned scratch: reader extraction dirs (flat|bundletool|apkm|xapk) and
        // the rebuilt/signed intermediates all land inside one cleanup boundary.
        val scratch = File(workDir, "clone-pipeline")
        try {
            // 1. Open + inspect + validate (T7); device-variant selection is inside.
            // OPEN fires before the reader so an unreadable source still reports a start.
            onEvent(PipelineEvent(PipelineStage.OPEN))
            val set = reader.open(source, scratch, device)
            onEvent(PipelineEvent(PipelineStage.OPEN, detail = "${set.members.size} member(s)"))
            // 2. Total, collision-checked set-wide plan (T4b).
            val manifests = set.members.mapIndexed { index, file -> readManifest(file, set.facts[index].fileName) }
            onEvent(PipelineEvent(PipelineStage.MANIFESTS))
            val base = set.facts.first { it.splitName == null }
            val plan = planBuilder.build(
                set.facts, manifests, spec.originalPackage, spec.clonePackage, spec.labelLiteral, spec.keepOriginalLabel,
            )
            onEvent(PipelineEvent(PipelineStage.PLAN, detail = "${plan.permissionMap.size} permission(s) renamed"))
            // 3. Patch each member manifest (T4).
            val patched = manifests.mapIndexed { index, bytes ->
                val member = set.facts[index].fileName
                patcher.patch(bytes, plan, member).also { onEvent(PipelineEvent(PipelineStage.PATCH, member)) }
            }
            // 4. Rebuild each member with its replacement manifest (T5).
            val rebuilt = patched.mapIndexed { index, bytes ->
                File(scratch, "rebuilt-$index.apk").also { output ->
                    output.parentFile.mkdirs()
                    rebuilder.rebuild(set.members[index], output, bytes)
                    onEvent(PipelineEvent(PipelineStage.REBUILD, set.facts[index].fileName))
                }
            }
            // 5. Pipeline-owned structural check; the code's pinned throw site.
            val mappedPermissions = plan.permissionMap.values.toSet()
            rebuilt.forEachIndexed { index, file ->
                val member = set.facts[index].fileName
                requireRebuiltManifest(file, spec.clonePackage, member, mappedPermissions)
                onEvent(PipelineEvent(PipelineStage.CHECK, member))
            }
            // 6. Key identity (T6), loaded only after members rebuild cleanly.
            val key = keyStore()
            onEvent(PipelineEvent(PipelineStage.KEYS, detail = key.keyId))
            // 7. v1 is a set-wide decision from the member SDK facts (T6 policy).
            val includeV1 = set.facts.any { signer.requiresV1(it.minSdk) }
            onEvent(PipelineEvent(PipelineStage.SIGN, detail = if (includeV1) "v1+v2" else "v2"))
            // 8. Sign every member, verify, and re-read alignment post-signing. Failures
            // name the source member, never the scratch rebuilt-N/signed-N files.
            val signed = rebuilt.mapIndexed { index, file ->
                File(scratch, "signed-$index.apk").also {
                    signer.sign(file, it, key, includeV1, set.facts[index].fileName)
                }
            }
            signed.forEachIndexed { index, file ->
                val member = set.facts[index].fileName
                signer.verify(file, member)
                requireSignedAlignment(file, member)
                onEvent(PipelineEvent(PipelineStage.SIGN, member, "ok"))
            }
            // 9-10. Assemble: one member is a bare APK; a set goes through the writer
            // and only ApksArchive.members are installable.
            outDir.mkdirs()
            val artifact = if (signed.size == 1) publishSingle(signed[0], artifactName(spec, archive = false), outDir)
            else publishArchive(signed, set.facts, base, spec, key, outDir)
            val published = when (artifact) {
                is CloneArtifact.SingleApk -> artifact.file
                is CloneArtifact.ApksArchive -> artifact.file
            }
            onEvent(PipelineEvent(PipelineStage.PUBLISH, detail = published.name))
            return artifact
        } catch (e: Throwable) {
            // Best-effort scratch cleanup; it never masks the primary typed error.
            try {
                scratch.deleteRecursively()
            } catch (ignored: Exception) {
                // Cleanup failure must not replace the propagated error.
            }
            throw e
        }
    }

    /**
     * Step-2 manifest re-read, bounded like the inspection read so a source that grew
     * between step 1 and step 2 cannot balloon past [MANIFEST_LIMIT].
     */
    internal fun readManifest(file: File, member: String): ByteArray = try {
        ZipFile(file).use { zip ->
            val entry = zip.getEntry(MANIFEST_ENTRY)
                ?: throw CloneException(INVALID_APK, member, "AndroidManifest.xml missing")
            zip.getInputStream(entry).use { readBounded(it, MANIFEST_LIMIT, member, MALFORMED_AXML) }
        }
    } catch (e: CloneException) {
        throw e
    } catch (e: IOException) {
        throw CloneException(INPUT_UNREADABLE, member, "${e.javaClass.simpleName} reading manifest: ${e.message}")
    }

    /**
     * Step-5 structural check on the rebuilt member. The manifest is re-read under
     * [MANIFEST_LIMIT], so a runaway rebuilt manifest fails MALFORMED_AXML on the
     * bound instead of being read whole (A4 residual). A manifest that parses but
     * carries the wrong package stays REBUILD_VALIDATION_FAILED. Declared
     * permission/permission-group names are fail-closed: the plan maps every literal
     * declaration outside the framework namespace, so a rebuilt manifest may carry
     * neither an unmapped literal nor a non-literal name. End to end the patcher's
     * UNRESOLVABLE_MANIFEST_VALUE fires first; this guards the rebuilt artifact itself.
     */
    internal fun requireRebuiltManifest(
        rebuilt: File,
        clonePackage: String,
        member: String,
        mappedPermissions: Set<String>,
    ) {
        val bytes = try {
            ZipFile(rebuilt).use { zip ->
                val entry = zip.getEntry(MANIFEST_ENTRY)
                    ?: throw validation(member, "rebuilt APK lost its AndroidManifest.xml")
                zip.getInputStream(entry).use { readBounded(it, MANIFEST_LIMIT, member, MALFORMED_AXML) }
            }
        } catch (e: IOException) {
            throw validation(member, "rebuilt APK is not a readable archive: ${e.message}")
        }
        val doc = try {
            AxmlDocument.parse(bytes)
        } catch (e: CloneException) {
            throw validation(member, "rebuilt manifest does not re-parse: ${e.message}")
        }
        val parsedPackage = try {
            // Package extraction shares the parse boundary: a manifest that parses
            // but lacks the package attribute fails here, not as a codec error.
            doc.packageName
        } catch (e: CloneException) {
            throw validation(member, "rebuilt manifest does not re-parse: ${e.message}")
        }
        if (parsedPackage != clonePackage)
            throw validation(member, "rebuilt package '$parsedPackage' is not the clone package")
        val pool = doc.stringPool
        for (element in doc.elements) {
            if (element.namespace != -1) continue
            val tag = pool[element.name]
            if (tag != "permission" && tag != "permission-group") continue
            for (attribute in element.attributes) {
                if (attribute.namespace == -1 || pool[attribute.namespace] != ANDROID) continue
                if (pool[attribute.name] != "name") continue
                if (attribute.value.type != 3)
                    throw validation(member, "rebuilt $tag/name is not a literal")
                val value = pool[attribute.value.data]
                if (value !in mappedPermissions && !value.startsWith(RewritePlanBuilder.FRAMEWORK_PERMISSION_PREFIX))
                    throw validation(member, "rebuilt $tag/name '$value' has no permission mapping")
            }
        }
    }

    private fun validation(member: String, detail: String) =
        CloneException(REBUILD_VALIDATION_FAILED, member, detail)

    /**
     * Post-signing re-read, fail-closed: the EOCD scan verifies the signature magic
     * at the located offset and not-found is the typed validation failure at any
     * file size; the comment length must match the file, and every parser IO/seek
     * failure is the typed validation failure, never a raw IO error.
     * resources.arsc %4, STORED .so %16384.
     */
    internal fun requireSignedAlignment(signed: File, member: String) {
        try {
            RandomAccessFile(signed, "r").use { input ->
                fun u16(): Int = input.readUnsignedByte() or (input.readUnsignedByte() shl 8)
                fun u32(): Long = u16().toLong() or (u16().toLong() shl 16)
                var end = input.length() - EOCD_MIN_BYTES
                var found = false
                while (end >= maxOf(0L, input.length() - EOCD_SCAN_WINDOW)) {
                    input.seek(end)
                    if (u32() == EOCD_SIGNATURE) {
                        found = true
                        break
                    }
                    end--
                }
                if (!found) throw validation(member, "signed output has no EOCD signature")
                input.seek(end + 10)
                val count = u16()
                input.seek(end + 16)
                var central = u32()
                input.seek(end + 20)
                val commentLength = u16()
                if (end + EOCD_MIN_BYTES + commentLength != input.length())
                    throw validation(member, "EOCD comment length $commentLength does not match file size ${input.length()}")
                repeat(count) {
                    input.seek(central)
                    if (u32() != CENTRAL_SIGNATURE) throw validation(member, "signed output central record corrupted")
                    input.seek(central + 10)
                    val method = u16()
                    input.seek(central + 28)
                    val nameLength = u16()
                    val extraLength = u16()
                    val commentLengthEntry = u16()
                    input.seek(central + 42)
                    val local = u32()
                    val nameBytes = ByteArray(nameLength)
                    input.readFully(nameBytes)
                    central += 46 + nameLength + extraLength + commentLengthEntry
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
        } catch (e: CloneException) {
            throw e
        } catch (e: IOException) {
            throw validation(member, "signed output unreadable while checking alignment: ${e.message}")
        }
    }

    private fun publishSingle(signed: File, name: String, outDir: File): CloneArtifact {
        val final = File(outDir, name)
        val temp = File(outDir, ".$name.tmp")
        try {
            Files.copy(signed.toPath(), temp.toPath(), REPLACE_EXISTING)
            Files.move(temp.toPath(), final.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
        } catch (e: IOException) {
            try {
                temp.delete()
            } catch (ignored: Exception) {
                // Cleanup failure must not mask the output error below.
            }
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
        val outer = File(outDir, artifactName(spec, archive = true))
        apksWriter.write(members, meta, outer)
        return CloneArtifact.ApksArchive(outer, signed)
    }

    // ponytail: v1 names artifacts after labelLiteral or the original package, never a
    // resolved resources.arsc label (RULING 2); upgrade = resolve the original label for
    // keepOriginalLabel at this naming site.
    private fun artifactName(spec: CloneSpec, archive: Boolean): String {
        val requested = spec.labelLiteral ?: spec.originalPackage
        val safe = buildString {
            for (char in requested) append(if (char == '/' || char == '\\' || char.code < 32) '_' else char)
        }
        val extension = if (archive) ".apks" else ".apk"
        return resolveArtifactName("${safe.ifEmpty { "app" }}$extension", spec.clonePackage)
    }

    private companion object {
        const val MANIFEST_ENTRY = "AndroidManifest.xml"
        const val ANDROID = "http://schemas.android.com/apk/res/android"
        const val ARSC_ENTRY = "resources.arsc"
        const val EOCD_MIN_BYTES = 22
        const val EOCD_SCAN_WINDOW = 65557L
        const val EOCD_SIGNATURE = 0x06054b50L
        const val CENTRAL_SIGNATURE = 0x02014b50L
    }
}

/** First 8 lowercase hex chars of the SHA-256 digest of [value] (UTF-8). */
internal fun sha8Hex(value: String): String =
    MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8))
        .joinToString("") { "%02x".format(it) }.take(8)

/**
 * Unique stored name for a published artifact: [base] (a full file name, extension
 * included) with "-<sha8 of clonePackage>" inserted before the extension. Always
 * suffixed, so two clone packages sharing one source label never overwrite each
 * other's artifact, while a same-package re-clone deterministically replaces its
 * own file. The result fits the 255-byte filename limit by truncating the base
 * stem's UTF-8 bytes (the suffix and extension stay intact, and no multi-byte
 * character is split). [sha] is an internal test seam (forced-collision evidence);
 * production call sites never pass it.
 */
internal fun resolveArtifactName(
    base: String,
    clonePackage: String,
    sha: (String) -> String = ::sha8Hex,
): String {
    val dot = base.lastIndexOf('.')
    val stem = if (dot > 0) base.substring(0, dot) else base
    val extension = if (dot > 0) base.substring(dot) else ""
    val suffix = "-" + sha(clonePackage).take(8)
    val budget = 255 - suffix.toByteArray(Charsets.UTF_8).size - extension.toByteArray(Charsets.UTF_8).size
    val fitted = StringBuilder()
    var used = 0
    var index = 0
    while (index < stem.length) {
        val codePoint = stem.codePointAt(index)
        val char = String(Character.toChars(codePoint))
        val bytes = char.toByteArray(Charsets.UTF_8).size
        if (used + bytes > budget) break
        fitted.append(char)
        used += bytes
        index += Character.charCount(codePoint)
    }
    return "$fitted$suffix$extension"
}
