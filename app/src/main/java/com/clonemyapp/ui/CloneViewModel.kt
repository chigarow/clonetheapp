package com.clonemyapp.ui

import com.clonemyapp.adapters.AppEntry
import com.clonemyapp.adapters.InstallAdapter
import com.clonemyapp.adapters.InstallIntent
import com.clonemyapp.adapters.InstallOutcome
import com.clonemyapp.adapters.InstalledAppsAdapter
import com.clonemyapp.adapters.OutputStore
import com.clonemyapp.adapters.SafAdapter
import com.clonemyapp.core.container.CloneArtifact
import com.clonemyapp.core.error.CloneException
import com.clonemyapp.core.pipeline.CloneSpec
import com.clonemyapp.domain.CloneEvent
import com.clonemyapp.domain.CloneState
import com.clonemyapp.domain.CloneStateMachine
import com.clonemyapp.domain.SourceSummary
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/**
 * Thin plain state-holder between the XML screens and the domain machine; the
 * Activity renders from [state]. Adapters are injected seams with fakes until
 * Task 12. Only [CloneException] from the pipeline is typed; any other throwable
 * is a programming error and crashes honestly. Progress is coarse: the real
 * pipeline has no progress callback, so wiring reports stage boundaries only.
 */
class CloneViewModel(
    private val machine: CloneStateMachine = CloneStateMachine(),
    private val saf: SafAdapter,
    private val installedApps: InstalledAppsAdapter,
    private val installAdapter: InstallAdapter,
    private val output: OutputStore,
    private val runPipeline: suspend (CloneSpec, onProgress: (String, Int) -> Unit) -> CloneArtifact,
    private val scope: CoroutineScope = CoroutineScope(Dispatchers.Main.immediate),
) {
    /** Invoked after every machine transition; the Activity re-renders. */
    var onUpdate: (() -> Unit)? = null

    val state: CloneState get() = machine.state
    val keepScreenOn: Boolean get() = machine.keepScreenOn
    val canKeep: Boolean get() = machine.canKeep
    val canExport: Boolean get() = machine.canExport
    val artifact: CloneArtifact? get() = (state as? CloneState.Done)?.artifact

    fun listInstalled(): List<AppEntry> = installedApps.listInstalled()

    fun pickApkFile() {
        saf.openApk { summary -> dispatch(CloneEvent.FilePicked(summary, installedPackages())) }
    }

    fun chooseInstalled(entry: AppEntry) {
        dispatch(
            CloneEvent.InstalledAppChosen(
                SourceSummary(entry.packageName, entry.label, resolvedLabel = entry.label),
                installedPackages(),
            ),
        )
    }

    fun submit(clonePackage: String, label: String, keepOriginalLabel: Boolean) {
        dispatch(
            CloneEvent.FormSubmitted(
                clonePackage,
                if (keepOriginalLabel) null else label.ifBlank { null },
                keepOriginalLabel,
            ),
        )
        if (state is CloneState.FormConfirmed) startRun()
    }

    fun cancel() = dispatch(CloneEvent.Canceled)

    fun install() {
        val spec = activeSpec ?: return
        val toInstall = artifact ?: return
        dispatch(CloneEvent.InstallRequested)
        if (state !is CloneState.InstallPending) return
        scope.launch {
            val members = when (toInstall) {
                is CloneArtifact.ApksArchive -> toInstall.members
                is CloneArtifact.SingleApk -> listOf(toInstall.file)
            }
            when (val outcome = installAdapter.install(members, spec.clonePackage, InstallIntent.FreshInstall)) {
                is InstallOutcome.PendingUserAction -> dispatch(CloneEvent.InstallUserActionReady(outcome.intentSender))
                is InstallOutcome.Failed -> dispatch(CloneEvent.InstallCompleted(outcome.code))
                InstallOutcome.Success -> dispatch(CloneEvent.InstallCompleted())
            }
        }
    }

    fun keep() {
        val toKeep = artifact ?: return
        output.keep(toKeep)
    }

    fun export() {
        val toExport = artifact ?: return
        output.export(toExport) { onUpdate?.invoke() }
    }

    private var activeSpec: CloneSpec? = null

    private fun startRun() {
        val spec = (state as? CloneState.FormConfirmed)?.spec ?: return
        activeSpec = spec
        scope.launch {
            try {
                dispatch(CloneEvent.Succeeded(runPipeline(spec) { stage, pct -> dispatch(CloneEvent.Progress(stage, pct)) }))
            } catch (e: CloneException) {
                dispatch(CloneEvent.Failure(e.code, e.member))
            }
        }
    }

    private fun installedPackages(): Set<String> = installedApps.listInstalled().map { it.packageName }.toSet()

    private fun dispatch(event: CloneEvent) {
        machine.dispatch(event)
        onUpdate?.invoke()
    }
}
