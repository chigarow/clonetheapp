package com.clonetheapp.ui

import com.clonetheapp.adapters.AppEntry
import com.clonetheapp.adapters.ExpectedInstallFacts
import com.clonetheapp.adapters.ExportOutcome
import com.clonetheapp.adapters.InstallAdapter
import com.clonetheapp.adapters.InstallIntent
import com.clonetheapp.adapters.InstallOutcome
import com.clonetheapp.adapters.InstalledPackageFacts
import com.clonetheapp.adapters.PickDelivery
import com.clonetheapp.adapters.InstalledAppsAdapter
import com.clonetheapp.adapters.OutputStore
import com.clonetheapp.adapters.SafAdapter
import com.clonetheapp.core.container.CloneArtifact
import com.clonetheapp.core.error.CloneException
import com.clonetheapp.core.error.ErrorCode
import com.clonetheapp.core.pipeline.CloneSpec
import com.clonetheapp.domain.CloneState
import com.clonetheapp.domain.SourceSummary
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
        override fun openApk() = Unit

        override fun onPicked(uri: Any?, onPicked: (PickDelivery) -> Unit, onError: (CloneException) -> Unit) =
            onPicked(PickDelivery(summary, File("/fake/photos.apk"), displayName = "Photos"))
    }

    private class FakeInstalled : InstalledAppsAdapter {
        override fun listInstalled() = listOf(AppEntry("Photos", "com.foo", isSplit = false, versionName = "1.0"))
    }

    private class FakeInstall : InstallAdapter {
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

    private val fakeOutput = object : OutputStore {
        override fun keep(artifact: CloneArtifact): List<File> = listOf(
            when (artifact) {
                is CloneArtifact.SingleApk -> artifact.file
                is CloneArtifact.ApksArchive -> artifact.file
            },
        )

        override fun export(artifact: CloneArtifact, onResult: (ExportOutcome) -> Unit) = onResult(ExportOutcome.Exported)
    }

    private val instantRun: suspend (CloneSpec, CloneSourceBinding?, (String, Int) -> Unit) -> CloneArtifact = { spec, _, _ ->
        CloneArtifact.SingleApk(File("/fake/clones/${spec.clonePackage}.apk"))
    }

    /** Default expected artifact facts for reconcile tests: signer "aa", version 7. */
    private val expectedFacts: (CloneArtifact) -> ExpectedInstallFacts? = { ExpectedInstallFacts(7, "aa") }

    private fun vm(
        install: InstallAdapter = FakeInstall(),
        output: OutputStore = fakeOutput,
        installed: InstalledAppsAdapter = FakeInstalled(),
        artifactFacts: (CloneArtifact) -> ExpectedInstallFacts? = expectedFacts,
        releaseArtifact: (CloneArtifact) -> Unit = {},
        runPipeline: suspend (CloneSpec, CloneSourceBinding?, (String, Int) -> Unit) -> CloneArtifact = instantRun,
    ) = CloneViewModel(
        saf = FakeSaf(),
        installedApps = installed,
        installAdapter = install,
        output = output,
        runPipeline = runPipeline,
        ioDispatcher = Dispatchers.Unconfined,
        scope = CoroutineScope(Dispatchers.Unconfined),
        releaseArtifact = releaseArtifact,
        artifactFacts = artifactFacts,
    )

    /** Setup shorthand for the helper VMs: issue a pick and deliver it inline. */
    private fun CloneViewModel.pickSource() {
        pickApkFile()
        onPickDelivered("content://setup")
    }

    // --- FIX 1: pending install user action path ---
    @Test fun `pending user action holds install pending then completes to done`() {
        val fakeInstall = FakeInstall().apply { outcome = InstallOutcome.PendingUserAction(intentSender = null) }
        val vm = vm(install = fakeInstall)
        vm.pickSource()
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
        val vm = vm { _, _, _ -> gate.await() }
        vm.pickSource()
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
        val vm = vm { _, _, _ -> active.await() }
        vm.pickSource()
        vm.submit("com.foo2", "Photos 2", keepOriginalLabel = false) // run 1, suspended on gate1
        vm.cancel()
        assertEquals(CloneState.Idle, vm.state)
        vm.pickSource()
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
        val vm = vm { _, _, _ -> runs++; gate.await(); artifact }
        vm.pickSource()
        vm.submit("com.foo2", "Photos 2", keepOriginalLabel = false)
        vm.submit("com.foo2", "Photos 2", keepOriginalLabel = false)
        assertEquals("second submit must not start another run", 1, runs)
        gate.complete(Unit)
    }

    // --- Fix round 2: render never invents install events; completion is outcome-driven only ---

    @Test fun `render of null sender install pending has nothing to launch and must not auto complete`() {
        assertNull(
            "null-sender render must not auto-complete InstallPending",
            installLaunchAction(CloneState.InstallPending(intentSender = null), consumed = false),
        )
    }

    @Test fun `render does not relaunch the sender after launching`() {
        assertNull(installLaunchAction(CloneState.InstallPending(intentSender = null), consumed = true))
    }

    // --- T12 wiring pins: install intent choice + cancel hook ---

    @Test fun `install over a live clone package rides the update intent`() {
        var seenIntent: InstallIntent? = null
        val capturing = object : InstallAdapter {
            override fun install(members: List<File>, clonePackage: String, intent: InstallIntent, onResult: (InstallOutcome) -> Unit) {
                seenIntent = intent
                onResult(InstallOutcome.Success())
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
            ioDispatcher = Dispatchers.Unconfined,
            scope = CoroutineScope(Dispatchers.Unconfined),
        )
        vm.pickSource() // installed set contains com.foo (the ORIGINAL package, not the clone)
        vm.submit("com.foo2", "Photos 2", keepOriginalLabel = false)
        vm.install()
        assertEquals("fresh clone package installs fresh", InstallIntent.FreshInstall, seenIntent)
    }

    @Test fun `install over an installed clone package rides the update intent`() {
        var seenIntent: InstallIntent? = null
        val capturing = object : InstallAdapter {
            override fun install(members: List<File>, clonePackage: String, intent: InstallIntent, onResult: (InstallOutcome) -> Unit) {
                seenIntent = intent
                onResult(InstallOutcome.Success())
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
            ioDispatcher = Dispatchers.Unconfined,
            scope = CoroutineScope(Dispatchers.Unconfined),
        )
        vm.pickSource()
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
        vm.pickSource()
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
        vm.pickSource()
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

    // --- Fix round 4, A3: generation check + dispatch are atomic ON MAIN; no shared pick state ---

    /** Manual-flush dispatcher: deliveries queue; tests flush to force interleavings. */
    private class QueuingDispatcher : kotlinx.coroutines.CoroutineDispatcher() {
        val queue = ArrayDeque<Runnable>()
        val flushed = mutableListOf<Runnable>()
        override fun dispatch(context: kotlin.coroutines.CoroutineContext, block: Runnable) {
            queue += block
        }

        fun flushAll() {
            while (queue.isNotEmpty()) {
                val r = queue.removeFirst()
                flushed += r
                r.run()
            }
        }
    }

    /** Stateful-free fake: the delivery carries the summary AND its own staged file (round 4, A3).
     *  Round 6: staged paths are per-delivery (uuid), display name carried for the label. */
    private class UriFakeSaf(private val summaryFor: (String) -> SourceSummary) : SafAdapter {
        val deliveries = mutableListOf<String>()

        override fun openApk() = Unit

        override fun onPicked(uri: Any?, onPicked: (PickDelivery) -> Unit, onError: (CloneException) -> Unit) {
            val token = uri as? String ?: return onError(CloneException(ErrorCode.INPUT_UNREADABLE, member = "pick", detail = "no uri"))
            deliveries += token
            val delivery = PickDelivery(summaryFor(token), File("/fake/picks/$token.apk"), displayName = token)
            if (token == "cancel") onError(CloneException(ErrorCode.INPUT_UNREADABLE, member = "cancel", detail = "canceled"))
            else onPicked(delivery)
        }
    }

    @Test fun `stale queued delivery must not land after a newer pick`() {
        val io = QueuingDispatcher()
        val main = QueuingDispatcher()
        val saf = UriFakeSaf(summaryFor = { token -> SourceSummary("com.$token", "Label", resolvedLabel = "Label") })
        val bound = mutableListOf<File>()
        val states = mutableListOf<CloneState>()
        val vm = CloneViewModel(
            saf = saf,
            installedApps = FakeInstalled(),
            installAdapter = FakeInstall(),
            output = fakeOutput,
            runPipeline = instantRun,
            ioDispatcher = io,
            scope = CoroutineScope(main),
        )
        vm.onFilePicked = { bound += it }
        vm.onUpdate = { states += vm.state }
        vm.pickApkFile() // pick 1 stamps on main
        vm.onPickDelivered("stale") // delivery 1 staged on io
        io.flushAll() // outcome queued for main
        vm.pickApkFile() // pick 2 interleaved BEFORE delivery 1's outcome runs
        vm.onPickDelivered("fresh") // delivery 2
        io.flushAll()
        main.flushAll() // delivery 1's check+dispatch happens here, AFTER pick 2
        val readyStates = states.filterIsInstance<CloneState.SourceReady>()
        assertTrue(
            "exactly one SourceReady may render; stale deliveries must not land: $readyStates",
            readyStates.size == 1 && readyStates.single().summary.originalPackage == "com.fresh",
        )
        assertTrue("the superseded delivery must not render a failure", states.none { it is CloneState.Failed })
        assertEquals("each delivery binds its own staged file", listOf(File("/fake/picks/fresh.apk")), bound)
        assertEquals(CloneState.SourceReady(SourceSummary("com.fresh", "Label", resolvedLabel = "Label"), "com.fresh2", "Label 2"), vm.state)
    }

    @Test fun `cancel then repick keeps the newer pick deliverable`() {
        val io = QueuingDispatcher()
        val main = QueuingDispatcher()
        val saf = UriFakeSaf(summaryFor = { token -> SourceSummary("com.$token", "Label", resolvedLabel = "Label") })
        val bound = mutableListOf<File>()
        val states = mutableListOf<CloneState>()
        val vm = CloneViewModel(
            saf = saf,
            installedApps = FakeInstalled(),
            installAdapter = FakeInstall(),
            output = fakeOutput,
            runPipeline = instantRun,
            ioDispatcher = io,
            scope = CoroutineScope(main),
        )
        vm.onFilePicked = { bound += it }
        vm.onUpdate = { states += vm.state }
        vm.pickApkFile()
        vm.onPickDelivered("cancel") // old cancellation
        io.flushAll()
        vm.pickApkFile() // newer pick issues before the cancellation's outcome runs
        vm.onPickDelivered("fresh") // newer pick's delivery
        io.flushAll()
        main.flushAll()
        assertTrue("the superseded cancellation must not render a failure", states.none { it is CloneState.Failed })
        assertEquals(
            "the newer pick's delivery must land despite the queued cancellation",
            CloneState.SourceReady(SourceSummary("com.fresh", "Label", resolvedLabel = "Label"), "com.fresh2", "Label 2"),
            vm.state,
        )
        assertEquals(listOf(File("/fake/picks/fresh.apk")), bound)
    }

    @Test fun `two overlapping deliveries each bind their own uri`() {
        val io = QueuingDispatcher()
        val main = QueuingDispatcher()
        val saf = UriFakeSaf(summaryFor = { token -> SourceSummary("com.$token", "Label", resolvedLabel = "Label") })
        val bound = mutableListOf<File>()
        val vm = CloneViewModel(
            saf = saf,
            installedApps = FakeInstalled(),
            installAdapter = FakeInstall(),
            output = fakeOutput,
            runPipeline = instantRun,
            ioDispatcher = io,
            scope = CoroutineScope(main),
        )
        vm.onFilePicked = { bound += it }
        vm.pickApkFile() // one pick generation, two overlapping deliveries (same gen)
        vm.onPickDelivered("first")
        vm.onPickDelivered("second")
        io.flushAll()
        main.flushAll()
        assertEquals(
            "no shared pick state: each delivery binds its OWN staged file",
            listOf(File("/fake/picks/first.apk"), File("/fake/picks/second.apk")),
            bound,
        )
        assertEquals(
            CloneState.SourceReady(SourceSummary("com.second", "Label", resolvedLabel = "Label"), "com.second2", "Label 2"),
            vm.state,
        )
    }

    /** Round 5/6: mirrors the REAL adapter's staging contract (path + summary derivation). */
    private class StagingFakeSaf(private val picksDir: File) : SafAdapter {
        val written = mutableListOf<Pair<File, String>>()

        override fun openApk() = Unit

        override fun onPicked(uri: Any?, onPicked: (PickDelivery) -> Unit, onError: (CloneException) -> Unit) {
            // Round 7: mirror the real adapter — sanitize ONCE at the entry.
            val name = (uri as? String)?.let { com.clonetheapp.adapters.sanitizeDisplayName(it) }
                ?: return onError(CloneException(ErrorCode.INPUT_UNREADABLE, member = "pick", detail = "no uri"))
            val staged = File(picksDir, com.clonetheapp.adapters.stagedPickName(name))
            val payload = "bytes of $name (${java.util.UUID.randomUUID()})"
            staged.writeText(payload)
            written += staged to payload
            onPicked(PickDelivery(SourceSummary("com.same", name.substringBeforeLast('.'), resolvedLabel = null), staged, displayName = name))
        }
    }

    @Test fun `same-name picks stage to distinct paths and stale bytes never win`() {
        val io = QueuingDispatcher()
        val main = QueuingDispatcher()
        val picks = java.nio.file.Files.createTempDirectory("round5-picks").toFile()
        val saf = StagingFakeSaf(picks)
        val bound = mutableListOf<File>()
        val vm = CloneViewModel(
            saf = saf,
            installedApps = FakeInstalled(),
            installAdapter = FakeInstall(),
            output = fakeOutput,
            runPipeline = instantRun,
            ioDispatcher = io,
            scope = CoroutineScope(main),
        )
        vm.onFilePicked = { bound += it }
        vm.pickApkFile() // gen 1
        vm.onPickDelivered("photos.apk") // SAME display name as the next pick
        io.flushAll() // delivery 1 outcome queued
        vm.pickApkFile() // gen 2, same display name
        vm.onPickDelivered("photos.apk")
        io.flushAll()
        main.flushAll() // gen 1 rejected (superseded), gen 2 lands
        assertEquals("the newer delivery must be the only one bound", 1, bound.size)
        val staged = bound.single()
        assertEquals("the pipeline must see the NEWER bytes", saf.written.last().second, staged.readText())
        assertTrue(
            "the stale delivery's staged file is cleaned up (best-effort delete on generation-reject)",
            saf.written.first().let { (file, _) -> !file.exists() },
        )
    }

    @Test fun `staged paths stay unique across vm recreation same gen same name`() {
        val io = QueuingDispatcher()
        val main = QueuingDispatcher()
        val picks = java.nio.file.Files.createTempDirectory("round6-picks").toFile()
        // Recreation simulation: TWO independent VM instances over the SHARED
        // cacheDir; each restarts its generation counter at 1.
        val bound1 = mutableListOf<File>()
        val bound2 = mutableListOf<File>()
        val saf1 = StagingFakeSaf(picks)
        val vm1 = CloneViewModel(
            saf = saf1,
            installedApps = FakeInstalled(),
            installAdapter = FakeInstall(),
            output = fakeOutput,
            runPipeline = instantRun,
            ioDispatcher = io,
            scope = CoroutineScope(main),
        )
        vm1.onFilePicked = { bound1 += it }
        vm1.pickApkFile()
        vm1.onPickDelivered("photos.apk")
        io.flushAll()
        main.flushAll()

        val saf2 = StagingFakeSaf(picks)
        val vm2 = CloneViewModel(
            saf = saf2,
            installedApps = FakeInstalled(),
            installAdapter = FakeInstall(),
            output = fakeOutput,
            runPipeline = instantRun,
            ioDispatcher = io,
            scope = CoroutineScope(main),
        )
        vm2.onFilePicked = { bound2 += it }
        vm2.pickApkFile() // also generation 1 after recreation
        vm2.onPickDelivered("photos.apk") // same display name
        io.flushAll()
        main.flushAll()

        assertEquals(1, bound1.size)
        assertEquals(1, bound2.size)
        val path1 = bound1.single()
        val path2 = bound2.single()
        assertTrue(
            "per-delivery paths must be unique even with equal generation counters: $path1 vs $path2",
            path1.name != path2.name,
        )
        assertEquals("the older VM's staged bytes must survive the newer pick", saf1.written.single().second, path1.readText())
        assertEquals("the newer VM's staged bytes must be intact", saf2.written.single().second, path2.readText())
    }

    @Test fun `suggested label never derives from the staging path`() {
        val io = QueuingDispatcher()
        val main = QueuingDispatcher()
        val picks = java.nio.file.Files.createTempDirectory("round6-labels").toFile()
        val vm = CloneViewModel(
            saf = StagingFakeSaf(picks),
            installedApps = FakeInstalled(),
            installAdapter = FakeInstall(),
            output = fakeOutput,
            runPipeline = instantRun,
            ioDispatcher = io,
            scope = CoroutineScope(main),
        )
        vm.pickApkFile()
        vm.onPickDelivered("Photos.apk") // clean display name; the staged path carries prefixes
        io.flushAll()
        main.flushAll()
        val ready = vm.state as CloneState.SourceReady
        assertEquals("label fallback uses the display name, not the staging path", "Photos", ready.summary.fileBase)
        assertEquals("Photos 2", ready.suggestedLabel)
    }

    @Test fun `hostile display names sanitize at the pick entry`() {
        val io = QueuingDispatcher()
        val main = QueuingDispatcher()
        val picks = java.nio.file.Files.createTempDirectory("round7-picks").toFile()
        val vm = CloneViewModel(
            saf = StagingFakeSaf(picks),
            installedApps = FakeInstalled(),
            installAdapter = FakeInstall(),
            output = fakeOutput,
            runPipeline = instantRun,
            ioDispatcher = io,
            scope = CoroutineScope(main),
        )
        vm.pickApkFile()
        vm.onPickDelivered("../../evil\n\t.apk") // hostile provider name
        io.flushAll()
        main.flushAll()
        val ready = vm.state as CloneState.SourceReady
        assertEquals("fileBase comes from the sanitized display name", "evil", ready.summary.fileBase)
        assertEquals("evil 2", ready.suggestedLabel)
    }

    @Test fun `sourceready renders only after the staged bind landed`() {
        val dispatcher = QueuingDispatcher()
        val saf = UriFakeSaf(summaryFor = { SourceSummary("com.fresh", "Label", resolvedLabel = "Label") })
        val vm = CloneViewModel(
            saf = saf,
            installedApps = FakeInstalled(),
            installAdapter = FakeInstall(),
            output = fakeOutput,
            runPipeline = instantRun,
            ioDispatcher = dispatcher,
            scope = CoroutineScope(Dispatchers.Unconfined),
        )
        var bindLanded = false
        var boundAtReady = false
        vm.onFilePicked = { bindLanded = true }
        vm.onUpdate = { if (vm.state is CloneState.SourceReady) boundAtReady = boundAtReady || bindLanded }
        vm.pickApkFile()
        vm.onPickDelivered("fresh")
        dispatcher.flushAll()
        assertTrue("the staged bind must complete before SourceReady renders", boundAtReady)
    }

    @Test fun `output folder pick delegates to the store`() {
        var chosen = false
        val store = object : OutputStore {
            override fun keep(artifact: CloneArtifact): List<File> = listOf(artifact.outermost())
            override fun export(artifact: CloneArtifact, onResult: (ExportOutcome) -> Unit) = onResult(ExportOutcome.Exported)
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
            override fun openApk() = Unit

            override fun onPicked(uri: Any?, onPicked: (PickDelivery) -> Unit, onError: (CloneException) -> Unit) {
                onError(CloneException(ErrorCode.INPUT_UNREADABLE, member = "Photos.apks", detail = "no manifest"))
            }
        }
        val vm = CloneViewModel(
            saf = failing,
            installedApps = FakeInstalled(),
            installAdapter = FakeInstall(),
            output = fakeOutput,
            runPipeline = instantRun,
            ioDispatcher = Dispatchers.Unconfined,
            scope = CoroutineScope(Dispatchers.Unconfined),
        )
        vm.pickApkFile()
        vm.onPickDelivered("content://Photos.apks")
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

    /** Deferring fake: openApk does nothing; the delivery carries the outcome. */
    private class DeferringSaf : SafAdapter {
        var delivered = 0

        override fun openApk() = Unit

        override fun onPicked(uri: Any?, onPicked: (PickDelivery) -> Unit, onError: (CloneException) -> Unit) {
            delivered += 1
            onPicked(PickDelivery(summary, File("/fake/deferring.apk"), displayName = "Photos"))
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

    // --- B6 (bug hunt): export requests are single-flight; the control re-enables on exit ---

    @Test fun `export request is single flight and clears on the callback`() {
        val held = mutableListOf<(ExportOutcome) -> Unit>()
        val store = object : OutputStore {
            override fun keep(artifact: CloneArtifact): List<File> = listOf(artifact.outermost())
            override fun export(artifact: CloneArtifact, onResult: (ExportOutcome) -> Unit) {
                held += onResult
            }
        }
        val vm = vm(output = store)
        vm.pickSource()
        vm.submit("com.foo2", "Photos 2", keepOriginalLabel = false)
        vm.export()
        assertTrue("the export control must report in-flight", vm.exportInFlight)
        vm.export() // double tap while the picker is open
        assertEquals("a superseding request must not overwrite the pending slot", 1, held.size)
        held.single()(ExportOutcome.Exported)
        assertFalse("the callback must clear the in-flight state", vm.exportInFlight)
    }

    // --- B9 (bug hunt): install outcomes are reconciled against PackageManager ---

    private class MutableInstalled(var packages: MutableSet<String>) : InstalledAppsAdapter {
        override fun listInstalled() = packages.map { AppEntry(it, it, isSplit = false, versionName = "1.0") }

        override fun packageFacts(packageName: String): InstalledPackageFacts? =
            if (packageName in packages) InstalledPackageFacts(versionCode = 7, signerKeyId = "aa") else null
    }

    @Test fun `failed status with the package present reconciles to a done success`() {
        val installed = MutableInstalled(mutableSetOf("com.foo"))
        val installing = object : InstallAdapter {
            override fun install(members: List<File>, clonePackage: String, intent: InstallIntent, onResult: (InstallOutcome) -> Unit) {
                installed.packages += clonePackage // the platform DID install it
                onResult(InstallOutcome.Failed(ErrorCode.INSTALL_SESSION_FAILED))
            }
        }
        val vm = vm(install = installing, installed = installed)
        vm.pickSource()
        vm.submit("com.foo2", "Photos 2", keepOriginalLabel = false)
        val cloned = CloneArtifact.SingleApk(File("/fake/clones/com.foo2.apk"))
        vm.install()
        assertEquals(
            "a present package reconciles a false failure into a recorded success",
            CloneState.Done(cloned, null, installReconciled = true),
            vm.state,
        )
    }

    @Test fun `success status with the package absent is a typed failure`() {
        val vm = vm(install = FakeInstall().apply { outcome = InstallOutcome.Success() })
        vm.pickSource()
        vm.submit("com.foo2", "Photos 2", keepOriginalLabel = false)
        val cloned = CloneArtifact.SingleApk(File("/fake/clones/com.foo2.apk"))
        vm.install()
        assertEquals(
            "a success status cannot be trusted when the package is absent; the pinned " +
                "install-failure rendering keeps the artifact with the typed blockers",
            CloneState.Done(cloned, ErrorCode.INSTALL_SESSION_FAILED),
            vm.state,
        )
    }

    // --- A10 (round 2): reconciliation runs off main and reaches the render sink ---

    @Test fun `install reconciliation is deferred to the io dispatcher and reaches the render sink`() {
        val io = QueuingDispatcher()
        val installed = MutableInstalled(mutableSetOf("com.foo"))
        val installing = object : InstallAdapter {
            override fun install(members: List<File>, clonePackage: String, intent: InstallIntent, onResult: (InstallOutcome) -> Unit) {
                installed.packages += clonePackage // the platform DID install it
                onResult(InstallOutcome.Failed(ErrorCode.INSTALL_SESSION_FAILED))
            }
        }
        val states = mutableListOf<CloneState>()
        val vm = CloneViewModel(
            saf = FakeSaf(),
            installedApps = installed,
            installAdapter = installing,
            output = fakeOutput,
            runPipeline = instantRun,
            ioDispatcher = io,
            scope = CoroutineScope(Dispatchers.Unconfined),
            artifactFacts = expectedFacts,
        )
        vm.onUpdate = { states += vm.state }
        vm.pickApkFile()
        vm.onPickDelivered("content://setup")
        io.flushAll() // pick delivery lands
        vm.submit("com.foo2", "Photos 2", keepOriginalLabel = false)
        vm.install()
        assertEquals(
            "the PackageManager cross-check must be deferred to io, never run in the install callback on main",
            CloneState.InstallPending(intentSender = null),
            vm.state,
        )
        io.flushAll()
        assertEquals(
            "the reconciled success must reach the render sink",
            true,
            (states.last() as? CloneState.Done)?.installReconciled,
        )
        assertEquals(
            CloneState.Done(CloneArtifact.SingleApk(File("/fake/clones/com.foo2.apk")), null, installReconciled = true),
            vm.state,
        )
    }

    // --- A3 (round 2): genuine finish tears the retained VM down ---

    @Test fun `dispose cancels the live run, the install session and the render sink`() {
        val gate = CompletableDeferred<CloneArtifact>()
        var abandons = 0
        val installing = object : InstallAdapter {
            override fun install(members: List<File>, clonePackage: String, intent: InstallIntent, onResult: (InstallOutcome) -> Unit) =
                onResult(InstallOutcome.Success())

            override fun cancelActiveSession() {
                abandons += 1
            }
        }
        val vm = vm(install = installing, runPipeline = { _, _, _ -> gate.await() })
        var updates = 0
        vm.onUpdate = { updates++ }
        vm.pickSource()
        vm.submit("com.foo2", "Photos 2", keepOriginalLabel = false)
        assertTrue(vm.state is CloneState.Running || vm.state is CloneState.FormConfirmed)
        val rendersBeforeDispose = updates

        vm.dispose()
        gate.complete(artifact) // a straggler terminal must never render after finish

        assertEquals("no late render after a genuine finish", rendersBeforeDispose, updates)
        assertFalse("a disposed VM must not land a late terminal", vm.state is CloneState.Done)
        assertEquals("finish must abandon the in-flight install session", 1, abandons)
    }

    // --- A4 (round 2): the one-shot install sender is consumed in the retained VM ---

    @Test fun `consumed install sender is not relaunched after a rebind`() {
        val fakeInstall = FakeInstall().apply { outcome = InstallOutcome.PendingUserAction(intentSender = null) }
        val vm = vm(install = fakeInstall)
        vm.pickSource()
        vm.submit("com.foo2", "Photos 2", keepOriginalLabel = false)
        vm.install()
        vm.markInstallActionLaunched() // the first render launched the sender
        vm.rebind(FakeSaf(), fakeOutput) { _, _, _ -> artifact } // simulated recreation

        assertTrue("the consumed flag must survive recreation inside the retained VM", vm.installActionConsumed)
        assertNull(
            "a consumed one-shot sender must never be relaunched by the recreated render",
            installLaunchAction(vm.state, vm.installActionConsumed),
        )
    }

    @Test fun `launch failure lands a typed install failure on the kept artifact`() {
        val fakeInstall = FakeInstall().apply { outcome = InstallOutcome.PendingUserAction(intentSender = null) }
        val vm = vm(install = fakeInstall)
        vm.pickSource()
        vm.submit("com.foo2", "Photos 2", keepOriginalLabel = false)
        vm.install()
        vm.installActionLaunchFailed() // startIntentSenderForResult threw
        assertEquals(
            "a failed sender launch is a typed install failure that keeps the artifact",
            CloneState.Done(CloneArtifact.SingleApk(File("/fake/clones/com.foo2.apk")), ErrorCode.INSTALL_SESSION_FAILED),
            vm.state,
        )
    }

    // --- A1 (round 2): the durable artifact is released when Done exits ---

    @Test fun `done artifact release fires exactly once on cancel`() {
        val released = mutableListOf<CloneArtifact>()
        val vm = vm(releaseArtifact = { released += it })
        vm.pickSource()
        vm.submit("com.foo2", "Photos 2", keepOriginalLabel = false)
        val doneArtifact = (vm.state as CloneState.Done).artifact
        vm.cancel()
        assertEquals("the durable members are released once", listOf(doneArtifact), released)
    }

    private fun CloneArtifact.outermost(): File = when (this) {
        is CloneArtifact.SingleApk -> file
        is CloneArtifact.ApksArchive -> file
    }
}
