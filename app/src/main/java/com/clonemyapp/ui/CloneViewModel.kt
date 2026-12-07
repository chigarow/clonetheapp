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
import com.clonemyapp.core.error.ErrorCode
import com.clonemyapp.core.pipeline.CloneSpec
import com.clonemyapp.domain.CloneEvent
import com.clonemyapp.domain.CloneState
import com.clonemyapp.domain.CloneStateMachine
import com.clonemyapp.domain.SourceSummary
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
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
    val ioDispatcher: kotlinx.coroutines.CoroutineDispatcher = Dispatchers.IO,
    private val scope: CoroutineScope = CoroutineScope(Dispatchers.Main.immediate),
) {
    /** Invoked after every machine transition; the Activity re-renders. */
    var onUpdate: (() -> Unit)? = null

    /** Invoked on the main dispatcher when the persisted store tree is revoked or mirror fails. */
    var onOutputRevoked: ((CloneException) -> Unit)? = null

    /** Invoked after a file pick lands (fix round 2, F2): lets the shell bind the staged artifact. */
    var onFilePicked: (() -> Unit)? = null

    init {
        // The store may fire the revoke callback from any thread (keep runs on
        // ioDispatcher); marshal it to the VM scope (main) before UI touches it.
        output.setOnTreeRevoked { e -> scope.launch { onOutputRevoked?.invoke(e) } }
    }

    val state: CloneState get() = machine.state
    val keepScreenOn: Boolean get() = machine.keepScreenOn
    val canKeep: Boolean get() = machine.canKeep
    val canExport: Boolean get() = machine.canExport
    val artifact: CloneArtifact? get() = (state as? CloneState.Done)?.artifact

    fun listInstalled(): List<AppEntry> = installedApps.listInstalled()

    /**
     * Pick generations (fix round 3, A3): a queued delivery from an older pick
     * must never land after a newer pick was issued. Callbacks are created at
     * DELIVERY time with the generation captured then (main-serialized in
     * onActivityResult, before any newer openApk can run), and each callback
     * re-checks the generation before dispatching.
     */
    @Volatile private var pickGeneration = 0L

    fun pickApkFile() {
        pickGeneration += 1
        saf.openApk()
    }

    /**
     * Launcher result for the SAF pick (fix round 2, F2): staging + manifest
     * mining run HERE on [ioDispatcher] (same shape as keep), never on the
     * main thread inside onActivityResult; typed failures surface through the
     * delivery's onError and land as a machine Failure in Idle.
     */
    fun onPickDelivered(uri: Any?) {
        // A cancellation carries nothing; dropping it here cannot invalidate a
        // newer pick's in-flight delivery (A3).
        if (uri == null) return
        val gen = pickGeneration
        scope.launch(ioDispatcher) {
            saf.onPicked(
                uri,
                onPicked = { summary ->
                    if (pickGeneration != gen) return@onPicked // stale delivery
                    onFilePicked?.invoke() // A4: staged bind lands FIRST; only then SourceReady renders
                    dispatch(CloneEvent.FilePicked(summary, installedPackages()))
                },
                onError = { e -> if (pickGeneration == gen) dispatch(CloneEvent.Failure(e.code, e.member)) },
            )
        }
    }

    /** Council B3: first-use output-folder affordance (Sources overflow). */
    fun chooseOutputFolder() {
        output.chooseFolder()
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

    fun cancel() {
        runJob?.cancel()
        runGeneration += 1 // invalidate any emissions from the cancelled run
        installGeneration += 1
        // T12 wiring: a cancelled episode abandons the in-flight install session.
        installAdapter.cancelActiveSession()
        dispatch(CloneEvent.Canceled)
    }

    fun install() {
        val spec = activeSpec ?: return
        val toInstall = artifact ?: return
        dispatch(CloneEvent.InstallRequested)
        // Unconditional after dispatch: nothing may bail between InstallRequested
        // and the adapter invocation, or a PendingUserAction outcome would be lost.
        installGeneration += 1
        val gen = installGeneration
        val members = when (toInstall) {
            is CloneArtifact.ApksArchive -> toInstall.members
            is CloneArtifact.SingleApk -> listOf(toInstall.file)
        }
        // T12 wiring: reinstalling over a live clone is an update (preflight's
        // signer/downgrade checks apply); a fresh package installs as fresh.
        val intent = if (spec.clonePackage in installedPackages()) InstallIntent.Update else InstallIntent.FreshInstall
        installAdapter.install(members, spec.clonePackage, intent) { outcome ->
            if (installGeneration != gen) return@install // stale install outcome
            when (outcome) {
                is InstallOutcome.PendingUserAction -> dispatch(CloneEvent.InstallUserActionReady(outcome.intentSender))
                is InstallOutcome.Failed -> dispatch(CloneEvent.InstallCompleted(outcome.code))
                InstallOutcome.Success -> dispatch(CloneEvent.InstallCompleted())
            }
        }
    }

    /**
     * Launcher result for the pending install user action (MainActivity.onActivityResult).
     * The machine applies it only in InstallPending; blocked-by codes arrive from the
     * adapter's status callback (T12) via InstallCompleted(code).
     */
    fun installActionCompleted() = dispatch(CloneEvent.InstallCompleted())

    fun keep() {
        val toKeep = artifact ?: return
        // FIX: file work runs off the main thread; storage failures surface as
        // a typed Failed state (machine accepts Failure in Done).
        scope.launch(ioDispatcher) {
            try {
                output.keep(toKeep)
            } catch (e: CloneException) {
                dispatch(CloneEvent.Failure(e.code, e.member))
            }
        }
    }

    fun export() {
        val toExport = artifact ?: return
        output.export(toExport) { result ->
            result.fold(
                onSuccess = { onUpdate?.invoke() },
                onFailure = { e ->
                    // FIX: SAF export failures are surfaced, not swallowed.
                    dispatch(CloneEvent.Failure((e as? CloneException)?.code ?: ErrorCode.OUTPUT_WRITE_FAILED))
                },
            )
        }
    }

    private var activeSpec: CloneSpec? = null
    @Volatile private var runGeneration = 0L
    @Volatile private var installGeneration = 0L
    private var runJob: Job? = null

    private fun startRun() {
        val spec = (state as? CloneState.FormConfirmed)?.spec ?: return
        if (runJob?.isActive == true) return // no second run while one is active
        runGeneration += 1
        val gen = runGeneration
        activeSpec = spec
        runJob = scope.launch {
            try {
                val artifact =
                    runPipeline(spec) { stage, pct -> if (runGeneration == gen) dispatch(CloneEvent.Progress(stage, pct)) }
                if (runGeneration != gen) return@launch // stale run terminal
                dispatch(CloneEvent.Succeeded(artifact))
            } catch (e: CloneException) {
                if (runGeneration != gen) return@launch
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
