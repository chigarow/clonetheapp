package com.clonetheapp.preflight

import com.clonetheapp.adapters.InstallAdapter
import com.clonetheapp.adapters.InstallIntent
import com.clonetheapp.adapters.InstallOutcome
import com.clonetheapp.core.container.MemberFacts
import com.clonetheapp.core.error.ErrorCode
import java.io.File

/** Device/installed-state inputs gathered once per install by the platform probe. */
data class PreflightProbe(
    val facts: MemberFacts,
    val deviceApi: Int,
    val freeBytes: Long,
    val installedSignerMatches: Boolean?,
    val installedVersionCode: Long?,
    val newVersionCode: Long?,
    val revisions: Pair<Int, Int>?,
)

/**
 * Pure install policy table (plan Task 12). Floors platform-doc verified at
 * execution (2026-12-08, exact quotes in task-12-report.md): *  - Android 14 / API 34: targetSdkVersion < 23 cannot be installed.
 *    developer.android.com/about/versions/14/behavior-changes-all#minimum-installable-target-api-level
 *  - Android 15 / API 35+: targetSdkVersion < 24 cannot be installed.
 *    developer.android.com/about/versions/15/behavior-changes-all#increased-minimum-target-sdk-version-from-23-to-24
 * Blockers are reported in pinned table order: sdk floor, storage, signer, downgrade.
 * Update-scoped checks (signer mismatch, downgrade) apply only when intent == Update;
 * targetSdk comes from the base MemberFacts (pinned T2 derivation), never a re-parse.
 */
open class InstallPreflight {
    open fun check(
        intent: InstallIntent,
        facts: MemberFacts,
        deviceApi: Int,
        requiredBytes: Long,
        freeBytes: Long,
        installedSignerMatches: Boolean?,
        installedVersionCode: Long?,
        newVersionCode: Long?,
        revisions: Pair<Int, Int>?,
    ): List<ErrorCode> {
        val blockers = mutableListOf<ErrorCode>()
        val targetSdk = effectiveTargetSdk(facts)
        val floor = when {
            deviceApi >= 35 -> 24
            deviceApi == 34 -> 23
            else -> null
        }
        if (floor != null && targetSdk < floor) blockers += ErrorCode.TARGET_SDK_INSTALL_BLOCKED
        if (requiredBytes > freeBytes) blockers += ErrorCode.INSUFFICIENT_STORAGE
        if (intent == InstallIntent.Update) {
            if (installedSignerMatches == false) blockers += ErrorCode.UPDATE_SIGNER_MISMATCH
            val downgrade = installedVersionCode != null && newVersionCode != null &&
                (
                    newVersionCode < installedVersionCode ||
                        (newVersionCode == installedVersionCode && revisions != null && revisions.second < revisions.first)
                    )
            if (downgrade) blockers += ErrorCode.VERSION_OR_REVISION_DOWNGRADE
        }
        return blockers
    }

    /** Pinned derivation (T2 MemberInspector): explicit targetSdk, else minSdk, else 1. */
    internal fun effectiveTargetSdk(facts: MemberFacts): Int = facts.targetSdk ?: facts.minSdk ?: 1
}

/**
 * Controller-pinned composite: preflight gates install(); a blocked preflight
 * NEVER creates a session (asserted in InstallPreflightTest with a recording
 * fake adapter). [runner] moves the probe+check off the caller thread;
 * [postOutcome] marshals the blocked outcome back (device: worker + main).
 */
class PreflightInstallAdapter(
    private val preflight: InstallPreflight,
    private val probe: (members: List<File>, clonePackage: String) -> PreflightProbe?,
    private val delegate: InstallAdapter,
    private val runner: (Runnable) -> Unit = { it.run() },
    private val postOutcome: (Runnable) -> Unit = { it.run() },
) : InstallAdapter {
    @Volatile private var pendingCancel = false // a cancel that landed while the probe ran

    // B2: the final re-check + delegate.install must be atomic against cancel,
    // or a cancel lands between them and the delegate still mints a session.
    private val claimLock = Any()

    override fun install(
        members: List<File>,
        clonePackage: String,
        intent: InstallIntent,
        onResult: (InstallOutcome) -> Unit,
    ) = install(members, clonePackage, intent, { true }, onResult)

    override fun install(
        members: List<File>,
        clonePackage: String,
        intent: InstallIntent,
        isEpisodeCurrent: () -> Boolean,
        onResult: (InstallOutcome) -> Unit,
    ) {
        pendingCancel = false // a fresh install call always starts a new episode
        runner {
            val probe = probe(members, clonePackage)
            if (pendingCancel) {
                pendingCancel = false
                return@runner // canceled during preflight: no session, no outcome
            }
            // FIX: fail-closed. A probe that could not establish facts is a typed
            // blocker, never a silent pass.
            if (probe == null) {
                postOutcome { onResult(InstallOutcome.Failed(ErrorCode.INPUT_UNREADABLE)) }
                return@runner
            }
            val blockers = preflight.check(
                intent, probe.facts, probe.deviceApi,
                members.sumOf { it.length() }, probe.freeBytes,
                probe.installedSignerMatches, probe.installedVersionCode,
                probe.newVersionCode, probe.revisions,
            )
            if (blockers.isEmpty()) {
                // B2: hold the same monitor cancelActiveSession takes, so the
                // re-check and the delegate's episode claim cannot interleave
                // with a cancel. A cancel lands either fully before (no session)
                // or fully after (it abandons the delegate's live session).
                synchronized(claimLock) {
                    if (pendingCancel) {
                        pendingCancel = false
                        return@runner
                    }
                    // F1: the caller may have dropped this episode (a Cancel landed
                    // between its own re-check and this call, and the entry reset
                    // pendingCancel). Never claim a session whose outcome will be
                    // discarded; never cancel here, a newer episode may own the live
                    // session.
                    if (!isEpisodeCurrent()) return@runner
                    delegate.install(members, clonePackage, intent, onResult)
                }
            } else {
                postOutcome { onResult(InstallOutcome.Failed(blockers.first())) }
            }
        }
    }

    override fun cancelActiveSession() {
        // B2: same monitor as the claim site — cancel either precedes the claim
        // entirely or abandons the session it created; never in between.
        synchronized(claimLock) {
            pendingCancel = true
            delegate.cancelActiveSession()
        }
    }
}
