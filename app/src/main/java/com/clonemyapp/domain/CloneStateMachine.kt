package com.clonemyapp.domain

import android.content.IntentSender
import com.clonemyapp.core.container.CloneArtifact
import com.clonemyapp.core.error.ErrorCode
import com.clonemyapp.core.pipeline.CloneSpec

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
    data object InstallPending : CloneState
    data class Done(val artifact: CloneArtifact, val installBlockedBy: ErrorCode?) : CloneState
    data class Failed(val code: ErrorCode, val member: String? = null) : CloneState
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

    data class Progress(val stage: String, val progressPct: Int) : CloneEvent
    data object InstallRequested : CloneEvent
    /** Null sender in tests/fakes; the real sender arrives from the install adapter (T12). */
    data class InstallUserActionReady(val intentSender: IntentSender?) : CloneEvent
    data class InstallCompleted(val blockedBy: ErrorCode? = null) : CloneEvent
    data class Succeeded(val artifact: CloneArtifact) : CloneEvent
    data class Failure(val code: ErrorCode, val member: String? = null) : CloneEvent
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
            if (s is CloneState.SourceReady && PackageNameValidator.isValid(e.clonePackage)) {
                CloneState.FormConfirmed(
                    CloneSpec(s.summary.originalPackage, e.clonePackage, e.labelLiteral, e.keepOriginalLabel),
                )
            } else {
                s
            }

        is CloneEvent.Progress -> when (s) {
            is CloneState.FormConfirmed -> CloneState.Running(e.stage, e.progressPct)
            is CloneState.Running -> s.copy(stage = e.stage, progressPct = e.progressPct)
            else -> s
        }

        is CloneEvent.InstallRequested -> if (s is CloneState.Done) CloneState.InstallPending else s
        is CloneEvent.InstallUserActionReady -> s
        is CloneEvent.InstallCompleted ->
            if (s is CloneState.InstallPending) lastArtifact?.let { CloneState.Done(it, e.blockedBy) } ?: s else s
        is CloneEvent.Succeeded -> if (s is CloneState.Running) CloneState.Done(e.artifact, null) else s
        is CloneEvent.Failure ->
            if (s is CloneState.Running || s is CloneState.InstallPending) CloneState.Failed(e.code, e.member) else s
        is CloneEvent.Canceled -> CloneState.Idle
    }

    private fun sourceReady(summary: SourceSummary, installed: Set<String>): CloneState.SourceReady {
        val pkg = PackageNameGenerator.nextFree(summary.originalPackage, installed)
        val n = pkg.removePrefix(summary.originalPackage).toIntOrNull() ?: 2
        return CloneState.SourceReady(summary, pkg, "${summary.labelBase} $n")
    }
}
