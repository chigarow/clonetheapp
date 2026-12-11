package com.clonetheapp.adapters

import android.Manifest
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.core.content.ContextCompat
import com.clonetheapp.core.error.ErrorCode
import java.io.Closeable

import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.util.concurrent.Executors
import android.content.IntentSender

enum class InstallIntent { FreshInstall, Update }

sealed interface InstallOutcome {
    /** Null sender only in fakes/tests (IntentSender is not JVM-constructible); real flows carry the sender. */
    data class PendingUserAction(val intentSender: IntentSender?) : InstallOutcome
    data class Failed(val code: ErrorCode, val detail: String? = null) : InstallOutcome
    /** [reconciled]: the status said failure but PackageManager proved the package installed (B9). */
    data class Success(val reconciled: Boolean = false) : InstallOutcome
}

/**
 * PackageInstaller session seam (Task 12 implements the pinned protocol:
 * unique member names, openWrite -> stream -> fsync -> close -> single commit).
 * The outcome arrives asynchronously on the adapter's thread.
 */
interface InstallAdapter {
    fun install(
        members: List<File>,
        clonePackage: String,
        intent: InstallIntent,
        onResult: (InstallOutcome) -> Unit,
    )

    /**
     * F1: [isEpisodeCurrent] is the caller's episode token check, consulted once
     * immediately before the session claim. A false answer abandons the attempt
     * without claiming, and without touching another episode's live session.
     * The default forwards to the untokened install, so existing fakes stay valid.
     */
    fun install(
        members: List<File>,
        clonePackage: String,
        intent: InstallIntent,
        isEpisodeCurrent: () -> Boolean,
        onResult: (InstallOutcome) -> Unit,
    ) {
        install(members, clonePackage, intent, onResult)
    }

    /** Best-effort abandon of the in-flight session; default no-op keeps fakes trivial (T12). */
    fun cancelActiveSession() {}
}

/** Narrow SPI over PackageInstaller.Session so the pinned write protocol is JVM-testable. */
interface InstallSessionHandle : Closeable {
    fun openWrite(name: String, lengthBytes: Long): OutputStream
    fun fsync(stream: OutputStream)
    fun commit(intentSender: IntentSender?)
    override fun close()
}

/** Narrow SPI over PackageInstaller (session lifecycle + the commit status receiver). */
interface InstallSessionProvider {
    fun create(): Int
    fun open(sessionId: Int): InstallSessionHandle
    fun abandon(sessionId: Int)
    /** Sessions still alive on the installer; null = unknown (old platforms: preserve). */
    fun activeSessionIds(): Set<Int>?
    /** The status receiver handed to commit(); the platform fills its extras. */
    fun statusReceiverFor(sessionId: Int): IntentSender?
}

/**
 * B3/A5: a status broadcast's EXTRA_INTENT is untrusted data (session ids are
 * small and predictable). A confirmation target is trusted only when it is a
 * system/privileged app OR holds INSTALL_PACKAGES: the permissioncontroller /
 * packageinstaller confirm UI does not itself install (the system server does),
 * so an INSTALL_PACKAGES-only rule dropped the legitimate actor (device-proven).
 *
 * The target is the confirm Intent's component package when present, else its
 * explicit package. The platform builds the pending-action confirm as
 * new Intent(ACTION_CONFIRM_INSTALL).setPackage(getPackageInstallerPackageName())
 * with NO component (AOSP frameworks/base PackageInstallerSession
 * .sendPendingUserActionIntent, Android 13..master), so the intent package is
 * the normal source on device; the packageinstaller app is a system app and
 * passes the rule above. No target at all, or a foreign one, still drops.
 */
internal fun trustedConfirmTarget(
    componentPackage: String?,
    intentPackage: String? = null,
    isInstaller: (String) -> Boolean,
    isSystem: (String) -> Boolean,
): String? = (componentPackage ?: intentPackage)?.takeIf { isInstaller(it) || isSystem(it) }

/**
 * A5: whether [packageName] is a system/privileged app. FLAG_UPDATED_SYSTEM_APP
 * covers a updated system app (e.g. a Play-updated permissioncontroller).
 */
internal fun isSystemConfirmComponent(pm: PackageManager, packageName: String): Boolean = try {
    val info = pm.getApplicationInfo(packageName, 0)
    (info.flags and (ApplicationInfo.FLAG_SYSTEM or ApplicationInfo.FLAG_UPDATED_SYSTEM_APP)) != 0
} catch (_: PackageManager.NameNotFoundException) {
    false
}

/**
 * A5: signature-protected custom permission declared in the app manifest. Below
 * API 33 ContextCompat's RECEIVER_NOT_EXPORTED is IGNORED (the compat shim only
 * refuses foreign apps from 33 on), so the legacy path must enforce the sender
 * by framework registration permission instead.
 */
internal const val STATUS_RECEIVER_PERMISSION = "com.clonetheapp.INSTALL_STATUS_PROTECT"

/** Explicit registration guards, one per path; never both (below 33 flags don't exist). */
internal data class StatusReceiverRegistration(val permission: String?, val flags: Int)

internal fun statusReceiverRegistration(api: Int): StatusReceiverRegistration =
    if (api >= 33) {
        StatusReceiverRegistration(permission = null, flags = ContextCompat.RECEIVER_NOT_EXPORTED)
    } else {
        StatusReceiverRegistration(permission = STATUS_RECEIVER_PERMISSION, flags = 0)
    }

/** The real registration seam; JVM tests pin which guard each API level applies. */
internal fun registerStatusReceiver(
    context: Context,
    receiver: BroadcastReceiver,
    filter: IntentFilter,
    api: Int = Build.VERSION.SDK_INT,
) {
    val plan = statusReceiverRegistration(api)
    if (plan.permission != null) {
        @Suppress("UnspecifiedRegisterReceiverFlag")
        context.registerReceiver(receiver, filter, plan.permission, null)
    } else {
        ContextCompat.registerReceiver(context, receiver, filter, plan.flags)
    }
}

/**
 * Typed mapping of a PackageInstaller status failure to an ErrorCode. This is the
 * pinned INSTALL_POLICY_BLOCKED throw site: policy/blocked statuses (and
 * INSTALL_FAILED_POLICY_* messages) map there; storage maps to INSUFFICIENT_STORAGE;
 * everything else is the generic session failure.
 */
internal fun installFailureCode(status: Int, message: String?): ErrorCode = when {
    status == PackageInstaller.STATUS_FAILURE_BLOCKED -> ErrorCode.INSTALL_POLICY_BLOCKED
    message?.contains("INSTALL_FAILED_POLICY") == true -> ErrorCode.INSTALL_POLICY_BLOCKED
    status == PackageInstaller.STATUS_FAILURE_STORAGE -> ErrorCode.INSUFFICIENT_STORAGE
    else -> ErrorCode.INSTALL_SESSION_FAILED
}

/** Platform status text: strip ISO control + Unicode FORMAT (bidi/zero-width), cap 240, blank -> null. */
internal fun sanitizeStatusMessage(message: String?): String? =
    message?.let { raw ->
        val clean = raw.map { if (Character.isISOControl(it) || Character.getType(it) == Character.FORMAT.toInt()) ' ' else it }
            .joinToString("").trim().take(240).ifEmpty { null }
        clean
    }

/**
 * filesDir/install-sessions.json: a fixed-schema JSON array of session records,
 * hand-rolled like core's CloneMeta.jsonBytes (no JSON dependency). Advisory
 * reconciliation state only: a corrupt file reads as empty and is rewritten.
 */
class SessionJournal(private val file: File) {
    enum class State { ACTIVE, DONE, FAILED, CANCELED }

    data class Entry(val sessionId: Int, val pkg: String, val state: State, val createdAtMs: Long)

    fun read(): List<Entry> = try {
        val text = file.readText().trim()
        if (!text.startsWith("[") || !text.endsWith("]")) {
            emptyList()
        } else {
            text.substring(1, text.length - 1)
                .split("},{")
                .filter { it.isNotBlank() }
                .map { raw ->
                    val body = raw.trim().removePrefix("{").removeSuffix("}")
                    fun field(name: String): String =
                        body.substringAfter("\"$name\":").substringBefore(",").trim().trim('"')
                    Entry(field("sessionId").toInt(), field("pkg"), State.valueOf(field("state")), field("createdAtMs").toLong())
                }
        }
    } catch (_: Exception) {
        emptyList()
    }

    @Synchronized
    fun upsert(entry: Entry) {
        val rest = read().filterNot { it.sessionId == entry.sessionId }
        write(rest + entry)
    }

    @Synchronized
    fun remove(sessionId: Int) = write(read().filterNot { it.sessionId == sessionId })

    private fun write(entries: List<Entry>) {
        file.parentFile?.mkdirs()
        val body = entries.joinToString(",") { e ->
            "{\"sessionId\":${e.sessionId},\"pkg\":\"${e.pkg}\",\"state\":\"${e.state.name}\",\"createdAtMs\":${e.createdAtMs}}"
        }
        file.writeText("[$body]")
    }
}

/**
 * The pinned PackageInstaller session protocol (plan Task 12), testable against
 * fakes: unique member names, openWrite -> complete streaming -> fsync -> close
 * -> single commit(status receiver); journal install-sessions.json; status
 * callback maps failures to typed codes; cancel abandons; reconciliation on
 * start preserves sessions awaiting user action and abandons failed/canceled/stale.
 *
 * Cancellation is a monotonic episode token ([claim]): the caller claims before
 * queueing, cancelActive invalidates the current token AND directly abandons the
 * live session (never queued behind start). start holds NO monitor across the
 * copy; it re-checks the token at the pinned points: entry, per member, per
 * copy chunk, and immediately before commit. Status extras are processed only
 * for the episode's own session id (session-id correlation).
 */
internal class InstallSessionCoordinator(
    private val provider: InstallSessionProvider,
    private val journal: SessionJournal,
    private val nowMs: () -> Long = { System.currentTimeMillis() },
) {
    private val episode = java.util.concurrent.atomic.AtomicLong(0)
    @Volatile private var liveSessionId = -1 // session owned by the in-flight start
    @Volatile private var episodeSessionId = -1 // correlator: the session this episode committed
    @Volatile private var pendingUserActionDelivered = false
    private val abandonedOnce = HashSet<Int>()
    private var onOutcome: ((InstallOutcome) -> Unit)? = null

    /** Claims an episode; a later [cancelActive] invalidates the claim before any session exists. */
    fun claim(): Long = episode.incrementAndGet()

    fun start(claimed: Long, members: List<File>, clonePackage: String, onOutcome: (InstallOutcome) -> Unit) {
        this.onOutcome = onOutcome
        pendingUserActionDelivered = false
        if (claimed != episode.get()) return // canceled while queued/in preflight: no session, no outcome
        val sessionId = try {
            provider.create()
        } catch (e: SecurityException) {
            // No REQUEST_INSTALL_PACKAGES grant (appop/permission): policy denies sideloading.
            onOutcome(InstallOutcome.Failed(ErrorCode.INSTALL_POLICY_BLOCKED))
            return
        } catch (e: Exception) {
            // FIX: EVERY session-path failure delivers a typed outcome; none may escape.
            onOutcome(InstallOutcome.Failed(ErrorCode.INSTALL_SESSION_FAILED))
            return
        }
        val session = try {
            provider.open(sessionId)
        } catch (e: Exception) {
            failSession(sessionId, ErrorCode.INSTALL_SESSION_FAILED)
            return
        }
        journal.upsert(SessionJournal.Entry(sessionId, clonePackage, SessionJournal.State.ACTIVE, nowMs()))
        liveSessionId = sessionId
        episodeSessionId = sessionId
        try {
            // Pinned protocol: unique member names, openWrite -> complete streaming ->
            // fsync -> close, then a single commit of the status receiver.
            val names = uniqueNames(members.map { it.name })
            for ((name, file) in names.zip(members)) {
                if (claimed != episode.get()) { canceledStart(sessionId, session); return }
                val out = session.openWrite(name, file.length())
                try {
                    file.inputStream().use { input ->
                        val buf = ByteArray(COPY_BUFFER_BYTES)
                        while (true) {
                            if (claimed != episode.get()) { canceledStart(sessionId, session); return }
                            val n = input.read(buf)
                            if (n < 0) break
                            out.write(buf, 0, n)
                        }
                    }
                    session.fsync(out)
                } finally {
                    out.close()
                }
            }
            if (claimed != episode.get()) { canceledStart(sessionId, session); return } // never commit a dead episode
            session.commit(provider.statusReceiverFor(sessionId))
            session.close()
            // liveSessionId stays set: the session is still live (user action /
            // platform work) until a terminal status or a cancel; canceling here
            // must keep invalidating the correlator so late statuses are ignored.
        } catch (e: Exception) {
            failSession(sessionId, ErrorCode.INSTALL_SESSION_FAILED)
        }
    }

    /** Status extras from the commit status receiver, marshaled by the thin adapter. */
    @Synchronized
    fun onStatus(status: Int, message: String?, confirmSender: IntentSender?, statusSessionId: Int) {
        // Session-id correlation: only the episode's own session may complete or fail it;
        // a stale id from a canceled/previous session is ignored outright.
        if (statusSessionId != episodeSessionId) return
        when {
            status == PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                // Awaiting user action: the session stays alive (journal keeps ACTIVE).
                if (!pendingUserActionDelivered) {
                    pendingUserActionDelivered = true
                    onOutcome?.invoke(InstallOutcome.PendingUserAction(confirmSender))
                }
            }
            status == PackageInstaller.STATUS_SUCCESS -> {
                episodeSessionId = -1
                liveSessionId = -1
                journal.remove(statusSessionId)
                onOutcome?.invoke(InstallOutcome.Success())
            }
            else -> failSession(statusSessionId, installFailureCode(status, message), sanitizeStatusMessage(message))
        }
    }

    /**
     * VM cancel: invalidates the episode token (a queued/preflight start will
     * not create a session) and DIRECTLY abandons the live session; no terminal
     * outcome is ever delivered for a canceled episode.
     */
    @Synchronized
    fun cancelActive() {
        episode.incrementAndGet()
        val sessionId = liveSessionId
        if (sessionId < 0) return
        liveSessionId = -1
        episodeSessionId = -1
        journal.remove(sessionId) // CANCELED state never lingers: reconcile would only prune it
        abandonOnce(sessionId)
    }

    /** Reconciliation on start: preserve awaiting-user-action sessions, prune the rest. */
    @Synchronized
    fun reconcile() {
        val alive = provider.activeSessionIds()
        for (entry in journal.read()) {
            val preserved = entry.state == SessionJournal.State.ACTIVE && (alive == null || entry.sessionId in alive)
            if (preserved) continue
            // Stale (installer no longer lists it) or failed/canceled leftover.
            if (alive != null && entry.sessionId in alive) abandonOnce(entry.sessionId)
            journal.remove(entry.sessionId)
        }
    }

    private fun failSession(sessionId: Int, code: ErrorCode, detail: String? = null) {
        liveSessionId = -1
        episodeSessionId = -1 // late statuses for the failed session are ignored
        journal.remove(sessionId)
        abandonOnce(sessionId)
        onOutcome?.invoke(InstallOutcome.Failed(code, detail))
    }

    /** Canceled mid-start: cleanup without an outcome (cancelActive already abandoned). */
    private fun canceledStart(sessionId: Int, session: InstallSessionHandle) {
        liveSessionId = -1
        episodeSessionId = -1
        journal.remove(sessionId)
        abandonOnce(sessionId) // idempotent when cancelActive got here first
        runCatching { session.close() }
    }

    private fun abandonOnce(sessionId: Int) {
        val first = synchronized(abandonedOnce) { abandonedOnce.add(sessionId) }
        if (first) provider.abandon(sessionId)
    }

    private companion object {
        const val COPY_BUFFER_BYTES = 64 * 1024
    }
}

/**
 * The real thin wrapper: PackageInstaller session creation, a same-signature
 * status broadcast receiver (A5: permission below 33, NOT_EXPORTED at 33+), and
 * main-thread marshaling of outcomes. All sequencing lives in
 * [InstallSessionCoordinator] (fakes cover it on JVM).
 */
class AndroidInstallAdapter(context: Context) : InstallAdapter {
    private val appContext = context.applicationContext
    private val installer = appContext.packageManager.packageInstaller
    private val coordinator = InstallSessionCoordinator(
        AndroidSessions(),
        SessionJournal(File(appContext.filesDir, JOURNAL_FILE)),
    )
    private val worker = Executors.newSingleThreadExecutor { r -> Thread(r, "install-session").apply { isDaemon = true } }
    private val main = Handler(Looper.getMainLooper())

    private val statusReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)
            val message = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE)
            val sessionId = intent.getIntExtra(EXTRA_SESSION_ID, 0)
            val confirm = intent.confirmIntentExtra()
            // B3/A5: never launch a component a spoofed broadcast supplied (the
            // platform confirm intent is package-scoped, so the explicit package
            // is the fallback target); the legitimate system confirm UI is
            // accepted without INSTALL_PACKAGES.
            val confirmComponent = confirm?.component?.packageName
            val confirmPackage = confirm?.getPackage()
            val pm = appContext.packageManager
            val trustedPackage = trustedConfirmTarget(
                confirmComponent,
                confirmPackage,
                isInstaller = { pkg -> pm.checkPermission(Manifest.permission.INSTALL_PACKAGES, pkg) == PackageManager.PERMISSION_GRANTED },
                isSystem = { pkg -> isSystemConfirmComponent(pm, pkg) },
            )
            if (confirm != null && trustedPackage == null) {
                Log.w(TAG, "dropped status: untrusted confirm target ${confirmComponent ?: confirmPackage}")
                return
            }
            val sender = if (confirm != null) {
                val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_ONE_SHOT or
                    (if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_IMMUTABLE else 0)
                PendingIntent.getActivity(appContext, sessionId, confirm, flags).intentSender
            } else {
                null
            }
            main.post { coordinator.onStatus(status, message, sender, sessionId) }
        }
    }

    init {
        // B3/A5: API 33+ uses RECEIVER_NOT_EXPORTED; below 33 that flag does NOT
        // exist (ContextCompat ignores it), so the receiver is registered under a
        // same-signature custom permission instead. One guard per path.
        registerStatusReceiver(appContext, statusReceiver, IntentFilter(ACTION_INSTALL_STATUS))
        worker.execute { coordinator.reconcile() }
    }

    override fun install(
        members: List<File>,
        clonePackage: String,
        intent: InstallIntent,
        onResult: (InstallOutcome) -> Unit,
    ) {
        // intent: preflight (PreflightInstallAdapter) already applied the Fresh/Update
        // policy; MODE_FULL_INSTALL handles both on the platform side.
        val claimed = coordinator.claim() // cancels after this point kill the episode
        worker.execute {
            coordinator.start(claimed, members, clonePackage) { outcome -> main.post { onResult(outcome) } }
        }
    }

    override fun cancelActiveSession() {
        // Direct, never queued behind start: invalidates the episode token and
        // abandons the live session on the caller's thread (binder call).
        coordinator.cancelActive()
    }

    private inner class AndroidSessions : InstallSessionProvider {
        override fun create(): Int =
            installer.createSession(PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL))

        override fun open(sessionId: Int): InstallSessionHandle = AndroidSession(installer.openSession(sessionId))

        override fun abandon(sessionId: Int) {
            try {
                installer.abandonSession(sessionId)
            } catch (_: SecurityException) {
                // Already gone (abandoned/finished): reconciliation only prunes state.
            } catch (_: IllegalArgumentException) {
            }
        }

        override fun activeSessionIds(): Set<Int>? =
            if (Build.VERSION.SDK_INT >= 29) installer.mySessions.mapNotNull { it?.sessionId }.toSet() else null

        override fun statusReceiverFor(sessionId: Int): IntentSender {
            val intent = Intent(ACTION_INSTALL_STATUS)
                .setPackage(appContext.packageName)
                .putExtra(EXTRA_SESSION_ID, sessionId)
            val flags = PendingIntent.FLAG_UPDATE_CURRENT or
                (if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0)
            return PendingIntent.getBroadcast(appContext, sessionId, intent, flags).intentSender
        }
    }

    private class AndroidSession(private val session: PackageInstaller.Session) : InstallSessionHandle {
        override fun openWrite(name: String, lengthBytes: Long): OutputStream =
            session.openWrite(name, 0, lengthBytes)

        override fun fsync(stream: OutputStream) = session.fsync(stream)

        override fun commit(intentSender: IntentSender?) {
            if (intentSender != null) session.commit(intentSender)
        }

        override fun close() = session.close()
    }

    private companion object {
        const val TAG = "CloneInstall"
        const val ACTION_INSTALL_STATUS = "com.clonetheapp.INSTALL_STATUS"
        const val EXTRA_SESSION_ID = "com.clonetheapp.EXTRA_SESSION_ID"
        const val JOURNAL_FILE = "install-sessions.json"

        fun Intent.confirmIntentExtra(): Intent? =
            if (Build.VERSION.SDK_INT >= 33) {
                getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java)
            } else {
                @Suppress("DEPRECATION")
                getParcelableExtra(Intent.EXTRA_INTENT) as Intent?
            }
    }
}
