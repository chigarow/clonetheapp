package com.clonetheapp.ui

import com.clonetheapp.adapters.AppEntry
import com.clonetheapp.adapters.CloneHistoryStore
import com.clonetheapp.adapters.ExpectedInstallFacts
import com.clonetheapp.adapters.ExportOutcome
import com.clonetheapp.adapters.HistoryStore
import com.clonetheapp.adapters.InstallAdapter
import com.clonetheapp.adapters.InstallIntent
import com.clonetheapp.adapters.InstallOutcome
import com.clonetheapp.adapters.InstalledAppsAdapter
import com.clonetheapp.adapters.InstalledPackageFacts
import com.clonetheapp.adapters.KeyBackupManager
import com.clonetheapp.adapters.OutputStore
import com.clonetheapp.adapters.PickDelivery
import com.clonetheapp.adapters.ReinstallExtractor
import com.clonetheapp.adapters.SafAdapter
import com.clonetheapp.core.container.CloneArtifact
import com.clonetheapp.core.pipeline.CloneSpec
import com.clonetheapp.core.pipeline.PipelineEvent
import com.clonetheapp.domain.CloneStateMachine
import com.clonetheapp.domain.SourceSummary
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import java.io.File

/** Shared CloneViewModel test fixtures (extracted from CloneViewModelTest; also used by the tear model). */
internal val fixtureSummary = SourceSummary("com.foo", "Photos", resolvedLabel = "Photos")

internal class FakeSaf : SafAdapter {
    override fun openApk() = Unit

    override fun onPicked(uri: Any?, onPicked: (PickDelivery) -> Unit, onError: (com.clonetheapp.core.error.CloneException) -> Unit) =
        onPicked(PickDelivery(fixtureSummary, File("/fake/photos.apk"), displayName = "Photos"))
}

internal class FakeInstalled(
    val installedPackages: Set<String> = emptySet(),
    val launchablePackages: Set<String> = emptySet(),
) : InstalledAppsAdapter {
    override fun listInstalled() = listOf(AppEntry("Photos", "com.foo", isSplit = false, versionName = "1.0"))

    override fun packageFacts(packageName: String): InstalledPackageFacts? =
        if (packageName in installedPackages) InstalledPackageFacts(7, "aa", false) else null

    override fun launchIntent(packageName: String): Any? =
        if (packageName in launchablePackages) "intent:$packageName" else null
}

internal class FakeInstall : InstallAdapter {
    var outcome: InstallOutcome = InstallOutcome.Success()
    var holdOutcome = false
    private var held: ((InstallOutcome) -> Unit)? = null

    override fun install(
        members: List<File>,
        clonePackage: String,
        intent: InstallIntent,
        onResult: (InstallOutcome) -> Unit,
    ) {
        if (holdOutcome) held = onResult else onResult(outcome)
    }

    fun release() {
        held?.invoke(outcome)
        held = null
    }
}

/** Holds every callback so a test releases it after a rebind. */
internal class FakeKeyBackupManager : KeyBackupManager {
    var launchCount = 0
    var exportPassphrase: CharArray? = null
    var importUri: Any? = null
    var importPassphrase: CharArray? = null
    private var exportCallback: ((Result<Unit>) -> Unit)? = null
    private var importCallback: ((Result<Unit>) -> Unit)? = null

    val exportHeld: Boolean get() = exportCallback != null
    val importHeld: Boolean get() = importCallback != null

    override fun export(passphrase: CharArray, onResult: (Result<Unit>) -> Unit) {
        exportPassphrase = passphrase
        exportCallback = onResult
    }

    override fun launchImportPick() {
        launchCount += 1
    }

    override fun importPicked(uri: Any?, passphrase: CharArray, onResult: (Result<Unit>) -> Unit) {
        importUri = uri
        importPassphrase = passphrase
        importCallback = onResult
    }

    fun releaseExport(result: Result<Unit> = Result.success(Unit)) {
        val callback = exportCallback
        exportCallback = null
        callback?.invoke(result)
    }

    fun releaseImport(result: Result<Unit> = Result.success(Unit)) {
        val callback = importCallback
        importCallback = null
        callback?.invoke(result)
    }
}

internal class FakeOutputStore : OutputStore {
    /** When true, export callbacks are held for [releaseExport] instead of auto-delivered. */
    var holdExport = false
    var exportCalls = 0
    val heldExports = mutableListOf<(ExportOutcome) -> Unit>()

    override fun keep(artifact: CloneArtifact): List<File> = listOf(
        when (artifact) {
            is CloneArtifact.SingleApk -> artifact.file
            is CloneArtifact.ApksArchive -> artifact.file
        },
    )

    override fun export(artifact: CloneArtifact, onResult: (ExportOutcome) -> Unit) {
        exportCalls += 1
        if (holdExport) heldExports += onResult else onResult(ExportOutcome.Exported)
    }

    fun releaseExport(outcome: ExportOutcome = ExportOutcome.Exported) {
        if (heldExports.isEmpty()) return
        heldExports.removeAt(0).invoke(outcome)
    }
}

internal val instantRun: suspend (CloneSpec, CloneSourceBinding?, (String, Int) -> Unit, (PipelineEvent) -> Unit) -> CloneArtifact =
    { spec, _, _, _ -> CloneArtifact.SingleApk(File("/fake/clones/${spec.clonePackage}.apk")) }

/** Default expected artifact facts for reconcile tests: signer "aa", version 7. */
internal val expectedFacts: (CloneArtifact) -> ExpectedInstallFacts? = { ExpectedInstallFacts(7, "aa") }

internal fun vm(
    machine: CloneStateMachine = CloneStateMachine(),
    saf: SafAdapter = FakeSaf(),
    install: InstallAdapter = FakeInstall(),
    output: OutputStore = FakeOutputStore(),
    installed: InstalledAppsAdapter = FakeInstalled(),
    artifactFacts: (CloneArtifact) -> ExpectedInstallFacts? = expectedFacts,
    releaseArtifact: (CloneArtifact) -> Unit = {},
    ioDispatcher: CoroutineDispatcher = Dispatchers.Unconfined,
    history: HistoryStore = CloneHistoryStore(File.createTempFile("clone-history", ".json")),
    keyBackupManager: KeyBackupManager = FakeKeyBackupManager(),
    scratchRoot: File = java.nio.file.Files.createTempDirectory("reinstall-scratch").toFile(),
    inspectBasePackage: (List<File>) -> String? = { "com.foo2" },
    extractMembers: (File, File) -> List<File>? = ReinstallExtractor::members,
    runPipeline: suspend (CloneSpec, CloneSourceBinding?, (String, Int) -> Unit, (PipelineEvent) -> Unit) -> CloneArtifact = instantRun,
) = CloneViewModel(
    machine = machine,
    saf = saf,
    installedApps = installed,
    installAdapter = install,
    output = output,
    runPipeline = runPipeline,
    ioDispatcher = ioDispatcher,
    scope = CoroutineScope(Dispatchers.Unconfined),
    releaseArtifact = releaseArtifact,
    artifactFacts = artifactFacts,
    scratchRoot = scratchRoot,
    history = history,
    keyBackupManager = keyBackupManager,
    inspectBasePackage = inspectBasePackage,
    extractMembers = extractMembers,
)

/** Setup shorthand for the helper VMs: issue a pick and deliver it inline. */
internal fun CloneViewModel.pickSource() {
    pickApkFile()
    onPickDelivered("content://setup")
}
