package com.clonetheapp.ui

import com.clonetheapp.adapters.AppEntry
import com.clonetheapp.adapters.CloneHistoryStore
import com.clonetheapp.adapters.ExpectedInstallFacts
import com.clonetheapp.adapters.HistoryEntry
import com.clonetheapp.adapters.HistoryStatus
import com.clonetheapp.adapters.HistoryStore
import com.clonetheapp.adapters.ExportOutcome
import com.clonetheapp.adapters.InstallAdapter
import com.clonetheapp.adapters.InstallIntent
import com.clonetheapp.adapters.InstallOutcome
import com.clonetheapp.adapters.InstalledPackageFacts
import com.clonetheapp.adapters.PickDelivery
import com.clonetheapp.adapters.ReinstallExtractor
import com.clonetheapp.adapters.CANCELED_PICK_DETAIL
import com.clonetheapp.adapters.InstalledAppsAdapter
import com.clonetheapp.adapters.KeyBackupManager
import com.clonetheapp.adapters.OutputStore
import com.clonetheapp.adapters.SafAdapter
import com.clonetheapp.adapters.exportTitle
import com.clonetheapp.adapters.storedNameUsable
import com.clonetheapp.core.container.CloneArtifact
import com.clonetheapp.core.error.CloneException
import com.clonetheapp.core.error.ErrorCode
import com.clonetheapp.core.container.MemberFacts
import com.clonetheapp.core.pipeline.CloneSpec
import com.clonetheapp.core.pipeline.PipelineEvent
import com.clonetheapp.core.pipeline.PipelineStage
import com.clonetheapp.domain.CloneEvent
import com.clonetheapp.domain.CloneState
import com.clonetheapp.domain.CloneStateMachine
import com.clonetheapp.domain.PackageNameValidator
import com.clonetheapp.domain.SourceSummary
import com.clonetheapp.preflight.InstallPreflight
import com.clonetheapp.preflight.PreflightInstallAdapter
import com.clonetheapp.preflight.PreflightProbe
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
/** Fix-round 1 ViewModel tests: pending install path (F1) and run-lifecycle hygiene (F3). */
class CloneViewModelTest {

    private companion object {
        val summary = SourceSummary("com.foo", "Photos", resolvedLabel = "Photos")
        val artifact = CloneArtifact.SingleApk(File("/fake/photos-clone.apk"))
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
        val vm = vm { _, _, _, _ -> gate.await() }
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
        val vm = vm { _, _, _, _ -> active.await() }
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
        val vm = vm { _, _, _, _ -> runs++; gate.await(); artifact }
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
            output = FakeOutputStore(),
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
            output = FakeOutputStore(),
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
        val bindings = mutableListOf<CloneSourceBinding?>()
        val states = mutableListOf<CloneState>()
        val vm = CloneViewModel(
            saf = saf,
            installedApps = FakeInstalled(),
            installAdapter = FakeInstall(),
            output = FakeOutputStore(),
            runPipeline = { spec, binding, _, _ ->
                bindings += binding
                CloneArtifact.SingleApk(File("/fake/clones/${spec.clonePackage}.apk"))
            },
            ioDispatcher = io,
            scope = CoroutineScope(main),
        )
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
        assertEquals(CloneState.SourceReady(SourceSummary("com.fresh", "Label", resolvedLabel = "Label"), "com.fresh2", "Label 2"), vm.state)
        // R3-9: the staged bind is observed through the run it drives (no dead hook).
        vm.submit("com.fresh2", "Fresh", keepOriginalLabel = false)
        main.flushAll()
        assertEquals("the surviving delivery binds its own staged file", listOf(File("/fake/picks/fresh.apk")), bindings.map { it?.file })
    }

    @Test fun `cancel then repick keeps the newer pick deliverable`() {
        val io = QueuingDispatcher()
        val main = QueuingDispatcher()
        val saf = UriFakeSaf(summaryFor = { token -> SourceSummary("com.$token", "Label", resolvedLabel = "Label") })
        val bindings = mutableListOf<CloneSourceBinding?>()
        val states = mutableListOf<CloneState>()
        val vm = CloneViewModel(
            saf = saf,
            installedApps = FakeInstalled(),
            installAdapter = FakeInstall(),
            output = FakeOutputStore(),
            runPipeline = { spec, binding, _, _ ->
                bindings += binding
                CloneArtifact.SingleApk(File("/fake/clones/${spec.clonePackage}.apk"))
            },
            ioDispatcher = io,
            scope = CoroutineScope(main),
        )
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
        vm.submit("com.fresh2", "Fresh", keepOriginalLabel = false)
        main.flushAll()
        assertEquals(listOf(File("/fake/picks/fresh.apk")), bindings.map { it?.file })
    }

    @Test fun `two overlapping deliveries each bind their own uri`() {
        val io = QueuingDispatcher()
        val main = QueuingDispatcher()
        val saf = UriFakeSaf(summaryFor = { token -> SourceSummary("com.$token", "Label", resolvedLabel = "Label") })
        val bindings = mutableListOf<CloneSourceBinding?>()
        val vm = CloneViewModel(
            saf = saf,
            installedApps = FakeInstalled(),
            installAdapter = FakeInstall(),
            output = FakeOutputStore(),
            runPipeline = { spec, binding, _, _ ->
                bindings += binding
                CloneArtifact.SingleApk(File("/fake/clones/${spec.clonePackage}.apk"))
            },
            ioDispatcher = io,
            scope = CoroutineScope(main),
        )
        vm.pickApkFile() // one pick generation, two overlapping deliveries (same gen)
        vm.onPickDelivered("first")
        vm.onPickDelivered("second")
        io.flushAll()
        main.flushAll()
        assertEquals(
            CloneState.SourceReady(SourceSummary("com.second", "Label", resolvedLabel = "Label"), "com.second2", "Label 2"),
            vm.state,
        )
        vm.submit("com.second2", "Second", keepOriginalLabel = false)
        main.flushAll()
        assertEquals(
            "no shared pick state: the latest delivery's own staged file drives the run",
            listOf(File("/fake/picks/second.apk")),
            bindings.map { it?.file },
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
        val bindings = mutableListOf<CloneSourceBinding?>()
        val vm = CloneViewModel(
            saf = saf,
            installedApps = FakeInstalled(),
            installAdapter = FakeInstall(),
            output = FakeOutputStore(),
            runPipeline = { spec, binding, _, _ ->
                bindings += binding
                CloneArtifact.SingleApk(File("/fake/clones/${spec.clonePackage}.apk"))
            },
            ioDispatcher = io,
            scope = CoroutineScope(main),
        )
        vm.pickApkFile() // gen 1
        vm.onPickDelivered("photos.apk") // SAME display name as the next pick
        io.flushAll() // delivery 1 outcome queued
        vm.pickApkFile() // gen 2, same display name
        vm.onPickDelivered("photos.apk")
        io.flushAll()
        main.flushAll() // gen 1 rejected (superseded), gen 2 lands
        vm.submit("com.same2", "Photos 2", keepOriginalLabel = false)
        main.flushAll()
        assertEquals("only the newer delivery may drive the run", 1, bindings.size)
        val staged = bindings.single()!!.file!!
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
        val bindings1 = mutableListOf<CloneSourceBinding?>()
        val bindings2 = mutableListOf<CloneSourceBinding?>()
        val saf1 = StagingFakeSaf(picks)
        val vm1 = CloneViewModel(
            saf = saf1,
            installedApps = FakeInstalled(),
            installAdapter = FakeInstall(),
            output = FakeOutputStore(),
            runPipeline = { spec, binding, _, _ ->
                bindings1 += binding
                CloneArtifact.SingleApk(File("/fake/clones/${spec.clonePackage}.apk"))
            },
            ioDispatcher = io,
            scope = CoroutineScope(main),
        )
        vm1.pickApkFile()
        vm1.onPickDelivered("photos.apk")
        io.flushAll()
        main.flushAll()
        vm1.submit("com.same2", "Photos 2", keepOriginalLabel = false)
        main.flushAll()

        val saf2 = StagingFakeSaf(picks)
        val vm2 = CloneViewModel(
            saf = saf2,
            installedApps = FakeInstalled(),
            installAdapter = FakeInstall(),
            output = FakeOutputStore(),
            runPipeline = { spec, binding, _, _ ->
                bindings2 += binding
                CloneArtifact.SingleApk(File("/fake/clones/${spec.clonePackage}.apk"))
            },
            ioDispatcher = io,
            scope = CoroutineScope(main),
        )
        vm2.pickApkFile() // also generation 1 after recreation
        vm2.onPickDelivered("photos.apk") // same display name
        io.flushAll()
        main.flushAll()
        vm2.submit("com.same2", "Photos 2", keepOriginalLabel = false)
        main.flushAll()

        assertEquals(1, bindings1.size)
        assertEquals(1, bindings2.size)
        val path1 = bindings1.single()!!.file!!
        val path2 = bindings2.single()!!.file!!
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
            output = FakeOutputStore(),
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
            output = FakeOutputStore(),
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

    @Test fun `sourceready enables a run bound to the delivered staged file`() {
        val dispatcher = QueuingDispatcher()
        val saf = UriFakeSaf(summaryFor = { SourceSummary("com.fresh", "Label", resolvedLabel = "Label") })
        val bindings = mutableListOf<CloneSourceBinding?>()
        val vm = CloneViewModel(
            saf = saf,
            installedApps = FakeInstalled(),
            installAdapter = FakeInstall(),
            output = FakeOutputStore(),
            runPipeline = { spec, binding, _, _ ->
                bindings += binding
                CloneArtifact.SingleApk(File("/fake/clones/${spec.clonePackage}.apk"))
            },
            ioDispatcher = dispatcher,
            scope = CoroutineScope(Dispatchers.Unconfined),
        )
        vm.pickApkFile()
        vm.onPickDelivered("fresh")
        dispatcher.flushAll()
        assertTrue("the delivered pick must reach SourceReady", vm.state is CloneState.SourceReady)
        vm.submit("com.fresh2", "Fresh", keepOriginalLabel = false)
        assertEquals(
            "the run the render enabled carries the delivered staged file",
            File("/fake/picks/fresh.apk"),
            bindings.single()?.file,
        )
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
            output = FakeOutputStore(),
            runPipeline = instantRun,
            ioDispatcher = Dispatchers.Unconfined,
            scope = CoroutineScope(Dispatchers.Unconfined),
        )
        vm.pickApkFile()
        vm.onPickDelivered("content://Photos.apks")
        assertEquals(CloneState.Failed(ErrorCode.INPUT_UNREADABLE, "Photos.apks", "no manifest"), vm.state)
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
            output = FakeOutputStore(),
            runPipeline = instantRun,
            ioDispatcher = dispatcher,
            scope = CoroutineScope(Dispatchers.Unconfined),
        )
        val beforePick = dispatcher.launched.size // init sweep + init history load already dispatched
        vm.pickApkFile() // registers only; nothing heavy on the caller thread
        assertEquals("no delivery before the launcher result", 0, saf.delivered)
        vm.onPickDelivered("content://x/Photos.apks") // opaque uri token; the VM must not care
        assertEquals("delivery must run exactly once", 1, saf.delivered)
        assertEquals("delivery must be dispatched through ioDispatcher", beforePick + 1, dispatcher.launched.size)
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
            output = FakeOutputStore(),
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
        val vm = vm(install = installing, runPipeline = { _, _, _, _ -> gate.await() })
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
        vm.rebind(FakeSaf(), FakeOutputStore()) { _, _, _, _ -> artifact } // simulated recreation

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

    // --- R3-2 (round 3): dispose clears the sinks, guards the export callback, releases durable ---

    @Test fun `finish from done releases the durable batch`() {
        val released = mutableListOf<CloneArtifact>()
        val vm = vm(releaseArtifact = { released += it })
        vm.pickSource()
        vm.submit("com.foo2", "Photos 2", keepOriginalLabel = false)
        val doneArtifact = (vm.state as CloneState.Done).artifact

        vm.dispose()

        assertEquals("a genuine finish releases the Done episode's durable members", listOf(doneArtifact), released)
    }

    @Test fun `export callback after finish never renders on the old sink`() {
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
        var updates = 0
        vm.onUpdate = { updates++ }
        vm.export()
        vm.dispose()
        val before = updates

        held.single()(ExportOutcome.Failed(ErrorCode.OUTPUT_WRITE_FAILED))

        assertEquals("a late export result must never render through a finished VM", before, updates)
    }

    // --- Task 7: key-backup operation state lives in the retained VM ---

    @Test fun `key backup controls disable both buttons while busy`() {
        assertEquals(KeyBackupControls(exportEnabled = true, importEnabled = true), keyBackupControls(busy = false))
        assertEquals(KeyBackupControls(exportEnabled = false, importEnabled = false), keyBackupControls(busy = true))
    }

    @Test fun `key backup export busy survives a rebind`() {
        val beforeRecreation = FakeKeyBackupManager()
        val vm = vm(keyBackupManager = beforeRecreation)
        var result: Result<Unit>? = null
        vm.startKeyBackupExport("secret".toCharArray()) { result = it }
        assertTrue("export must mark the VM busy", vm.keyBackupBusy)

        vm.rebind(FakeSaf(), FakeOutputStore(), FakeKeyBackupManager(), instantRun) // simulated recreation

        assertTrue("busy must survive recreation inside the retained VM", vm.keyBackupBusy)
        beforeRecreation.releaseExport()
        assertFalse("completion must clear the busy flag", vm.keyBackupBusy)
        assertEquals("the held callback must land through the retained VM", true, result?.isSuccess)
    }

    @Test fun `key backup import survives a rebind and completes from the picked uri`() {
        val beforeRecreation = FakeKeyBackupManager()
        val vm = vm(keyBackupManager = beforeRecreation)
        var result: Result<Unit>? = null
        val passphrase = "secret".toCharArray()
        vm.startKeyBackupImport(passphrase) { result = it }
        assertTrue(vm.keyBackupBusy)
        assertTrue("the pending import must sit in the retained VM", vm.hasPendingKeyBackupImport)
        assertEquals("the pick must launch through the seam", 1, beforeRecreation.launchCount)

        val afterRecreation = FakeKeyBackupManager()
        vm.rebind(FakeSaf(), FakeOutputStore(), afterRecreation, instantRun) // simulated recreation

        assertTrue("busy must survive recreation", vm.keyBackupBusy)
        assertTrue("the pending import must survive recreation", vm.hasPendingKeyBackupImport)
        vm.onKeyBackupPicked("content://key-backup.bin")

        assertEquals("the picked uri must reach the rebound manager via the VM", "content://key-backup.bin", afterRecreation.importUri)
        assertEquals("secret", afterRecreation.importPassphrase?.let { String(it) })
        assertTrue("busy stays until the import completes", vm.keyBackupBusy)
        afterRecreation.releaseImport()

        assertFalse(vm.keyBackupBusy)
        assertFalse("completion must drop the pending import", vm.hasPendingKeyBackupImport)
        assertEquals(true, result?.isSuccess)
        assertTrue("the passphrase must be zeroed on completion", passphrase.all { it == '\u0000' })
    }

    @Test fun `a canceled key backup pick clears the pending import`() {
        val fake = FakeKeyBackupManager()
        val vm = vm(keyBackupManager = fake)
        var result: Result<Unit>? = null
        val passphrase = "secret".toCharArray()
        vm.startKeyBackupImport(passphrase) { result = it }
        vm.rebind(FakeSaf(), FakeOutputStore(), FakeKeyBackupManager(), instantRun)
        vm.onKeyBackupPicked(null)

        assertFalse("a canceled pick must re-enable the controls", vm.keyBackupBusy)
        assertFalse(vm.hasPendingKeyBackupImport)
        assertEquals(CANCELED_PICK_DETAIL, result?.exceptionOrNull()?.message)
        assertTrue("the passphrase slot must be zeroed on cancel", passphrase.all { it == '\u0000' })
        assertNull("a canceled pick never reaches the manager crypto", fake.importPassphrase)
    }

    // --- R3-6 (round 3): a new Done episode starts without the previous storage error ---

    private class FailingKeep : OutputStore {
        override fun keep(artifact: CloneArtifact): List<File> = throw CloneException(
            ErrorCode.OUTPUT_WRITE_FAILED,
            when (artifact) {
                is CloneArtifact.SingleApk -> artifact.file.name
                is CloneArtifact.ApksArchive -> artifact.file.name
            },
            "disk gone",
        )

        override fun export(artifact: CloneArtifact, onResult: (ExportOutcome) -> Unit) = onResult(ExportOutcome.Exported)
    }

    @Test fun `a new install clears the stale storage error`() {
        val installed = MutableInstalled(mutableSetOf("com.foo", "com.foo2"))
        val vm = vm(output = FailingKeep(), installed = installed)
        vm.pickSource()
        vm.submit("com.foo2", "Photos 2", keepOriginalLabel = false)
        vm.keep()
        assertEquals(ErrorCode.OUTPUT_WRITE_FAILED, vm.storageError)

        vm.install()

        assertTrue("the install episode must end in Done", vm.state is CloneState.Done)
        assertNull("R3-6: the previous Keep failure must not outlive its episode", vm.storageError)
    }

    // --- R3-5 (round 3): a throwing PackageManager is wired through to the reconciler ---

    @Test fun `a throwing package manager keeps the reported install success`() {
        val throwing = object : InstalledAppsAdapter {
            override fun listInstalled() = listOf(AppEntry("Photos", "com.foo", isSplit = false, versionName = "1.0"))

            override fun packageFacts(packageName: String): InstalledPackageFacts? =
                throw IllegalStateException("PackageManager died")
        }
        val vm = vm(install = FakeInstall().apply { outcome = InstallOutcome.Success() }, installed = throwing)
        vm.pickSource()
        vm.submit("com.foo2", "Photos 2", keepOriginalLabel = false)
        vm.install()
        assertEquals(
            "R3-5: a PM throw must keep the reported success, not invent a failure",
            CloneState.Done(CloneArtifact.SingleApk(File("/fake/clones/com.foo2.apk")), null),
            vm.state,
        )
    }

    // --- R3-3 (round 3): every machine dispatch is main-confined; Cancel is final ---

    @Test fun `install dispatch is main confined and a stale outcome cannot resurrect done`() {
        val mainExec = Executors.newSingleThreadExecutor { r -> Thread(r, "r3-main") }
        val mainDispatcher = mainExec.asCoroutineDispatcher()
        val mainName = mainExec.submit(Callable { Thread.currentThread().name }).get()
        fun <T> onMain(block: () -> T): T = mainExec.submit(Callable(block)).get()
        try {
            val installed = object : InstalledAppsAdapter {
                override fun listInstalled() = listOf(AppEntry("Photos", "com.foo", isSplit = false, versionName = "1.0"))

                override fun packageFacts(packageName: String): InstalledPackageFacts =
                    InstalledPackageFacts(7, "aa")
            }
            val outcomeHeld = CountDownLatch(1)
            var held: ((InstallOutcome) -> Unit)? = null
            val installing = object : InstallAdapter {
                override fun install(members: List<File>, clonePackage: String, intent: InstallIntent, onResult: (InstallOutcome) -> Unit) {
                    held = onResult
                    outcomeHeld.countDown()
                }
            }
            val reconcileStarted = CountDownLatch(1)
            val releaseReconcile = CountDownLatch(1)
            val vm = CloneViewModel(
                saf = FakeSaf(),
                installedApps = installed,
                installAdapter = installing,
                output = FakeOutputStore(),
                runPipeline = instantRun,
                ioDispatcher = Dispatchers.IO,
                scope = CoroutineScope(mainDispatcher),
                artifactFacts = {
                    reconcileStarted.countDown()
                    releaseReconcile.await(2, TimeUnit.SECONDS)
                    ExpectedInstallFacts(7, "aa")
                },
            )
            val renderThreads = mutableListOf<String>()
            onMain {
                vm.onUpdate = { renderThreads += Thread.currentThread().name }
                vm.chooseInstalled(AppEntry("Photos", "com.foo", isSplit = false, versionName = "1.0"))
                vm.submit("com.foo2", "Photos 2", keepOriginalLabel = false)
            }
            mainExec.submit {}.get(2, TimeUnit.SECONDS) // drain the run coroutine
            assertTrue("the run must reach Done before the install", onMain { vm.state } is CloneState.Done)

            onMain { vm.install() }
            assertTrue("the adapter must be invoked on io", outcomeHeld.await(2, TimeUnit.SECONDS))
            held!!.invoke(InstallOutcome.Failed(ErrorCode.INSTALL_SESSION_FAILED))
            assertTrue("the reconcile must start on io", reconcileStarted.await(2, TimeUnit.SECONDS))

            onMain { vm.cancel() } // releases the durable members, invalidates the install generation
            releaseReconcile.countDown() // the stale reconcile now returns a matching success

            // Bounded wait for the (illegal) stale dispatch; the fixed VM never lands one.
            val deadline = System.currentTimeMillis() + 2_000
            while (System.currentTimeMillis() < deadline && onMain { vm.state } is CloneState.Idle) Thread.sleep(10)
            assertEquals(
                "R3-3: a stale InstallCompleted must never resurrect Done after Cancel",
                CloneState.Idle,
                onMain { vm.state },
            )
            assertTrue(
                "R3-3: every render/dispatch must happen on the main thread, saw $renderThreads",
                renderThreads.all { it.startsWith(mainName) },
            )
        } finally {
            mainExec.shutdownNow()
        }
    }

    // --- L2 (round-3 council lows): Progress is main confined; a late one cannot win ---

    @Test fun `late progress after cancel is main confined and leaves idle`() {
        val mainExec = Executors.newSingleThreadExecutor { r -> Thread(r, "l2-main") }
        val mainDispatcher = mainExec.asCoroutineDispatcher()
        val mainName = mainExec.submit(Callable { Thread.currentThread().name }).get()
        fun <T> onMain(block: () -> T): T = mainExec.submit(Callable(block)).get()
        try {
            val sinkHeld = CountDownLatch(1)
            val releaseRun = CompletableDeferred<Unit>()
            var progress: ((String, Int) -> Unit)? = null
            val vm = CloneViewModel(
                saf = FakeSaf(),
                installedApps = FakeInstalled(),
                installAdapter = FakeInstall(),
                output = FakeOutputStore(),
                runPipeline = { spec, _, onProgress, _ ->
                    progress = onProgress
                    sinkHeld.countDown()
                    releaseRun.await()
                    CloneArtifact.SingleApk(File("/fake/clones/${spec.clonePackage}.apk"))
                },
                ioDispatcher = Dispatchers.IO,
                scope = CoroutineScope(mainDispatcher),
            )
            val renderThreads = java.util.Collections.synchronizedList(mutableListOf<String>())
            onMain {
                vm.onUpdate = { renderThreads += Thread.currentThread().name }
                vm.chooseInstalled(AppEntry("Photos", "com.foo", isSplit = false, versionName = "1.0"))
                vm.submit("com.foo2", "Photos 2", keepOriginalLabel = false) // run starts on main, suspends
            }
            assertTrue("the run must expose its progress sink", sinkHeld.await(2, TimeUnit.SECONDS))
            // realRun reports progress from Dispatchers.Default; the VM must marshal that hop.
            val worker = Thread { progress!!("cloning", 15) }
            worker.start()
            worker.join(2_000)

            onMain { vm.cancel() }
            progress!!("cloning", 99) // a straggler after Cancel: never a render, never Running
            assertEquals("L2: a late Progress must not move the canceled machine", CloneState.Idle, onMain { vm.state })
            releaseRun.complete(Unit)
            mainExec.submit {}.get(2, TimeUnit.SECONDS)
            assertEquals(CloneState.Idle, onMain { vm.state })
            assertTrue(
                "L2: Progress must dispatch on main, saw $renderThreads",
                renderThreads.isNotEmpty() && renderThreads.all { it.startsWith(mainName) },
            )
        } finally {
            mainExec.shutdownNow()
        }
    }

    // --- L4 (round-3 council lows): Cancel during the PM query never starts a claim ---

    @Test fun `cancel during a held package query never claims an install`() {
        val ioExec = Executors.newSingleThreadExecutor { r -> Thread(r, "l4-io") }
        try {
            val pmEntered = CountDownLatch(1)
            val releasePm = CountDownLatch(1)
            val installed = object : InstalledAppsAdapter {
                @Volatile var hold = false

                override fun listInstalled(): List<AppEntry> {
                    if (hold) {
                        pmEntered.countDown()
                        releasePm.await(2, TimeUnit.SECONDS)
                    }
                    return listOf(AppEntry("Photos", "com.foo", isSplit = false, versionName = "1.0"))
                }
            }
            var claims = 0
            val installing = object : InstallAdapter {
                override fun install(members: List<File>, clonePackage: String, intent: InstallIntent, onResult: (InstallOutcome) -> Unit) {
                    claims += 1
                    onResult(InstallOutcome.Success())
                }
            }
            val vm = vm(install = installing, installed = installed, ioDispatcher = ioExec.asCoroutineDispatcher())
            vm.chooseInstalled(AppEntry("Photos", "com.foo", isSplit = false, versionName = "1.0"))
            vm.submit("com.foo2", "Photos 2", keepOriginalLabel = false) // Done
            installed.hold = true
            vm.install()
            assertTrue("the install must reach the package query", pmEntered.await(2, TimeUnit.SECONDS))

            vm.cancel() // lands while the PM query is held
            releasePm.countDown()
            ioExec.submit {}.get(2, TimeUnit.SECONDS) // the abandoned attempt is over

            assertEquals("L4: a Cancel must not let the adapter start a claim", 0, claims)
            assertEquals("L4: the canceled episode stays Idle", CloneState.Idle, vm.state)
        } finally {
            ioExec.shutdownNow()
        }
    }

    // --- F1 (final low): Cancel in the check->claim window never creates a session ---

    @Test fun `cancel between the package query and the adapter claim never creates a session`() {
        val ioExec = Executors.newSingleThreadExecutor { r -> Thread(r, "f1-io") }
        try {
            val memberFacts = MemberFacts(
                fileName = "base.apk", packageName = "com.clone", versionCode = 5,
                versionMajor = null, splitName = null, isFeatureSplit = false,
                configForSplit = null, minSdk = 24, hasUsesSdk = true, targetSdk = 30,
                revisionCode = null, requiredSplitTypes = emptyList(), signerCertSha256 = "aa",
            )
            val claimEntered = CountDownLatch(1)
            val releaseClaim = CountDownLatch(1)
            var claims = 0
            val delegate = object : InstallAdapter {
                override fun install(members: List<File>, clonePackage: String, intent: InstallIntent, onResult: (InstallOutcome) -> Unit) {
                    claims += 1
                    onResult(InstallOutcome.Success())
                }
            }
            val composite = PreflightInstallAdapter(
                InstallPreflight(),
                { _, _ ->
                    PreflightProbe(
                        memberFacts, deviceApi = 33, freeBytes = 100,
                        installedSignerMatches = null, installedVersionCode = null,
                        newVersionCode = 5, revisions = null,
                    )
                },
                delegate,
            )
            // Holds the call in the reported window: after the VM's post-query
            // generation check, before the composite's entry resets pendingCancel.
            val holding = object : InstallAdapter {
                override fun install(members: List<File>, clonePackage: String, intent: InstallIntent, onResult: (InstallOutcome) -> Unit) {
                    claimEntered.countDown()
                    releaseClaim.await(2, TimeUnit.SECONDS)
                    composite.install(members, clonePackage, intent, onResult)
                }

                override fun install(
                    members: List<File>,
                    clonePackage: String,
                    intent: InstallIntent,
                    isEpisodeCurrent: () -> Boolean,
                    onResult: (InstallOutcome) -> Unit,
                ) {
                    claimEntered.countDown()
                    releaseClaim.await(2, TimeUnit.SECONDS)
                    composite.install(members, clonePackage, intent, isEpisodeCurrent, onResult)
                }

                override fun cancelActiveSession() = composite.cancelActiveSession()
            }
            val vm = vm(install = holding, ioDispatcher = ioExec.asCoroutineDispatcher())
            vm.chooseInstalled(AppEntry("Photos", "com.foo", isSplit = false, versionName = "1.0"))
            vm.submit("com.foo2", "Photos 2", keepOriginalLabel = false) // Done
            vm.install()
            assertTrue("the attempt must reach the adapter", claimEntered.await(2, TimeUnit.SECONDS))

            vm.cancel() // lands after the VM re-check, before the composite claim
            releaseClaim.countDown()
            ioExec.submit {}.get(2, TimeUnit.SECONDS)

            assertEquals("F1: a stale episode must not claim a session", 0, claims)
            assertEquals("F1: the canceled episode stays Idle", CloneState.Idle, vm.state)
        } finally {
            ioExec.shutdownNow()
        }
    }

    // --- Task 3: one-touch update flow + history recording ---

    private fun updateEntry(
        clone: String = "com.foo2",
        original: String = "com.foo",
        originalLabel: String = "Old",
        labelLiteral: String? = "Photos 2",
        keepOriginal: Boolean = false,
        kind: String = "installed",
    ) = HistoryEntry(clone, original, originalLabel, labelLiteral, keepOriginal, kind, null, 1L, 1L, "none")

    private class RecordingHistory : HistoryStore {
        val events = java.util.Collections.synchronizedList(mutableListOf<Pair<String, Any?>>())
        var onUpsert: (HistoryEntry) -> Unit = {}
        override fun list(): List<HistoryEntry> = emptyList()
        override fun upsert(e: HistoryEntry) {
            events += "upsert" to e
            onUpsert(e)
        }

        override fun markInstall(clonePackage: String, status: String) {
            events += "mark" to "$clonePackage=$status"
        }

        override fun remove(clonePackage: String) = Unit
        override fun clear() = Unit
        fun entries(): List<HistoryEntry> = events.filter { it.first == "upsert" }.map { it.second as HistoryEntry }
        fun marks(): List<String> = events.filter { it.first == "mark" }.map { it.second as String }
    }

    private class UpdateInstalled(
        private val sourceVersion: Long? = 9,
        private val sourceLabel: String? = "Photos",
        private val throwListTimes: Int = 0,
        private val throwFactsAfterFirst: Boolean = false,
        private val cloneVersion: Long? = 7,
    ) : InstalledAppsAdapter {
        private var listCalls = 0
        private var sourceFactsCalls = 0

        override fun listInstalled(): List<AppEntry> {
            listCalls += 1
            if (listCalls <= throwListTimes) throw IllegalStateException("PackageManager died")
            return listOfNotNull(
                sourceLabel?.let { AppEntry(it, "com.foo", isSplit = false, versionName = "1.0") },
                cloneVersion?.let { AppEntry("Photos 2", "com.foo2", isSplit = false, versionName = "1.0") },
            )
        }

        override fun packageFacts(packageName: String): InstalledPackageFacts? {
            if (packageName == "com.foo") {
                sourceFactsCalls += 1
                if (throwFactsAfterFirst && sourceFactsCalls > 1) throw IllegalStateException("PackageManager died")
                return sourceVersion?.let { InstalledPackageFacts(it, "aa") }
            }
            return cloneVersion?.let { InstalledPackageFacts(it, "aa") }
        }
    }

    private class CapturingInstall(private val outcome: InstallOutcome = InstallOutcome.Success()) : InstallAdapter {
        var claims = 0
        var seenIntent: InstallIntent? = null
        var seenMembers: List<File>? = null
        var seenPackage: String? = null
        override fun install(members: List<File>, clonePackage: String, intent: InstallIntent, onResult: (InstallOutcome) -> Unit) {
            claims += 1
            seenIntent = intent
            seenMembers = members
            seenPackage = clonePackage
            onResult(outcome)
        }
    }

    /** Deferring fake: captures the tokened call; the test releases each outcome. */
    private class HoldingInstall : InstallAdapter {
        var claims = 0
        var cancelCount = 0
        var seenMembers: List<File>? = null
        var seenPackage: String? = null
        var seenIntent: InstallIntent? = null
        var seenPredicate: (() -> Boolean)? = null
        private var callback: ((InstallOutcome) -> Unit)? = null

        override fun install(members: List<File>, clonePackage: String, intent: InstallIntent, onResult: (InstallOutcome) -> Unit) {
            install(members, clonePackage, intent, { true }, onResult)
        }

        override fun install(
            members: List<File>,
            clonePackage: String,
            intent: InstallIntent,
            isEpisodeCurrent: () -> Boolean,
            onResult: (InstallOutcome) -> Unit,
        ) {
            claims += 1
            seenMembers = members
            seenPackage = clonePackage
            seenIntent = intent
            seenPredicate = isEpisodeCurrent
            callback = onResult
        }

        override fun cancelActiveSession() {
            cancelCount += 1
        }

        fun release(outcome: InstallOutcome) {
            callback?.invoke(outcome)
        }
    }

    /** Temp-dir store implementing the stored-artifact seam via the real predicate. */
    private class FakeStoredOutput(private val dir: File) : OutputStore {
        override fun keep(artifact: CloneArtifact): List<File> = listOf(
            when (artifact) {
                is CloneArtifact.SingleApk -> artifact.file
                is CloneArtifact.ApksArchive -> artifact.file
            },
        )

        override fun export(artifact: CloneArtifact, onResult: (ExportOutcome) -> Unit) = onResult(ExportOutcome.Exported)

        override fun storedArtifact(name: String): File? {
            if (!storedNameUsable(name)) return null
            val file = File(dir, name)
            return if (file.isFile) file else null
        }

        override fun deleteStoredArtifact(name: String): Boolean {
            if (!storedNameUsable(name)) return false
            val file = File(dir, name)
            if (!file.isFile) return false
            return try {
                file.delete()
            } catch (e: java.io.IOException) {
                false
            }
        }

        override fun clearStoredArtifacts(): Int {
            var removed = 0
            dir.listFiles()?.filter { it.isFile }?.forEach { if (it.delete()) removed += 1 }
            return removed
        }
    }

    /** Captures the label the VM hands to the store for the export document title. */
    private class CapturingExportOutput : OutputStore {
        var label: String? = null
        var exported: CloneArtifact? = null

        override fun keep(artifact: CloneArtifact): List<File> = listOf(
            when (artifact) {
                is CloneArtifact.SingleApk -> artifact.file
                is CloneArtifact.ApksArchive -> artifact.file
            },
        )

        override fun export(artifact: CloneArtifact, onResult: (ExportOutcome) -> Unit) =
            onResult(ExportOutcome.Exported)

        override fun export(artifact: CloneArtifact, label: String?, onResult: (ExportOutcome) -> Unit) {
            exported = artifact
            this.label = label
            onResult(ExportOutcome.Exported)
        }
    }

    /** Presence gate for an in-flight update check: the first source lookup parks on [gate]. */
    private class GatedFacts(private val entered: CountDownLatch, private val gate: CountDownLatch) : InstalledAppsAdapter {
        override fun listInstalled() = listOf(
            AppEntry("Photos", "com.foo", isSplit = false, versionName = "1.0"),
            AppEntry("Photos 2", "com.foo2", isSplit = false, versionName = "1.0"),
        )

        override fun packageFacts(packageName: String): InstalledPackageFacts? {
            if (packageName == "com.foo") {
                entered.countDown()
                gate.await(2, TimeUnit.SECONDS)
            }
            return InstalledPackageFacts(9, "aa")
        }
    }

    private fun awaitTrue(timeoutMs: Long, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (!condition() && System.currentTimeMillis() < deadline) Thread.sleep(5)
        assertTrue("condition not met within ${timeoutMs}ms", condition())
    }

    private fun gatedStore(entered: CountDownLatch, release: CountDownLatch, log: MutableList<String>) = object : HistoryStore {
        override fun list(): List<HistoryEntry> = emptyList()
        override fun upsert(e: HistoryEntry) {
            log += "upsert"
            entered.countDown()
            release.await(2, TimeUnit.SECONDS)
        }

        override fun markInstall(clonePackage: String, status: String) {
            log += "mark:$status"
            if (status == "pending") {
                entered.countDown()
                release.await(2, TimeUnit.SECONDS)
            }
        }

        override fun remove(clonePackage: String) = Unit
        override fun clear() = Unit
    }

    @Test fun `update from history runs the stored spec and auto installs as an update`() {
        val specs = mutableListOf<CloneSpec>()
        val installing = CapturingInstall()
        val history = RecordingHistory()
        val vm = vm(install = installing, installed = UpdateInstalled(), history = history) { spec, _, _, _ ->
            specs += spec
            CloneArtifact.SingleApk(File("/fake/clones/${spec.clonePackage}.apk"))
        }
        vm.startUpdate(updateEntry())
        assertEquals(listOf(CloneSpec("com.foo", "com.foo2", "Photos 2", false)), specs)
        assertEquals("the update install must reuse the update path", InstallIntent.Update, installing.seenIntent)
        assertEquals("the auto install must fire with no further user action", 1, installing.claims)
        assertTrue("the update run must reach Done", vm.state is CloneState.Done)
        assertEquals("com.foo2=installed", history.marks().last())
    }

    @Test fun `history writes chain in submission order with real dispatchers`() {
        val io = Executors.newFixedThreadPool(2) { r -> Thread(r, "t3-chain") }
        try {
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            val log = java.util.Collections.synchronizedList(mutableListOf<String>())
            val vm = vm(
                install = FakeInstall().apply { outcome = InstallOutcome.PendingUserAction(intentSender = null) },
                ioDispatcher = io.asCoroutineDispatcher(),
                history = gatedStore(entered, release, log),
            )
            vm.pickSource()
            awaitTrue(2_000) { vm.state is CloneState.SourceReady }
            vm.submit("com.foo2", "Photos 2", keepOriginalLabel = false)
            assertTrue("the run upsert must start", entered.await(2, TimeUnit.SECONDS))
            vm.install() // pending write joins the blocked upsert
            assertFalse("a later write must wait for the blocked upsert", log.contains("mark:pending"))
            release.countDown()
            awaitTrue(2_000) { log.contains("mark:pending") }
            assertEquals(listOf("upsert", "mark:pending"), log.toList())
        } finally {
            io.shutdownNow()
        }
    }

    @Test fun `a terminal write lands after a gated pending write`() {
        val io = Executors.newFixedThreadPool(2) { r -> Thread(r, "t3-term") }
        try {
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            val log = java.util.Collections.synchronizedList(mutableListOf<String>())
            val vm = vm(
                install = CapturingInstall(),
                installed = MutableInstalled(mutableSetOf("com.foo", "com.foo2")),
                ioDispatcher = io.asCoroutineDispatcher(),
                history = gatedStore(entered, release, log),
            )
            vm.pickSource()
            awaitTrue(2_000) { vm.state is CloneState.SourceReady }
            vm.submit("com.foo2", "Photos 2", keepOriginalLabel = false)
            awaitTrue(2_000) { log.contains("upsert") }
            vm.install()
            assertTrue("the pending write must start", entered.await(2, TimeUnit.SECONDS))
            assertFalse("the terminal write must wait for pending", log.contains("mark:installed"))
            release.countDown()
            awaitTrue(2_000) { log.contains("mark:installed") }
            assertEquals(listOf("upsert", "mark:pending", "mark:installed"), log.toList())
        } finally {
            io.shutdownNow()
        }
    }

    @Test fun `accepted install request records pending`() {
        val history = RecordingHistory()
        val vm = vm(install = FakeInstall().apply { outcome = InstallOutcome.PendingUserAction(null) }, history = history)
        vm.pickSource()
        vm.submit("com.foo2", "Photos 2", keepOriginalLabel = false)
        history.events.clear()
        vm.install()
        assertEquals(listOf("com.foo2=pending"), history.marks())
    }

    @Test fun `bare activity result completion records nothing`() {
        val history = RecordingHistory()
        val holding = FakeInstall().apply {
            holdOutcome = true
            outcome = InstallOutcome.PendingUserAction(null)
        }
        val vm = vm(install = holding, history = history)
        vm.pickSource()
        vm.submit("com.foo2", "Photos 2", keepOriginalLabel = false)
        vm.install()
        vm.installActionCompleted()
        assertEquals("only the receiver-trust outcome may write installed", listOf("com.foo2=pending"), history.marks())
    }

    @Test fun `receiver trust success records installed`() {
        val history = RecordingHistory()
        val vm = vm(installed = MutableInstalled(mutableSetOf("com.foo", "com.foo2")), history = history)
        vm.pickSource()
        vm.submit("com.foo2", "Photos 2", keepOriginalLabel = false)
        vm.install()
        assertEquals(listOf("com.foo2=pending", "com.foo2=installed"), history.marks())
    }

    @Test fun `receiver trust blocker records failed`() {
        val history = RecordingHistory()
        val vm = vm(
            install = FakeInstall().apply { outcome = InstallOutcome.Failed(ErrorCode.INSTALL_SESSION_FAILED) },
            installed = MutableInstalled(mutableSetOf("com.foo", "com.foo2")),
            history = history,
        )
        vm.pickSource()
        vm.submit("com.foo2", "Photos 2", keepOriginalLabel = false)
        vm.install()
        assertEquals(listOf("com.foo2=pending", "com.foo2=failed"), history.marks())
    }

    @Test fun `an install launch failure records failed`() {
        val history = RecordingHistory()
        val vm = vm(install = FakeInstall().apply { outcome = InstallOutcome.PendingUserAction(null) }, history = history)
        vm.pickSource()
        vm.submit("com.foo2", "Photos 2", keepOriginalLabel = false)
        vm.install()
        vm.installActionLaunchFailed()
        assertEquals(listOf("com.foo2=pending", "com.foo2=failed"), history.marks())
    }

    @Test fun `cancel from install pending records failed`() {
        val history = RecordingHistory()
        val vm = vm(install = FakeInstall().apply { outcome = InstallOutcome.PendingUserAction(null) }, history = history)
        vm.pickSource()
        vm.submit("com.foo2", "Photos 2", keepOriginalLabel = false)
        vm.install()
        vm.cancel()
        assertEquals(listOf("com.foo2=pending", "com.foo2=failed"), history.marks())
    }

    @Test fun `a stale receiver trust outcome never writes a later episode`() {
        val installed = MutableInstalled(mutableSetOf("com.foo", "com.foo2"))
        val history = RecordingHistory()
        var hold = false
        var held: ((InstallOutcome) -> Unit)? = null
        val installing = object : InstallAdapter {
            override fun install(members: List<File>, clonePackage: String, intent: InstallIntent, onResult: (InstallOutcome) -> Unit) {
                if (hold) held = onResult else onResult(InstallOutcome.Success())
            }
        }
        val vm = vm(install = installing, installed = installed, history = history)
        vm.pickSource()
        vm.submit("com.foo2", "Photos 2", keepOriginalLabel = false)
        vm.install() // receiver trust success: installed
        hold = true
        vm.install() // a NEW episode: pending, outcome held
        vm.installActionCompleted() // bare completion: null blocker, no trust outcome
        held?.invoke(InstallOutcome.Success())
        assertEquals(listOf("com.foo2=pending", "com.foo2=installed", "com.foo2=pending"), history.marks())
    }

    @Test fun `a throwing history store never blocks the auto install`() {
        val throwing = object : HistoryStore {
            override fun list(): List<HistoryEntry> = emptyList()
            override fun upsert(e: HistoryEntry) = throw IllegalStateException("store died")
            override fun markInstall(clonePackage: String, status: String) = throw IllegalStateException("store died")
            override fun remove(clonePackage: String) = Unit
            override fun clear() = Unit
        }
        val installing = CapturingInstall()
        val vm = vm(install = installing, installed = UpdateInstalled(), history = throwing)
        vm.startUpdate(updateEntry())
        assertEquals("the auto install must fire even when the store throws", 1, installing.claims)
        assertTrue(vm.state is CloneState.Done)
    }

    @Test fun `a throwing version read never blocks the auto install`() {
        val installing = CapturingInstall()
        val history = RecordingHistory()
        val vm = vm(
            install = installing,
            installed = UpdateInstalled(throwFactsAfterFirst = true),
            history = history,
        )
        vm.startUpdate(updateEntry())
        assertEquals("the guarded version read must not abort the auto install", 1, installing.claims)
        assertNull("an unreadable version is provenance-null", history.entries().single().sourceVersionCode)
    }

    @Test fun `the auto install waits for the succeeded upsert`() {
        val io = Executors.newFixedThreadPool(2) { r -> Thread(r, "t3-order") }
        try {
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            val log = java.util.Collections.synchronizedList(mutableListOf<String>())
            val installing = CapturingInstall()
            val vm = vm(
                install = installing,
                installed = UpdateInstalled(),
                ioDispatcher = io.asCoroutineDispatcher(),
                history = gatedStore(entered, release, log),
            )
            vm.startUpdate(updateEntry())
            assertTrue("the update upsert must start", entered.await(2, TimeUnit.SECONDS))
            assertEquals("the auto install must wait for the upsert", 0, installing.claims)
            release.countDown()
            awaitTrue(2_000) { log.contains("mark:installed") }
            assertEquals(1, installing.claims)
            assertEquals(listOf("upsert", "mark:pending", "mark:installed"), log.toList())
        } finally {
            io.shutdownNow()
        }
    }

    @Test fun `a manual install during the chained upsert wins the single claim`() {
        val io = Executors.newFixedThreadPool(2) { r -> Thread(r, "t3-claim") }
        try {
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            val log = java.util.Collections.synchronizedList(mutableListOf<String>())
            val installing = CapturingInstall()
            val vm = vm(
                install = installing,
                installed = UpdateInstalled(),
                ioDispatcher = io.asCoroutineDispatcher(),
                history = gatedStore(entered, release, log),
            )
            vm.startUpdate(updateEntry())
            assertTrue("the update upsert must start", entered.await(2, TimeUnit.SECONDS))
            vm.install() // a fast manual install while the chained upsert still runs
            awaitTrue(2_000) { vm.state is CloneState.Done }
            release.countDown()
            awaitTrue(2_000) { log.contains("mark:installed") }
            assertEquals("the auto hop must not claim a second session", 1, installing.claims)
        } finally {
            io.shutdownNow()
        }
    }

    @Test fun `a blocked manual install can be retried`() {
        val installed = MutableInstalled(mutableSetOf("com.foo", "com.foo2"))
        val installing = object : InstallAdapter {
            var claims = 0
            override fun install(members: List<File>, clonePackage: String, intent: InstallIntent, onResult: (InstallOutcome) -> Unit) {
                claims += 1
                onResult(if (claims == 1) InstallOutcome.Failed(ErrorCode.INSTALL_SESSION_FAILED) else InstallOutcome.Success())
            }
        }
        val vm = vm(install = installing, installed = installed)
        vm.pickSource()
        vm.submit("com.foo2", "Photos 2", keepOriginalLabel = false)
        vm.install()
        assertTrue((vm.state as CloneState.Done).installBlockedBy != null)
        vm.install()
        assertEquals("a manual retry always claims", 2, installing.claims)
        assertNull((vm.state as CloneState.Done).installBlockedBy)
    }

    @Test fun `a failed update install records failed and keeps the upsert provenance`() {
        val history = RecordingHistory()
        val vm = vm(
            install = FakeInstall().apply { outcome = InstallOutcome.Failed(ErrorCode.INSTALL_SESSION_FAILED) },
            installed = UpdateInstalled(),
            history = history,
        )
        vm.startUpdate(updateEntry())
        val recorded = history.entries().single()
        assertEquals("Photos", recorded.originalLabel)
        assertEquals("Photos 2", recorded.labelLiteral)
        assertEquals("com.foo2=failed", history.marks().last())
    }

    @Test fun `a later successful run resets a recorded failure to none`() {
        val store = CloneHistoryStore(File.createTempFile("clone-history", ".json"))
        val installed = MutableInstalled(mutableSetOf("com.foo", "com.foo2"))
        val vm = vm(
            install = FakeInstall().apply { outcome = InstallOutcome.Failed(ErrorCode.INSTALL_SESSION_FAILED) },
            installed = installed,
            history = store,
        )
        vm.pickSource()
        vm.submit("com.foo2", "Photos 2", keepOriginalLabel = false)
        vm.install()
        assertEquals("failed", store.list().single().lastInstall)
        vm.cancel()
        vm.pickSource()
        vm.submit("com.foo2", "Photos 2", keepOriginalLabel = false)
        assertEquals("a fresh run starts clean", "none", store.list().single().lastInstall)
    }

    @Test fun `a succeeded run records the captured history entry`() {
        val history = RecordingHistory()
        val vm = vm(installed = UpdateInstalled(), history = history)
        vm.chooseInstalled(AppEntry("Photos", "com.foo", isSplit = false, versionName = "1.0"))
        vm.submit("com.foo2", "Photos 2", keepOriginalLabel = false)
        val recorded = history.entries().single()
        assertEquals("com.foo2", recorded.clonePackage)
        assertEquals("com.foo", recorded.originalPackage)
        assertEquals("Photos", recorded.originalLabel)
        assertEquals("Photos 2", recorded.labelLiteral)
        assertEquals("installed", recorded.sourceKind)
        assertEquals(9L, recorded.sourceVersionCode ?: -1L)
        assertEquals("none", recorded.lastInstall)
        assertEquals("both timestamps come from one capture", recorded.createdAtMs, recorded.updatedAtMs)
        assertTrue(recorded.createdAtMs > 0)
    }

    @Test fun `a successful clone stores the artifact filename in its history entry`() {
        val history = RecordingHistory()
        val dir = java.nio.file.Files.createTempDirectory("clone-artifact").toFile()
        val vm = vm(
            history = history,
            runPipeline = { _, _, _, _ -> CloneArtifact.SingleApk(File(dir, "Nuvio RS 2.apk")) },
        )
        vm.pickSource()
        vm.submit("com.foo2", "Photos 2", keepOriginalLabel = false)
        assertEquals("Nuvio RS 2.apk", history.entries().single().artifactFile)
    }

    @Test fun `an unresolved saf label falls back to the file base`() {
        val saf = object : SafAdapter {
            override fun openApk() = Unit

            override fun onPicked(uri: Any?, onPicked: (PickDelivery) -> Unit, onError: (CloneException) -> Unit) =
                onPicked(PickDelivery(SourceSummary("com.foo", "photos-file", resolvedLabel = null), File("/fake/p.apk"), displayName = "p"))
        }
        val history = RecordingHistory()
        val vm = vm(saf = saf, history = history)
        vm.pickSource()
        vm.submit("com.foo2", "Photos 2", keepOriginalLabel = false)
        assertEquals("photos-file", history.entries().single().originalLabel)
    }

    @Test fun `a keep original update refreshes the stored label from the live source`() {
        val history = RecordingHistory()
        val vm = vm(installed = UpdateInstalled(sourceLabel = "New"), history = history)
        vm.startUpdate(updateEntry(originalLabel = "Old", labelLiteral = null, keepOriginal = true))
        val recorded = history.entries().single()
        assertEquals("the live source label wins on a keep-original update", "New", recorded.originalLabel)
        assertNull(recorded.labelLiteral)
    }

    @Test fun `a missing label entry falls back to the stored label`() {
        val history = RecordingHistory()
        val vm = vm(installed = UpdateInstalled(sourceLabel = null), history = history)
        vm.startUpdate(updateEntry(originalLabel = "Stored"))
        assertFalse("a label gap never rejects", vm.consumeUpdateRejected())
        assertEquals("Stored", history.entries().single().originalLabel)
    }

    @Test fun `a throwing installed scan falls back to the stored label`() {
        val history = RecordingHistory()
        val vm = vm(installed = UpdateInstalled(sourceLabel = "New", throwListTimes = 1), history = history)
        vm.startUpdate(updateEntry(originalLabel = "Stored"))
        assertFalse("a scan throw never rejects", vm.consumeUpdateRejected())
        assertEquals("Stored", history.entries().single().originalLabel)
    }

    @Test fun `a missing source rejects the update once`() {
        val history = RecordingHistory()
        val vm = vm(installed = UpdateInstalled(sourceVersion = null), history = history)
        var updates = 0
        vm.onUpdate = { updates++ }
        vm.startUpdate(updateEntry())
        assertTrue(vm.consumeUpdateRejected())
        assertFalse("the rejection is one-shot", vm.consumeUpdateRejected())
        assertEquals("one render for the rejection", 1, updates)
        assertEquals(CloneState.Idle, vm.state)
        assertTrue(history.events.isEmpty())
    }

    @Test fun `an android namespace clone package rejects while its source still validates`() {
        val entry = updateEntry(clone = "android.foo", original = "com.foo")
        val vm = vm()
        vm.startUpdate(entry)
        assertTrue("the clone package is rejected", vm.consumeUpdateRejected())
        assertEquals(CloneState.Idle, vm.state)
        assertTrue("originalPackage keeps plain package validation",
            PackageNameValidator.isValid(entry.originalPackage))

        // Contrast: an android.* SOURCE package only validates with plain isValid, so the
        // clonePackage check must not reject it (the residual is the clone suggestion only).
        val source = updateEntry(clone = "com.foo2", original = "android.ext.foo")
        val vm2 = vm(installed = UpdateInstalled(sourceVersion = 9))
        vm2.startUpdate(source)
        assertFalse(vm2.consumeUpdateRejected())
        assertTrue(vm2.state is CloneState.Done)
    }

    @Test fun `invalid history entries reject without dispatching`() {
        val bad = listOf(
            updateEntry(kind = "file"),
            updateEntry(original = "bad"),
            updateEntry(clone = "Bad"),
            updateEntry(clone = "com.foo"),
        )
        for (entry in bad) {
            val history = RecordingHistory()
            val vm = vm(history = history)
            var updates = 0
            vm.onUpdate = { updates++ }
            vm.startUpdate(entry)
            assertTrue("must reject $entry", vm.consumeUpdateRejected())
            assertEquals("one render for $entry", 1, updates)
            assertEquals(CloneState.Idle, vm.state)
            assertTrue(history.events.isEmpty())
        }
    }

    @Test fun `an update tap outside idle is silent`() {
        val history = RecordingHistory()
        val vm = vm(history = history)
        vm.pickSource()
        vm.startUpdate(updateEntry())
        assertFalse("a non-idle tap is not a rejection", vm.consumeUpdateRejected())
        assertTrue(vm.state is CloneState.SourceReady)
        assertTrue(history.events.isEmpty())
    }

    @Test fun `a non idle tap does not cancel an in flight check`() {
        val io = Executors.newSingleThreadExecutor { r -> Thread(r, "t3-nonidle") }
        try {
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            val specs = mutableListOf<CloneSpec>()
            val machine = CloneStateMachine()
            val vm = vm(
                machine = machine,
                installed = GatedFacts(entered, release),
                ioDispatcher = io.asCoroutineDispatcher(),
                runPipeline = { spec, _, _, _ ->
                    specs += spec
                    CloneArtifact.SingleApk(File("/fake/clones/${spec.clonePackage}.apk"))
                },
            )
            vm.startUpdate(updateEntry())
            assertTrue("the update check must park", entered.await(2, TimeUnit.SECONDS))
            // Flip off Idle without touching updateCheckGen, then tap Update: the
            // rejected non-Idle tap must NOT bump the parked check's generation.
            machine.dispatch(CloneEvent.FilePicked(SourceSummary("com.bar", "Bar", resolvedLabel = "Bar")))
            assertTrue(vm.state is CloneState.SourceReady)
            vm.startUpdate(updateEntry())
            machine.dispatch(CloneEvent.Canceled)
            release.countDown()
            io.submit {}.get(2, TimeUnit.SECONDS)
            assertEquals("the parked check still lands", listOf("com.foo"), specs.map { it.originalPackage })
            assertFalse(vm.consumeUpdateRejected())
        } finally {
            io.shutdownNow()
        }
    }

    @Test fun `a rejected tap kills an in flight check`() {
        val io = Executors.newSingleThreadExecutor { r -> Thread(r, "t3-super") }
        try {
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            val history = RecordingHistory()
            val vm = vm(
                installed = GatedFacts(entered, release),
                ioDispatcher = io.asCoroutineDispatcher(),
                history = history,
            )
            vm.startUpdate(updateEntry())
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            vm.startUpdate(updateEntry(clone = "bad"))
            release.countDown()
            io.submit {}.get(2, TimeUnit.SECONDS)
            assertEquals("the superseded check stays dead", CloneState.Idle, vm.state)
            assertTrue(vm.consumeUpdateRejected())
            assertTrue(history.events.isEmpty())
        } finally {
            io.shutdownNow()
        }
    }

    @Test fun `a superseded check returns silently`() {
        val io = Executors.newSingleThreadExecutor { r -> Thread(r, "t3-gen") }
        try {
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            val specs = mutableListOf<CloneSpec>()
            val vm = vm(
                installed = GatedFacts(entered, release),
                ioDispatcher = io.asCoroutineDispatcher(),
                runPipeline = { spec, _, _, _ ->
                    specs += spec
                    CloneArtifact.SingleApk(File("/fake/clones/${spec.clonePackage}.apk"))
                },
            )
            vm.startUpdate(updateEntry())
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            vm.startUpdate(updateEntry(clone = "com.foo3"))
            release.countDown()
            io.submit {}.get(2, TimeUnit.SECONDS)
            assertEquals("only the newer tap may run", listOf("com.foo3"), specs.map { it.clonePackage })
            assertFalse("a superseded check must not toast", vm.consumeUpdateRejected())
        } finally {
            io.shutdownNow()
        }
    }

    @Test fun `a pick landing first wins over the in flight check`() {
        val io = Executors.newSingleThreadExecutor { r -> Thread(r, "t3-pick") }
        try {
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            val specs = mutableListOf<CloneSpec>()
            val vm = vm(
                installed = GatedFacts(entered, release),
                ioDispatcher = io.asCoroutineDispatcher(),
                runPipeline = { spec, _, _, _ ->
                    specs += spec
                    CloneArtifact.SingleApk(File("/fake/clones/${spec.clonePackage}.apk"))
                },
            )
            vm.startUpdate(updateEntry())
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            vm.chooseInstalled(AppEntry("Other", "com.bar", isSplit = false, versionName = "1.0"))
            release.countDown()
            io.submit {}.get(2, TimeUnit.SECONDS)
            vm.submit("com.bar2", "Other 2", keepOriginalLabel = false)
            assertEquals("the picked binding must win", "com.bar", specs.single().originalPackage)
            assertFalse(vm.consumeUpdateRejected())
        } finally {
            io.shutdownNow()
        }
    }

    @Test fun `a canceled pick leaves a superseded check dead`() {
        val io = Executors.newSingleThreadExecutor { r -> Thread(r, "t3-cancel") }
        try {
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            val specs = mutableListOf<CloneSpec>()
            val vm = vm(
                installed = GatedFacts(entered, release),
                ioDispatcher = io.asCoroutineDispatcher(),
                runPipeline = { spec, _, _, _ ->
                    specs += spec
                    CloneArtifact.SingleApk(File("/fake/clones/${spec.clonePackage}.apk"))
                },
            )
            vm.startUpdate(updateEntry())
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            vm.pickApkFile()
            vm.cancel()
            release.countDown()
            io.submit {}.get(2, TimeUnit.SECONDS)
            assertEquals(CloneState.Idle, vm.state)
            assertTrue("no run may start after the cancel", specs.isEmpty())
            assertFalse(vm.consumeUpdateRejected())
        } finally {
            io.shutdownNow()
        }
    }

    @Test fun `a failed update run never auto installs the next run`() {
        var runs = 0
        val installing = CapturingInstall()
        val vm = vm(install = installing, installed = UpdateInstalled()) { spec, _, _, _ ->
            runs += 1
            if (runs == 1) throw CloneException(ErrorCode.CORRUPT_ARCHIVE, member = "base.apk")
            CloneArtifact.SingleApk(File("/fake/clones/${spec.clonePackage}.apk"))
        }
        vm.startUpdate(updateEntry())
        assertTrue(vm.state is CloneState.Failed)
        vm.cancel()
        vm.pickSource()
        vm.submit("com.foo2", "Photos 2", keepOriginalLabel = false)
        assertEquals("a normal run never auto installs", 0, installing.claims)
        assertTrue(vm.state is CloneState.Done)
    }

    // --- Task 4: history screen VM API + live row build ---

    private class ListingHistory(
        var entries: List<HistoryEntry>,
        private val afterClear: List<HistoryEntry> = emptyList(),
    ) : HistoryStore {
        @Volatile var clears = 0
        @Volatile var lists = 0
        val marks = java.util.Collections.synchronizedList(mutableListOf<String>())
        override fun list(): List<HistoryEntry> {
            lists += 1
            return entries
        }
        override fun upsert(e: HistoryEntry) {
            entries = entries.filterNot { it.clonePackage == e.clonePackage } + e
        }
        override fun markInstall(clonePackage: String, status: String) {
            marks += "$clonePackage=$status"
            entries = entries.map { if (it.clonePackage == clonePackage) it.copy(lastInstall = status) else it }
        }
        override fun remove(clonePackage: String) {
            entries = entries.filterNot { it.clonePackage == clonePackage }
        }
        override fun clear() {
            clears += 1
            entries = afterClear
        }
    }

    /** Version-only facts; any listInstalled() call proves the rows path cheated. */
    private class VersionedInstalled(private val versions: Map<String, Long>) : InstalledAppsAdapter {
        override fun listInstalled(): List<AppEntry> = error("history rows must never use listInstalled")
        override fun packageFacts(packageName: String): InstalledPackageFacts? =
            versions[packageName]?.let { InstalledPackageFacts(it, "aa") }
    }

    /** Counting facts fake: proves a query change never reloads live facts. */
    private class CountingInstalled(private val versions: Map<String, Long>) : InstalledAppsAdapter {
        @Volatile var factsCalls = 0
        override fun listInstalled(): List<AppEntry> = error("history rows must never use listInstalled")
        override fun packageFacts(packageName: String): InstalledPackageFacts? {
            factsCalls += 1
            return versions[packageName]?.let { InstalledPackageFacts(it, "aa") }
        }
    }

    private class ThrowingPm : InstalledAppsAdapter {
        override fun listInstalled(): List<AppEntry> = error("history rows must never use listInstalled")
        override fun packageFacts(packageName: String): InstalledPackageFacts? =
            throw IllegalStateException("PackageManager died")
    }

    /** Parks the FIRST packageFacts call so a stale load can be superseded. */
    private class GatedVersions(
        private val entered: CountDownLatch,
        private val gate: CountDownLatch,
        private val versions: Map<String, Long>,
    ) : InstalledAppsAdapter {
        private var calls = 0
        override fun listInstalled(): List<AppEntry> = error("history rows must never use listInstalled")
        override fun packageFacts(packageName: String): InstalledPackageFacts? {
            synchronized(this) {
                calls += 1
                if (calls == 1) {
                    entered.countDown()
                    gate.await(2, TimeUnit.SECONDS)
                }
            }
            return versions[packageName]?.let { InstalledPackageFacts(it, "aa") }
        }
    }

    @Test fun `history is shown only from idle`() {
        val vm = vm()
        assertFalse(vm.shouldShowHistory(CloneState.Idle))
        var updates = 0
        vm.onUpdate = { updates++ }
        vm.showHistory = true
        assertEquals("the setter must re-render", 1, updates)
        assertTrue(vm.shouldShowHistory(CloneState.Idle))
        assertFalse(vm.shouldShowHistory(CloneState.SourceReady(summary, "com.foo2", "Photos 2")))
    }

    @Test fun `a throwing package manager still yields one row per entry`() {
        val history = ListingHistory(
            listOf(
                updateEntry(),
                updateEntry(clone = "com.foo3", original = "com.foo4", kind = "file"),
            ),
        )
        val vm = vm(installed = ThrowingPm(), history = history)
        vm.loadHistory()
        assertEquals("no entry may vanish on a PM throw", 2, vm.historyRows.size)
        assertEquals(HistoryStatus.NotInstalled, vm.historyRows[0].status)
        assertEquals(HistoryStatus.NotUpdatable, vm.historyRows[1].status)
    }

    @Test fun `a throwing history read settles the loading state`() {
        val history = object : HistoryStore {
            override fun list(): List<HistoryEntry> = throw IllegalStateException("store died")
            override fun upsert(e: HistoryEntry) = Unit
            override fun markInstall(clonePackage: String, status: String) = Unit
            override fun remove(clonePackage: String) = Unit
            override fun clear() = Unit
        }
        val vm = vm(history = history)
        var renders = 0
        vm.onUpdate = { renders++ }
        vm.loadHistory()

        assertFalse("a throwing read must not stick Loading", vm.historyLoading)
        assertTrue("the empty state must be shown", vm.historyRows.isEmpty())
        assertTrue("the settled state must reach the shell", renders > 0)
    }

    @Test fun `dispose does not drop a queued history write`() {
        val io = Executors.newSingleThreadExecutor { r -> Thread(r, "t5-dispose") }
        try {
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            val log = java.util.Collections.synchronizedList(mutableListOf<String>())
            val history = object : HistoryStore {
                override fun list(): List<HistoryEntry> {
                    log += "load"
                    entered.countDown()
                    release.await(2, TimeUnit.SECONDS)
                    return emptyList()
                }
                override fun upsert(e: HistoryEntry) = Unit
                override fun markInstall(clonePackage: String, status: String) = Unit
                override fun remove(clonePackage: String) = Unit
                override fun clear() { log += "clear" }
            }
            val vm = vm(history = history, ioDispatcher = io.asCoroutineDispatcher())
            vm.loadHistory()
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            vm.clearHistory()
            vm.dispose()
            release.countDown()

            awaitTrue(2_000) { "clear" in log }
        } finally {
            io.shutdownNow()
        }
    }

    @Test fun `history rows refresh on every load`() {
        val versions = hashMapOf("com.foo" to 7L, "com.foo2" to 7L)
        val vm = vm(installed = VersionedInstalled(versions), history = ListingHistory(listOf(updateEntry())))
        vm.loadHistory()
        assertEquals(HistoryStatus.UpToDate, vm.historyRows.single().status)
        versions["com.foo"] = 9L
        vm.loadHistory()
        assertEquals("every open re-reads the live versions", HistoryStatus.UpdateAvailable, vm.historyRows.single().status)
    }

    @Test fun `changing the query refilters cached rows without reloading facts`() {
        val installed = CountingInstalled(
            mapOf("com.foo" to 9L, "com.foo2" to 7L, "com.bar" to 9L, "com.bar2" to 7L),
        )
        val history = ListingHistory(
            listOf(
                updateEntry(),
                updateEntry(clone = "com.bar2", original = "com.bar", originalLabel = "Music", labelLiteral = "Music 2"),
            ),
        )
        val vm = vm(installed = installed, history = history)
        vm.loadHistory()
        assertEquals(2, vm.historyRows.size)
        val callsAfterLoad = installed.factsCalls
        assertTrue("the load must read live facts", callsAfterLoad > 0)

        vm.setHistoryQuery("photos")

        assertEquals("photos", vm.historyQuery)
        assertEquals(listOf("com.foo2"), vm.historyRows.map { it.entry.clonePackage })
        assertEquals("the unfiltered cache keeps every row", 2, vm.allRows.size)
        assertEquals("a query change must not reload facts", callsAfterLoad, installed.factsCalls)
    }

    @Test fun `show history clears when the state leaves idle`() {
        val vm = vm()
        vm.showHistory = true
        vm.pickSource()
        assertTrue(vm.state is CloneState.SourceReady)
        assertFalse("leaving Idle must drop the history flag", vm.showHistory)
    }

    @Test fun `a stale load never renders after a newer load`() {
        val io = Executors.newSingleThreadExecutor { r -> Thread(r, "t4-load-gen") }
        try {
            val entered = CountDownLatch(1)
            val gate = CountDownLatch(1)
            val first = updateEntry()
            val second = updateEntry(clone = "com.foo5", original = "com.foo6")
            val history = object : HistoryStore {
                private var lists = 0
                override fun list(): List<HistoryEntry> {
                    lists += 1
                    return if (lists == 1) listOf(first) else listOf(second)
                }
                override fun upsert(e: HistoryEntry) = Unit
                override fun markInstall(clonePackage: String, status: String) = Unit
                override fun remove(clonePackage: String) = Unit
                override fun clear() = Unit
            }
            val vm = vm(
                installed = GatedVersions(entered, gate, mapOf("com.foo" to 9L, "com.foo2" to 7L)),
                ioDispatcher = io.asCoroutineDispatcher(),
                history = history,
            )
            val renders = java.util.concurrent.atomic.AtomicInteger()
            vm.onUpdate = { renders.incrementAndGet() }
            vm.loadHistory()
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            vm.loadHistory()
            gate.countDown()
            awaitTrue(2_000) { vm.historyRows.singleOrNull()?.entry?.clonePackage == "com.foo5" }
            // Two entry renders (loading on) + the one final render of the accepted
            // load; the superseded load's final hop contributes nothing.
            assertEquals("the superseded load must not render", 3, renders.get())
        } finally {
            io.shutdownNow()
        }
    }

    @Test fun `a clear drops an in flight load and reloads once`() {
        val io = Executors.newSingleThreadExecutor { r -> Thread(r, "t4-clear-gen") }
        try {
            val entered = CountDownLatch(1)
            val gate = CountDownLatch(1)
            val after = updateEntry(clone = "com.foo7", original = "com.foo8")
            val history = ListingHistory(listOf(updateEntry()), afterClear = listOf(after))
            val vm = vm(
                installed = GatedVersions(
                    entered,
                    gate,
                    mapOf("com.foo" to 9L, "com.foo2" to 7L, "com.foo8" to 1L),
                ),
                ioDispatcher = io.asCoroutineDispatcher(),
                history = history,
            )
            val renders = java.util.concurrent.atomic.AtomicInteger()
            vm.onUpdate = { renders.incrementAndGet() }
            vm.loadHistory()
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            vm.clearHistory()
            gate.countDown()
            awaitTrue(2_000) { vm.historyRows.singleOrNull()?.entry?.clonePackage == "com.foo7" }
            assertEquals("clear must run once", 1, history.clears)
            // Load entry + reload entry (loading on) + the accepted reload's final
            // render; the stale load's final hop contributes nothing.
            assertEquals("the stale load must not render", 3, renders.get())
        } finally {
            io.shutdownNow()
        }
    }

    // --- v1.6 Task 1: home screen state, recent home rows, launchable picker listing ---

    private class RecordingPickerInstalled : InstalledAppsAdapter {
        var listCalls = 0
        var launchableCalls = 0
        override fun listInstalled(): List<AppEntry> {
            listCalls += 1
            return listOf(AppEntry("All", "com.all", isSplit = false, versionName = "1.0"))
        }

        override fun launchablePackages(): List<AppEntry> {
            launchableCalls += 1
            return listOf(AppEntry("Launchable", "com.launch", isSplit = false, versionName = "2.0"))
        }
    }

    @Test fun `home screen starts landing per process`() {
        val vm = vm()
        assertEquals(HomeScreen.LANDING, vm.homeScreen)
        assertTrue(vm.recentEntries.isEmpty())
    }

    @Test fun `history remembers and restores the picker home screen`() {
        val vm = vm()
        vm.homeScreen = HomeScreen.PICKER
        vm.showHistory = true
        vm.closeHistory()
        assertEquals(HomeScreen.PICKER, vm.homeScreen)
        assertFalse(vm.showHistory)
    }

    @Test fun `history remembers and restores the settings home screen`() {
        val vm = vm()
        vm.homeScreen = HomeScreen.SETTINGS
        vm.showHistory = true
        vm.closeHistory()
        assertEquals(HomeScreen.SETTINGS, vm.homeScreen)
        assertFalse(vm.showHistory)
    }

    @Test fun `history restores the screen it was opened from, not a later change`() {
        val vm = vm()
        vm.showHistory = true
        vm.homeScreen = HomeScreen.PICKER
        vm.closeHistory()
        assertEquals(HomeScreen.LANDING, vm.homeScreen)
    }

    @Test fun `close history without a remembered screen falls back to landing`() {
        val vm = vm()
        vm.homeScreen = HomeScreen.PICKER
        vm.closeHistory()
        assertEquals(HomeScreen.LANDING, vm.homeScreen)
    }

    @Test fun `returning to idle keeps the remembered home screen`() {
        val vm = vm()
        vm.homeScreen = HomeScreen.PICKER
        vm.pickSource()
        assertTrue(vm.state is CloneState.SourceReady)
        vm.cancel()
        assertEquals(CloneState.Idle, vm.state)
        assertEquals(HomeScreen.PICKER, vm.homeScreen)
    }

    @Test fun `home recent entries are the three newest rows from the one init load`() {
        val entries = (1..5).map {
            updateEntry(clone = "com.foo$it", original = "com.orig$it", originalLabel = "App $it", labelLiteral = "Clone $it")
        }
        val history = ListingHistory(entries)
        val vm = vm(installed = VersionedInstalled(emptyMap()), history = history)
        assertEquals("the VM fires the load once at init", 1, history.lists)
        assertEquals(listOf("com.foo1", "com.foo2", "com.foo3"), vm.recentEntries.map { it.entry.clonePackage })
        assertEquals("recent rows come from the loaded rows", vm.allRows.take(3), vm.recentEntries)
    }

    @Test fun `recent entries refresh with the single load facts pass and cap at three`() {
        val history = ListingHistory(
            listOf(
                updateEntry(clone = "com.foo2", original = "com.foo"),
                updateEntry(clone = "com.bar2", original = "com.bar", originalLabel = "Music", labelLiteral = "Music 2"),
            ),
        )
        val installed = CountingInstalled(mapOf("com.foo" to 9L, "com.foo2" to 7L, "com.bar" to 9L, "com.bar2" to 7L))
        val vm = vm(installed = installed, history = history)
        assertEquals("init load reads each package once", 4, installed.factsCalls)
        assertEquals(2, vm.recentEntries.size)
        assertEquals(vm.allRows.take(3), vm.recentEntries)
        history.entries = (1..4).map {
            updateEntry(clone = "com.new$it", original = "com.src$it", originalLabel = "New $it", labelLiteral = "New $it")
        }
        vm.loadHistory()
        assertEquals("one facts pass per package on the single load path", 4 + 8, installed.factsCalls)
        assertEquals(listOf("com.new1", "com.new2", "com.new3"), vm.recentEntries.map { it.entry.clonePackage })
    }

    @Test fun `picker listing calls launchablePackages not listInstalled`() {
        val installed = RecordingPickerInstalled()
        val vm = vm(installed = installed)
        assertEquals(listOf("com.launch"), vm.launchablePackages().map { it.packageName })
        assertEquals(1, installed.launchableCalls)
        assertEquals("the picker listing must not use the unfiltered scan", 0, installed.listCalls)
    }

    @Test fun `install package decisions stay on listInstalled`() {
        val installed = RecordingPickerInstalled()
        val vm = vm(installed = installed)
        vm.chooseInstalled(AppEntry("Launchable", "com.launch", isSplit = false, versionName = "2.0"))
        assertEquals(1, installed.listCalls)
        assertEquals("choosing a source must not switch install decisions to the launchable scan", 0, installed.launchableCalls)
    }

    // --- F2 UI half: typed detail on the result screen ---

    @Test fun `install rejection detail lands on done`() {
        val detail = "INSTALL_FAILED_DUPLICATE_PERMISSION: package com.nuvioreshaped.app attempted " +
            "to redeclare permission com.nuvio.reshaped.permission.MIGRATE"
        val vm = vm(
            install = FakeInstall().apply {
                outcome = InstallOutcome.Failed(ErrorCode.INSTALL_SESSION_FAILED, detail)
            },
        )
        vm.pickSource()
        vm.submit("com.foo2", "Photos 2", keepOriginalLabel = false)
        vm.install()
        val done = vm.state as CloneState.Done
        assertEquals(ErrorCode.INSTALL_SESSION_FAILED, done.installBlockedBy)
        assertEquals(detail, done.installBlockDetail)
    }

    @Test fun `run failure carries the sanitized capped detail`() {
        val vm = vm { _, _, _, _ ->
            throw CloneException(
                ErrorCode.CORRUPT_ARCHIVE,
                member = "base.apk",
                detail = "bad\u0000zip " + "x".repeat(300),
            )
        }
        vm.pickSource()
        vm.submit("com.foo2", "Photos 2", keepOriginalLabel = false)
        val failed = vm.state as CloneState.Failed
        assertEquals(ErrorCode.CORRUPT_ARCHIVE, failed.code)
        assertEquals("base.apk", failed.member)
        assertEquals("the run detail rides the same strip + 240 cap", "bad zip " + "x".repeat(232), failed.detail)
        assertFalse("no control character may reach the render", failed.detail!!.any { it.isISOControl() })
    }

    @Test fun `run failure with a blank detail carries null`() {
        val vm = vm { _, _, _, _ ->
            throw CloneException(ErrorCode.CORRUPT_ARCHIVE, member = "base.apk", detail = " \u0007 ")
        }
        vm.pickSource()
        vm.submit("com.foo2", "Photos 2", keepOriginalLabel = false)
        assertNull((vm.state as CloneState.Failed).detail)
    }

    @Test fun `install block text appends a present detail only`() {
        val resolve: (ErrorCode) -> String = { "ERR_${it.name}" }
        assertEquals("ERR_INSTALL_SESSION_FAILED", installBlockText(ErrorCode.INSTALL_SESSION_FAILED, null, resolve))
        assertEquals("ERR_INSTALL_SESSION_FAILED", installBlockText(ErrorCode.INSTALL_SESSION_FAILED, "  ", resolve))
        assertEquals(
            "ERR_INSTALL_SESSION_FAILED\nplatform said no",
            installBlockText(ErrorCode.INSTALL_SESSION_FAILED, "platform said no", resolve),
        )
    }

    @Test fun `failed block text joins code member and detail without blank lines`() {
        val resolve: (ErrorCode) -> String = { "ERR_${it.name}" }
        assertEquals("ERR_CORRUPT_ARCHIVE", failedBlockText(ErrorCode.CORRUPT_ARCHIVE, null, null, resolve))
        assertEquals(
            "ERR_CORRUPT_ARCHIVE\nbase.apk",
            failedBlockText(ErrorCode.CORRUPT_ARCHIVE, "base.apk", " ", resolve),
        )
        assertEquals(
            "ERR_CORRUPT_ARCHIVE\nbase.apk\nbad zip",
            failedBlockText(ErrorCode.CORRUPT_ARCHIVE, "base.apk", "bad zip", resolve),
        )
        assertEquals(
            "a control-character detail passes through untouched (sanitized at the VM boundary)",
            "ERR_CORRUPT_ARCHIVE\na\u0001b",
            failedBlockText(ErrorCode.CORRUPT_ARCHIVE, null, "a\u0001b", resolve),
        )
    }

    // --- F3: bounded run log ring + stage events drive the progress bar ---

    private fun CloneViewModel.runToDone(pkg: String = "com.foo2") {
        pickSource()
        submit(pkg, "Photos 2", keepOriginalLabel = false)
        assertTrue("the run must reach Done", state is CloneState.Done)
        assertTrue("the run must leave a trail", runLogs.isNotEmpty())
    }

    @Test fun `run log ring keeps the newest two hundred lines in order`() {
        val vm = vm(
            runPipeline = { _, _, _, onEvent ->
                repeat(205) { onEvent(PipelineEvent(PipelineStage.PATCH, member = "m$it")) }
                artifact
            },
        )
        vm.pickSource()
        vm.submit("com.foo2", "Photos 2", keepOriginalLabel = false)
        assertEquals("the ring is capped", CloneViewModel.RUN_LOG_CAP, vm.runLogs.size)
        assertTrue("the five oldest lines drop first", vm.runLogs.first().endsWith("PATCH m5"))
        assertTrue("the newest line stays last", vm.runLogs.last().endsWith("PATCH m204"))
    }

    @Test fun `a new run log never inherits the previous run`() {
        var run = 0
        val vm = vm(
            runPipeline = { _, _, _, onEvent ->
                onEvent(PipelineEvent(PipelineStage.PLAN, detail = "run${++run}"))
                artifact
            },
        )
        vm.runToDone()
        assertTrue(vm.runLogs.single().endsWith("run1"))
        vm.cancel()
        vm.runToDone("com.foo3")
        assertEquals("the old trail is dropped on the new episode", listOf(true), vm.runLogs.map { it.endsWith("run2") })
    }

    @Test fun `a cancelled run's late event never lands in the next run log`() {
        var staleSink: ((PipelineEvent) -> Unit)? = null
        val hold = CompletableDeferred<CloneArtifact>()
        var run = 0
        val vm = vm(
            runPipeline = { _, _, _, onEvent ->
                if (run++ == 0) {
                    staleSink = onEvent
                    hold.await()
                }
                artifact
            },
        )
        vm.pickSource()
        vm.submit("com.foo2", "Photos 2", keepOriginalLabel = false)
        vm.cancel()
        vm.pickSource()
        vm.submit("com.clone3", "Photos 3", keepOriginalLabel = false)
        assertEquals(CloneState.Done(artifact, null), vm.state)
        val settled = vm.runLogs
        staleSink!!(PipelineEvent(PipelineStage.REBUILD, member = "stale.apk"))
        assertEquals("a cancelled run's event must land dead", settled, vm.runLogs)
    }

    @Test fun `run log lines pin timestamp stage member and detail`() {
        val vm = vm(
            runPipeline = { _, _, _, onEvent ->
                onEvent(PipelineEvent(PipelineStage.REBUILD, member = "base.apk", detail = "ok"))
                artifact
            },
        )
        vm.pickSource()
        vm.submit("com.foo2", "Photos 2", keepOriginalLabel = false)
        val line = vm.runLogs.single()
        assertTrue("pinned shape was '$line'", line.matches(Regex("""\d{2}:\d{2}:\d{2} REBUILD base\.apk ok""")))
    }

    @Test fun `every new episode entry point clears the run log`() {
        var run = 0
        val vm = vm(
            runPipeline = { _, _, _, onEvent ->
                onEvent(PipelineEvent(PipelineStage.MANIFESTS, detail = "run${++run}"))
                artifact
            },
        )
        fun seedRun() {
            if (vm.state !is CloneState.Idle) vm.cancel()
            vm.runToDone()
        }

        seedRun()
        vm.pickApkFile()
        assertTrue("pickApkFile clears", vm.runLogs.isEmpty())

        seedRun()
        vm.chooseInstalled(AppEntry("Photos", "com.foo", isSplit = false, versionName = "1.0"))
        assertTrue("chooseInstalled clears", vm.runLogs.isEmpty())

        seedRun()
        vm.submit("com.foo2", "Photos 2", keepOriginalLabel = false)
        assertTrue("submit clears", vm.runLogs.isEmpty())

        seedRun()
        vm.cancel()
        assertTrue("cancel clears", vm.runLogs.isEmpty())

        seedRun()
        vm.startUpdate(updateEntry())
        assertTrue("startUpdate clears", vm.runLogs.isEmpty())
    }

    @Test fun `stage events drive a monotonic progress on the pinned percent map`() {
        val expected = mapOf(
            PipelineStage.OPEN to 10,
            PipelineStage.MANIFESTS to 25,
            PipelineStage.PLAN to 40,
            PipelineStage.PATCH to 55,
            PipelineStage.REBUILD to 70,
            PipelineStage.CHECK to 80,
            PipelineStage.KEYS to 85,
            PipelineStage.SIGN to 90,
            PipelineStage.PUBLISH to 95,
        )
        for ((stage, pct) in expected) assertEquals("$stage maps to $pct", pct, CloneViewModel.stagePercent(stage))
        val states = mutableListOf<CloneState>()
        val vm = vm(
            // The main hop is unconfined in these tests, so each event posts behind
            // the running body; yielding lets the queued hop land before the next
            // event, mirroring the real Default-to-Main hand-off.
            runPipeline = { _, _, _, onEvent ->
                onEvent(PipelineEvent(PipelineStage.OPEN)); yield()
                onEvent(PipelineEvent(PipelineStage.PATCH)); yield()
                onEvent(PipelineEvent(PipelineStage.PLAN)); yield() // 40 < 55: must never regress the bar
                onEvent(PipelineEvent(PipelineStage.CHECK)); yield()
                onEvent(PipelineEvent(PipelineStage.KEYS)); yield()
                artifact
            },
        )
        vm.onUpdate = { states += vm.state }
        vm.pickSource()
        vm.submit("com.foo2", "Photos 2", keepOriginalLabel = false)
        val steps = states.filterIsInstance<CloneState.Running>().distinct()
        assertEquals(listOf(10, 55, 80, 85), steps.map { it.progressPct })
        assertEquals(listOf("OPEN", "PATCH", "CHECK", "KEYS"), steps.map { it.stage })
    }

    @Test fun `stageIndex maps all nine pipeline stages to six steps and clamps unknown to read`() {
        val expected = mapOf(
            PipelineStage.OPEN to 0,
            PipelineStage.MANIFESTS to 0,
            PipelineStage.PLAN to 1,
            PipelineStage.PATCH to 2,
            PipelineStage.REBUILD to 3,
            PipelineStage.CHECK to 4,
            PipelineStage.KEYS to 5,
            PipelineStage.SIGN to 5,
            PipelineStage.PUBLISH to 5,
        )
        assertEquals(9, PipelineStage.entries.size)
        assertEquals(9, expected.size)
        for ((stage, step) in expected) assertEquals("$stage maps to step $step", step, CloneViewModel.stageIndex(stage))
        assertEquals("localized initial phase clamps to step 0", 0, CloneViewModel.stageIndex("Cloning"))
        assertEquals("unknown stage clamps to step 0", 0, CloneViewModel.stageIndex("NOPE"))
        assertEquals("null stage clamps to step 0", 0, CloneViewModel.stageIndex(null as String?))
        assertEquals("enum name resolves to its step", 5, CloneViewModel.stageIndex("SIGN"))
    }

    // --- Reinstall from stored private artifacts ---

    private fun reinstallEntry(clone: String = "com.foo2", artifactFile: String?) = HistoryEntry(
        clonePackage = clone,
        originalPackage = "com.foo",
        originalLabel = "Photos",
        labelLiteral = "Photos 2",
        keepOriginalLabel = false,
        sourceKind = "installed",
        sourceVersionCode = 7L,
        createdAtMs = 1L,
        updatedAtMs = 1L,
        lastInstall = "none",
        artifactFile = artifactFile,
    )

    private fun reinstallWorkDirs(scratch: File): List<File> =
        scratch.listFiles()?.filter { it.name.startsWith("pipeline-members-reinstall-") }.orEmpty()

    private fun fakeStoreDir(): File = java.nio.file.Files.createTempDirectory("stored-clones").toFile()

    @Test fun `reinstall with a null artifactFile shows the unavailable notice and never installs`() {
        val install = CapturingInstall()
        val vm = vm(install = install, output = FakeStoredOutput(fakeStoreDir()))
        val notices = mutableListOf<HistoryNotice>()
        vm.onHistoryMessage = { notices += it }
        val entry = reinstallEntry(artifactFile = null)

        vm.reinstall(entry)

        assertEquals(listOf(HistoryNotice.Unavailable(entry)), notices)
        assertEquals(0, install.claims)
        assertFalse(vm.reinstallActive)
    }

    @Test fun `reinstall with a missing stored file shows the unavailable notice and never installs`() {
        val install = CapturingInstall()
        val vm = vm(install = install, output = FakeStoredOutput(fakeStoreDir()))
        val notices = mutableListOf<HistoryNotice>()
        vm.onHistoryMessage = { notices += it }
        val entry = reinstallEntry(artifactFile = "missing.apk")

        vm.reinstall(entry)

        assertEquals(listOf(HistoryNotice.Unavailable(entry)), notices)
        assertEquals(0, install.claims)
        assertFalse(vm.reinstallActive)
    }

    @Test fun `reinstall with an unsafe artifact filename shows the unavailable notice`() {
        val storeDir = fakeStoreDir()
        File(storeDir.parentFile, "evil.apk").writeBytes(byteArrayOf(1))
        val install = CapturingInstall()
        val vm = vm(install = install, output = FakeStoredOutput(storeDir))
        val notices = mutableListOf<HistoryNotice>()
        vm.onHistoryMessage = { notices += it }
        val entry = reinstallEntry(artifactFile = "../evil.apk")

        vm.reinstall(entry)

        assertEquals(listOf(HistoryNotice.Unavailable(entry)), notices)
        assertEquals(0, install.claims)
        assertFalse(vm.reinstallActive)
    }

    @Test fun `reinstalling a stored single apk streams that file to the installer`() {
        val storeDir = fakeStoreDir()
        val stored = File(storeDir, "clone.apk").apply { writeBytes(byteArrayOf(1, 2, 3)) }
        val install = CapturingInstall()
        val installed = MutableInstalled(mutableSetOf("com.foo", "com.foo2"))
        val vm = vm(install = install, output = FakeStoredOutput(storeDir), installed = installed)
        val notices = mutableListOf<HistoryNotice>()
        vm.onHistoryMessage = { notices += it }

        vm.reinstall(reinstallEntry(artifactFile = "clone.apk"))

        assertEquals(1, install.claims)
        assertEquals(listOf(stored), install.seenMembers)
        assertEquals("com.foo2", install.seenPackage)
        assertTrue(notices.any { it == HistoryNotice.ReinstallStarted })
        assertFalse(vm.reinstallActive)
    }

    @Test fun `reinstalling a stored archive extracts members and installs them`() {
        val storeDir = fakeStoreDir()
        val archive = File(storeDir, "clone.apks")
        java.util.zip.ZipOutputStream(archive.outputStream()).use { zip ->
            zip.putNextEntry(java.util.zip.ZipEntry("base.apk"))
            zip.write(byteArrayOf(1))
            zip.closeEntry()
            zip.putNextEntry(java.util.zip.ZipEntry("split.apk"))
            zip.write(byteArrayOf(2))
            zip.closeEntry()
        }
        val install = CapturingInstall()
        val installed = MutableInstalled(mutableSetOf("com.foo", "com.foo2"))
        val vm = vm(install = install, output = FakeStoredOutput(storeDir), installed = installed)
        vm.onHistoryMessage = {}

        vm.reinstall(reinstallEntry(artifactFile = "clone.apks"))

        assertEquals(1, install.claims)
        assertEquals(2, install.seenMembers?.size)
        assertTrue(install.seenMembers!![0].name.endsWith("base.apk"))
        assertTrue(install.seenMembers!![1].name.endsWith("split.apk"))
        assertEquals("com.foo2", install.seenPackage)
        assertFalse(vm.reinstallActive)
    }

    @Test fun `a package mismatch resolves to the unavailable notice, tears down, and a later valid tap still installs`() {
        val storeDir = fakeStoreDir()
        File(storeDir, "clone.apk").writeBytes(byteArrayOf(1))
        val scratch = java.nio.file.Files.createTempDirectory("reinstall-mismatch").toFile()
        var probe = "com.other"
        val install = CapturingInstall()
        val installed = MutableInstalled(mutableSetOf("com.foo", "com.foo2"))
        val vm = vm(
            install = install,
            output = FakeStoredOutput(storeDir),
            installed = installed,
            scratchRoot = scratch,
            inspectBasePackage = { probe },
        )
        val notices = mutableListOf<HistoryNotice>()
        vm.onHistoryMessage = { notices += it }
        var updates = 0
        vm.onUpdate = { updates++ }
        val entry = reinstallEntry(artifactFile = "clone.apk")

        vm.reinstall(entry)

        assertTrue(notices.any { it == HistoryNotice.Unavailable(entry) })
        assertEquals(0, install.claims)
        assertFalse("the mismatch must clear the in-flight flag", vm.reinstallActive)
        assertTrue("the mismatch teardown must fire onUpdate", updates > 0)
        assertTrue("the mismatch work dir must be deleted", reinstallWorkDirs(scratch).isEmpty())

        probe = "com.foo2"
        vm.reinstall(entry)

        assertEquals("a later valid tap still installs", 1, install.claims)
        assertEquals("com.foo2", install.seenPackage)
    }

    @Test fun `reinstall of the older of two same labeled clones installs the right package`() {
        val storeDir = fakeStoreDir()
        val older = File(storeDir, "Photos-11111111.apk").apply { writeBytes(byteArrayOf(1)) }
        val newer = File(storeDir, "Photos-22222222.apk").apply { writeBytes(byteArrayOf(2)) }
        val install = CapturingInstall()
        val installed = MutableInstalled(mutableSetOf("com.foo", "com.foo2", "com.foo3"))
        val vm = vm(
            install = install,
            output = FakeStoredOutput(storeDir),
            installed = installed,
            inspectBasePackage = { files -> if (files.first().name == older.name) "com.foo2" else "com.foo3" },
        )
        vm.onHistoryMessage = {}

        vm.reinstall(reinstallEntry(clone = "com.foo2", artifactFile = older.name))

        assertEquals("the older clone reinstalls its own package", "com.foo2", install.seenPackage)
        assertEquals(listOf(older), install.seenMembers)

        vm.reinstall(reinstallEntry(clone = "com.foo3", artifactFile = newer.name))

        assertEquals("com.foo3", install.seenPackage)
        assertEquals(listOf(newer), install.seenMembers)
    }

    @Test fun `forced hash collision reports unavailable and never installs the wrong clone`() {
        val storeDir = fakeStoreDir()
        // One shared stored file (the forced-collision state); it actually holds com.foo3's clone.
        File(storeDir, "Photos-deadbeef.apk").writeBytes(byteArrayOf(2))
        val install = CapturingInstall()
        val installed = MutableInstalled(mutableSetOf("com.foo", "com.foo2", "com.foo3"))
        val vm = vm(
            install = install,
            output = FakeStoredOutput(storeDir),
            installed = installed,
            inspectBasePackage = { "com.foo3" },
        )
        val notices = mutableListOf<HistoryNotice>()
        vm.onHistoryMessage = { notices += it }
        val older = reinstallEntry(clone = "com.foo2", artifactFile = "Photos-deadbeef.apk")

        vm.reinstall(older)

        assertTrue(notices.any { it == HistoryNotice.Unavailable(older) })
        assertEquals("a collision must never install the other clone", 0, install.claims)
        assertFalse(vm.reinstallActive)
    }

    @Test fun `legacy entry re-clone deletes the old unsuffixed stored file when unreferenced`() {
        val storeDir = fakeStoreDir()
        val legacy = File(storeDir, "Photos 2.apk").apply { writeBytes(byteArrayOf(1)) }
        val history = ListingHistory(listOf(reinstallEntry(clone = "com.foo2", artifactFile = "Photos 2.apk")))
        val vm = vm(
            output = FakeStoredOutput(storeDir),
            history = history,
            runPipeline = { _, _, _, _ -> CloneArtifact.SingleApk(File(storeDir, "Photos 2-deadbeef.apk")) },
        )

        vm.pickSource()
        vm.submit("com.foo2", "Photos 2", keepOriginalLabel = false)

        assertTrue(vm.state is CloneState.Done)
        assertEquals("Photos 2-deadbeef.apk", history.entries.single().artifactFile)
        assertFalse("the pre-suffix file must be cleaned when nothing references it", legacy.exists())
    }

    @Test fun `legacy stored file shared with another entry survives a re-clone upsert`() {
        val storeDir = fakeStoreDir()
        val shared = File(storeDir, "Photos 2.apk").apply { writeBytes(byteArrayOf(1)) }
        val history = ListingHistory(
            listOf(
                reinstallEntry(clone = "com.foo2", artifactFile = "Photos 2.apk"),
                reinstallEntry(clone = "com.foo3", artifactFile = "Photos 2.apk"),
            ),
        )
        val vm = vm(
            output = FakeStoredOutput(storeDir),
            history = history,
            runPipeline = { _, _, _, _ -> CloneArtifact.SingleApk(File(storeDir, "Photos 2-deadbeef.apk")) },
        )

        vm.pickSource()
        vm.submit("com.foo2", "Photos 2", keepOriginalLabel = false)

        assertTrue(vm.state is CloneState.Done)
        assertTrue("a still-referenced legacy file must survive", shared.exists())
    }

    @Test fun `export title stays the label name for a collided artifact`() {
        val output = CapturingExportOutput()
        val vm = vm(
            output = output,
            runPipeline = { _, _, _, _ ->
                CloneArtifact.ApksArchive(File("/fake/Photos 2-deadbeef.apks"), emptyList())
            },
        )
        vm.pickSource()
        vm.submit("com.foo2", "Photos 2", keepOriginalLabel = false)

        vm.export()

        assertEquals("the VM passes the clone label, not the suffixed file name", "Photos 2", output.label)
        assertEquals("Photos 2.apks", exportTitle(output.label, output.exported!!))
    }

    @Test fun `exportTitle derives the spec section 12 name from the label`() {
        assertEquals(
            "Photos.apk",
            exportTitle("Photos", CloneArtifact.SingleApk(File("/fake/Photos-deadbeef.apk"))),
        )
        assertEquals(
            "Photos.apks",
            exportTitle("Photos", CloneArtifact.ApksArchive(File("/fake/Photos-deadbeef.apks"), emptyList())),
        )
    }

    @Test fun `a successful reinstall marks installed and refreshes the row to Up to date`() {
        val storeDir = fakeStoreDir()
        File(storeDir, "clone.apk").writeBytes(byteArrayOf(1))
        val entry = reinstallEntry(artifactFile = "clone.apk")
        val history = ListingHistory(listOf(entry))
        val installed = MutableInstalled(mutableSetOf("com.foo", "com.foo2"))
        val vm = vm(install = CapturingInstall(), output = FakeStoredOutput(storeDir), installed = installed, history = history)
        vm.onHistoryMessage = {}

        vm.reinstall(entry)

        assertTrue("markInstall must record installed: ${history.marks}", "com.foo2=installed" in history.marks)
        awaitTrue(2_000) { vm.historyRows.singleOrNull()?.status == HistoryStatus.UpToDate }
    }

    @Test fun `an aborted reinstall marks failed and keeps the row not installed`() {
        val storeDir = fakeStoreDir()
        File(storeDir, "clone.apk").writeBytes(byteArrayOf(1))
        val entry = reinstallEntry(artifactFile = "clone.apk")
        val history = ListingHistory(listOf(entry))
        val installed = MutableInstalled(mutableSetOf("com.foo"))
        val install = CapturingInstall(InstallOutcome.Failed(ErrorCode.INSTALL_SESSION_FAILED))
        val vm = vm(install = install, output = FakeStoredOutput(storeDir), installed = installed, history = history)
        val notices = mutableListOf<HistoryNotice>()
        vm.onHistoryMessage = { notices += it }

        vm.reinstall(entry)

        assertTrue("markInstall must record failed: ${history.marks}", "com.foo2=failed" in history.marks)
        assertTrue(
            "the failure notice must carry the code: $notices",
            notices.any { it == HistoryNotice.ReinstallFailed(ErrorCode.INSTALL_SESSION_FAILED) },
        )
        awaitTrue(2_000) { vm.historyRows.singleOrNull()?.status == HistoryStatus.NotInstalled }
    }

    @Test fun `a user-action outcome retains the sender and defers the status write`() {
        val storeDir = fakeStoreDir()
        File(storeDir, "clone.apk").writeBytes(byteArrayOf(1))
        val scratch = java.nio.file.Files.createTempDirectory("reinstall-pending").toFile()
        val entry = reinstallEntry(artifactFile = "clone.apk")
        val history = ListingHistory(listOf(entry))
        val installed = MutableInstalled(mutableSetOf("com.foo", "com.foo2"))
        val install = HoldingInstall()
        val vm = vm(
            install = install,
            output = FakeStoredOutput(storeDir),
            installed = installed,
            history = history,
            scratchRoot = scratch,
        )
        val notices = mutableListOf<HistoryNotice>()
        vm.onHistoryMessage = { notices += it }

        vm.reinstall(entry)
        install.release(InstallOutcome.PendingUserAction(null))

        assertTrue(vm.reinstallActive)
        assertEquals(null, vm.pendingReinstallSender)
        assertTrue("the user action notice must post: $notices", notices.any { it is HistoryNotice.UserAction })
        assertTrue("no status write may land yet: ${history.marks}", history.marks.isEmpty())
        assertTrue("no failure notice may land yet", notices.none { it is HistoryNotice.ReinstallFailed })
        assertEquals("the work dir stays for the pending sender", 1, reinstallWorkDirs(scratch).size)

        install.release(InstallOutcome.Success())

        assertTrue("the terminal success writes installed", "com.foo2=installed" in history.marks)
        assertFalse(vm.reinstallActive)
        assertTrue("the work dir is deleted at the terminal", reinstallWorkDirs(scratch).isEmpty())
    }

    @Test fun `a stale reinstall outcome after a new run is dropped and torn down`() {
        val storeDir = fakeStoreDir()
        File(storeDir, "clone.apk").writeBytes(byteArrayOf(1))
        val scratch = java.nio.file.Files.createTempDirectory("reinstall-stale").toFile()
        val entry = reinstallEntry(artifactFile = "clone.apk")
        val history = ListingHistory(listOf(entry))
        val installed = MutableInstalled(mutableSetOf("com.foo", "com.foo2"))
        val install = HoldingInstall()
        val vm = vm(
            install = install,
            output = FakeStoredOutput(storeDir),
            installed = installed,
            history = history,
            scratchRoot = scratch,
        )
        val notices = mutableListOf<HistoryNotice>()
        vm.onHistoryMessage = { notices += it }

        vm.reinstall(entry)
        assertEquals(1, reinstallWorkDirs(scratch).size)
        vm.cancel()
        assertFalse(vm.reinstallActive)
        awaitTrue(2_000) { reinstallWorkDirs(scratch).isEmpty() }
        val noticesAfterCancel = notices.toList()

        install.release(InstallOutcome.Success())

        assertTrue("a stale outcome writes nothing: ${history.marks}", history.marks.isEmpty())
        assertEquals("a stale outcome posts nothing new", noticesAfterCancel, notices)
        assertFalse(vm.reinstallActive)
        assertTrue(reinstallWorkDirs(scratch).isEmpty())
    }

    @Test fun `a reported failure that actually installed marks installed`() {
        val storeDir = fakeStoreDir()
        File(storeDir, "clone.apk").writeBytes(byteArrayOf(1))
        val entry = reinstallEntry(artifactFile = "clone.apk")
        val history = ListingHistory(listOf(entry))
        val installed = MutableInstalled(mutableSetOf("com.foo"))
        val install = HoldingInstall()
        val vm = vm(install = install, output = FakeStoredOutput(storeDir), installed = installed, history = history)
        val notices = mutableListOf<HistoryNotice>()
        vm.onHistoryMessage = { notices += it }

        vm.reinstall(entry)
        assertEquals(InstallIntent.FreshInstall, install.seenIntent)
        installed.packages += "com.foo2" // the platform DID install it
        install.release(InstallOutcome.Failed(ErrorCode.INSTALL_SESSION_FAILED))

        assertTrue("the reconciler upgrades to installed: ${history.marks}", "com.foo2=installed" in history.marks)
        assertTrue("no failure notice for a reconciled success", notices.none { it is HistoryNotice.ReinstallFailed })
        assertFalse(vm.reinstallActive)
    }

    @Test fun `a not-yet-delivered retained user-action is delivered once, on the first assignment`() {
        val storeDir = fakeStoreDir()
        File(storeDir, "clone.apk").writeBytes(byteArrayOf(1))
        val entry = reinstallEntry(artifactFile = "clone.apk")
        val history = ListingHistory(listOf(entry))
        val installed = MutableInstalled(mutableSetOf("com.foo", "com.foo2"))
        val install = HoldingInstall()
        val vm = vm(install = install, output = FakeStoredOutput(storeDir), installed = installed, history = history)
        // No callback assigned yet: the pending notice must be retained.

        vm.reinstall(entry)
        install.release(InstallOutcome.PendingUserAction(null))
        assertFalse(vm.reinstallSenderConsumed)

        val first = mutableListOf<HistoryNotice>()
        vm.onHistoryMessage = { first += it } // deliberately never calls markReinstallSenderConsumed

        assertEquals(listOf(HistoryNotice.UserAction(null)), first.filterIsInstance<HistoryNotice.UserAction>())
        assertFalse("delivery must not be keyed on the consumed bookkeeping flag", vm.reinstallSenderConsumed)

        val second = mutableListOf<HistoryNotice>()
        vm.onHistoryMessage = { second += it }

        assertTrue("delivery cleared the retention: no second delivery", second.isEmpty())
        assertEquals(1, first.filterIsInstance<HistoryNotice.UserAction>().size)

        install.release(InstallOutcome.Success())
        assertTrue("com.foo2=installed" in history.marks)
    }

    @Test fun `storedNameUsable admits a dot-leading artifact name and rejects blank, traversal, and dot segments`() {
        assertTrue(storedNameUsable(".hidden.apk"))
        assertTrue("suffixed artifact names are usable stored names", storedNameUsable("Photos 2-deadbeef.apk"))
        assertTrue(storedNameUsable("Photos 2-deadbeef.apks"))
        assertFalse(storedNameUsable(""))
        assertFalse(storedNameUsable("  "))
        assertFalse(storedNameUsable("../evil.apk"))
        assertFalse(storedNameUsable("sub/dir.apk"))
        assertFalse(storedNameUsable("."))
        assertFalse(storedNameUsable(".."))

        val storeDir = fakeStoreDir()
        val parentEvil = File(storeDir.parentFile, "evil.apk").apply { writeBytes(byteArrayOf(9)) }
        val store = FakeStoredOutput(storeDir)
        assertFalse(store.deleteStoredArtifact("../evil.apk"))
        assertTrue("the parent dir file must be untouched", parentEvil.isFile)

        val hidden = File(storeDir, ".hidden.apk").apply { writeBytes(byteArrayOf(1)) }
        assertEquals(hidden, store.storedArtifact(".hidden.apk"))
        assertNull(store.storedArtifact(".."))
    }

    @Test fun `reinstallUserActionLaunchFailed aborts the episode and posts the failure notice`() {
        val storeDir = fakeStoreDir()
        File(storeDir, "clone.apk").writeBytes(byteArrayOf(1))
        val scratch = java.nio.file.Files.createTempDirectory("reinstall-launchfail").toFile()
        val entry = reinstallEntry(artifactFile = "clone.apk")
        val installed = MutableInstalled(mutableSetOf("com.foo", "com.foo2"))
        val install = HoldingInstall()
        val vm = vm(install = install, output = FakeStoredOutput(storeDir), installed = installed, scratchRoot = scratch)
        val notices = mutableListOf<HistoryNotice>()
        vm.onHistoryMessage = { notices += it }
        var updates = 0
        vm.onUpdate = { updates++ }

        vm.reinstall(entry)
        install.release(InstallOutcome.PendingUserAction(null))
        vm.markReinstallSenderConsumed()
        assertTrue(vm.reinstallSenderConsumed)
        assertEquals(1, reinstallWorkDirs(scratch).size)
        val updatesBefore = updates

        vm.reinstallUserActionLaunchFailed()

        assertFalse(vm.reinstallActive)
        assertEquals(null, vm.pendingReinstallSender)
        assertFalse(vm.reinstallSenderConsumed)
        assertEquals("the abort must cancel the adapter session", 1, install.cancelCount)
        assertTrue("onUpdate must fire so Update buttons re-enable", updates > updatesBefore)
        assertEquals(HistoryNotice.ReinstallFailed(ErrorCode.INSTALL_SESSION_FAILED), notices.last())
        awaitTrue(2_000) { reinstallWorkDirs(scratch).isEmpty() }
    }

    @Test fun `dispose tears the episode down`() {
        val storeDir = fakeStoreDir()
        File(storeDir, "clone.apk").writeBytes(byteArrayOf(1))
        val scratch = java.nio.file.Files.createTempDirectory("reinstall-dispose").toFile()
        val entry = reinstallEntry(artifactFile = "clone.apk")
        val installed = MutableInstalled(mutableSetOf("com.foo", "com.foo2"))
        val install = HoldingInstall()
        val vm = vm(install = install, output = FakeStoredOutput(storeDir), installed = installed, scratchRoot = scratch)
        vm.onHistoryMessage = {}

        vm.reinstall(entry)
        install.release(InstallOutcome.PendingUserAction(null))
        vm.markReinstallSenderConsumed()
        assertTrue(vm.reinstallActive)
        assertEquals(1, reinstallWorkDirs(scratch).size)

        vm.dispose()

        assertFalse(vm.reinstallActive)
        assertEquals(null, vm.pendingReinstallSender)
        awaitTrue(2_000) { reinstallWorkDirs(scratch).isEmpty() }
    }

    @Test fun `a second reinstall tap while one is in flight is ignored`() {
        val storeDir = fakeStoreDir()
        File(storeDir, "clone.apk").writeBytes(byteArrayOf(1))
        val installed = MutableInstalled(mutableSetOf("com.foo", "com.foo2"))
        val install = HoldingInstall()
        val vm = vm(install = install, output = FakeStoredOutput(storeDir), installed = installed)
        val notices = mutableListOf<HistoryNotice>()
        vm.onHistoryMessage = { notices += it }
        var updates = 0
        vm.onUpdate = { updates++ }
        val entry = reinstallEntry(artifactFile = "clone.apk")

        vm.reinstall(entry)
        assertEquals("the claim fires onUpdate exactly once", 1, updates)
        vm.reinstall(entry)

        assertEquals("the adapter is invoked exactly once", 1, install.claims)
        assertEquals("the ignored tap fires no render", 1, updates)
        assertEquals(1, notices.count { it == HistoryNotice.ReinstallStarted })

        install.release(InstallOutcome.Success())
        assertFalse(vm.reinstallActive)
    }

    @Test fun `non-IO extractor failure clears reinstall state and keeps VM responsive`() {
        val storeDir = fakeStoreDir()
        val archive = File(storeDir, "clone.apks").apply { writeBytes(byteArrayOf(1)) }
        val scratch = java.nio.file.Files.createTempDirectory("reinstall-extractor-fail").toFile()
        var fail = true
        val install = CapturingInstall()
        val installed = MutableInstalled(mutableSetOf("com.foo", "com.foo2"))
        val vm = vm(
            install = install,
            output = FakeStoredOutput(storeDir),
            installed = installed,
            scratchRoot = scratch,
            extractMembers = { _, _ ->
                if (fail) throw IllegalStateException("boom")
                listOf(archive)
            },
        )
        val notices = mutableListOf<HistoryNotice>()
        vm.onHistoryMessage = { notices += it }
        val entry = reinstallEntry(artifactFile = "clone.apks")

        vm.reinstall(entry)

        assertFalse(vm.reinstallActive)
        assertNull(vm.inFlightWorkDir)
        assertNull(vm.inFlightPackage)
        assertTrue(
            "the typed failure must surface through the notice channel: $notices",
            HistoryNotice.ReinstallFailed(ErrorCode.INPUT_UNREADABLE) in notices,
        )
        assertEquals(0, install.claims)
        awaitTrue(2_000) { reinstallWorkDirs(scratch).isEmpty() }

        fail = false
        vm.reinstall(entry)

        assertEquals("the VM must stay responsive after the failure", 1, install.claims)
        assertEquals("com.foo2", install.seenPackage)
        assertFalse(vm.reinstallActive)
    }

    @Test fun `cancel-then-stale-failure touches nothing`() {
        val storeDir = fakeStoreDir()
        File(storeDir, "clone.apks").writeBytes(byteArrayOf(1))
        val scratch = java.nio.file.Files.createTempDirectory("reinstall-stale-fail").toFile()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val io = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
        try {
            val install = CapturingInstall()
            val vm = vm(
                install = install,
                output = FakeStoredOutput(storeDir),
                installed = MutableInstalled(mutableSetOf("com.foo", "com.foo2")),
                scratchRoot = scratch,
                ioDispatcher = io,
                extractMembers = { _, _ ->
                    entered.countDown()
                    release.await(5, TimeUnit.SECONDS)
                    throw IllegalStateException("late boom")
                },
            )
            val notices = mutableListOf<HistoryNotice>()
            vm.onHistoryMessage = { notices += it }
            val entry = reinstallEntry(artifactFile = "clone.apks")

            vm.reinstall(entry)
            assertTrue("the extractor must be entered", entered.await(2, TimeUnit.SECONDS))
            assertTrue(vm.reinstallActive)

            vm.cancel()
            assertFalse(vm.reinstallActive)
            val noticesAfterCancel = notices.toList()
            val stateAfterCancel = vm.state

            release.countDown()
            awaitTrue(2_000) { reinstallWorkDirs(scratch).isEmpty() }

            assertEquals("a stale failure must post nothing", noticesAfterCancel, notices)
            assertTrue(
                "no typed failure may land after cancel: $notices",
                notices.none { it is HistoryNotice.ReinstallFailed },
            )
            assertEquals(stateAfterCancel, vm.state)
            assertFalse(vm.reinstallActive)
            assertEquals(0, install.claims)
        } finally {
            io.close()
        }
    }

    @Test fun `default scope is supervised and the reinstall catch rethrows cancellation`() {
        val source = sequenceOf(
            File("src/main/java/com/clonetheapp/ui/CloneViewModel.kt"),
            File("app/src/main/java/com/clonetheapp/ui/CloneViewModel.kt"),
        ).first { it.isFile }
        val text = source.readText()
        val scopeLine = text.lineSequence().first { it.contains("private val scope") }
        assertTrue("the default scope line must carry SupervisorJob: $scopeLine", scopeLine.contains("SupervisorJob()"))
        assertTrue(
            "the default scope line must stay on Main.immediate: $scopeLine",
            scopeLine.contains("Dispatchers.Main.immediate"),
        )
        assertTrue(
            "the reinstall catch must rethrow CancellationException",
            Regex("""catch \(e: CancellationException\) \{\s*throw e""").containsMatchIn(text),
        )
        assertTrue("the reinstall boundary must catch Exception", text.contains("catch (e: Exception)"))
    }

    // --- History deletion: stored artifact cleanup + reinstall teardown ---

    @Test fun `deleting one of two entries sharing an artifact keeps the stored file`() {
        val storeDir = fakeStoreDir()
        val stored = File(storeDir, "shared.apk").apply { writeBytes(byteArrayOf(1)) }
        val kept = reinstallEntry(clone = "com.foo3", artifactFile = "shared.apk")
        val history = ListingHistory(listOf(reinstallEntry(artifactFile = "shared.apk"), kept))
        val vm = vm(output = FakeStoredOutput(storeDir), history = history, installed = MutableInstalled(mutableSetOf("com.foo", "com.foo2", "com.foo3")))

        vm.deleteHistoryEntries(setOf("com.foo2"))

        awaitTrue(2_000) { history.entries == listOf(kept) }
        assertTrue("a surviving entry still references the file", stored.isFile)
    }

    @Test fun `deleting the last entry referencing an artifact deletes the stored file`() {
        val storeDir = fakeStoreDir()
        val stored = File(storeDir, "shared.apk").apply { writeBytes(byteArrayOf(1)) }
        val history = ListingHistory(listOf(reinstallEntry(artifactFile = "shared.apk")))
        val vm = vm(output = FakeStoredOutput(storeDir), history = history, installed = MutableInstalled(mutableSetOf("com.foo", "com.foo2")))

        vm.deleteHistoryEntries(setOf("com.foo2"))

        awaitTrue(2_000) { history.entries.isEmpty() && !stored.exists() }
    }

    @Test fun `clear history deletes every stored artifact file`() {
        val storeDir = fakeStoreDir()
        val first = File(storeDir, "one.apk").apply { writeBytes(byteArrayOf(1)) }
        val second = File(storeDir, "two.apks").apply { writeBytes(byteArrayOf(2)) }
        val history = ListingHistory(
            listOf(
                reinstallEntry(artifactFile = "one.apk"),
                reinstallEntry(clone = "com.foo3", artifactFile = "two.apks"),
            ),
        )
        val vm = vm(output = FakeStoredOutput(storeDir), history = history, installed = MutableInstalled(mutableSetOf("com.foo", "com.foo2", "com.foo3")))

        vm.clearHistory()

        awaitTrue(2_000) { history.entries.isEmpty() && !first.exists() && !second.exists() }
        assertEquals(1, history.clears)
    }

    @Test fun `clear history with no artifacts still clears entries`() {
        val history = ListingHistory(listOf(reinstallEntry(artifactFile = null)))
        val vm = vm(output = FakeStoredOutput(fakeStoreDir()), history = history, installed = MutableInstalled(mutableSetOf("com.foo", "com.foo2")))

        vm.clearHistory()

        awaitTrue(2_000) { history.entries.isEmpty() }
        assertEquals(1, history.clears)
    }

    @Test fun `deleting entries refreshes the rows`() {
        val history = ListingHistory(
            listOf(
                reinstallEntry(artifactFile = "one.apk"),
                reinstallEntry(clone = "com.foo3", artifactFile = "two.apk"),
            ),
        )
        val vm = vm(output = FakeStoredOutput(fakeStoreDir()), history = history, installed = MutableInstalled(mutableSetOf("com.foo", "com.foo2", "com.foo3")))
        vm.loadHistory()
        assertEquals(2, vm.historyRows.size)

        vm.deleteHistoryEntries(setOf("com.foo2"))

        awaitTrue(2_000) { vm.historyRows.map { it.entry.clonePackage } == listOf("com.foo3") }
    }

    @Test fun `starting a new run aborts an in-flight reinstall`() {
        val storeDir = fakeStoreDir()
        File(storeDir, "clone.apk").writeBytes(byteArrayOf(1))
        val scratch = java.nio.file.Files.createTempDirectory("reinstall-newrun").toFile()
        val entry = reinstallEntry(artifactFile = "clone.apk")
        val history = ListingHistory(listOf(entry))
        val installed = MutableInstalled(mutableSetOf("com.foo", "com.foo2"))
        val install = HoldingInstall()
        val vm = vm(install = install, output = FakeStoredOutput(storeDir), installed = installed, history = history, scratchRoot = scratch)
        val notices = mutableListOf<HistoryNotice>()
        vm.onHistoryMessage = { notices += it }

        vm.reinstall(entry)
        assertTrue(vm.reinstallActive)
        assertTrue("the episode predicate is live before the run", install.seenPredicate?.invoke() == true)

        vm.pickSource()
        vm.submit("com.foo2", "Photos 2", keepOriginalLabel = false)

        assertFalse("a new run clears the in-flight flag", vm.reinstallActive)
        assertNull(vm.inFlightPackage)
        assertNull(vm.inFlightWorkDir)
        assertEquals("a new run cancels the adapter session", 1, install.cancelCount)
        assertFalse("the abort bumps the episode generation", install.seenPredicate?.invoke() == true)
        awaitTrue(2_000) { reinstallWorkDirs(scratch).isEmpty() }

        val noticesAfterAbort = notices.toList()
        install.release(InstallOutcome.Success())

        assertTrue("a stale outcome after a new run writes nothing: ${history.marks}", history.marks.isEmpty())
        assertEquals("a stale outcome after a new run posts nothing new", noticesAfterAbort, notices)
        assertFalse(vm.reinstallActive)
    }

    @Test fun `deleting the reinstalling entry tears the episode down`() {
        val storeDir = fakeStoreDir()
        val stored = File(storeDir, "clone.apk").apply { writeBytes(byteArrayOf(1)) }
        val scratch = java.nio.file.Files.createTempDirectory("reinstall-delete").toFile()
        val entry = reinstallEntry(artifactFile = "clone.apk")
        val history = ListingHistory(listOf(entry))
        val installed = MutableInstalled(mutableSetOf("com.foo", "com.foo2"))
        val install = HoldingInstall()
        val vm = vm(install = install, output = FakeStoredOutput(storeDir), installed = installed, history = history, scratchRoot = scratch)
        val notices = mutableListOf<HistoryNotice>()
        vm.onHistoryMessage = { notices += it }

        vm.reinstall(entry)
        install.release(InstallOutcome.PendingUserAction(null))
        vm.markReinstallSenderConsumed()
        assertTrue(vm.reinstallActive)
        assertEquals(1, reinstallWorkDirs(scratch).size)

        vm.deleteHistoryEntries(setOf("com.foo2"))

        assertFalse("deleting the reinstalling entry clears the flag", vm.reinstallActive)
        assertNull(vm.inFlightPackage)
        assertNull(vm.inFlightWorkDir)
        assertNull("the pending sender is cleared", vm.pendingReinstallSender)
        assertFalse("the sender-consumed bookkeeping is cleared", vm.reinstallSenderConsumed)
        assertEquals("the adapter session is canceled", 1, install.cancelCount)
        awaitTrue(2_000) { reinstallWorkDirs(scratch).isEmpty() && history.entries.isEmpty() && !stored.exists() }

        val noticesAfterDelete = notices.toList()
        install.release(InstallOutcome.Success())

        assertTrue("a stale outcome after deletion writes nothing: ${history.marks}", history.marks.isEmpty())
        assertEquals("a stale outcome after deletion posts no notice", noticesAfterDelete, notices)
        assertEquals("no new session is claimed", 1, install.claims)
        assertFalse(vm.reinstallActive)
    }

    // --- v1.7 Task 1: launch state + debounced open ---

    @Test fun `open delivers the launch intent once and a double tap is debounced`() {
        val fake = FakeInstalled(installedPackages = setOf("com.foo2"), launchablePackages = setOf("com.foo2"))
        val vm = vm(installed = fake)
        val deliveries = mutableListOf<String>()
        vm.onOpenRequested = { pkg, _ -> deliveries += pkg }
        vm.pickSource()
        vm.submit("com.foo2", "Photos 2", keepOriginalLabel = false)
        vm.refreshCloneLaunchState()
        assertEquals("the done episode must be launchable", CloneLaunchState.LAUNCHABLE, vm.cloneLaunchState)

        vm.openClone()
        vm.openClone() // double tap while the first open is still latched

        assertEquals("exactly one launch per guard cycle", 1, deliveries.size)
        assertTrue("the guard must latch the package", vm.openInFlight)

        vm.refreshCloneLaunchState() // re-arms: bumps the epoch, clears the guard, republishes
        vm.openClone()

        assertEquals("a re-armed control delivers again", 2, deliveries.size)
    }

    @Test fun `an interleaved open sync open stays debounced`() {
        val io = QueuingDispatcher()
        val fake = FakeInstalled(installedPackages = setOf("com.foo2"), launchablePackages = setOf("com.foo2"))
        val vm = vm(installed = fake, ioDispatcher = io)
        val deliveries = mutableListOf<String>()
        vm.onOpenRequested = { pkg, _ -> deliveries += pkg }
        vm.pickSource()
        io.flushAll() // init sweep + history load + FilePicked land
        vm.submit("com.foo2", "Photos 2", keepOriginalLabel = false)
        io.flushAll() // the Succeeded refresh publishes LAUNCHABLE
        assertEquals(CloneLaunchState.LAUNCHABLE, vm.cloneLaunchState)

        vm.openClone() // #1 latches against epoch E, its hop queues
        vm.refreshCloneLaunchState() // bumps to E+1, clears the guard, hop queues
        vm.openClone() // #2 latches against E+1, its hop queues
        io.flushAll() // queue order: open #1, refresh, open #2

        assertEquals("the stale open hop must not deliver", 1, deliveries.size)
        assertTrue("the newest open stays latched", vm.openInFlight)
        assertEquals(setOf("com.foo2"), vm.openInFlightPackages)
        assertEquals("the refresh hop publishes", CloneLaunchState.LAUNCHABLE, vm.cloneLaunchState)
    }

    @Test fun `open is a no-op and the done state reports installed unlaunchable when no launcher exists`() {
        val fake = FakeInstalled(installedPackages = setOf("com.foo2")) // installed, no launcher
        val vm = vm(installed = fake)
        val deliveries = mutableListOf<String>()
        vm.onOpenRequested = { pkg, _ -> deliveries += pkg }
        vm.pickSource()
        vm.submit("com.foo2", "Photos 2", keepOriginalLabel = false)
        vm.refreshCloneLaunchState()

        assertEquals("facts without a launcher are unlaunchable", CloneLaunchState.INSTALLED_UNLAUNCHABLE, vm.cloneLaunchState)
        assertFalse("the null resolve must not latch the guard", vm.openInFlight)

        vm.openClone()

        assertEquals("a blocked open never delivers", 0, deliveries.size)
        assertFalse(vm.openInFlight)
    }

    @Test fun `refresh after an external uninstall reports absent`() {
        val installed = mutableSetOf("com.foo2")
        val launchable = mutableSetOf("com.foo2")
        val vm = vm(installed = FakeInstalled(installedPackages = installed, launchablePackages = launchable))
        val deliveries = mutableListOf<String>()
        vm.onOpenRequested = { pkg, _ -> deliveries += pkg }
        vm.pickSource()
        vm.submit("com.foo2", "Photos 2", keepOriginalLabel = false)
        vm.refreshCloneLaunchState()
        assertEquals(CloneLaunchState.LAUNCHABLE, vm.cloneLaunchState)

        installed.clear()
        launchable.clear() // the clone vanished while the app was backgrounded
        vm.refreshCloneLaunchState()

        assertEquals("a vanished clone reports absent", CloneLaunchState.ABSENT, vm.cloneLaunchState)
        vm.openClone()
        assertEquals("an absent clone never delivers", 0, deliveries.size)
    }

    @Test fun `a failed open launch re-arms the control and re-syncs`() {
        val installed = mutableSetOf("com.foo2")
        val launchable = mutableSetOf("com.foo2")
        val vm = vm(installed = FakeInstalled(installedPackages = installed, launchablePackages = launchable))
        val deliveries = mutableListOf<String>()
        vm.onOpenRequested = { pkg, _ -> deliveries += pkg }
        vm.pickSource()
        vm.submit("com.foo2", "Photos 2", keepOriginalLabel = false)
        vm.openClone()
        assertEquals(1, deliveries.size)
        assertTrue(vm.openInFlight)

        launchable.clear() // the launch screen is gone; the package stays installed
        vm.onOpenLaunchFailed("com.foo2")

        assertFalse("the failure must re-arm the guard", vm.openInFlight)
        assertEquals("the failure re-syncs against PackageManager", CloneLaunchState.INSTALLED_UNLAUNCHABLE, vm.cloneLaunchState)
    }

    @Test fun `a failed history open never overwrites the result launch state`() {
        val fake = FakeInstalled(
            installedPackages = setOf("com.foo2", "com.other"),
            launchablePackages = setOf("com.foo2", "com.other"),
        )
        val vm = vm(installed = fake)
        val deliveries = mutableListOf<String>()
        vm.onOpenRequested = { pkg, _ -> deliveries += pkg }
        vm.pickSource()
        vm.submit("com.foo2", "Photos 2", keepOriginalLabel = false)
        assertEquals(CloneLaunchState.LAUNCHABLE, vm.cloneLaunchState)

        vm.openClone("com.other")
        assertEquals(listOf("com.other"), deliveries)
        assertTrue(vm.openInFlight)

        vm.onOpenLaunchFailed("com.other")

        assertFalse("the history guard is cleared", vm.openInFlight)
        assertEquals("the result episode keeps its launch state", CloneLaunchState.LAUNCHABLE, vm.cloneLaunchState)
    }

    @Test fun `an explicit history open delivers that package even when no episode is active`() {
        val fake = FakeInstalled(launchablePackages = setOf("com.other"))
        val vm = vm(installed = fake)
        val deliveries = mutableListOf<Pair<String, Any>>()
        vm.onOpenRequested = { pkg, intent -> deliveries += pkg to intent }

        vm.openClone("com.other")

        assertEquals(listOf("com.other" to "intent:com.other"), deliveries)
        assertTrue(vm.openInFlight)
    }

    @Test fun `two different history opens back to back both deliver`() {
        val io = QueuingDispatcher()
        val fake = FakeInstalled(launchablePackages = setOf("com.other1", "com.other2"))
        val vm = vm(installed = fake, ioDispatcher = io)
        val deliveries = mutableListOf<String>()
        vm.onOpenRequested = { pkg, _ -> deliveries += pkg }

        vm.openClone("com.other1") // hop queued while epoch E is current
        vm.openClone("com.other2") // a distinct package must not be blocked
        io.flushAll()

        assertEquals("both hops land against the unbumped epoch", listOf("com.other1", "com.other2"), deliveries)
        assertEquals(setOf("com.other1", "com.other2"), vm.openInFlightPackages)
    }

    @Test fun `an open in flight dies when its episode ends`() {
        val io = QueuingDispatcher()
        val fake = FakeInstalled(installedPackages = setOf("com.foo2"), launchablePackages = setOf("com.foo2"))
        val vm = vm(installed = fake, ioDispatcher = io)
        val deliveries = mutableListOf<String>()
        vm.onOpenRequested = { pkg, _ -> deliveries += pkg }
        vm.pickSource()
        io.flushAll()
        vm.submit("com.foo2", "Photos 2", keepOriginalLabel = false)
        io.flushAll()
        assertEquals(CloneLaunchState.LAUNCHABLE, vm.cloneLaunchState)

        vm.openClone() // hop queued against epoch E
        vm.cancel() // the episode hook resets and invalidates the pending open
        assertEquals("cancel resets the launch state", CloneLaunchState.UNKNOWN, vm.cloneLaunchState)
        assertFalse(vm.openInFlight)

        vm.pickSource()
        io.flushAll() // FilePicked lands (SourceReady) while A's hop dies stale
        vm.submit("com.foo2", "Photos 2", keepOriginalLabel = false)
        io.flushAll() // drain: A's stale hop + episode B's refresh

        assertEquals("the dead episode must never deliver", 0, deliveries.size)
        assertFalse("the guard must be free", vm.openInFlight)
    }

    @Test fun `a new clone episode never inherits the previous launch state`() {
        val io = QueuingDispatcher()
        val installed = mutableSetOf("com.foo2") // com.foo3 stays absent
        val launchable = mutableSetOf("com.foo2")
        val fake = FakeInstalled(installedPackages = installed, launchablePackages = launchable)
        val vm = vm(installed = fake, ioDispatcher = io)
        val deliveries = mutableListOf<String>()
        vm.onOpenRequested = { pkg, _ -> deliveries += pkg }
        vm.pickSource()
        io.flushAll()
        vm.submit("com.foo2", "Photos 2", keepOriginalLabel = false)
        io.flushAll()
        assertEquals("episode A is launchable", CloneLaunchState.LAUNCHABLE, vm.cloneLaunchState)

        vm.cancel()
        assertEquals("cancel resets to unknown", CloneLaunchState.UNKNOWN, vm.cloneLaunchState)
        vm.pickSource()
        io.flushAll() // FilePicked lands
        vm.submit("com.foo3", "Photos 3", keepOriginalLabel = false) // lands Done, queues the Succeeded refresh

        assertEquals("the new episode starts unknown, never A's state", CloneLaunchState.UNKNOWN, vm.cloneLaunchState)
        vm.openClone()
        assertEquals("a gated open must not deliver", 0, deliveries.size)

        io.flushAll() // the pending refresh resolves against the absent package
        assertEquals("the refresh reports the new package absent", CloneLaunchState.ABSENT, vm.cloneLaunchState)
    }

    @Test fun `an install completion refreshes the launch state`() {
        val installed = mutableSetOf("com.foo", "com.foo2")
        val launchable = mutableSetOf<String>() // no launch screen yet
        val fake = FakeInstalled(installedPackages = installed, launchablePackages = launchable)
        val vm = vm(installed = fake)
        assertEquals("a fresh view model starts unknown", CloneLaunchState.UNKNOWN, vm.cloneLaunchState)
        vm.pickSource()
        vm.submit("com.foo2", "Photos 2", keepOriginalLabel = false)
        assertEquals("the done landing reports the installed clone unlaunchable", CloneLaunchState.INSTALLED_UNLAUNCHABLE, vm.cloneLaunchState)

        launchable += "com.foo2" // the platform now offers a launch screen
        vm.install()

        assertEquals("the install completion refreshes the launch state", CloneLaunchState.LAUNCHABLE, vm.cloneLaunchState)
    }

    // --- v1.7 Task 3: history reinstall success notice ---

    @Test fun `a successful reinstall posts a can open notice`() {
        val storeDir = fakeStoreDir()
        File(storeDir, "clone.apk").writeBytes(byteArrayOf(1))
        val entry = reinstallEntry(artifactFile = "clone.apk")
        val launchVm = vm(
            install = CapturingInstall(),
            output = FakeStoredOutput(storeDir),
            installed = FakeInstalled(
                installedPackages = setOf("com.foo2"),
                launchablePackages = setOf("com.foo2"),
            ),
            history = ListingHistory(listOf(entry)),
        )
        val launchNotices = mutableListOf<HistoryNotice>()
        launchVm.onHistoryMessage = { launchNotices += it }

        launchVm.reinstall(entry)

        assertTrue(
            "the existing start notice still posts: $launchNotices",
            launchNotices.any { it == HistoryNotice.ReinstallStarted },
        )
        assertEquals(
            "a launchable clone offers the open action: $launchNotices",
            HistoryNotice.ReinstallSucceeded("com.foo2", canOpen = true),
            launchNotices.filterIsInstance<HistoryNotice.ReinstallSucceeded>().single(),
        )

        val plainVm = vm(
            install = CapturingInstall(),
            output = FakeStoredOutput(storeDir),
            installed = FakeInstalled(installedPackages = setOf("com.foo2")), // installed, no launcher
            history = ListingHistory(listOf(entry)),
        )
        val plainNotices = mutableListOf<HistoryNotice>()
        plainVm.onHistoryMessage = { plainNotices += it }

        plainVm.reinstall(entry)

        assertEquals(
            "an unlaunchable clone posts canOpen false: $plainNotices",
            HistoryNotice.ReinstallSucceeded("com.foo2", canOpen = false),
            plainNotices.filterIsInstance<HistoryNotice.ReinstallSucceeded>().single(),
        )
    }

    @Test fun `a failed reinstall posts ReinstallStarted then ReinstallFailed and never ReinstallSucceeded`() {
        val storeDir = fakeStoreDir()
        File(storeDir, "clone.apk").writeBytes(byteArrayOf(1))
        val entry = reinstallEntry(artifactFile = "clone.apk")
        val vm = vm(
            install = CapturingInstall(InstallOutcome.Failed(ErrorCode.INSTALL_SESSION_FAILED)),
            output = FakeStoredOutput(storeDir),
            installed = FakeInstalled(installedPackages = setOf("com.foo")), // the clone is absent
            history = ListingHistory(listOf(entry)),
        )
        val notices = mutableListOf<HistoryNotice>()
        vm.onHistoryMessage = { notices += it }

        vm.reinstall(entry)

        assertEquals(
            "started then failed, in order: $notices",
            listOf(
                HistoryNotice.ReinstallStarted,
                HistoryNotice.ReinstallFailed(ErrorCode.INSTALL_SESSION_FAILED),
            ),
            notices,
        )
        assertTrue("a failed reinstall never posts success", notices.none { it is HistoryNotice.ReinstallSucceeded })
    }

    @Test fun `reinstall success preserves the active query and sort`() {
        val storeDir = fakeStoreDir()
        File(storeDir, "clone.apk").writeBytes(byteArrayOf(1))
        val entry = reinstallEntry(artifactFile = "clone.apk") // Photos 2
        val other = reinstallEntry(clone = "com.foo3", artifactFile = "two.apk")
            .copy(originalLabel = "Music", labelLiteral = "Music 2")
        val history = ListingHistory(listOf(entry, other))
        val vm = vm(
            install = CapturingInstall(),
            output = FakeStoredOutput(storeDir),
            installed = FakeInstalled(installedPackages = setOf("com.foo2", "com.foo3")),
            history = history,
        )
        val notices = mutableListOf<HistoryNotice>()
        vm.onHistoryMessage = { notices += it }
        vm.loadHistory()
        awaitTrue(2_000) { vm.historyRows.size == 2 }
        vm.setHistoryQuery("photos")
        vm.setHistorySort(HistorySort.NameAz)
        assertEquals(listOf("com.foo2"), vm.historyRows.map { it.entry.clonePackage })

        vm.reinstall(entry)

        assertTrue(
            "the success notice must post: $notices",
            notices.any { it is HistoryNotice.ReinstallSucceeded },
        )
        assertEquals("the query survives the success reload", "photos", vm.historyQuery)
        assertEquals("the sort survives the success reload", HistorySort.NameAz, vm.historySort)
        awaitTrue(2_000) { vm.historyRows.map { it.entry.clonePackage } == listOf("com.foo2") }
    }

    private fun CloneArtifact.outermost(): File = when (this) {
        is CloneArtifact.SingleApk -> file
        is CloneArtifact.ApksArchive -> file
    }
}
