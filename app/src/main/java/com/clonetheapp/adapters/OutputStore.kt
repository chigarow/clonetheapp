package com.clonetheapp.adapters

import android.app.Activity
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import android.content.Intent
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.provider.DocumentsContract
import com.clonetheapp.R
import com.clonetheapp.core.container.CloneArtifact
import com.clonetheapp.core.error.CloneException
import com.clonetheapp.core.error.ErrorCode
import com.clonetheapp.core.error.ErrorCode.INSUFFICIENT_STORAGE
import com.clonetheapp.core.error.ErrorCode.OUTPUT_WRITE_FAILED
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING

/**
 * A7: of the 42 taxonomy codes, only the storage family (INSUFFICIENT_STORAGE /
 * OUTPUT_WRITE_FAILED) can surface here; the owning VM keeps them typed.
 */
sealed interface ExportOutcome {
    data object Exported : ExportOutcome

    /** The user backed out of the picker: no transition, no error. */
    data object Canceled : ExportOutcome

    data class Failed(val code: ErrorCode) : ExportOutcome
}

/**
 * Pure stored-name predicate: a single path segment, never blank, "." or ".."
 * (java.io.File keeps those as names; exists()/isFile on them would hand back
 * clonesDir itself or its parent). Leading dots are allowed: artifact names
 * preserve them.
 */
internal fun storedNameUsable(name: String): Boolean =
    name.isNotBlank() && name == File(name).name && name != "." && name != ".."

private val ARTIFACT_SUFFIX = Regex("-[0-9a-f]{8}$")

/**
 * Spec section 12 export document name: `<label>.apk` / `<label>.apks`, regardless
 * of the uniquifying suffix on the stored artifact name. The label is sanitized
 * exactly like the pipeline artifact base; without a usable label the artifact's
 * own name is used with any "-<8hex>" suffix stripped.
 */
internal fun exportTitle(label: String?, artifact: CloneArtifact): String {
    val fileName = when (artifact) {
        is CloneArtifact.SingleApk -> artifact.file.name
        is CloneArtifact.ApksArchive -> artifact.file.name
    }
    val extension = if (artifact is CloneArtifact.ApksArchive) ".apks" else ".apk"
    val safeLabel = label?.let { raw ->
        buildString { for (char in raw) append(if (char == '/' || char == '\\' || char.code < 32) '_' else char) }
    }?.takeIf { it.isNotEmpty() }
    val stem = safeLabel ?: fileName.removeSuffix(extension).replace(ARTIFACT_SUFFIX, "")
    return stem + extension
}

/** Storage seam: Keep persists locally, Export goes through SAF. Implemented in Task 12. */
interface OutputStore {
    /** Persists the artifact for reinstall across process death; returns the stored files. */
    fun keep(artifact: CloneArtifact): List<File>

    /** Launches a SAF create-document flow for the artifact; reports the outcome. */
    fun export(artifact: CloneArtifact, onResult: (ExportOutcome) -> Unit)

    /**
     * Label-aware export: [label] is the clone label the VM passes so the created
     * document keeps its spec-section-12 name (`<label>.apk` / `<label>.apks`)
     * even though the stored artifact carries a uniquifying suffix. Stores that
     * only implement the two-arg form keep working through this default.
     */
    fun export(artifact: CloneArtifact, label: String?, onResult: (ExportOutcome) -> Unit) {
        export(artifact, onResult)
    }

    /**
     * Registers the tree-revoked/fail handler. Implementations may fire it from
     * ANY thread (keep runs on a worker); the receiver marshals to main.
     */
    fun setOnTreeRevoked(callback: ((CloneException) -> Unit)?) {}

    /** Council B3: launches the persisted output-folder pick (first-use affordance). */
    fun chooseFolder() {}

    /** The stored private artifact named [name], or null when unusable/missing. */
    fun storedArtifact(name: String): File? = null

    /** Deletes the stored artifact named [name]; false when unusable/missing/failed. */
    fun deleteStoredArtifact(name: String): Boolean = false

    /** Deletes every regular file in the clones dir; returns the count removed. */
    fun clearStoredArtifacts(): Int = 0
}

/**
 * Real store: Keep writes the artifact into the pinned default dir
 * (getExternalFilesDir(null)/clones/, filesDir fallback) with tmp+rename, and
 * best-effort mirrors it into the user-picked persisted tree when one exists.
 * Revoked tree access fires the registered [setOnTreeRevoked] handler (typed
 * error + re-pick prompt), possibly from a worker thread.
 * Export is ACTION_CREATE_DOCUMENT titled by [exportTitle]: the spec-section-12
 * <label>.apk / <label>.apks name, derived from the VM-passed label rather than
 * the suffixed stored artifact name.
 */
class AndroidOutputStore(private val activity: Activity) : OutputStore {
    private val prefs = activity.getSharedPreferences(PREFS, Activity.MODE_PRIVATE)
    private val main = Handler(Looper.getMainLooper())

    /** Fired with the typed error when the persisted store tree was revoked or failed; the UI re-prompts. */
    private var treeRevokedCallback: ((CloneException) -> Unit)? = null
    override fun setOnTreeRevoked(callback: ((CloneException) -> Unit)?) {
        treeRevokedCallback = callback
    }

    private var pendingExport: ((ExportOutcome) -> Unit)? = null
    private var pendingExportFile: File? = null

    /** The pinned store root: external files clones dir, filesDir fallback when external is null. */
    fun clonesDir(): File =
        activity.getExternalFilesDir(null)?.let { File(it, "clones") } ?: File(activity.filesDir, "clones")

    override fun keep(artifact: CloneArtifact): List<File> {
        val source = artifact.outermostFile()
        val dir = clonesDir()
        dir.mkdirs()
        val stored = File(dir, source.name)
        val tmp = File(dir, "." + source.name + ".tmp")
        try {
            Files.copy(source.toPath(), tmp.toPath(), REPLACE_EXISTING)
            Files.move(tmp.toPath(), stored.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
        } catch (e: IOException) {
            tmp.delete()
            throw storageFailure(e, stored.name)
        }
        mirrorToTree(stored)
        return listOf(stored)
    }

    override fun storedArtifact(name: String): File? {
        if (!storedNameUsable(name)) return null
        val file = File(clonesDir(), name)
        return if (file.isFile) file else null
    }

    override fun deleteStoredArtifact(name: String): Boolean {
        if (!storedNameUsable(name)) return false
        val file = File(clonesDir(), name)
        if (!file.isFile) return false
        return try {
            file.delete()
        } catch (e: IOException) {
            false
        }
    }

    override fun clearStoredArtifacts(): Int {
        var removed = 0
        clonesDir().listFiles()?.filter { it.isFile }?.forEach {
            try {
                if (it.delete()) removed += 1
            } catch (_: IOException) {
                // best-effort clear: one undeletable file never blocks the rest
            }
        }
        return removed
    }

    override fun export(artifact: CloneArtifact, onResult: (ExportOutcome) -> Unit) =
        export(artifact, null, onResult)

    override fun export(artifact: CloneArtifact, label: String?, onResult: (ExportOutcome) -> Unit) {
        pendingExport = onResult
        pendingExportFile = artifact.outermostFile()
        val intent = Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "application/octet-stream"
            putExtra(Intent.EXTRA_TITLE, exportTitle(label, artifact))
        }
        activity.startActivityForResult(intent, REQUEST_EXPORT)
    }

    /** Routes from MainActivity.onActivityResult (request code [REQUEST_EXPORT]). */
    fun onExportPicked(uri: Uri?) {
        val callback = pendingExport
        val source = pendingExportFile
        pendingExport = null
        pendingExportFile = null
        if (callback == null || source == null) return
        if (uri == null) {
            // B6/A7: the canceled pick is an exit path, typed so the VM keeps Done
            // and only re-enables the export control (no transition, no error).
            main.post { callback(ExportOutcome.Canceled) }
            return
        }
        Thread {
            val outcome = runCatching {
                activity.contentResolver.openOutputStream(uri)!!.use { out ->
                    source.inputStream().use { it.copyTo(out, COPY_BUFFER_BYTES) }
                }
                ExportOutcome.Exported
            }.getOrElse { e ->
                // A7: a storage failure is typed and never moves the VM off Done.
                ExportOutcome.Failed(
                    (e as? CloneException)?.code
                        ?: storageFailure(e as? IOException ?: IOException("${e.javaClass.simpleName}: ${e.message}"), source.name).code,
                )
            }
            main.post { callback(outcome) }
        }.start()
    }

    /** Offers the persisted ACTION_OPEN_DOCUMENT_TREE store folder (mirror target). */
    override fun chooseFolder() {
        activity.startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT_TREE), REQUEST_TREE)
    }

    /** Routes from MainActivity.onActivityResult (request code [REQUEST_TREE]). */
    fun onTreePicked(uri: Uri?) {
        val picked = uri ?: return
        persistTreeGrant(
            uri = picked.toString(),
            takePermission = {
                activity.contentResolver.takePersistableUriPermission(
                    picked,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
                )
            },
            persist = { prefs.edit().putString(KEY_TREE, it).apply() },
            onFailure = { treeRevokedCallback?.invoke(it) },
        )
    }

    private fun mirrorToTree(stored: File) {
        val uri = prefs.getString(KEY_TREE, null)?.let(Uri::parse) ?: return
        val alive = activity.contentResolver.persistedUriPermissions.any { it.uri == uri && it.isWritePermission }
        if (!alive) {
            // Pinned: revoked persisted access -> typed error + re-pick prompt.
            treeRevokedCallback?.invoke(CloneException(OUTPUT_WRITE_FAILED, member = stored.name, detail = "store folder access revoked"))
            return
        }
        runCatching {
            val root = DocumentsContract.buildDocumentUriUsingTree(uri, DocumentsContract.getTreeDocumentId(uri))
            val doc = DocumentsContract.createDocument(activity.contentResolver, root, "application/octet-stream", stored.name)
                ?: throw IllegalStateException("createDocument returned null")
            activity.contentResolver.openOutputStream(doc)!!.use { out ->
                stored.inputStream().use { it.copyTo(out, COPY_BUFFER_BYTES) }
            }
        }.onFailure {
            treeRevokedCallback?.invoke(CloneException(OUTPUT_WRITE_FAILED, member = stored.name, detail = "store folder mirror failed: ${it.message}"))
        }
    }

    private fun CloneArtifact.outermostFile(): File = when (this) {
        is CloneArtifact.SingleApk -> file
        is CloneArtifact.ApksArchive -> file
    }

    companion object {
        const val REQUEST_EXPORT = 4004
        const val REQUEST_TREE = 4003
        private const val PREFS = "output-store"
        private const val KEY_TREE = "tree_uri"
        private const val COPY_BUFFER_BYTES = 64 * 1024

        /** Re-pick prompt for a revoked store folder; wired to [chooseFolder]. */
        fun revokedPrompt(activity: Activity, store: AndroidOutputStore) {
            MaterialAlertDialogBuilder(activity)
                .setTitle(R.string.storage_folder_revoked)
                .setMessage(R.string.storage_folder_revoked_hint)
                .setPositiveButton(R.string.choose_again) { _, _ -> store.chooseFolder() }
                .setNegativeButton(android.R.string.cancel, null)
                .show()
        }
    }
}

/**
 * B7: persists a picked SAF tree only when the platform grants persistable
 * access. takePersistableUriPermission can throw on the main thread for a URI
 * without a persistable grant; that must become the typed re-prompt (and the URI
 * must not be stored), never a crash.
 */
internal fun persistTreeGrant(
    uri: String?,
    takePermission: () -> Unit,
    persist: (String) -> Unit,
    onFailure: (CloneException) -> Unit,
) {
    if (uri == null) return
    if (runCatching(takePermission).isFailure) {
        onFailure(CloneException(OUTPUT_WRITE_FAILED, member = uri, detail = "store folder grant failed"))
        return
    }
    persist(uri)
}

/**
 * T9 storage rules for output streams: [storageExhausted] decides (ENOSPC/EDQUOT
 * token or the canonical strerror phrase) -> INSUFFICIENT_STORAGE; every other
 * output failure -> OUTPUT_WRITE_FAILED.
 */
internal fun storageFailure(e: IOException, target: String): CloneException =
    if (storageExhausted(e)) {
        CloneException(INSUFFICIENT_STORAGE, File(target).name, "${e.javaClass.simpleName}: ${e.message}")
    } else {
        CloneException(OUTPUT_WRITE_FAILED, File(target).name, "${e.javaClass.simpleName} writing $target: ${e.message}")
    }

internal fun storageExhausted(e: IOException): Boolean {
    // L5: only errno-shaped text decides: the ENOSPC/EDQUOT token in the message
    // (the platform's ErrnoException format, "open failed: ENOSPC (...)") or the
    // canonical strerror phrase NIO keeps in FileSystemException.reason. A bare
    // "space"/"quota" can just be a path component, so it must not decide.
    val reason = (e as? java.nio.file.FileSystemException)?.reason ?: e.message
    val text = reason?.lowercase(java.util.Locale.US) ?: return false
    return "enospc" in text || "edquot" in text ||
        "no space left on device" in text || "quota exceeded" in text
}
