package com.clonetheapp.ui

import com.clonetheapp.adapters.AppEntry
import com.clonetheapp.adapters.ExpectedInstallFacts
import com.clonetheapp.adapters.ExportOutcome
import com.clonetheapp.adapters.InstallAdapter
import com.clonetheapp.adapters.InstallIntent
import com.clonetheapp.adapters.InstallOutcome
import com.clonetheapp.adapters.InstallReconciler
import com.clonetheapp.adapters.InstalledAppsAdapter
import com.clonetheapp.adapters.OutputStore
import com.clonetheapp.adapters.SafAdapter
import com.clonetheapp.adapters.artifactInstallFacts
import com.clonetheapp.core.container.ApkSource
import com.clonetheapp.core.container.CloneArtifact
import com.clonetheapp.core.error.CloneException
import com.clonetheapp.core.error.ErrorCode
import com.clonetheapp.core.pipeline.CloneSpec
import com.clonetheapp.domain.CloneEvent
import com.clonetheapp.domain.CloneState
import com.clonetheapp.domain.CloneStateMachine
import com.clonetheapp.domain.SourceSummary
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * A2: the picked source decision, owned by the RETAINED VM. Exactly one of
 * [file]/[installedPackage] is set. The destroyed Activity must never be the
 * carrier: after recreation the binding is still here and drives the run.
 */
data class CloneSourceBinding(val file: File?, val installedPackage: String?)

/**
 * Thin plain state-holder between the XML screens and the domain machine; the
 * Activity renders from [state]. Adapters are injected seams with fakes until
 * Task 12. Only [CloneException] from the pipeline is typed; any other throwable
 * is a programming error and crashes honestly. Progress is coarse: the real
 * pipeline has no progress callback, so wiring reports stage boundaries only.
 */
class CloneViewModel(
    private val machine: CloneStateMachine = CloneStateMachine(),
    private var saf: SafAdapter,
    private var installedApps: InstalledAppsAdapter,
    private var installAdapter: InstallAdapter,
    private var output: OutputStore,
    private var runPipeline: suspend (CloneSpec, CloneSourceBinding?, onProgress: (String, Int) -> Unit) -> CloneArtifact,
    val ioDispatcher: kotlinx.coroutines.CoroutineDispatcher = Dispatchers.IO,
    private val scope: CoroutineScope = CoroutineScope(Dispatchers.Main.immediate),
    /** A1: releases a Done artifact's durable files when the Done screen exits. */
    private val releaseArtifact: (CloneArtifact) -> Unit = ::deleteDurableMembers,
    /** A6: the artifact's expected installed identity; null = cannot prove it. */
    private val artifactFacts: (CloneArtifact) -> ExpectedInstallFacts? = ::artifactInstallFacts,
    /** A11: the cache dir swept at init for pre-process run scratch (null = skip). */
    private val scratchRoot: File? = null,
    /** A11: the durable member parent swept at init (a Done state never survives a process). */
    private val durableRoot: File? = null,
) {
    /** Invoked after every machine transition; the Activity re-renders. */
    var onUpdate: (() -> Unit)? = null

    /** Invoked on the main dispatcher when the persisted store tree is revoked or mirror fails. */
    var onOutputRevoked: ((CloneException) -> Unit)? = null

    init {
        // The store may fire the revoke callback from any thread (keep runs on
        // ioDispatcher); marshal it to the VM scope (main) before UI touches it.
        output.setOnTreeRevoked { e -> scope.launch { onOutputRevoked?.invoke(e) } }
        // A11/R3-7: a pipeline-run dir from a previous process can never be live
        // now; the sweep is disk work, so it never blocks construction (onCreate).
        val now = System.currentTimeMillis()
        scope.launch(ioDispatcher) {
            scratchRoot?.let { sweepStaleRunDirs(it, now) }
            durableRoot?.let { sweepStaleRunDirs(it, now) }
        }
    }

    val state: CloneState get() = machine.state
    val keepScreenOn: Boolean get() = machine.keepScreenOn
    val canKeep: Boolean get() = machine.canKeep
    val canExport: Boolean get() = machine.canExport
    val artifact: CloneArtifact? get() = (state as? CloneState.Done)?.artifact

    /** B6: an export pick is open; the shell disables the control until the callback. */
    var exportInFlight: Boolean = false
        private set

    /** A7: a Keep/Export storage failure keeps Done; the shell surfaces this code and retries. */
    var storageError: ErrorCode? = null
        private set

    /**
     * A4: the InstallPending sender has been launched. PackageInstaller senders are
     * ONE-SHOT, so this lives in the retained VM: a recreation must not relaunch it.
     */
    var installActionConsumed: Boolean = false
        private set

    /** A2: the source the next/queued run reads; owned here so recreation cannot lose it. */
    private var sourceBinding: CloneSourceBinding? = null

    /** A3/R3-2: a genuine finish tears the VM down; late callbacks and events are dropped. */
    @Volatile private var disposed = false

    /** A1: the durable artifact of the current Done episode (survives InstallPending). */
    private var durableArtifact: CloneArtifact? = null

    /**
     * B1: rebinds the Activity-bound seams after a configuration change. The
     * retained VM keeps its machine state, scope and source binding, so the live
     * run, the pending install and a picked-but-not-submitted source survive. The
     * installed-apps and install adapters are application-scoped (a live install
     * session must stay cancelable through the adapter that owns it).
     */
    internal fun rebind(
        saf: SafAdapter,
        output: OutputStore,
        runPipeline: suspend (CloneSpec, CloneSourceBinding?, onProgress: (String, Int) -> Unit) -> CloneArtifact,
    ) {
        this.saf = saf
        this.output = output
        this.runPipeline = runPipeline
        // The old Activity's SAF result can no longer reach this VM: never stay disabled.
        exportInFlight = false
        output.setOnTreeRevoked { e -> scope.launch { onOutputRevoked?.invoke(e) } }
    }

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
     * Launcher result for the SAF pick (round 2, F2; round 4, A3): IO runs
     * ONLY the staging + manifest mining; the outcome hops back to the VM's
     * main dispatcher ([scope]), where the generation check + staged bind +
     * dispatch are ATOMIC with new picks, which also stamp on main — the
     * round-3 check-on-IO had a TOCTOU window against main-thread stamping.
     * Typed failures land as a machine Failure in Idle.
     */
    fun onPickDelivered(uri: Any?) {
        // A cancellation carries nothing; dropping it here cannot invalidate a
        // newer pick's in-flight delivery.
        if (uri == null) return
        val gen = pickGeneration
        scope.launch(ioDispatcher) {
            saf.onPicked(
                uri,
                onPicked = { delivery ->
                    scope.launch {
                        if (pickGeneration != gen) {
                            // Round 5 (critical): a superseded delivery's staged
                            // bytes are junk — best-effort delete on reject.
                            delivery.stagedFile.delete()
                            return@launch
                        }
                        sourceBinding = CloneSourceBinding(file = delivery.stagedFile, installedPackage = null)
                        dispatch(CloneEvent.FilePicked(delivery.summary, installedPackages()))
                    }
                },
                onError = { e ->
                    scope.launch { if (pickGeneration == gen) dispatch(CloneEvent.Failure(e.code, e.member)) }
                },
            )
        }
    }

    /** Council B3: first-use output-folder affordance (Sources overflow). */
    fun chooseOutputFolder() {
        output.chooseFolder()
    }

    fun chooseInstalled(entry: AppEntry) {
        sourceBinding = CloneSourceBinding(file = null, installedPackage = entry.packageName)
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
        installActionConsumed = false
        // T12 wiring: a cancelled episode abandons the in-flight install session.
        installAdapter.cancelActiveSession()
        dispatch(CloneEvent.Canceled)
    }

    /**
     * A3/R3-2: a genuine finish (not a configuration change) tears the retained VM
     * down: no late render, the install session is abandoned, and the durable member
     * batch is released (its Done episode can never be rendered again).
     */
    fun dispose() {
        disposed = true
        runGeneration += 1
        installGeneration += 1
        runJob?.cancel()
        installAdapter.cancelActiveSession()
        releaseDurable()
        onUpdate = null
        onOutputRevoked = null
        scope.cancel()
    }

    fun install() {
        val spec = activeSpec ?: return
        val toInstall = artifact ?: return
        storageError = null // R3-6: a new install episode never renders a stale Keep failure
        dispatch(CloneEvent.InstallRequested)
        installActionConsumed = false
        // Unconditional after dispatch: nothing may bail between InstallRequested
        // and the adapter invocation, or a PendingUserAction outcome would be lost.
        installGeneration += 1
        val gen = installGeneration
        val members = when (toInstall) {
            is CloneArtifact.ApksArchive -> toInstall.members
            is CloneArtifact.SingleApk -> listOf(toInstall.file)
        }
        // A10: the installed-apps scan (a PM query) and the outcome reconciliation
        // run on the IO dispatcher, never in the adapter's main-thread callback.
        scope.launch(ioDispatcher) {
            if (installGeneration != gen) return@launch
            // T12 wiring: reinstalling over a live clone is an update (preflight's
            // signer/downgrade checks apply); a fresh package installs as fresh.
            val intent = if (spec.clonePackage in installedPackages()) InstallIntent.Update else InstallIntent.FreshInstall
            // L4: the PM query may hold while a Cancel lands. Re-check after it so the
            // adapter never claims a session whose outcome is already stale (the same
            // generation-guard abandon used at the start of this block).
            if (installGeneration != gen) return@launch
            val reconciler = InstallReconciler(
                packageFacts = { pkg -> installedApps.packageFacts(pkg) },
                expectedFacts = { artifactFacts(toInstall) },
            )
            // F1: the episode token travels into the adapter claim, which re-checks
            // it under the claim lock: a Cancel landing between this call and the
            // claim aborts without a session (and never cancels a newer episode).
            installAdapter.install(members, spec.clonePackage, intent, { installGeneration == gen }) { outcome ->
                if (installGeneration != gen) return@install // stale install outcome
                // B9/A6: the status and PackageManager can disagree; prove identity
                // off main before rendering.
                scope.launch(ioDispatcher) {
                    if (installGeneration != gen) return@launch
                    val reconciled = reconciler.reconcile(spec.clonePackage, intent, outcome)
                    // R3-3: the machine is main-confined. This is the ONLY hop back,
                    // and the generation is re-checked HERE so a Cancel that landed
                    // while the reconcile ran can never be resurrected as Done.
                    scope.launch {
                        if (disposed || installGeneration != gen) return@launch
                        when (reconciled) {
                            is InstallOutcome.PendingUserAction -> {
                                installActionConsumed = false
                                dispatch(CloneEvent.InstallUserActionReady(reconciled.intentSender))
                            }
                            is InstallOutcome.Failed -> dispatch(CloneEvent.InstallCompleted(reconciled.code))
                            is InstallOutcome.Success -> dispatch(CloneEvent.InstallCompleted(reconciled = reconciled.reconciled))
                        }
                    }
                }
            }
        }
    }

    /** A4: render launched the pending sender; a recreation must not launch it again. */
    fun markInstallActionLaunched() {
        installActionConsumed = true
    }

    /**
     * A4: startIntentSenderForResult threw (sender already consumed / platform
     * refusal). The artifact stays and the typed install failure is rendered.
     */
    fun installActionLaunchFailed() {
        installActionConsumed = true
        if (state is CloneState.InstallPending) dispatch(CloneEvent.InstallCompleted(ErrorCode.INSTALL_SESSION_FAILED))
    }

    /**
     * Launcher result for the pending install user action (MainActivity.onActivityResult).
     * The machine applies it only in InstallPending; blocked-by codes arrive from the
     * adapter's status callback (T12) via InstallCompleted(code).
     */
    fun installActionCompleted() = dispatch(CloneEvent.InstallCompleted())

    fun keep() {
        val toKeep = artifact ?: return
        // A7: file work runs off the main thread; a storage failure is SURFACED
        // but the machine stays on Done, so the artifact never becomes unreachable.
        // R3-3: the IO block returns the code; only the main hop touches VM state.
        scope.launch(ioDispatcher) {
            val failure = try {
                output.keep(toKeep)
                null
            } catch (e: CloneException) {
                e.code
            }
            if (disposed) return@launch
            scope.launch {
                if (disposed) return@launch
                storageError = failure
                onUpdate?.invoke()
            }
        }
    }

    fun export() {
        val toExport = artifact ?: return
        if (exportInFlight) return // B6: a superseding request would overwrite the pending slot
        exportInFlight = true
        onUpdate?.invoke() // shell disables the control before the picker opens
        output.export(toExport) { outcome ->
            // R3-2: the store posts this to main; a genuine finish may have landed
            // while the picker was open (or the copy ran), so never touch the old sink.
            if (disposed) return@export
            exportInFlight = false
            // A7/L3: Failed = Done stays reachable; Exported clears; Canceled changes
            // nothing, so a Keep failure that is still true must survive a backed-out pick.
            when (outcome) {
                is ExportOutcome.Failed -> storageError = outcome.code
                is ExportOutcome.Exported -> storageError = null
                is ExportOutcome.Canceled -> Unit
            }
            onUpdate?.invoke()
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
        storageError = null
        val binding = sourceBinding
        runJob = scope.launch {
            try {
                val artifact =
                    runPipeline(spec, binding) { stage, pct ->
                        // L2: the real pipeline reports from Dispatchers.Default; this hop
                        // re-checks the generation ON the main-confined scope, so a Progress
                        // that races a Cancel can never dispatch off main or after the cancel.
                        scope.launch { if (runGeneration == gen) dispatch(CloneEvent.Progress(stage, pct)) }
                    }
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
        if (disposed) return
        // R3-6: a new Done episode starts clean; a failed Keep's code belongs to the
        // episode that produced it, never to a later install/run result.
        if (event is CloneEvent.Succeeded || event is CloneEvent.InstallCompleted) storageError = null
        machine.dispatch(event)
        val current = machine.state
        if (current is CloneState.Done) {
            durableArtifact = current.artifact
        } else if (current !is CloneState.InstallPending) {
            // A1: the Done screen exited (Idle/Failed); release the durable batch.
            releaseDurable()
        }
        onUpdate?.invoke()
    }

    /** A1: one release per Done episode; the kept reference prevents a double release. */
    private fun releaseDurable() {
        val artifact = durableArtifact ?: return
        durableArtifact = null
        releaseArtifact(artifact)
    }
}

/**
 * A1: pipeline scratch dies with the run, but a split set's installable members
 * live there. Copy the signed members into a run-owned durable dir under
 * [durableDir] (cacheDir, never the user-visible clones dir) and return durable
 * copies as the artifact; SingleApk already publishes to outDir and is passed
 * through untouched. R3-8: a mid-copy failure deletes the partial batch.
 */
internal fun publishDurableArtifact(artifact: CloneArtifact, durableDir: File): CloneArtifact {
    if (artifact !is CloneArtifact.ApksArchive) return artifact
    return try {
        durableDir.mkdirs()
        val copies = artifact.members.map { member ->
            File(durableDir, member.name).also { member.copyTo(it, overwrite = true) }
        }
        artifact.copy(members = copies)
    } catch (e: Exception) {
        // A1: a failed publish must not crash the run; it is a typed storage failure.
        durableDir.deleteRecursively() // R3-8: no partial member batch may survive
        throw CloneException(ErrorCode.OUTPUT_WRITE_FAILED, member = "artifact", detail = "cannot publish members: ${e.message}")
    }
}

/** Prefix of a durable member batch; the startup sweep recognises and prunes it. */
internal const val APKS_MEMBERS_PREFIX = "pipeline-members-"

/** R3-10: the durable member root lives under cacheDir, outside the user-visible store. */
internal fun newDurableDir(cacheDir: File): File = File(cacheDir, APKS_MEMBERS_PREFIX + java.util.UUID.randomUUID())

/** A1: releasing a split set deletes its durable batch; the outer archive stays. */
internal fun deleteDurableMembers(artifact: CloneArtifact) {
    if (artifact is CloneArtifact.ApksArchive) {
        artifact.members.firstOrNull()?.parentFile?.deleteRecursively()
    }
}

/** A11: run scratch older than this cannot belong to the current process. */
internal const val STALE_RUN_DIR_AGE_MS = 3_600_000L

/** A11: the pre-B1 fixed scratch name, still found on devices after a process death. */
private const val LEGACY_RUN_DIR = "pipeline-run"

/**
 * A11: best-effort sweep of run-owned cache dirs (pipeline-run*, durable member
 * batches) last touched before [STALE_RUN_DIR_AGE_MS]. Only prefixed directories
 * are candidates; unrelated cache state is never touched. Returns the count removed.
 */
internal fun sweepStaleRunDirs(cacheDir: File, nowMs: Long): Int {
    val cutoff = nowMs - STALE_RUN_DIR_AGE_MS
    var removed = 0
    cacheDir.listFiles()?.forEach { dir ->
        val owned = dir.isDirectory && (
            dir.name == LEGACY_RUN_DIR || dir.name.startsWith("$LEGACY_RUN_DIR-") ||
                dir.name.startsWith(APKS_MEMBERS_PREFIX)
            )
        if (owned && dir.lastModified() < cutoff && dir.deleteRecursively()) removed++
    }
    return removed
}

/** A10: additive Done suffix for a reconciled install; the 42 err_* strings are untouched. */
internal fun doneArtifactLine(artifactLine: String, reconciled: Boolean, verifiedSuffix: String): String =
    if (reconciled) "$artifactLine $verifiedSuffix" else artifactLine

/**
 * R3-6: the Done screen surfaces BOTH blockers; a storage failure never hides the
 * typed install blocker (and vice versa). Order: install blocker first.
 */
internal fun doneBlockCodes(
    installBlockedBy: com.clonetheapp.core.error.ErrorCode?,
    storageError: com.clonetheapp.core.error.ErrorCode?,
): Pair<com.clonetheapp.core.error.ErrorCode?, com.clonetheapp.core.error.ErrorCode?> =
    installBlockedBy to storageError
