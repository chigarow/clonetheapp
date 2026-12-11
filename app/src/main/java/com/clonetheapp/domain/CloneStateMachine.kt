package com.clonetheapp.domain

import android.content.IntentSender
import com.clonetheapp.core.container.CloneArtifact
import com.clonetheapp.core.error.ErrorCode
import com.clonetheapp.core.pipeline.CloneSpec

/** Pinned shell states (plan Task 11). */
sealed interface CloneState {
    data object Idle : CloneState
    data class SourceReady(
        val summary: SourceSummary,
        val suggestedPackage: String,
        val suggestedLabel: String,
    ) : CloneState

    data class FormConfirmed(val spec: CloneSpec) : CloneState
    data class Running(val stage: String, val progressPct: Int) : CloneState

    /**
     * Awaiting the install user action. [intentSender] is the confirmation to
     * launch (null until the adapter delivers one; fakes ride null). The
     * non-null sender cannot be constructed on the JVM, so its carrying is
     * device-verified (T12 real sender); JVM tests pin acceptance and shape.
     */
    data class InstallPending(val intentSender: IntentSender? = null) : CloneState

    /**
     * [installReconciled]: the install status reported a failure but PackageManager
     * proved the clone present; the result is still a success (B9), flagged so the
     * reconciliation stays visible in the result model.
     */
    data class Done(
        val artifact: CloneArtifact,
        val installBlockedBy: ErrorCode?,
        val installReconciled: Boolean = false,
        /** F2: the sanitized platform rejection text riding the install blocker. */
        val installBlockDetail: String? = null,
    ) : CloneState
    data class Failed(
        val code: ErrorCode,
        val member: String? = null,
        /** F2: the sanitized typed failure detail. */
        val detail: String? = null,
    ) : CloneState
}

/** Pinned shell events (plan Task 11). */
sealed interface CloneEvent {
    data class FilePicked(val summary: SourceSummary, val installed: Set<String> = emptySet()) : CloneEvent
    data class InstalledAppChosen(val summary: SourceSummary, val installed: Set<String> = emptySet()) : CloneEvent
    data class FormSubmitted(
        val clonePackage: String,
        val labelLiteral: String?,
        val keepOriginalLabel: Boolean,
    ) : CloneEvent

    /** One-touch update from history: re-enter the confirmed form with the stored spec. */
    data class UpdateStarted(val spec: CloneSpec) : CloneEvent

    data class Progress(val stage: String, val progressPct: Int) : CloneEvent
    data object InstallRequested : CloneEvent
    /** Null sender in tests/fakes; the real sender arrives from the install adapter (T12). */
    data class InstallUserActionReady(val intentSender: IntentSender?) : CloneEvent
    data class InstallCompleted(
        val blockedBy: ErrorCode? = null,
        val reconciled: Boolean = false,
        /** F2: a sanitized platform status message (already stripped and capped by the adapter). */
        val detail: String? = null,
    ) : CloneEvent
    data class Succeeded(val artifact: CloneArtifact) : CloneEvent
    data class Failure(val code: ErrorCode, val member: String? = null, val detail: String? = null) : CloneEvent
    data object Canceled : CloneEvent
}

/**
 * Pure shell state machine. keepScreenOn is true EXACTLY in Running (spec R5);
 * InstallPending does not hold it. Keep/Export stay available in Done even when
 * installBlockedBy is set.
 */
class CloneStateMachine {
    var state: CloneState = CloneState.Idle
        private set
    private var lastArtifact: CloneArtifact? = null

    /** Sender delivered while still Running (T12 may fire before the run exits); reused by the next InstallRequested. */
    private var pendingSender: android.content.IntentSender? = null

    /** R5 binding: the flag is held EXACTLY in Running; InstallPending and terminals release it. */
    val keepScreenOn: Boolean get() = state is CloneState.Running

    /** Keep/Export stay available on the Result screen even when installBlockedBy is set. */
    val canKeep: Boolean get() = state is CloneState.Done
    val canExport: Boolean get() = state is CloneState.Done

    fun dispatch(event: CloneEvent) {
        if (event is CloneEvent.Succeeded) lastArtifact = event.artifact
        state = reduce(state, event)
    }

    private fun reduce(s: CloneState, e: CloneEvent): CloneState = when (e) {
        is CloneEvent.FilePicked ->
            if (s is CloneState.Idle || s is CloneState.SourceReady) sourceReady(e.summary, e.installed) else s

        is CloneEvent.InstalledAppChosen ->
            if (s is CloneState.Idle || s is CloneState.SourceReady) sourceReady(e.summary, e.installed) else s

        is CloneEvent.FormSubmitted ->
            if (s is CloneState.SourceReady && PackageNameValidator.isValidClonePackage(e.clonePackage)) {
                CloneState.FormConfirmed(
                    CloneSpec(s.summary.originalPackage, e.clonePackage, e.labelLiteral, e.keepOriginalLabel),
                )
            } else {
                s
            }

        is CloneEvent.UpdateStarted -> if (s is CloneState.Idle) CloneState.FormConfirmed(e.spec) else s

        is CloneEvent.Progress -> when (s) {
            is CloneState.FormConfirmed -> CloneState.Running(e.stage, e.progressPct)
            is CloneState.Running -> s.copy(stage = e.stage, progressPct = e.progressPct)
            else -> s
        }

        is CloneEvent.InstallRequested -> if (s is CloneState.Done) CloneState.InstallPending(pendingSender) else s

        // Accepted from Running (stored for the next InstallRequested) and InstallPending
        // (carried by the state for the UI launcher).
        is CloneEvent.InstallUserActionReady -> when (s) {
            is CloneState.Running -> {
                pendingSender = e.intentSender; s
            }
            is CloneState.InstallPending -> s.copy(intentSender = e.intentSender)
            else -> s
        }
        is CloneEvent.InstallCompleted ->
            if (s is CloneState.InstallPending) {
                // T12 (pendingSender refresh per install): a consumed episode's sender
                // must never ride into the next one; PackageInstaller senders are one-shot.
                pendingSender = null
                lastArtifact?.let { CloneState.Done(it, e.blockedBy, e.reconciled, e.detail) } ?: s
            } else {
                s
            }
        is CloneEvent.Succeeded ->
            if (s is CloneState.Running || s is CloneState.FormConfirmed) CloneState.Done(e.artifact, null) else s

        is CloneEvent.Failure ->
            // T11 states plus Done: storage/export failures surface from the
            // result screen (Task 12 fix round 1) instead of being swallowed.
            // Plus Idle (task 14, council B1): a typed SAF pick failure reaches
            // the user from the Sources screen, it is never silently dropped.
            if (s is CloneState.Idle || s is CloneState.Running || s is CloneState.FormConfirmed ||
                s is CloneState.InstallPending || s is CloneState.Done
            ) {
                CloneState.Failed(e.code, e.member, e.detail)
            } else {
                s
            }
        is CloneEvent.Canceled -> {
            pendingSender = null
            CloneState.Idle
        }
    }

    private fun sourceReady(summary: SourceSummary, installed: Set<String>): CloneState.SourceReady {
        val pkg = PackageNameGenerator.nextFree(summary.originalPackage, installed)
        val n = pkg.removePrefix(summary.originalPackage).toIntOrNull() ?: 2
        return CloneState.SourceReady(summary, pkg, "${summary.labelBase} $n")
    }
}
