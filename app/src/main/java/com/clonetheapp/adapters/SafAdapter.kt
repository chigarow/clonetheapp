package com.clonetheapp.adapters

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.provider.OpenableColumns
import com.clonetheapp.core.container.ApkSource
import com.clonetheapp.core.container.DeviceProfile
import com.clonetheapp.core.container.containerManifestPackage
import com.clonetheapp.core.error.CloneException
import com.clonetheapp.core.error.ErrorCode.ARCHIVE_LIMIT_EXCEEDED
import com.clonetheapp.core.error.ErrorCode.INPUT_UNREADABLE
import com.clonetheapp.core.zip.RebuildLimits
import com.clonetheapp.domain.SourceSummary
import java.io.File
import java.io.IOException

/**
 * SAF file-pick seam (round 3, A3; round 4, A3): stateless for picks — no
 * shared pending, no shared staged file. [openApk] only launches the picker;
 * [onPicked] is the heavy delivery (staging + mining) whose outcome carries
 * the summary AND the staged file together ([PickDelivery]), so overlapping
 * deliveries can never cross-bind. Exactly one callback fires per delivery.
 * The uri is platform-opaque (`Any?`) so the seam stays unit-testable; the
 * real adapter casts.
 */
interface SafAdapter {
    /** Launches the system pick (fix round 3, A3: launch only, no callbacks). */
    fun openApk()

    /**
     * Heavy delivery for the launcher result (staging + mining); runs wherever
     * the shell schedules it. Staged paths are unique PER DELIVERY
     * ([stagedPickName], round 6, F1) — independent of any generation counter.
     */
    fun onPicked(uri: Any?, onPicked: (PickDelivery) -> Unit, onError: (CloneException) -> Unit)
}

/** Outcome of one pick delivery: the mined summary, the staged file, and the
 *  ORIGINAL sanitized display name (round 6, F2: the label fallback derives
 *  from the display name, never from the staging path). */
data class PickDelivery(val summary: SourceSummary, val stagedFile: java.io.File, val displayName: String)

/**
 * Round 7: ONE sanitization pass at the pick entry — its output feeds
 * displayName, fileBase and the staged path. Provider display names are
 * untrusted: path separators become spaces, control characters drop, dot
 * segments never survive, and the result is byte-capped so the
 * "pick-<uuid>-" prefix (42 bytes) keeps the staged file name within the
 * 255-byte filename limit.
 */
fun sanitizeDisplayName(raw: String): String {
    val noSeparators = raw.replace('/', ' ').replace('\\', ' ')
    val noControls = noSeparators.replace(Regex("[\\x00-\\x1f\\x7f]"), "")
    val noDotSegments = noControls.replace("..", "")
    val name = noDotSegments.trim(' ', '.').ifEmpty { "picked.apk" }
    val budget = 255 - 42 // "pick-" (5) + uuid (36) + '-' (1)
    var out = name
    while (out.toByteArray(Charsets.UTF_8).size > budget) out = out.dropLast(1)
    return out
}

/**
 * Round 6 (F1): staged pick file name — unique PER DELIVERY via UUID.
 * Generation counters reset when the Activity recreates the ViewModel, so
 * `pick-<generation>-<name>` could collide across VM instances sharing the
 * cacheDir; a UUID cannot. The display name stays for traceability ('/' is
 * the only path-relevant character a provider-supplied name can carry).
 */
fun stagedPickName(displayName: String): String =
    "pick-${java.util.UUID.randomUUID()}-${displayName.replace('/', '_')}"

/**
 * Real SAF pick (round 3, A3; round 4, A3): ACTION_OPEN_DOCUMENT; the chosen
 * document is staged into cacheDir/picks (the pipeline streams from it later),
 * and the summary carries the TRUE manifest package (council B1: the file name
 * is only the label fallback). Stateless between openApk and onPicked: no
 * pending callbacks, no shared staged-file field — the delivery result carries
 * its own file ([PickDelivery]), so overlapping deliveries never cross-bind.
 * Staging/mining failures are typed INPUT_UNREADABLE through the delivery's
 * onError — no filename-identity fallback.
 */
class SafSourceAdapter(
    private val activity: Activity,
    private val device: DeviceProfile,
    private val limits: RebuildLimits = RebuildLimits(),
) : SafAdapter {
    private val picksDir = File(activity.cacheDir, "picks")

    override fun openApk() {
        val pick = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
            putExtra(
                Intent.EXTRA_MIME_TYPES,
                arrayOf("application/vnd.android.package-archive", "application/octet-stream", "application/zip"),
            )
        }
        activity.startActivityForResult(pick, REQUEST_PICK_APK)
    }

    /** Heavy delivery (staging + mining) for the launcher result; callbacks fire on completion. */
    override fun onPicked(uri: Any?, onPicked: (PickDelivery) -> Unit, onError: (CloneException) -> Unit) {
        val picked = uri as? Uri
        if (picked == null) {
            onError(CloneException(INPUT_UNREADABLE, member = "pick", detail = "no document"))
            return
        }
        val resolver = activity.contentResolver
        // Round 7: sanitize ONCE at the pick entry; everything downstream
        // (staged path, displayName, fileBase) uses the sanitized name.
        val name = sanitizeDisplayName(queryDisplayName(picked) ?: "picked.apk")
        picksDir.mkdirs()
        // Round 6 (F1): per-DELIVERY uuid path — immune to VM-recreation
        // counter resets; the display name stays for traceability.
        val staged = File(picksDir, stagedPickName(name))
        try {
            // B4: a null stream (or a throw) is a typed failure, never `!!`; the
            // copy is capped at the container aggregate limit and a failed staging
            // deletes its partial file (stageBounded owns that cleanup).
            val input = resolver.openInputStream(picked)
                ?: throw CloneException(INPUT_UNREADABLE, member = name, detail = "SAF stream unavailable")
            stageBounded(input, staged, limits.maxTotalBytes, name, ARCHIVE_LIMIT_EXCEEDED)
        } catch (e: IOException) {
            onError(CloneException(INPUT_UNREADABLE, member = name, detail = "${e.javaClass.simpleName} staging $name: ${e.message}"))
            return
        } catch (e: CloneException) {
            onError(e)
            return
        }
        val pkg = try {
            containerManifestPackage(staged, device, limits)
        } catch (e: CloneException) {
            staged.delete() // B4: unreadable container leaves no staged junk behind
            onError(e)
            return
        }
        // F2 (round 6): the label fallback derives from the ORIGINAL display
        // name, never from the staged path (which now carries a uuid prefix).
        val summary = SourceSummary(pkg, name.substringBeforeLast('.'), resolvedLabel = null)
        onPicked(PickDelivery(summary, staged, name))
    }

    private fun queryDisplayName(uri: Uri): String? = runCatching {
        activity.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) cursor.getString(0) else null
        }
    }.getOrNull()

    companion object {
        const val REQUEST_PICK_APK = 4005
        private const val COPY_BUFFER_BYTES = 64 * 1024
    }
}
