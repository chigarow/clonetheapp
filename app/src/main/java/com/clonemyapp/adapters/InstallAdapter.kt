package com.clonemyapp.adapters

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageInstaller
import android.os.Build
import android.os.Handler
import android.os.Looper
import com.clonemyapp.core.error.ErrorCode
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
    data class Failed(val code: ErrorCode) : InstallOutcome
    data object Success : InstallOutcome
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
 * One install runs at a time (the VM's generation guards already serialize
 * episodes); status events for any other session are ignored.
 */
internal class InstallSessionCoordinator(
    private val provider: InstallSessionProvider,
    private val journal: SessionJournal,
    private val nowMs: () -> Long = { System.currentTimeMillis() },
) {
    private var activeSessionId = -1
    private var pendingUserActionDelivered = false
    private var onOutcome: ((InstallOutcome) -> Unit)? = null

    @Synchronized
    fun start(members: List<File>, clonePackage: String, onOutcome: (InstallOutcome) -> Unit) {
        activeSessionId = -1
        pendingUserActionDelivered = false
        this.onOutcome = onOutcome
        val sessionId = try {
            provider.create()
        } catch (e: SecurityException) {
            // No REQUEST_INSTALL_PACKAGES grant (appop/permission): policy denies sideloading.
            onOutcome(InstallOutcome.Failed(ErrorCode.INSTALL_POLICY_BLOCKED))
            return
        }
        val session = try {
            provider.open(sessionId)
        } catch (e: Exception) {
            abandon(sessionId, ErrorCode.INSTALL_SESSION_FAILED, onOutcome)
            return
        }
        journal.upsert(SessionJournal.Entry(sessionId, clonePackage, SessionJournal.State.ACTIVE, nowMs()))
        activeSessionId = sessionId
        try {
            // Pinned protocol: unique member names, openWrite -> complete streaming ->
            // fsync -> close, then a single commit of the status receiver.
            val names = uniqueNames(members.map { it.name })
            for ((name, file) in names.zip(members)) {
                val out = session.openWrite(name, file.length())
                try {
                    file.inputStream().use { input -> input.copyTo(out, COPY_BUFFER_BYTES) }
                    session.fsync(out)
                } finally {
                    out.close()
                }
            }
            if (activeSessionId != sessionId) {
                // Cancelled mid-stream: the session was already abandoned; commit nothing.
                return
            }
            session.commit(provider.statusReceiverFor(sessionId))
            session.close()
        } catch (e: IOException) {
            abandon(sessionId, ErrorCode.INSTALL_SESSION_FAILED, onOutcome)
        }
    }

    /** Status extras from the commit status receiver, marshaled by the thin adapter. */
    @Synchronized
    fun onStatus(status: Int, message: String?, confirmSender: IntentSender?) {
        val sessionId = activeSessionId
        if (sessionId < 0) return
        when {
            status == PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                // Awaiting user action: the session stays alive (journal keeps ACTIVE).
                if (!pendingUserActionDelivered) {
                    pendingUserActionDelivered = true
                    onOutcome?.invoke(InstallOutcome.PendingUserAction(confirmSender))
                }
            }
            status == PackageInstaller.STATUS_SUCCESS -> {
                activeSessionId = -1
                journal.remove(sessionId)
                onOutcome?.invoke(InstallOutcome.Success)
            }
            else -> abandon(sessionId, installFailureCode(status, message), onOutcome)
        }
    }

    /** VM cancel: abandon the in-flight session; no terminal outcome is delivered. */
    @Synchronized
    fun cancelActive() {
        val sessionId = activeSessionId
        if (sessionId < 0) return
        activeSessionId = -1
        onOutcome = null
        journal.remove(sessionId) // CANCELED state never lingers: reconcile would only prune it
        provider.abandon(sessionId)
    }

    /** Reconciliation on start: preserve awaiting-user-action sessions, prune the rest. */
    @Synchronized
    fun reconcile() {
        val alive = provider.activeSessionIds()
        for (entry in journal.read()) {
            val preserved = entry.state == SessionJournal.State.ACTIVE && (alive == null || entry.sessionId in alive)
            if (preserved) continue
            // Stale (installer no longer lists it) or failed/canceled leftover.
            if (alive != null && entry.sessionId in alive) provider.abandon(entry.sessionId)
            journal.remove(entry.sessionId)
        }
    }

    private fun abandon(sessionId: Int, code: ErrorCode, onOutcome: ((InstallOutcome) -> Unit)?) {
        if (activeSessionId == sessionId) activeSessionId = -1
        journal.remove(sessionId)
        provider.abandon(sessionId)
        onOutcome?.invoke(InstallOutcome.Failed(code))
    }

    private companion object {
        const val COPY_BUFFER_BYTES = 64 * 1024
    }
}

/**
 * The real thin wrapper: PackageInstaller session creation, a package-scoped
 * status broadcast receiver, and main-thread marshaling of outcomes. All
 * sequencing lives in [InstallSessionCoordinator] (fakes cover it on JVM).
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
            val sender = confirm?.let {
                val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_ONE_SHOT or
                    (if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_IMMUTABLE else 0)
                PendingIntent.getActivity(appContext, sessionId, it, flags).intentSender
            }
            main.post { coordinator.onStatus(status, message, sender) }
        }
    }

    init {
        val filter = IntentFilter(ACTION_INSTALL_STATUS)
        if (Build.VERSION.SDK_INT >= 33) {
            appContext.registerReceiver(statusReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            appContext.registerReceiver(statusReceiver, filter)
        }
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
        worker.execute {
            coordinator.start(members, clonePackage) { outcome -> main.post { onResult(outcome) } }
        }
    }

    override fun cancelActiveSession() {
        worker.execute { coordinator.cancelActive() }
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
        const val ACTION_INSTALL_STATUS = "com.clonemyapp.INSTALL_STATUS"
        const val EXTRA_SESSION_ID = "com.clonemyapp.EXTRA_SESSION_ID"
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
