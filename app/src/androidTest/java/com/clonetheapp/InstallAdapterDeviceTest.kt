package com.clonetheapp

import android.app.Instrumentation
import android.content.Context
import com.clonetheapp.adapters.AndroidInstallAdapter
import com.clonetheapp.adapters.InstallIntent
import com.clonetheapp.adapters.InstallOutcome
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Device test FILE (executed in T13). The app module has NO instrumentation
 * dependency (Task 12 ambiguity resolution: none may be added), so this is a
 * bare framework pattern: no androidx.test, no InstrumentationRegistry, no
 * JUnit annotations. T13's CloneInstrumentationRunner supplies the
 * instrumentation and target context and invokes each `run*` method; a method
 * throws AssertionError on failure and returns normally on success.
 */
class InstallAdapterDeviceTest {

    private fun check(name: String, ok: Boolean) {
        if (!ok) throw AssertionError("FAILED: $name")
    }

    private fun installBlocking(adapter: AndroidInstallAdapter, members: List<File>, pkg: String): InstallOutcome {
        val latch = CountDownLatch(1)
        var outcome: InstallOutcome? = null
        instrumentationMain {
            adapter.install(members, pkg, InstallIntent.FreshInstall) {
                outcome = it
                latch.countDown()
            }
        }
        check("install delivers an outcome within 60s", latch.await(60, TimeUnit.SECONDS))
        return outcome!!
    }

    private fun instrumentationMain(block: () -> Unit) {
        // CloneInstrumentationRunner invokes run* on the instrumentation worker
        // thread, never main: the adapter marshals outcomes to the main looper,
        // so a main-thread invocation would deadlock here. The wait is bounded
        // so a violated invocation contract fails instead of hanging forever.
        val latch = CountDownLatch(1)
        android.os.Handler(android.os.Looper.getMainLooper()).post {
            try {
                block()
            } finally {
                latch.countDown()
            }
        }
        check("main-post completes within 60s", latch.await(60, TimeUnit.SECONDS))
    }

    /**
     * Protocol: our own APK streams through a real PackageInstaller session;
     * the commit status comes back as a REAL sender (never null) for the
     * user-confirmation dialog; cancel abandons the session and clears the
     * journal; the NEXT install delivers a FRESH sender (pendingSender refresh).
     */
    fun runPendingUserActionAndRefresh(instrumentation: Instrumentation, context: Context) {
        val self = File(context.applicationInfo.sourceDir!!)
        val adapter = AndroidInstallAdapter(context)
        val journal = File(context.filesDir, "install-sessions.json")

        val first = installBlocking(adapter, listOf(self), context.packageName)
        check("first install is a pending user action", first is InstallOutcome.PendingUserAction)
        val sender = (first as InstallOutcome.PendingUserAction).intentSender
        check("real protocol delivers a non-null IntentSender", sender != null)
        check("awaiting user action keeps the session journal", journal.readText().contains(context.packageName))

        adapter.cancelActiveSession()
        // cancelActive is direct (caller thread): the session is abandoned and
        // the journal entry removed before cancelActiveSession returns.
        val cleared = !journal.exists() || journal.readText() == "[]"
        check("cancel abandons the in-flight session", cleared)

        val second = installBlocking(adapter, listOf(self), context.packageName)
        check("next install gets a fresh pending action", second is InstallOutcome.PendingUserAction)
        check(
            "pendingSender refresh per install (one-shot senders are not reused)",
            (second as InstallOutcome.PendingUserAction).intentSender != sender,
        )
        adapter.cancelActiveSession()
    }

    /** Policy rejection path: a status callback failure arrives as a typed InstallOutcome.Failed. */
    fun runFailureMappingIsTyped(instrumentation: Instrumentation, context: Context) {
        val outcome = installBlocking(AndroidInstallAdapter(context), listOf(File("/nonexistent/base.apk")), "com.clone")
        check(
            "an unreadable member surfaces the generic session failure, typed",
            outcome is InstallOutcome.Failed && outcome.code == com.clonetheapp.core.error.ErrorCode.INSTALL_SESSION_FAILED,
        )
    }
}
