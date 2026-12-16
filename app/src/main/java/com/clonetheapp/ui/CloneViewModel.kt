package com.clonetheapp.ui

import com.clonetheapp.adapters.AppEntry
import com.clonetheapp.adapters.CANCELED_PICK_DETAIL
import com.clonetheapp.adapters.CloneHistoryStore
import com.clonetheapp.adapters.ExpectedInstallFacts
import com.clonetheapp.adapters.HistoryEntry
import com.clonetheapp.adapters.HistoryStore
import com.clonetheapp.adapters.ExportOutcome
import com.clonetheapp.adapters.InstallAdapter
import com.clonetheapp.adapters.InstallIntent
import com.clonetheapp.adapters.InstallOutcome
import com.clonetheapp.adapters.InstallReconciler
import com.clonetheapp.adapters.InstalledAppsAdapter
import com.clonetheapp.adapters.InstalledPackageFacts
import com.clonetheapp.adapters.KEY_BACKUP_FILE_NAME
import com.clonetheapp.adapters.KeyBackupManager
import android.content.IntentSender
import com.clonetheapp.adapters.OutputStore
import com.clonetheapp.adapters.ReinstallExtractor
import com.clonetheapp.adapters.SafAdapter
import com.clonetheapp.adapters.UnavailableKeyBackupManager
import com.clonetheapp.adapters.artifactInstallFacts
import com.clonetheapp.adapters.sanitizeStatusMessage
import com.clonetheapp.core.container.ApkSource
import com.clonetheapp.core.container.CloneArtifact
import com.clonetheapp.core.container.MemberInspector
import com.clonetheapp.core.error.CloneException
import com.clonetheapp.core.error.ErrorCode
import com.clonetheapp.core.pipeline.CloneSpec
import com.clonetheapp.core.pipeline.PipelineEvent
import com.clonetheapp.core.pipeline.PipelineStage
import com.clonetheapp.domain.CloneEvent
import com.clonetheapp.domain.CloneState
import com.clonetheapp.domain.CloneStateMachine
import com.clonetheapp.domain.PackageNameValidator
import com.clonetheapp.domain.SourceSummary
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * A2: the picked source decision, owned by the RETAINED VM. Exactly one of
 * [file]/[installedPackage] is set. The destroyed Activity must never be the
 * carrier: after recreation the binding is still here and drives the run.
 */
data class CloneSourceBinding(val file: File?, val installedPackage: String?)

/** v1.6 D10/D14: the three home screens; history overlays and closes back to the remembered one. */
enum class HomeScreen { LANDING, PICKER, SETTINGS }

/** v1.7 Task 1: PM ground truth for the current clone package's launch readiness. */
enum class CloneLaunchState { UNKNOWN, ABSENT, INSTALLED_UNLAUNCHABLE, LAUNCHABLE }

/** One-shot notices for a history-screen reinstall episode. */
sealed interface HistoryNotice {
    data class Unavailable(val entry: HistoryEntry) : HistoryNotice
    data object ReinstallStarted : HistoryNotice
    data class UserAction(val sender: IntentSender?) : HistoryNotice
    data class ReinstallFailed(val code: ErrorCode?) : HistoryNotice

    /** v1.7 Task 3: success carries PM-ground-truth launch readiness for the Open action. */
    data class ReinstallSucceeded(val clonePackage: String, val canOpen: Boolean) : HistoryNotice
}

/**
 * Thin plain state-holder between the XML screens and the domain machine; the
 * Activity renders from [state]. Adapters are injected seams with fakes until
 * Task 12. Only [CloneException] from the pipeline is typed; any other throwable
 * is a programming error and crashes honestly. The reinstall IO boundary is a
 * typed boundary instead: a raw throw from member extraction is caught
 * (CancellationException rethrown) and surfaces as INPUT_UNREADABLE through
 * HistoryNotice.ReinstallFailed, per the adapter-boundary rule that raw
 * exceptions never escape; the crash-honest contract applies to paths outside
 * typed boundaries. Progress arrives through two
 * per-run callbacks: coarse stage percentages and pipeline events that feed the
 * bounded run log.
 */
class CloneViewModel(
    private val machine: CloneStateMachine = CloneStateMachine(),
    private var saf: SafAdapter,
    private var installedApps: InstalledAppsAdapter,
    private var installAdapter: InstallAdapter,
    private var output: OutputStore,
    private var runPipeline: suspend (CloneSpec, CloneSourceBinding?, onProgress: (String, Int) -> Unit, onEvent: (PipelineEvent) -> Unit) -> CloneArtifact,
    val ioDispatcher: kotlinx.coroutines.CoroutineDispatcher = Dispatchers.IO,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate),
    /** A1: releases a Done artifact's durable files when the Done screen exits. */
    private val releaseArtifact: (CloneArtifact) -> Unit = ::deleteDurableMembers,
    /** A6: the artifact's expected installed identity; null = cannot prove it. */
    private val artifactFacts: (CloneArtifact) -> ExpectedInstallFacts? = ::artifactInstallFacts,
    /** A11: the cache dir swept at init for pre-process run scratch (null = skip). */
    private val scratchRoot: File? = null,
    /** A11: the durable member parent swept at init (a Done state never survives a process). */
    private val durableRoot: File? = null,
    /** Clone history: one chained writer serializes every operation (see launchHistoryWrite). */
    private val history: HistoryStore = CloneHistoryStore(
        File(System.getProperty("java.io.tmpdir"), "clone-history-${System.nanoTime()}.json"),
    ),
    /**
     * Task 7: key-backup seam, rebound on recreation like the other
     * Activity-bound adapters. The default keeps every existing call site
     * compiling (and key backup inert) when no manager is injected.
     */
    private var keyBackupManager: KeyBackupManager = UnavailableKeyBackupManager,
    /** Reinstall identity probe: the base member's package, or null when unreadable. */
    private val inspectBasePackage: (List<File>) -> String? = { members ->
        runCatching {
            members.asSequence().map { MemberInspector().inspect(it) }.firstOrNull { it.splitName == null }?.packageName
        }.getOrNull()
    },
    /** Reinstall member extraction seam; the real signature is nullable (null = unreadable archive). */
    private val extractMembers: (File, File) -> List<File>? = ReinstallExtractor::members,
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

    /**
     * Task 7: a key-backup export or import is in flight; the dialog disables
     * both controls while it holds. Lives here so a recreation cannot lose it.
     */
    var keyBackupBusy: Boolean = false
        private set

    /** Task 7: a key-backup import is parked on the SAF pick (or its crypto). */
    private var pendingKeyBackupImport: ((Result<Unit>) -> Unit)? = null

    /** Task 7: the pending operation's passphrase copy (B8: zeroed at completion). */
    private var pendingKeyBackupPassphrase: CharArray? = null

    /** True while the pending import still waits for the SAF result. */
    private var awaitingKeyBackupPick = false

    /** Whether the pending operation is an import (vs an export). */
    private var pendingKeyBackupIsImport = false

    /** Whether an import is pending; the dialog/tests read it after a recreation. */
    val hasPendingKeyBackupImport: Boolean get() = pendingKeyBackupIsImport && pendingKeyBackupImport != null

    /** A7: a Keep/Export storage failure keeps Done; the shell surfaces this code and retries. */
    var storageError: ErrorCode? = null
        private set

    /**
     * v1.7 Task 1: ONE shared epoch for launch refresh + open IO. Bumped ONLY by
     * refreshCloneLaunchState() entry and the dispatch episode hook; openClone
     * captures without bumping (an open-entry bump would kill a distinct
     * package's pending delivery). House convention: @Volatile Long.
     */
    @Volatile private var launchEpoch = 0L

    /** v1.7 Task 1: the last non-stale PackageManager launch readiness. */
    var cloneLaunchState: CloneLaunchState = CloneLaunchState.UNKNOWN
        private set

    /** v1.7 Task 1: package-scoped open guard; a distinct package proceeds while one is latched. */
    private val openInFlightPkgs = mutableSetOf<String>()

    /** v1.7 Task 1: true while any package's open is latched (one delivery per guard cycle). */
    val openInFlight: Boolean get() = openInFlightPkgs.isNotEmpty()

    /** v1.7 Task 1: snapshot of the latched packages (the tear host reads this accessor, not the private set). */
    internal val openInFlightPackages: Set<String> get() = openInFlightPkgs.toSet()

    /** v1.7 Task 1: delivers (clonePackage, launch intent) to the shell; null = nothing can consume a delivery. */
    var onOpenRequested: ((String, Any) -> Unit)? = null

    /**
     * F3: bounded run-log snapshot of the current run; main-confined,
     * generation-guarded, [RUN_LOG_CAP] lines. Cleared by every new episode.
     */
    var runLogs: List<String> = emptyList()
        private set

    /** The ring behind [runLogs]; mutated ONLY on main inside the generation hop. */
    private val runLogLines = ArrayDeque<String>()

    /**
     * A4: the InstallPending sender has been launched. PackageInstaller senders are
     * ONE-SHOT, so this lives in the retained VM: a recreation must not relaunch it.
     */
    var installActionConsumed: Boolean = false
        private set

    /** A not-yet-delivered user-action notice; cleared by delivery (the setter flush). */
    private var retainedUserAction: HistoryNotice.UserAction? = null

    /**
     * History-screen notice sink. The setter flushes a retained user action
     * immediately; delivery clears the retention, so each assignment delivers
     * at most once.
     */
    var onHistoryMessage: ((HistoryNotice) -> Unit)? = null
        set(value) {
            field = value
            val retained = retainedUserAction
            if (retained != null && value != null) {
                retainedUserAction = null
                value(retained)
            }
        }

    /** Reinstall episode bookkeeping, main-confined like the machine fields. */
    var reinstallInFlight: Boolean = false
        private set

    var inFlightPackage: String? = null
        private set

    var inFlightWorkDir: File? = null
        private set

    var pendingReinstallSender: IntentSender? = null
        private set

    /** Launch bookkeeping only (mirrors [installActionConsumed]); never the flush key. */
    var reinstallSenderConsumed: Boolean = false
        private set

    val reinstallActive: Boolean get() = reinstallInFlight

    /** A2: the source the next/queued run reads; owned here so recreation cannot lose it. */
    private var sourceBinding: CloneSourceBinding? = null

    /** The source summary of the queued run; the history label comes from it. */
    private var activeSource: SourceSummary? = null

    /** One-shot surface for a rejected update tap; render() is the single consumer. */
    var updateRejected: Boolean = false
        private set

    /** Bumped by every new user intent, so a superseded update check lands dead. */
    @Volatile private var updateCheckGen = 0L

    /** An accepted update started this run: the Succeeded path auto-installs it. */
    private var updateRunArmed = false

    /** Run generation whose Succeeded must auto-install; ONE consume point (the Succeeded chain). */
    private var autoInstallRun: Long? = null

    /** Run generation whose install session is already claimed (auto-hop double-claim guard). */
    private var installClaimedForRun = 0L

    /** Receiver-trust install outcome, set before dispatch and consumed by it. */
    private var installOutcome: String? = null

    /** The tail of the history write chain; captures keep submission order end to end. */
    @Volatile private var historyWriteJob: Job? = null

    /** Serializes the history-write tail capture/assign against non-main callers. */
    private val historyWriteLock = Any()

    /**
     * Dedicated writer scope: writes are bounded file IO; dropping a queued record
     * or the auto install on dispose is worse than a briefly-live scope that drains
     * naturally. NEVER canceled in dispose().
     */
    private val historyScope = CoroutineScope(SupervisorJob() + ioDispatcher)

    /** The render scope's dispatcher without its Job; history writes hop here to settle UI state. */
    private val mainContext = scope.coroutineContext.minusKey(Job)

    /** Run context captured on main at RUN START; recordSucceeded reads only this snapshot. */
    private var runContext: RunContext? = null

    private data class RunContext(
        val spec: CloneSpec,
        val binding: CloneSourceBinding?,
        val source: SourceSummary?,
    )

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
        // Task 7: same safe-default treatment as the constructor; omitting it
        // keeps the current manager. It sits BEFORE runPipeline so existing
        // trailing-lambda rebind call sites keep compiling unchanged.
        keyBackupManager: KeyBackupManager? = null,
        runPipeline: suspend (CloneSpec, CloneSourceBinding?, onProgress: (String, Int) -> Unit, onEvent: (PipelineEvent) -> Unit) -> CloneArtifact,
    ) {
        this.saf = saf
        this.output = output
        this.runPipeline = runPipeline
        if (keyBackupManager != null) this.keyBackupManager = keyBackupManager
        // The old Activity's SAF result can no longer reach this VM: never stay disabled.
        // Task 7: key-backup state is deliberately NOT reset here; the pending
        // import, its passphrase and the busy flag survive the recreation and
        // the picked uri lands through [onKeyBackupPicked] on the new Activity.
        exportInFlight = false
        output.setOnTreeRevoked { e -> scope.launch { onOutputRevoked?.invoke(e) } }
    }

    /** D3: picker listing is launchable apps only (adapter default delegates to listInstalled). */
    fun launchablePackages(): List<AppEntry> = installedApps.launchablePackages()

    /**
     * Pick generations (fix round 3, A3): a queued delivery from an older pick
     * must never land after a newer pick was issued. Callbacks are created at
     * DELIVERY time with the generation captured then (main-serialized in
     * onActivityResult, before any newer openApk can run), and each callback
     * re-checks the generation before dispatching.
     */
    @Volatile private var pickGeneration = 0L

    fun pickApkFile() {
        clearRunLogs()
        pickGeneration += 1
        updateCheckGen += 1
        updateRunArmed = false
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
                        activeSource = delivery.summary
                        dispatch(CloneEvent.FilePicked(delivery.summary, installedPackages()))
                    }
                },
                onError = { e ->
                    scope.launch { if (pickGeneration == gen) dispatch(CloneEvent.Failure(e.code, e.member, sanitizeStatusMessage(e.detail))) }
                },
            )
        }
    }

    /** Council B3: first-use output-folder affordance (Sources overflow). */
    fun chooseOutputFolder() {
        output.chooseFolder()
    }

    fun chooseInstalled(entry: AppEntry) {
        clearRunLogs()
        updateCheckGen += 1
        updateRunArmed = false
        sourceBinding = CloneSourceBinding(file = null, installedPackage = entry.packageName)
        val summary = SourceSummary(entry.packageName, entry.label, resolvedLabel = entry.label)
        activeSource = summary
        dispatch(CloneEvent.InstalledAppChosen(summary, installedPackages()))
    }

    fun submit(clonePackage: String, label: String, keepOriginalLabel: Boolean) {
        clearRunLogs()
        updateCheckGen += 1
        updateRunArmed = false
        dispatch(
            CloneEvent.FormSubmitted(
                clonePackage,
                if (keepOriginalLabel) null else label.ifBlank { null },
                keepOriginalLabel,
            ),
        )
        if (state is CloneState.FormConfirmed) startRun()
    }

    /**
     * One-touch update: re-run the pipeline against the live source app with the
     * stored spec, then install through the normal update path. Pre-checks run on
     * the calling (main) thread in order; the presence and live-label reads run
     * on IO and hop back with the generation AND the Idle state re-checked.
     */
    fun startUpdate(entry: HistoryEntry) {
        clearRunLogs()
        if (state !is CloneState.Idle) return
        updateCheckGen += 1
        val gen = updateCheckGen
        updateRunArmed = false
        val valid = entry.sourceKind == "installed" &&
            PackageNameValidator.isValid(entry.originalPackage) &&
            PackageNameValidator.isValidClonePackage(entry.clonePackage) &&
            entry.clonePackage != entry.originalPackage
        if (!valid) {
            rejectUpdate()
            return
        }
        scope.launch(ioDispatcher) {
            // Presence: only the source package facts prove the app is live; a throw or
            // a null both mean absent, and the menu row never offers Update without it.
            val facts = runCatching { installedApps.packageFacts(entry.originalPackage) }.getOrNull()
            // Label: provenance only. A scan throw or a missing entry falls back to the
            // stored label and NEVER rejects the update.
            val appEntry = runCatching {
                installedApps.listInstalled().firstOrNull { it.packageName == entry.originalPackage }
            }.getOrNull()
            scope.launch {
                if (disposed) return@launch
                if (state !is CloneState.Idle || updateCheckGen != gen) return@launch
                if (facts == null) {
                    rejectUpdate()
                    return@launch
                }
                val liveLabel = appEntry?.label ?: entry.originalLabel
                activeSource = SourceSummary(entry.originalPackage, fileBase = liveLabel, resolvedLabel = liveLabel)
                sourceBinding = CloneSourceBinding(file = null, installedPackage = entry.originalPackage)
                dispatch(
                    CloneEvent.UpdateStarted(
                        CloneSpec(entry.originalPackage, entry.clonePackage, entry.labelLiteral, entry.keepOriginalLabel),
                    ),
                )
                // Defensive: UpdateStarted is accepted only from Idle, so the dispatch
                // above always lands FormConfirmed. Unreachable today; kept as cheap
                // insurance against a future state-machine change.
                updateRunArmed = state is CloneState.FormConfirmed
                if (state is CloneState.FormConfirmed) startRun()
            }
        }
    }

    /** One-shot read-and-clear of the rejection surface; render() is the single consumer. */
    fun consumeUpdateRejected(): Boolean {
        val rejected = updateRejected
        updateRejected = false
        return rejected
    }

    private fun rejectUpdate() {
        updateRejected = true
        onUpdate?.invoke()
    }

    private var showHistoryFlag = false

    /** D10: the homeScreen remembered when history opened; null = fall back to LANDING. */
    private var historyReturnScreen: HomeScreen? = null

    /** D10: current home screen; starts LANDING per process and survives Idle round trips. */
    var homeScreen: HomeScreen = HomeScreen.LANDING
        set(value) {
            field = value
            onUpdate?.invoke()
        }

    /** Retained history-screen flag; the setter re-renders (pure VM state, no Activity). */
    var showHistory: Boolean
        get() = showHistoryFlag
        set(value) {
            if (value) historyReturnScreen = homeScreen
            showHistoryFlag = value
            onUpdate?.invoke()
        }

    /** The last completed history load; renderHistory draws ONLY this and never triggers a load. */
    var historyRows: List<HistoryRowModel> = emptyList()
        private set

    /** D4: up to RECENT_ENTRY_CAP newest rows from the last completed load. */
    var recentEntries: List<HistoryRowModel> = emptyList()
        private set

    /** A load is in flight; the history screen shows a loading label until rows land. */
    var historyLoading: Boolean = false
        private set

    /** Unfiltered rows from the last completed load; query/sort refilter these in memory. */
    private var allRowsCache: List<HistoryRowModel> = emptyList()

    val allRows: List<HistoryRowModel> get() = allRowsCache

    private var historyQueryValue: String = ""

    val historyQuery: String get() = historyQueryValue

    private var historySortValue: HistorySort = HistorySort.Recent

    val historySort: HistorySort get() = historySortValue

    fun setHistoryQuery(query: String) {
        historyQueryValue = query
        historyRows = filterRows(allRowsCache, historyQueryValue, historySortValue)
        onUpdate?.invoke()
    }

    fun setHistorySort(sort: HistorySort) {
        historySortValue = sort
        historyRows = filterRows(allRowsCache, historyQueryValue, historySortValue)
        onUpdate?.invoke()
    }

    /** Bumped on main by EVERY load and clear, so an in-flight load lands dead. */
    private var historyLoadGen = 0L

    fun shouldShowHistory(state: CloneState): Boolean = showHistory && state is CloneState.Idle

    fun closeHistory() {
        val restore = historyReturnScreen ?: HomeScreen.LANDING
        historyReturnScreen = null
        showHistoryFlag = false
        homeScreen = restore
    }

    /**
     * Reloads rows through the ONE chained writer: the store read and the LIVE
     * per-package `packageFacts` reads run on IO, each guarded so a PM throw means
     * absent/null (one safe row per entry), and the main hop re-checks the load
     * generation before storing rows.
     */
    fun loadHistory() {
        historyLoadGen += 1
        val gen = historyLoadGen
        historyLoading = true
        onUpdate?.invoke()
        launchHistoryWrite {
            try {
                val entries = history.list()
                val sourceFacts = LinkedHashMap<String, InstalledPackageFacts?>()
                val cloneFacts = LinkedHashMap<String, InstalledPackageFacts?>()
                for (entry in entries) {
                    if (!sourceFacts.containsKey(entry.originalPackage)) {
                        sourceFacts[entry.originalPackage] =
                            runCatching { installedApps.packageFacts(entry.originalPackage) }.getOrNull()
                    }
                    if (!cloneFacts.containsKey(entry.clonePackage)) {
                        cloneFacts[entry.clonePackage] =
                            runCatching { installedApps.packageFacts(entry.clonePackage) }.getOrNull()
                    }
                }
                val rows = buildRows(
                    entries = entries,
                    sourceInstalled = sourceFacts.filterValues { it != null }.keys,
                    sourceVersionOf = { pkg -> sourceFacts[pkg]?.versionCode },
                    cloneInstalled = cloneFacts.filterValues { it != null }.keys,
                    cloneVersionOf = { pkg -> cloneFacts[pkg]?.versionCode },
                )
                scope.launch {
                    if (disposed || historyLoadGen != gen) return@launch
                    allRowsCache = rows
                    historyRows = filterRows(rows, historyQueryValue, historySortValue)
                    recentEntries = rows.take(RECENT_ENTRY_CAP)
                    historyLoading = false
                    onUpdate?.invoke()
                }
            } finally {
                // A throwing read or row build must never leave the screen stuck on
                // Loading; the success hop above already settled its own generation.
                withContext(mainContext) {
                    if (!disposed && historyLoadGen == gen && historyLoading) {
                        historyLoading = false
                        onUpdate?.invoke()
                    }
                }
            }
        }
    }

    init {
        // D4: one load at VM init fills the cold-start recent strip off main.
        loadHistory()
    }

    /**
     * Deletes entries through the chained writer, then removes each orphaned
     * stored artifact (refcounted by filename against the entries that remain),
     * and reloads on main after the write. Deleting the reinstalling package
     * aborts its episode on main first.
     */
    fun deleteHistoryEntries(clonePackages: Set<String>) {
        val inFlight = inFlightPackage
        if (reinstallInFlight && inFlight != null && inFlight in clonePackages) {
            abortReinstallEpisode(installGeneration)
        }
        val deleteJob = launchHistoryWrite {
            val removed = history.list().filter { it.clonePackage in clonePackages }
            for (clonePackage in clonePackages) history.remove(clonePackage)
            val surviving = history.list().mapNotNull { it.artifactFile }.toSet()
            for (name in removed.mapNotNull { it.artifactFile }.distinct()) {
                if (name !in surviving) output.deleteStoredArtifact(name)
            }
        }
        scope.launch {
            deleteJob.join()
            if (disposed) return@launch
            loadHistory()
        }
    }

    /**
     * Clears through the chained writer, then issues the reload as a MAIN POST
     * after the clear job completes (never from inside the clear block: that
     * would self-join the writer and let a queued upsert resurrect an entry).
     * Aborts any live reinstall episode and wipes every stored artifact.
     */
    fun clearHistory() {
        abortReinstallEpisode(installGeneration)
        historyLoadGen += 1
        val clearJob = launchHistoryWrite {
            history.clear()
            output.clearStoredArtifacts()
        }
        scope.launch {
            clearJob.join()
            if (disposed) return@launch
            loadHistory()
        }
    }

    /**
     * ONE chained history writer: the tail is captured on the CALLING thread
     * BEFORE launch. Reading the field inside the coroutine would join itself
     * (the assignment lands before the body runs) and stall every later write.
     */
    private fun launchHistoryWrite(block: suspend () -> Unit): Job {
        val job: Job
        synchronized(historyWriteLock) {
            val prior = historyWriteJob
            job = historyScope.launch(ioDispatcher) {
                prior?.join()
                runCatching { block() }
            }
            historyWriteJob = job
        }
        return job
    }

    /**
     * v1.7 Task 1: re-arm the open guard, kill pending opens, and re-read
     * PackageManager ground truth off main. Entry bumps the shared epoch ON MAIN
     * synchronously (so every in-flight hop stale-dies, including in Idle) and
     * clears the guard; the main hop re-checks disposed + epoch and returns
     * WITHOUT touching anything when stale.
     */
    fun refreshCloneLaunchState() {
        launchEpoch += 1
        val captured = launchEpoch
        openInFlightPkgs.clear()
        val spec = activeSpec
        if (spec == null) {
            cloneLaunchState = CloneLaunchState.UNKNOWN
            return
        }
        scope.launch(ioDispatcher) {
            // A6/A10: PM reads are IO and each throw maps to null, never raw.
            val facts = runCatching { installedApps.packageFacts(spec.clonePackage) }.getOrNull()
            val intent = runCatching { installedApps.launchIntent(spec.clonePackage) }.getOrNull()
            scope.launch {
                if (disposed || launchEpoch != captured) return@launch
                cloneLaunchState = when {
                    intent != null -> CloneLaunchState.LAUNCHABLE
                    facts != null -> CloneLaunchState.INSTALLED_UNLAUNCHABLE
                    else -> CloneLaunchState.ABSENT
                }
                onUpdate?.invoke()
            }
        }
    }

    /**
     * v1.7 Task 1: start the clone's launch intent through [onOpenRequested].
     * The result path (null argument) needs a Done episode in LAUNCHABLE state;
     * an explicit package (History) skips the state gate. No sink = no latch;
     * a latched package debounces same-package taps while distinct packages
     * proceed. The IO hop captures the epoch WITHOUT bumping; a stale hop (a
     * newer re-arm or episode) returns without touching anything.
     */
    fun openClone(packageName: String? = null) {
        val pkg = packageName ?: activeSpec?.clonePackage ?: return
        if (packageName == null && (state !is CloneState.Done || cloneLaunchState != CloneLaunchState.LAUNCHABLE)) return
        if (onOpenRequested == null) return // nothing can consume a delivery, so never latch
        if (pkg in openInFlightPkgs) return // same-package debounce
        openInFlightPkgs += pkg
        val captured = launchEpoch
        scope.launch(ioDispatcher) {
            val intent = runCatching { installedApps.launchIntent(pkg) }.getOrNull()
            scope.launch {
                if (disposed || launchEpoch != captured) return@launch // stale hop: touch nothing
                if (intent == null) {
                    openInFlightPkgs -= pkg
                    return@launch
                }
                onOpenRequested?.invoke(pkg, intent) // the package stays latched until the next re-arm
            }
        }
    }

    /**
     * v1.7 Task 1: the shell's launch failure report. The guard clears ALWAYS;
     * the re-sync runs only for the episode package (or the result path), so a
     * History open failure never overwrites the Result episode's launch state.
     */
    fun onOpenLaunchFailed(packageName: String? = null) {
        val pkg = packageName ?: activeSpec?.clonePackage
        if (pkg != null) openInFlightPkgs -= pkg
        if (packageName == null || packageName == activeSpec?.clonePackage) refreshCloneLaunchState()
    }

    fun cancel() {
        clearRunLogs()
        updateCheckGen += 1
        updateRunArmed = false
        runJob?.cancel()
        runGeneration += 1 // invalidate any emissions from the cancelled run
        abortReinstallEpisode(installGeneration)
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
        abortReinstallEpisode(installGeneration)
        onHistoryMessage = null
        // Task 7: a genuine finish must not leave a passphrase copy behind.
        pendingKeyBackupPassphrase?.fill('\u0000')
        pendingKeyBackupPassphrase = null
        pendingKeyBackupImport = null
        awaitingKeyBackupPick = false
        pendingKeyBackupIsImport = false
        keyBackupBusy = false
        runGeneration += 1
        runJob?.cancel()
        installAdapter.cancelActiveSession()
        releaseDurable()
        onUpdate = null
        onOutputRevoked = null
        onOpenRequested = null
        scope.cancel()
    }

    fun install(auto: Boolean = false) {
        val spec = activeSpec ?: return
        val toInstall = artifact ?: return
        // Only the auto hop can lose the race the claim guards: a fast manual install
        // already claimed a session for this run, so the delayed hop must stay silent.
        if (auto && installClaimedForRun == runGeneration) return
        storageError = null // R3-6: a new install episode never renders a stale Keep failure
        dispatch(CloneEvent.InstallRequested)
        installClaimedForRun = runGeneration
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
                            is InstallOutcome.Failed -> dispatch(CloneEvent.InstallCompleted(reconciled.code, detail = reconciled.detail))
                            is InstallOutcome.Success -> {
                                // Receiver trust: the only path allowed to record "installed".
                                installOutcome = "installed"
                                dispatch(CloneEvent.InstallCompleted(reconciled = reconciled.reconciled))
                            }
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

    /** A4 mirror: render launched the pending reinstall sender; never relaunch it. */
    fun markReinstallSenderConsumed() {
        reinstallSenderConsumed = true
    }

    /**
     * R6: the sender launch threw. The episode aborts (the abort owns the bump),
     * Update buttons re-enable through onUpdate, and the typed failure posts.
     */
    fun reinstallUserActionLaunchFailed() {
        if (!reinstallInFlight) return
        abortReinstallEpisode(installGeneration)
        onUpdate?.invoke()
        postHistoryNotice(HistoryNotice.ReinstallFailed(ErrorCode.INSTALL_SESSION_FAILED))
    }

    private fun postHistoryNotice(notice: HistoryNotice) {
        if (notice is HistoryNotice.UserAction) {
            retainedUserAction = notice
            val callback = onHistoryMessage
            if (callback != null) {
                retainedUserAction = null
                callback(notice)
            }
        } else {
            onHistoryMessage?.invoke(notice)
        }
    }

    /** The ONE reinstall teardown: a stale generation never touches a newer episode. */
    private fun abortReinstallEpisode(gen: Long) {
        if (gen != installGeneration) return // stale: never touch a newer episode
        installGeneration += 1 // the abort OWNS the bump
        if (!reinstallInFlight) return
        reinstallInFlight = false
        inFlightPackage = null
        pendingReinstallSender = null
        reinstallSenderConsumed = false
        retainedUserAction = null
        installAdapter.cancelActiveSession() // canceled episode delivers no outcome
        val dir = inFlightWorkDir
        inFlightWorkDir = null
        deleteReinstallWorkDir(dir)
    }

    /** Scratch deletion never rides the VM scope: dispose() cancels it. */
    private fun deleteReinstallWorkDir(dir: File?) {
        val target = dir ?: return
        historyScope.launch(ioDispatcher) { target.deleteRecursively() }
    }

    /**
     * Full reinstall of a stored clone artifact, bypassing the clone state
     * machine through the same tokened adapter call install() uses. Generation
     * stamps are rechecked after every IO hop; captured vals ride the hops,
     * never the mutable bookkeeping fields.
     */
    fun reinstall(entry: HistoryEntry) {
        if (reinstallInFlight) return
        val file = output.storedArtifact(entry.artifactFile ?: "")
        if (file == null) {
            postHistoryNotice(HistoryNotice.Unavailable(entry))
            return
        }
        val root = scratchRoot
        if (root == null) {
            postHistoryNotice(HistoryNotice.Unavailable(entry))
            return
        }
        val gen = ++installGeneration // the only direct bump in the reinstall path
        val episodeEntry = entry
        val episodeFile = file
        val episodeWorkDir = File(root, "pipeline-members-reinstall-${java.util.UUID.randomUUID()}").also { it.mkdirs() }
        val singleApk = episodeFile.name.endsWith(".apk") && !episodeFile.name.endsWith(".apks")
        inFlightPackage = episodeEntry.clonePackage
        inFlightWorkDir = episodeWorkDir
        pendingReinstallSender = null
        reinstallSenderConsumed = false
        retainedUserAction = null
        reinstallInFlight = true
        postHistoryNotice(HistoryNotice.ReinstallStarted)
        onUpdate?.invoke() // so the Update-button guard rebinds
        scope.launch(ioDispatcher) {
            val resolved: List<File>?
            val inspected: String?
            try {
                resolved = if (singleApk) {
                    listOf(episodeFile)
                } else {
                    extractMembers(episodeFile, episodeWorkDir)
                }
                inspected = if (resolved.isNullOrEmpty()) null else runCatching { inspectBasePackage(resolved) }.getOrNull()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                scope.launch {
                    if (disposed || installGeneration != gen) return@launch
                    abortReinstallEpisode(gen)
                    postHistoryNotice(HistoryNotice.ReinstallFailed(ErrorCode.INPUT_UNREADABLE))
                    onUpdate?.invoke()
                }
                return@launch
            }
            if (resolved.isNullOrEmpty() || inspected != episodeEntry.clonePackage) {
                scope.launch {
                    if (disposed || installGeneration != gen) return@launch
                    abortReinstallEpisode(gen)
                    postHistoryNotice(HistoryNotice.Unavailable(episodeEntry))
                    onUpdate?.invoke()
                }
                return@launch
            }
            val members = resolved.orEmpty()
            scope.launch {
                if (disposed || installGeneration != gen) return@launch
                if (state !is CloneState.Idle) {
                    abortReinstallEpisode(gen)
                    return@launch
                }
                scope.launch(ioDispatcher) {
                    if (installGeneration != gen) return@launch
                    val intent = if (episodeEntry.clonePackage in installedPackages()) InstallIntent.Update else InstallIntent.FreshInstall
                    if (installGeneration != gen) return@launch
                    val reconstructed: CloneArtifact = if (singleApk) {
                        CloneArtifact.SingleApk(episodeFile)
                    } else {
                        CloneArtifact.ApksArchive(episodeFile, members)
                    }
                    installAdapter.install(members, episodeEntry.clonePackage, intent, { installGeneration == gen }) { outcome ->
                        if (installGeneration != gen) return@install // stale reinstall outcome
                        if (outcome is InstallOutcome.PendingUserAction) {
                            scope.launch {
                                if (disposed || installGeneration != gen) return@launch
                                pendingReinstallSender = outcome.intentSender
                                reinstallSenderConsumed = false
                                postHistoryNotice(HistoryNotice.UserAction(outcome.intentSender))
                            }
                            return@install
                        }
                        val reconciler = InstallReconciler(
                            packageFacts = { pkg -> installedApps.packageFacts(pkg) },
                            expectedFacts = { artifactFacts(reconstructed) },
                        )
                        scope.launch(ioDispatcher) {
                            if (installGeneration != gen) return@launch
                            val reconciled = reconciler.reconcile(episodeEntry.clonePackage, intent, outcome)
                            // Task 3: canOpen is a CAPTURED VAL on IO (ground truth read
                            // off main), never a read of the retained cloneLaunchState.
                            val canOpen = reconciled is InstallOutcome.Success &&
                                runCatching { installedApps.launchIntent(episodeEntry.clonePackage) }
                                    .getOrNull() != null
                            scope.launch {
                                if (disposed || installGeneration != gen) return@launch
                                val succeeded = reconciled is InstallOutcome.Success
                                launchHistoryWrite {
                                    history.markInstall(episodeEntry.clonePackage, if (succeeded) "installed" else "failed")
                                }
                                deleteReinstallWorkDir(episodeWorkDir)
                                reinstallInFlight = false
                                inFlightPackage = null
                                inFlightWorkDir = null
                                pendingReinstallSender = null
                                reinstallSenderConsumed = false
                                retainedUserAction = null
                                loadHistory()
                                if (!succeeded) {
                                    postHistoryNotice(HistoryNotice.ReinstallFailed((reconciled as? InstallOutcome.Failed)?.code))
                                } else {
                                    postHistoryNotice(HistoryNotice.ReinstallSucceeded(episodeEntry.clonePackage, canOpen))
                                }
                            }
                        }
                    }
                }
            }
        }
    }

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
        val exportLabel = runContext?.spec?.let { it.labelLiteral ?: it.originalPackage }
        output.export(toExport, exportLabel) { outcome ->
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

    /**
     * Task 7: key-backup export entry point. The busy flag and the result
     * callback live in the retained VM, so a recreation mid-export keeps the
     * controls disabled and still delivers the result. The manager zeroes
     * [passphrase] after its crypto call (B8); completion zeroes the VM slot.
     */
    fun startKeyBackupExport(passphrase: CharArray, onResult: (Result<Unit>) -> Unit) {
        if (disposed || keyBackupBusy) {
            passphrase.fill('\u0000')
            return // B6: no superseding request while one is in flight
        }
        keyBackupBusy = true
        pendingKeyBackupPassphrase = passphrase
        pendingKeyBackupImport = onResult
        awaitingKeyBackupPick = false
        pendingKeyBackupIsImport = false
        onUpdate?.invoke()
        keyBackupManager.export(passphrase) { result -> completeKeyBackup(result) }
    }

    /**
     * Task 7: key-backup import entry point, split in two. This half stores
     * the pending import and passphrase in the retained VM and launches the
     * SAF pick through the manager's Activity-bound launcher; the picked uri
     * returns through [onKeyBackupPicked], so a rotation while the picker is
     * up cannot lose the operation.
     */
    fun startKeyBackupImport(passphrase: CharArray, onResult: (Result<Unit>) -> Unit) {
        if (disposed || keyBackupBusy) {
            passphrase.fill('\u0000')
            return // B6: no superseding request while one is in flight
        }
        keyBackupBusy = true
        pendingKeyBackupPassphrase = passphrase
        pendingKeyBackupImport = onResult
        awaitingKeyBackupPick = true
        pendingKeyBackupIsImport = true
        onUpdate?.invoke()
        keyBackupManager.launchImportPick()
    }

    /**
     * Task 7: SAF pick delivery for a key-backup import (MainActivity routes
     * the Activity result here). A canceled pick completes the pending import
     * as the typed B6 cancel; a picked uri runs the manager crypto. Stray
     * results (no import awaiting a pick) are dropped.
     */
    fun onKeyBackupPicked(uri: Any?) {
        if (!awaitingKeyBackupPick) return
        if (uri == null) {
            completeKeyBackup(
                Result.failure(CloneException(ErrorCode.INPUT_UNREADABLE, KEY_BACKUP_FILE_NAME, CANCELED_PICK_DETAIL)),
            )
            return
        }
        awaitingKeyBackupPick = false
        val passphrase = pendingKeyBackupPassphrase ?: CharArray(0)
        keyBackupManager.importPicked(uri, passphrase) { result -> completeKeyBackup(result) }
    }

    /** Task 7: the ONE completion point for a key-backup operation. */
    private fun completeKeyBackup(result: Result<Unit>) {
        val callback = pendingKeyBackupImport
        pendingKeyBackupImport = null
        awaitingKeyBackupPick = false
        pendingKeyBackupIsImport = false
        pendingKeyBackupPassphrase?.fill('\u0000') // B8: the slot never outlives the operation
        pendingKeyBackupPassphrase = null
        keyBackupBusy = false
        if (disposed) return
        callback?.invoke(result)
        onUpdate?.invoke()
    }

    private var activeSpec: CloneSpec? = null
    @Volatile private var runGeneration = 0L
    @Volatile private var installGeneration = 0L
    private var runJob: Job? = null

    private fun startRun() {
        val spec = (state as? CloneState.FormConfirmed)?.spec ?: return
        if (runJob?.isActive == true) return // no second run while one is active
        clearRunLogs()
        runGeneration += 1
        val gen = runGeneration
        // A new run invalidates a live reinstall episode (the abort owns the bump).
        abortReinstallEpisode(installGeneration)
        activeSpec = spec
        storageError = null
        // A new run owns a fresh claim; the auto hop consumes the armed flag exactly once.
        installClaimedForRun = 0L
        autoInstallRun = if (updateRunArmed) gen else null
        updateRunArmed = false
        val binding = sourceBinding
        // One snapshot on main: the Succeeded upsert must never re-read fields a
        // later pick/update could have moved.
        runContext = RunContext(spec, binding, activeSource)
        runJob = scope.launch {
            try {
                val artifact =
                    runPipeline(
                        spec,
                        binding,
                        { stage, pct ->
                            // L2: the real pipeline reports from Dispatchers.Default; this hop
                            // re-checks the generation ON the main-confined scope, so a Progress
                            // that races a Cancel can never dispatch off main or after the cancel.
                            scope.launch { if (runGeneration == gen) dispatch(CloneEvent.Progress(stage, pct)) }
                        },
                        { event ->
                            // F3: the log and the monotonic progress share the same gen-checked
                            // main hop, so a cancelled run can never write into a newer terminal.
                            scope.launch { if (runGeneration == gen) onRunEvent(event) }
                        },
                    )
                if (runGeneration != gen) return@launch // stale run terminal
                dispatch(CloneEvent.Succeeded(artifact))
            } catch (e: CloneException) {
                if (runGeneration != gen) return@launch
                dispatch(CloneEvent.Failure(e.code, e.member, sanitizeStatusMessage(e.detail)))
            }
        }
    }

    /** Runs ONLY on main inside [startRun]'s generation-checked hop. */
    private fun onRunEvent(event: PipelineEvent) {
        appendRunLog(event)
        val current = (state as? CloneState.Running)?.progressPct ?: 0
        val mapped = stagePercent(event.stage)
        // Monotonic: a later event of an earlier stage never regresses the bar.
        if (mapped > current) dispatch(CloneEvent.Progress(event.stage.name, mapped))
    }

    private fun appendRunLog(event: PipelineEvent, now: Long = System.currentTimeMillis()) {
        if (runLogLines.size >= RUN_LOG_CAP) runLogLines.removeFirst()
        runLogLines.addLast(
            "%tT %s%s%s".format(
                now,
                event.stage.name,
                event.member?.let { " $it" } ?: "",
                event.detail?.let { " $it" } ?: "",
            ),
        )
        runLogs = runLogLines.toList()
        onUpdate?.invoke()
    }

    private fun clearRunLogs() {
        runLogLines.clear()
        runLogs = emptyList()
    }

    private fun installedPackages(): Set<String> = installedApps.listInstalled().map { it.packageName }.toSet()

    private fun dispatch(event: CloneEvent) {
        if (disposed) return
        val before = machine.state
        // R3-6: a new Done episode starts clean; a failed Keep's code belongs to the
        // episode that produced it, never to a later install/run result.
        if (event is CloneEvent.Succeeded || event is CloneEvent.InstallCompleted) storageError = null
        machine.dispatch(event)
        val current = machine.state
        // A dispatched state that leaves Idle hides History (the flag is Idle-only UI).
        // The backing field is set directly: dispatch ends with its own onUpdate.
        if (before is CloneState.Idle && current !is CloneState.Idle) showHistoryFlag = false
        // v1.7 Task 1: episode-boundary hook. A landing that is NEITHER Done NOR
        // InstallPending dies with its episode (state, guard, epoch); a Done
        // landing on Succeeded/InstallCompleted re-syncs against PackageManager
        // (gated to the Done landing so a stray terminal in Idle cannot publish).
        if (current !is CloneState.Done && current !is CloneState.InstallPending) {
            cloneLaunchState = CloneLaunchState.UNKNOWN
            openInFlightPkgs.clear()
            launchEpoch += 1
        } else if (current is CloneState.Done && (event is CloneEvent.Succeeded || event is CloneEvent.InstallCompleted)) {
            refreshCloneLaunchState()
        }
        // Read AND null: a stale outcome can never write a later install episode.
        val outcome = installOutcome
        installOutcome = null
        recordInstallStatus(before, current, event, outcome)
        if (event is CloneEvent.Succeeded && current is CloneState.Done &&
            (before is CloneState.Running || before is CloneState.FormConfirmed)
        ) {
            recordSucceeded()
        }
        if (current is CloneState.Done) {
            durableArtifact = current.artifact
        } else if (current !is CloneState.InstallPending) {
            // A1: the Done screen exited (Idle/Failed); release the durable batch.
            releaseDurable()
        }
        onUpdate?.invoke()
    }

    /**
     * Accepted install transitions only, keyed on the pre-state: pending on the
     * claim, failed on a blocker or a cancel, installed ONLY on receiver trust.
     * The same-state events never reach a matching branch.
     */
    private fun recordInstallStatus(before: CloneState, after: CloneState, event: CloneEvent, outcome: String?) {
        val clone = activeSpec?.clonePackage ?: return
        val status = when {
            before is CloneState.Done && after is CloneState.InstallPending &&
                event is CloneEvent.InstallRequested -> "pending"

            before is CloneState.InstallPending && after is CloneState.Done &&
                event is CloneEvent.InstallCompleted -> when {
                event.blockedBy != null -> "failed"
                outcome == "installed" -> "installed"
                else -> null // the bare activity-result shape is not install truth
            }

            before is CloneState.InstallPending && after is CloneState.Idle &&
                event is CloneEvent.Canceled -> "failed"

            else -> null
        } ?: return
        launchHistoryWrite { history.markInstall(clone, status) }
    }

    /**
     * Succeeded: capture the entry ON MAIN (one clock read for both timestamps),
     * then chain the guarded version read + upsert. The auto-install hop runs
     * UNCONDITIONALLY after the write attempt, so a throwing store never strands
     * a one-touch update in Done.
     */
    private fun recordSucceeded() {
        val context = runContext ?: return
        val spec = context.spec
        val now = System.currentTimeMillis()
        val labelBase = context.source?.labelBase ?: spec.originalPackage
        val sourceKind = if (context.binding?.installedPackage != null) "installed" else "file"
        val entry = HistoryEntry(
            clonePackage = spec.clonePackage,
            originalPackage = spec.originalPackage,
            originalLabel = labelBase,
            labelLiteral = spec.labelLiteral,
            keepOriginalLabel = spec.keepOriginalLabel,
            sourceKind = sourceKind,
            sourceVersionCode = null,
            createdAtMs = now,
            updatedAtMs = now,
            lastInstall = "none",
            artifactFile = when (val done = artifact) {
                is CloneArtifact.SingleApk -> done.file.name
                is CloneArtifact.ApksArchive -> done.file.name
                null -> null
            },
        )
        val gen = runGeneration
        launchHistoryWrite {
            // Provenance only: a PM throw leaves the version null, never aborts the hop.
            val version = runCatching { installedApps.packageFacts(spec.originalPackage)?.versionCode }.getOrNull()
            // Legacy-only cleanup (v1.5): a pre-suffix stored name replaced by this
            // run's suffixed name is deleted once no surviving entry references it
            // (the same filename refcount deleteHistoryEntries applies). A failed
            // upsert leaves the previous entry in place, so nothing is unreferenced.
            val previousFile = history.list().firstOrNull { it.clonePackage == spec.clonePackage }?.artifactFile
            runCatching { history.upsert(entry.copy(sourceVersionCode = version)) }
            if (previousFile != null && previousFile != entry.artifactFile &&
                history.list().none { it.artifactFile == previousFile }
            ) {
                output.deleteStoredArtifact(previousFile)
            }
            scope.launch {
                if (disposed || runGeneration != gen) return@launch
                if (autoInstallRun == gen) {
                    autoInstallRun = null
                    install(auto = true)
                }
            }
        }
    }

    /** A1: one release per Done episode; the kept reference prevents a double release. */
    private fun releaseDurable() {
        val artifact = durableArtifact ?: return
        durableArtifact = null
        releaseArtifact(artifact)
    }

    companion object {
        /** F3: the bounded run-log ring size; the oldest line drops first. */
        internal const val RUN_LOG_CAP = 200

        /** D4: cap of the landing recent-clones strip. */
        internal const val RECENT_ENTRY_CAP = 3

        /** F3 UI policy: pipeline stage to progress percent, strictly increasing. */
        internal fun stagePercent(stage: PipelineStage): Int = when (stage) {
            PipelineStage.OPEN -> 10
            PipelineStage.MANIFESTS -> 25
            PipelineStage.PLAN -> 40
            PipelineStage.PATCH -> 55
            PipelineStage.REBUILD -> 70
            PipelineStage.CHECK -> 80
            PipelineStage.KEYS -> 85
            PipelineStage.SIGN -> 90
            PipelineStage.PUBLISH -> 95
        }

        /** Task 11 (D10): pipeline stage to the 0..5 step shown on the progress panel. */
        internal fun stageIndex(stage: PipelineStage): Int = when (stage) {
            PipelineStage.OPEN, PipelineStage.MANIFESTS -> 0
            PipelineStage.PLAN -> 1
            PipelineStage.PATCH -> 2
            PipelineStage.REBUILD -> 3
            PipelineStage.CHECK -> 4
            PipelineStage.KEYS, PipelineStage.SIGN, PipelineStage.PUBLISH -> 5
        }

        /** Running.stage is a String: an enum name resolves, anything else (the localized initial phase) clamps to step 0. */
        internal fun stageIndex(stage: String?): Int =
            stage?.let { name -> runCatching { PipelineStage.valueOf(name) }.getOrNull() }?.let { stageIndex(it) } ?: 0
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

/** F2: the install blocker line plus its sanitized platform detail when one exists. */
internal fun installBlockText(code: ErrorCode, detail: String?, resolve: (ErrorCode) -> String): String =
    if (detail.isNullOrBlank()) resolve(code) else resolve(code) + "\n" + detail

/** F2: the failed line joins the resolved code, the member and the sanitized detail. */
internal fun failedBlockText(code: ErrorCode, member: String?, detail: String?, resolve: (ErrorCode) -> String): String =
    listOf(resolve(code), member, detail?.takeIf { it.isNotBlank() }).filterNotNull().joinToString("\n")

/** Task 7: key-backup button enablement derived from the VM busy flag. */
internal data class KeyBackupControls(val exportEnabled: Boolean, val importEnabled: Boolean)

/** Task 7: both controls stay disabled while a backup operation is in flight (B6). */
internal fun keyBackupControls(busy: Boolean): KeyBackupControls =
    KeyBackupControls(exportEnabled = !busy, importEnabled = !busy)
