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
import com.clonemyapp.domain.CloneState
import com.clonemyapp.domain.SourceSummary
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** Fix-round 1 ViewModel tests: pending install path (F1) and run-lifecycle hygiene (F3). */
class CloneViewModelTest {

    private companion object {
        val summary = SourceSummary("com.foo", "Photos", resolvedLabel = "Photos")
        val artifact = CloneArtifact.SingleApk(File("/fake/photos-clone.apk"))
    }

    private class FakeSaf : SafAdapter {
        override fun openApk(onPicked: (SourceSummary) -> Unit, onError: (CloneException) -> Unit) = onPicked(summary)
    }

    private class FakeInstalled : InstalledAppsAdapter {
        override fun listInstalled() = listOf(AppEntry("Photos", "com.foo", isSplit = false, versionName = "1.0"))
    }

    private class FakeInstall : InstallAdapter {
        var outcome: InstallOutcome = InstallOutcome.Success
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

    private val fakeOutput = object : OutputStore {
        override fun keep(artifact: CloneArtifact): List<File> = listOf(
            when (artifact) {
                is CloneArtifact.SingleApk -> artifact.file
                is CloneArtifact.ApksArchive -> artifact.file
            },
        )

        override fun export(artifact: CloneArtifact, onResult: (Result<Unit>) -> Unit) = onResult(Result.success(Unit))
    }

    private val instantRun: suspend (CloneSpec, (String, Int) -> Unit) -> CloneArtifact = { spec, _ ->
        CloneArtifact.SingleApk(File("/fake/clones/${spec.clonePackage}.apk"))
    }

    private fun vm(
        install: InstallAdapter = FakeInstall(),
        runPipeline: suspend (CloneSpec, (String, Int) -> Unit) -> CloneArtifact = instantRun,
    ) = CloneViewModel(
        saf = FakeSaf(),
        installedApps = FakeInstalled(),
        installAdapter = install,
        output = fakeOutput,
        runPipeline = runPipeline,
        scope = CoroutineScope(Dispatchers.Unconfined),
    )

    // --- FIX 1: pending install user action path ---
    @Test fun `pending user action holds install pending then completes to done`() {
        val fakeInstall = FakeInstall().apply { outcome = InstallOutcome.PendingUserAction(intentSender = null) }
        val vm = vm(install = fakeInstall)
        vm.pickApkFile()
        vm.submit("com.foo2", "Photos 2", keepOriginalLabel = false)
        val cloned = CloneArtifact.SingleApk(File("/fake/clones/com.foo2.apk"))
        assertEquals(CloneState.Done(cloned, null), vm.state)
        vm.install()
        assertEquals("pending action must hold InstallPending", CloneState.InstallPending(intentSender = null), vm.state)
        vm.installActionCompleted() // simulated launcher result
        assertEquals(CloneState.Done(cloned, null), vm.state)
    }

    // --- FIX 3: run-lifecycle hygiene ---

    @Test fun `cancel mid run ignores stale success`() {
        val gate = CompletableDeferred<CloneArtifact>()
        val vm = vm { _, _ -> gate.await() }
        vm.pickApkFile()
        vm.submit("com.foo2", "Photos 2", keepOriginalLabel = false)
        assertTrue(vm.state is CloneState.Running || vm.state is CloneState.FormConfirmed)
        vm.cancel()
        assertEquals(CloneState.Idle, vm.state)
        gate.complete(artifact) // stale run completes after cancel
        assertEquals("stale terminal must not replace the canceled state", CloneState.Idle, vm.state)
    }

    @Test fun `stale run terminal after cancel and restart is ignored`() {
        val gate1 = CompletableDeferred<CloneArtifact>()
        val gate2 = CompletableDeferred<CloneArtifact>()
        var active: CompletableDeferred<CloneArtifact> = gate1
        val vm = vm { _, _ -> active.await() }
        vm.pickApkFile()
        vm.submit("com.foo2", "Photos 2", keepOriginalLabel = false) // run 1, suspended on gate1
        vm.cancel()
        assertEquals(CloneState.Idle, vm.state)
        vm.pickApkFile()
        active = gate2
        vm.submit("com.foo2", "Photos 2", keepOriginalLabel = false) // run 2, suspended on gate2
        assertTrue(vm.state !is CloneState.Done)
        gate1.complete(artifact) // STALE run-1 terminal arrives during run 2
        assertEquals("stale terminal must not land in the restarted run", false, vm.state is CloneState.Done)
        gate2.complete(artifact)
        assertEquals(CloneState.Done(artifact, null), vm.state)
    }

    @Test fun `double submit while a run is active starts exactly one run`() {
        val gate = CompletableDeferred<Unit>()
        var runs = 0
        val vm = vm { _, _ -> runs++; gate.await(); artifact }
        vm.pickApkFile()
        vm.submit("com.foo2", "Photos 2", keepOriginalLabel = false)
        vm.submit("com.foo2", "Photos 2", keepOriginalLabel = false)
        assertEquals("second submit must not start another run", 1, runs)
        gate.complete(Unit)
    }

    // --- Fix round 2: render never invents install events; completion is outcome-driven only ---

    @Test fun `render of null sender install pending has nothing to launch and must not auto complete`() {
        assertNull(
            "null-sender render must not auto-complete InstallPending",
            installLaunchAction(CloneState.InstallPending(intentSender = null), alreadyLaunched = false),
        )
    }

    @Test fun `render does not relaunch the sender after launching`() {
        assertNull(installLaunchAction(CloneState.InstallPending(intentSender = null), alreadyLaunched = true))
    }

    // --- T12 wiring pins: install intent choice + cancel hook ---

    @Test fun `install over a live clone package rides the update intent`() {
        var seenIntent: InstallIntent? = null
        val capturing = object : InstallAdapter {
            override fun install(members: List<File>, clonePackage: String, intent: InstallIntent, onResult: (InstallOutcome) -> Unit) {
                seenIntent = intent
                onResult(InstallOutcome.Success)
            }
        }
        val installed = object : InstalledAppsAdapter {
            override fun listInstalled() = listOf(AppEntry("Photos", "com.foo", isSplit = false, versionName = "1.0"))
        }
        val vm = CloneViewModel(
            saf = FakeSaf(),
            installedApps = installed,
            installAdapter = capturing,
            output = fakeOutput,
            runPipeline = instantRun,
            scope = CoroutineScope(Dispatchers.Unconfined),
        )
        vm.pickApkFile() // installed set contains com.foo (the ORIGINAL package, not the clone)
        vm.submit("com.foo2", "Photos 2", keepOriginalLabel = false)
        vm.install()
        assertEquals("fresh clone package installs fresh", InstallIntent.FreshInstall, seenIntent)
    }

    @Test fun `install over an installed clone package rides the update intent`() {
        var seenIntent: InstallIntent? = null
        val capturing = object : InstallAdapter {
            override fun install(members: List<File>, clonePackage: String, intent: InstallIntent, onResult: (InstallOutcome) -> Unit) {
                seenIntent = intent
                onResult(InstallOutcome.Success)
            }
        }
        val installed = object : InstalledAppsAdapter {
            override fun listInstalled() = listOf(
                AppEntry("Photos", "com.foo", isSplit = false, versionName = "1.0"),
                AppEntry("Photos 2", "com.foo2", isSplit = false, versionName = "1.0"),
            )
        }
        val vm = CloneViewModel(
            saf = FakeSaf(),
            installedApps = installed,
            installAdapter = capturing,
            output = fakeOutput,
            runPipeline = instantRun,
            scope = CoroutineScope(Dispatchers.Unconfined),
        )
        vm.pickApkFile()
        vm.submit("com.foo2", "Photos 2", keepOriginalLabel = false)
        vm.install()
        assertEquals("reinstalling over the live clone is an update", InstallIntent.Update, seenIntent)
    }

    @Test fun `cancel during install pending abandons the active session`() {
        var abandons = 0
        val abandonable = object : InstallAdapter {
            override fun install(members: List<File>, clonePackage: String, intent: InstallIntent, onResult: (InstallOutcome) -> Unit) =
                onResult(InstallOutcome.PendingUserAction(null))

            override fun cancelActiveSession() {
                abandons += 1
            }
        }
        val vm = vm(install = abandonable)
        vm.pickApkFile()
        vm.submit("com.foo2", "Photos 2", keepOriginalLabel = false)
        vm.install()
        vm.cancel()
        assertEquals("VM cancel must reach the adapter's session abandon", 1, abandons)
    }

    @Test fun `outcome arriving after the pre outcome render completes only via outcome events`() {
        val fakeInstall = FakeInstall().apply {
            holdOutcome = true
            outcome = InstallOutcome.PendingUserAction(intentSender = null)
        }
        val vm = vm(install = fakeInstall)
        vm.pickApkFile()
        vm.submit("com.foo2", "Photos 2", keepOriginalLabel = false)
        vm.install()
        val cloned = CloneArtifact.SingleApk(File("/fake/clones/com.foo2.apk"))
        // Pre-outcome render state; nothing may complete it from the UI side.
        assertEquals(CloneState.InstallPending(intentSender = null), vm.state)
        fakeInstall.release() // adapter outcome arrives late (async), against InstallPending
        assertEquals(CloneState.InstallPending(intentSender = null), vm.state)
        vm.installActionCompleted() // launcher result
        assertEquals(CloneState.Done(cloned, null), vm.state)
    }

    // --- Council round (task 14): B3 output-folder affordance + B1 typed pick failure ---

    @Test fun `output folder pick delegates to the store`() {
        var chosen = false
        val store = object : OutputStore {
            override fun keep(artifact: CloneArtifact): List<File> = listOf(artifact.outermost())
            override fun export(artifact: CloneArtifact, onResult: (Result<Unit>) -> Unit) = onResult(Result.success(Unit))
            override fun chooseFolder() {
                chosen = true
            }
        }
        val vm = CloneViewModel(
            saf = FakeSaf(),
            installedApps = FakeInstalled(),
            installAdapter = FakeInstall(),
            output = store,
            runPipeline = instantRun,
            scope = CoroutineScope(Dispatchers.Unconfined),
        )
        vm.chooseOutputFolder()
        assertTrue("the store's folder picker must be reachable from the VM", chosen)
    }

    @Test fun `typed saf pick failure lands as a failed state`() {
        val failing = object : SafAdapter {
            override fun openApk(onPicked: (SourceSummary) -> Unit, onError: (CloneException) -> Unit) {
                onError(CloneException(ErrorCode.INPUT_UNREADABLE, member = "Photos.apks", detail = "no manifest"))
            }
        }
        val vm = CloneViewModel(
            saf = failing,
            installedApps = FakeInstalled(),
            installAdapter = FakeInstall(),
            output = fakeOutput,
            runPipeline = instantRun,
            scope = CoroutineScope(Dispatchers.Unconfined),
        )
        vm.pickApkFile()
        assertEquals(CloneState.Failed(ErrorCode.INPUT_UNREADABLE, "Photos.apks"), vm.state)
    }

    // --- Fix round 2, F2: pick delivery (staging + mining) runs on the VM io dispatcher ---

    private class RecordingDispatcher : kotlinx.coroutines.CoroutineDispatcher() {
        val launched = mutableListOf<Runnable>()
        override fun dispatch(context: kotlin.coroutines.CoroutineContext, block: Runnable) {
            launched += block
            block.run()
        }
    }

    /** Deferring fake: openApk only registers; onPicked(uri) delivers later. */
    private class DeferringSaf : SafAdapter {
        var delivered = 0
        private var pending: ((SourceSummary) -> Unit)? = null

        override fun openApk(onPicked: (SourceSummary) -> Unit, onError: (CloneException) -> Unit) {
            pending = onPicked
        }

        override fun onPicked(uri: Any?) {
            delivered += 1
            pending?.invoke(summary)
        }
    }

    @Test fun `pick delivery is dispatched on the vm io dispatcher`() {
        val dispatcher = RecordingDispatcher()
        val saf = DeferringSaf()
        val vm = CloneViewModel(
            saf = saf,
            installedApps = FakeInstalled(),
            installAdapter = FakeInstall(),
            output = fakeOutput,
            runPipeline = instantRun,
            ioDispatcher = dispatcher,
            scope = CoroutineScope(Dispatchers.Unconfined),
        )
        vm.pickApkFile() // registers only; nothing heavy on the caller thread
        assertEquals("no delivery before the launcher result", 0, saf.delivered)
        vm.onPickDelivered("content://x/Photos.apks") // opaque uri token; the VM must not care
        assertEquals("delivery must run exactly once", 1, saf.delivered)
        assertEquals("delivery must be dispatched through ioDispatcher", 1, dispatcher.launched.size)
        assertEquals(CloneState.SourceReady(summary, "com.foo2", "Photos 2"), vm.state)
    }

    private fun CloneArtifact.outermost(): File = when (this) {
        is CloneArtifact.SingleApk -> file
        is CloneArtifact.ApksArchive -> file
    }
}
