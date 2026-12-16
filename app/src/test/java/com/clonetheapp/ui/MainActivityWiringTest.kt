package com.clonetheapp.ui

import android.view.View
import com.clonetheapp.adapters.AppEntry
import com.clonetheapp.adapters.CloneHistoryStore
import com.clonetheapp.adapters.ExportOutcome
import com.clonetheapp.adapters.HistoryEntry
import com.clonetheapp.adapters.HistoryStatus
import com.clonetheapp.adapters.HistoryStore
import com.clonetheapp.adapters.InstallAdapter
import com.clonetheapp.adapters.InstallIntent
import com.clonetheapp.adapters.InstallOutcome
import com.clonetheapp.adapters.InstalledAppsAdapter
import com.clonetheapp.adapters.OutputStore
import com.clonetheapp.adapters.PickDelivery
import com.clonetheapp.adapters.SafAdapter
import com.clonetheapp.core.container.CloneArtifact
import com.clonetheapp.core.error.CloneException
import com.clonetheapp.core.error.ErrorCode
import com.clonetheapp.core.pipeline.CloneSpec
import com.clonetheapp.core.pipeline.PipelineEvent
import com.clonetheapp.domain.CloneState
import com.clonetheapp.domain.PackageNameValidator
import com.clonetheapp.domain.SourceSummary
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * B1 (bug hunt): a recreated Activity must retain the live ViewModel and rebind
 * every platform seam to the new Activity; each pipeline run gets its own
 * scratch directory so overlapping runs can never overwrite staged members.
 *
 * Round 2 fixes: A1 split members are published outside the run scratch and
 * released when Done exits; A2 the source binding lives in the retained VM;
 * A11 stale run scratch is swept at VM init; A10 the reconciled install is
 * visible in the Done rendering input.
 */
class MainActivityWiringTest {

    private companion object {
        val summary = SourceSummary("com.foo", "Photos", resolvedLabel = "Photos")
        val firstRun = CloneArtifact.SingleApk(File("/fake/first.apk"))
        val secondRun = CloneArtifact.SingleApk(File("/fake/second.apk"))
        val stagedPick = File("/fake/photos.apk")
    }

    private class FakeSaf : SafAdapter {
        override fun openApk() = Unit

        override fun onPicked(uri: Any?, onPicked: (PickDelivery) -> Unit, onError: (CloneException) -> Unit) =
            onPicked(PickDelivery(summary, stagedPick, displayName = "Photos"))
    }

    private class FakeInstalled : InstalledAppsAdapter {
        override fun listInstalled() = listOf(AppEntry("Photos", "com.foo", isSplit = false, versionName = "1.0"))
    }

    private class FakeInstall : InstallAdapter {
        override fun install(
            members: List<File>,
            clonePackage: String,
            intent: InstallIntent,
            onResult: (InstallOutcome) -> Unit,
        ) = onResult(InstallOutcome.Success())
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

    private class QueuingDispatcher : kotlinx.coroutines.CoroutineDispatcher() {
        private val queue = ArrayDeque<Runnable>()
        override fun dispatch(context: kotlin.coroutines.CoroutineContext, block: Runnable) {
            queue += block
        }

        fun flush() {
            while (queue.isNotEmpty()) queue.removeFirst().run()
        }
    }

    private fun newVm(
        run: suspend (CloneSpec, CloneSourceBinding?, (String, Int) -> Unit, (PipelineEvent) -> Unit) -> CloneArtifact,
        scratchRoot: File? = null,
        durableRoot: File? = null,
        releaseArtifact: (CloneArtifact) -> Unit = {},
        io: kotlinx.coroutines.CoroutineDispatcher = Dispatchers.Unconfined,
        history: HistoryStore = CloneHistoryStore(File.createTempFile("clone-history", ".json")),
    ) = CloneViewModel(
        saf = FakeSaf(),
        installedApps = FakeInstalled(),
        installAdapter = FakeInstall(),
        output = fakeOutput,
        runPipeline = run,
        ioDispatcher = io,
        scope = CoroutineScope(Dispatchers.Unconfined),
        releaseArtifact = releaseArtifact,
        scratchRoot = scratchRoot,
        durableRoot = durableRoot,
        history = history,
    )

    private fun CloneViewModel.pickSource() {
        pickApkFile()
        onPickDelivered("content://setup")
    }

    @Test
    fun `every run allocates its own scratch directory`() {
        val cache = Files.createTempDirectory("run-scratch").toFile()
        val first = newRunDir(cache)
        val second = newRunDir(cache)
        assertNotEquals("two runs must not share a scratch dir", first, second)
        assertTrue("scratch dirs live under the cache dir", first.path.startsWith(cache.path))
    }

    @Test
    fun `retained vm keeps the live run and rebinds to the new sink`() {
        val gate = CompletableDeferred<CloneArtifact>()
        var rebindRuns = 0
        val vm = newVm(run = { _, _, _, _ -> gate.await() })
        var oldSinkCalls = 0
        vm.onUpdate = { oldSinkCalls++ }
        vm.pickSource()
        vm.submit("com.foo2", "Photos 2", keepOriginalLabel = false)
        assertTrue("the run must be live before the recreation", vm.state is CloneState.Running || vm.state is CloneState.FormConfirmed)
        val callsBeforeRecreate = oldSinkCalls

        // Simulated configuration change: the SAME VM instance is retained, and the
        // shell rebinds every seam to the new Activity's instances + new sinks.
        vm.rebind(FakeSaf(), fakeOutput) { _, _, _, _ ->
            rebindRuns++
            secondRun
        }
        val newSink = mutableListOf<CloneState>()
        vm.onUpdate = { newSink += vm.state }

        gate.complete(firstRun) // the pre-recreation run finishes after the rebind
        assertEquals("the live run survives the recreation", CloneState.Done(firstRun, null), vm.state)
        assertEquals(CloneState.Done(firstRun, null), newSink.last())
        assertEquals("the destroyed Activity's sink must stop receiving updates", callsBeforeRecreate, oldSinkCalls)

        vm.cancel()
        vm.pickSource()
        vm.submit("com.foo2", "Photos 2", keepOriginalLabel = false)
        assertEquals("a post-rebind run uses the new Activity's pipeline seam", CloneState.Done(secondRun, null), vm.state)
        assertEquals(1, rebindRuns)
    }

    // --- A1: split members must outlive the per-run scratch ---

    @Test
    fun `split members are published outside the run scratch and survive its deletion`() {
        val scratch = Files.createTempDirectory("publish-scratch").toFile()
        val base = File(scratch, "signed-0.apk").apply { writeText("base") }
        val split = File(scratch, "signed-1.apk").apply { writeText("split") }
        val outDir = Files.createTempDirectory("publish-out").toFile()
        val outer = File(outDir, "Photos.apks").apply { writeText("archive") }
        val durableDir = File(outDir, APKS_MEMBERS_PREFIX + "run1")

        val published = publishDurableArtifact(CloneArtifact.ApksArchive(outer, listOf(base, split)), durableDir)
        scratch.deleteRecursively() // the run finally

        val members = (published as CloneArtifact.ApksArchive).members
        assertEquals("durable copies carry the signed bytes", listOf("base", "split"), members.map { it.readText() })
        assertTrue("no installable member may stay in the deleted scratch", members.none { it.path.startsWith(scratch.path) })
        assertTrue("the members must live under the durable dir", members.all { it.parentFile == durableDir })
        assertEquals("the outer archive stays the pipeline's published file", outer, published.file)

        deleteDurableMembers(published)
        assertFalse("Done exit releases the durable member dir", durableDir.exists())
        assertTrue("the outer artifact is not a durable-members casualty", outer.exists())
    }

    @Test
    fun `single apk artifact is published unchanged`() {
        val apk = File("/fake/clones/Photos.apk")
        assertEquals(CloneArtifact.SingleApk(apk), publishDurableArtifact(CloneArtifact.SingleApk(apk), File("/unused")))
    }

    @Test
    fun `durable publish failure is a typed storage failure`() {
        val blocker = Files.createTempFile("durable-blocker", ".bin").toFile()
        val member = Files.createTempFile("durable-src", ".apk").toFile().apply { writeText("base") }
        val archive = CloneArtifact.ApksArchive(File("/fake/out.apks"), listOf(member))
        val failure = runCatching { publishDurableArtifact(archive, File(blocker, "members")) }.exceptionOrNull()
        assertTrue("a failed member publish must be typed, never a raw IOException", failure is CloneException)
        assertEquals(ErrorCode.OUTPUT_WRITE_FAILED, (failure as CloneException).code)
    }

    @Test
    fun `mid copy failure leaves no partial durable dir`() {
        val root = Files.createTempDirectory("durable-partial").toFile()
        val durable = File(root, APKS_MEMBERS_PREFIX + "run")
        val copyable = File(root, "copyable.apk").apply { writeText("base") }
        val missing = File(root, "missing.apk") // never created: copyTo throws mid-batch
        val archive = CloneArtifact.ApksArchive(File(root, "out.apks"), listOf(copyable, missing))

        val failure = runCatching { publishDurableArtifact(archive, durable) }.exceptionOrNull()

        assertTrue(failure is CloneException)
        assertEquals(ErrorCode.OUTPUT_WRITE_FAILED, (failure as CloneException).code)
        assertFalse("R3-8: a mid-copy failure must not leave a partial member dir", durable.exists())
    }

    @Test
    fun `durable copies are deleted when the done screen exits`() {
        val outDir = Files.createTempDirectory("done-release").toFile()
        val durable = File(outDir, APKS_MEMBERS_PREFIX + "run").apply { mkdirs() }
        val base = File(durable, "base.apk").apply { writeText("b") }
        val archive = CloneArtifact.ApksArchive(File(outDir, "Photos.apks").apply { writeText("a") }, listOf(base))
        val vm = newVm({ _, _, _, _ -> archive }, releaseArtifact = ::deleteDurableMembers)
        vm.pickSource()
        vm.submit("com.foo2", "Photos 2", keepOriginalLabel = false)
        assertTrue(vm.state is CloneState.Done)
        assertTrue("durable members live until Done exits", base.exists())

        vm.cancel()
        assertFalse("Done exit must release the durable members", durable.exists())
    }

    // --- A2: the picked source binding lives in the retained VM ---

    @Test
    fun `picked source binding survives recreation and drives the next run`() {
        val bindings = mutableListOf<CloneSourceBinding?>()
        val vm = newVm({ _, binding, _, _ -> bindings += binding; firstRun })
        vm.pickSource() // FakeSaf delivers its own staged file

        // Simulated recreation: the retained VM is rebound to new Activity seams.
        // No Activity field carries the source; the binding must already be in the VM.
        vm.rebind(FakeSaf(), fakeOutput) { _, binding, _, _ ->
            bindings += binding
            secondRun
        }
        vm.submit("com.foo2", "Photos 2", keepOriginalLabel = false)

        val binding = bindings.single() ?: error("the run must receive the retained source binding")
        assertEquals("the retained binding carries the delivered staged file", stagedPick, binding.file)
        assertEquals(null, binding.installedPackage)
    }

    @Test
    fun `installed app choice binds the package identity in the vm`() {
        val bindings = mutableListOf<CloneSourceBinding?>()
        val vm = newVm({ _, binding, _, _ -> bindings += binding; firstRun })
        vm.chooseInstalled(AppEntry("Photos", "com.foo", isSplit = false, versionName = "1.0"))
        vm.submit("com.foo2", "Photos 2", keepOriginalLabel = false)
        val binding = bindings.single()!!
        assertEquals("com.foo", binding.installedPackage)
        assertEquals(null, binding.file)
    }

    // --- A11: stale run scratch is swept at startup ---

    @Test
    fun `startup sweep removes stale run dirs and keeps live plus unrelated dirs`() {
        val cache = Files.createTempDirectory("run-sweep").toFile()
        val stale = File(cache, "pipeline-run-stale").apply {
            mkdirs()
            File(this, "leftover").writeText("x")
            setLastModified(System.currentTimeMillis() - 2 * STALE_RUN_DIR_AGE_MS)
        }
        val staleMembers = File(cache, APKS_MEMBERS_PREFIX + "old").apply {
            mkdirs()
            setLastModified(System.currentTimeMillis() - 2 * STALE_RUN_DIR_AGE_MS)
        }
        // The pre-B1 fixed name from t5-b1a-residual-run.txt.
        val legacy = File(cache, "pipeline-run").apply {
            mkdirs()
            setLastModified(System.currentTimeMillis() - 2 * STALE_RUN_DIR_AGE_MS)
        }
        val live = newRunDir(cache)
        val unrelated = File(cache, "picks").apply { mkdirs() }

        val removed = sweepStaleRunDirs(cache, System.currentTimeMillis())

        assertEquals("only the stale run-owned dirs are swept", 3, removed)
        assertFalse(stale.exists())
        assertFalse(staleMembers.exists())
        assertFalse("the legacy fixed-name scratch is swept too", legacy.exists())
        assertTrue("a dir owned by the current process is never swept", live.exists())
        assertTrue("unrelated cache dirs are never touched", unrelated.exists())
    }

    @Test
    fun `vm construction never sweeps on the main thread and the queued sweep still runs`() {
        val cache = Files.createTempDirectory("vm-sweep").toFile()
        val stale = File(cache, "pipeline-run-dead").apply {
            mkdirs()
            setLastModified(System.currentTimeMillis() - 2 * STALE_RUN_DIR_AGE_MS)
        }
        val io = QueuingDispatcher()
        newVm({ _, _, _, _ -> firstRun }, scratchRoot = cache, io = io)
        assertTrue("R3-7: construction (onCreate) must not do disk work", stale.exists())
        io.flush()
        assertFalse("R3-7: the sweep still happens, just off main", stale.exists())
    }

    @Test
    fun `vm init sweeps a stale durable member batch`() {
        val durable = Files.createTempDirectory("vm-durable-sweep").toFile()
        val stale = File(durable, APKS_MEMBERS_PREFIX + "dead").apply {
            mkdirs()
            setLastModified(System.currentTimeMillis() - 2 * STALE_RUN_DIR_AGE_MS)
        }
        val io = QueuingDispatcher()
        newVm({ _, _, _, _ -> firstRun }, durableRoot = durable, io = io)
        io.flush()
        assertFalse("A11: a dead process's durable batch is never live", stale.exists())
    }

    @Test
    fun `durable member batches are rooted under cache and never the user store`() {
        val cache = Files.createTempDirectory("durable-root").toFile()
        val durable = newDurableDir(cache)
        assertEquals("R3-10: the member root lives in cacheDir", cache, durable.parentFile)
        assertTrue(durable.name.startsWith(APKS_MEMBERS_PREFIX))
        assertNotEquals("each run gets its own batch", durable.name, newDurableDir(cache).name)
    }

    @Test
    fun `done renders the install blocker and the storage failure side by side`() {
        assertEquals(
            "R3-6: neither blocker may hide the other",
            ErrorCode.INSTALL_SESSION_FAILED to ErrorCode.OUTPUT_WRITE_FAILED,
            doneBlockCodes(ErrorCode.INSTALL_SESSION_FAILED, ErrorCode.OUTPUT_WRITE_FAILED),
        )
        assertEquals(null to ErrorCode.OUTPUT_WRITE_FAILED, doneBlockCodes(null, ErrorCode.OUTPUT_WRITE_FAILED))
        assertEquals(ErrorCode.INSTALL_SESSION_FAILED to null, doneBlockCodes(ErrorCode.INSTALL_SESSION_FAILED, null))
        assertEquals(null to null, doneBlockCodes(null, null))
    }

    // --- A10: the reconciled install is visible in the Done rendering input ---

    // --- Task 9: home mode, D1 back priority, no-IME expand, refresh ---

    @Test
    fun `home mode maps chip ids`() {
        assertEquals(HomeMode.Apps, homeMode(com.clonetheapp.R.id.chip_mode_apps))
        assertEquals(HomeMode.Files, homeMode(com.clonetheapp.R.id.chip_mode_files))
        assertEquals("unknown chip falls back to apps", HomeMode.Apps, homeMode(0))
    }

    @Test
    fun `back press priority is history then picker back`() {
        assertEquals(
            HomeBackAction.HistoryBack,
            homeBackAction(historyShown = true, homeScreen = HomeScreen.PICKER),
        )
        assertEquals(
            HomeBackAction.HistoryBack,
            homeBackAction(historyShown = true, homeScreen = HomeScreen.LANDING),
        )
        assertEquals(
            HomeBackAction.PickerBack,
            homeBackAction(historyShown = false, homeScreen = HomeScreen.PICKER),
        )
        assertEquals(
            HomeBackAction.Default,
            homeBackAction(historyShown = false, homeScreen = HomeScreen.LANDING),
        )
        assertEquals(
            HomeBackAction.SettingsBack,
            homeBackAction(historyShown = false, homeScreen = HomeScreen.SETTINGS),
        )
        assertEquals(
            HomeBackAction.HistoryBack,
            homeBackAction(historyShown = true, homeScreen = HomeScreen.SETTINGS),
        )
    }

    private class MutableInstalled(var entries: List<AppEntry>) : InstalledAppsAdapter {
        override fun listInstalled(): List<AppEntry> = entries
    }

    @Test
    fun `refresh preserves query and picks up apps installed while backgrounded`() {
        val installed = MutableInstalled(listOf(AppEntry("Coffee", "com.coffee", false, "1.0")))
        val vm = CloneViewModel(
            saf = FakeSaf(),
            installedApps = installed,
            installAdapter = FakeInstall(),
            output = fakeOutput,
            runPipeline = { _, _, _, _ -> firstRun },
            scope = CoroutineScope(Dispatchers.Unconfined),
        )
        val before = AppPickerModel(vm.launchablePackages()).apply { query = "cof" }
        assertEquals(listOf("com.coffee"), before.visible().map { it.packageName })
        // An app installed while backgrounded appears on the next query.
        installed.entries = installed.entries + AppEntry("Coffee filters", "com.coffee.filters", false, "2.0")
        val refreshed = refreshedHomeModel(before, vm.launchablePackages())
        assertEquals("refresh preserves the current query", "cof", refreshed.query)
        assertEquals(
            "stale-list regression: newly installed match appears on return",
            listOf("com.coffee", "com.coffee.filters"),
            refreshed.visible().map { it.packageName },
        )
        assertEquals("com.coffee.filters", refreshed.select(1)?.packageName)
    }

    // --- v1.6 Task 2: landing screen wiring ---

    private fun mainActivitySource(): String = sequenceOf(
        File("src/main/java/com/clonetheapp/ui/MainActivity.kt"),
        File("app/src/main/java/com/clonetheapp/ui/MainActivity.kt"),
    ).first { it.isFile }.readText()

    private fun sourceBlock(source: String, signature: String): String {
        val start = source.indexOf(signature)
        assertTrue("MainActivity missing $signature", start >= 0)
        val rest = source.substring(start + signature.length)
        val end = Regex("""\n    (?:private |override |internal |@Suppress)|\n\}""").find(rest)?.range?.first
            ?: rest.length
        return rest.take(end)
    }

    @Test
    fun `home screen maps landing picker and settings layouts`() {
        assertEquals(com.clonetheapp.R.layout.screen_home, homeScreenLayout(HomeScreen.LANDING))
        assertEquals(com.clonetheapp.R.layout.screen_picker, homeScreenLayout(HomeScreen.PICKER))
        assertEquals(com.clonetheapp.R.layout.screen_settings, homeScreenLayout(HomeScreen.SETTINGS))
    }

    @Test
    fun `on resume refresh gate covers landing and picker`() {
        assertTrue(homeRefreshActive(com.clonetheapp.R.layout.screen_home))
        assertTrue(homeRefreshActive(com.clonetheapp.R.layout.screen_picker))
        assertFalse(homeRefreshActive(com.clonetheapp.R.layout.screen_form))
        assertFalse(homeRefreshActive(com.clonetheapp.R.layout.screen_history))
        val source = mainActivitySource()
        val onResume = sourceBlock(source, "override fun onResume()")
        assertTrue("onResume must gate on homeRefreshActive", onResume.contains("homeRefreshActive(currentScreen)"))
        val refresh = sourceBlock(source, "private fun refreshHomeApps()")
        assertTrue("refreshHomeApps bail must use the widened gate", refresh.contains("homeRefreshActive(currentScreen)"))
    }

    @Test
    fun `picker wiring preserves mode query and adapter and removes search view`() {
        val source = mainActivitySource()
        val wirePicker = sourceBlock(source, "private fun wirePicker()")
        // Scope addition: no back arrow on a dock screen; the dock is the chrome.
        assertFalse("the picker toolbar must not wire a back icon",
            wirePicker.contains("R.id.toolbar_picker"))
        assertTrue("picker re-entry applies the remembered mode", wirePicker.contains("applyHomeMode(selectedHomeMode)"))
        assertFalse("picker re-entry must not hard-reset the mode to apps",
            wirePicker.contains("applyHomeMode(HomeMode.Apps)"))
        assertTrue("picker seeds the search field from the home model query",
            wirePicker.contains("txt_search_picker") && wirePicker.contains("homeModel?.query"))
        assertTrue("picker TextWatcher feeds the existing home model query", wirePicker.contains("model.query ="))
        assertTrue("picker reuses the held adapter (icon cache survives swaps)",
            wirePicker.contains("homeAdapter ?:"))
        assertTrue("picker wires the file cards to the SAF pick",
            wirePicker.contains("R.id.card_apk") && wirePicker.contains("vm.pickApkFile()"))
        assertTrue("render dispatches the picker screen", source.contains("R.layout.screen_picker -> Unit"))
        assertTrue("wire dispatches the picker screen", source.contains("R.layout.screen_picker -> wirePicker()"))
        assertTrue("back callback enablement covers picker and settings screens",
            source.contains(
                "homeBack.isEnabled = screen == R.layout.screen_picker || " +
                    "screen == R.layout.screen_settings",
            ))
        for (dead in listOf(
            "SearchView", "search_view_home", "search_bar_home",
            "searchVisible", "searchBarVisibility", "setAutoShowKeyboard", "CollapseSearch",
        )) {
            assertFalse("MainActivity must not reference $dead", source.contains(dead))
        }
    }

    @Test
    fun `landing recent strip hides when recent entries are empty`() {
        assertEquals(View.GONE, recentStripVisibility(emptyList()))
        val row = HistoryRowModel(
            entry = HistoryEntry(
                clonePackage = "com.foo.clone",
                originalPackage = "com.foo",
                originalLabel = "Photos",
                labelLiteral = null,
                keepOriginalLabel = true,
                sourceKind = "installed",
                sourceVersionCode = 3L,
                createdAtMs = 1L,
                updatedAtMs = 2L,
                lastInstall = "",
            ),
            status = HistoryStatus.NotInstalled,
            displayLabel = "Photos",
            sourceVersionCode = 3L,
        )
        assertEquals(View.VISIBLE, recentStripVisibility(listOf(row)))
        val source = mainActivitySource()
        val landing = sourceBlock(source, "private fun renderLanding()")
        assertTrue(
            "renderLanding must drive strip visibility from vm.recentEntries",
            landing.contains("recentStripVisibility(vm.recentEntries)"),
        )
    }

    @Test
    fun `shell wireDock routes home clone history settings and landing keeps from apk file`() {
        val source = mainActivitySource()
        val wireDock = sourceBlock(source, "private fun wireDock()")
        assertTrue(
            "dock HOME stays on landing",
            wireDock.contains("R.id.dock_home") && wireDock.contains("HomeScreen.LANDING"),
        )
        assertTrue(
            "dock CLONE opens the picker",
            wireDock.contains("R.id.dock_clone") && wireDock.contains("HomeScreen.PICKER"),
        )
        assertTrue(
            "dock HISTORY opens history",
            wireDock.contains("R.id.dock_history") && wireDock.contains("openHistory()"),
        )
        assertTrue(
            "dock SETTINGS opens settings",
            wireDock.contains("R.id.dock_settings") && wireDock.contains("HomeScreen.SETTINGS"),
        )
        // D17a: ONE rule for all four taps: close history first, then the target;
        // dock HISTORY short-circuits when history is already shown (no redundant load).
        val closeHistoryAt = wireDock.indexOf("vm.closeHistory()")
        assertTrue("a dock tap on history must close history first", closeHistoryAt >= 0)
        assertTrue("the target applies after closeHistory",
            wireDock.indexOf("vm.homeScreen = target") > closeHistoryAt)
        assertTrue("HISTORY short-circuits when history is already shown",
            wireDock.contains("if (!historyShown) openHistory()"))
        // The landing screen keeps only its own action.
        val wireLanding = sourceBlock(source, "private fun wireLanding()")
        assertFalse("the dock routes moved to wireDock", wireLanding.contains("R.id.dock_"))
        assertTrue(
            "btn_clone_file starts the SAF pick",
            wireLanding.contains("R.id.btn_clone_file") && wireLanding.contains("vm.pickApkFile()"),
        )
        assertFalse("wireLanding must not bind the deleted overflow menu", wireLanding.contains("toolbar_home"))
        assertFalse("bindHomeMenu must be deleted", source.contains("bindHomeMenu"))
        assertFalse("menu_home must not be inflated", source.contains("menu_home"))
        assertFalse("btn_clone_app must be deleted", source.contains("R.id.btn_clone_app"))
        assertFalse("btn_open_history must be deleted", source.contains("R.id.btn_open_history"))
        val openHistory = sourceBlock(source, "private fun openHistory()")
        assertTrue(
            "openHistory is the single history path",
            openHistory.contains("vm.showHistory = true") && openHistory.contains("vm.loadHistory()"),
        )
        val landing = sourceBlock(source, "private fun renderLanding()")
        assertTrue("renderLanding inflates row_recent bindings", landing.contains("R.layout.row_recent"))
        assertTrue("recent rows bind icons via PackageManager", landing.contains("getApplicationIcon("))
        assertTrue("recent rows open history on tap", landing.contains("setOnClickListener { openHistory() }"))
        assertTrue("render dispatches the landing screen", source.contains("R.layout.screen_home -> renderLanding()"))
        assertTrue("wire dispatches the landing screen", source.contains("R.layout.screen_home -> wireLanding()"))
        assertTrue("screenFor maps Idle through homeScreenLayout", source.contains("homeScreenLayout(vm.homeScreen)"))
    }

    @Test
    fun `render swaps screen children into the shell container and never re sets the content view`() {
        val source = mainActivitySource()
        val contentViews = source.lines().filter { it.contains("setContentView(") }
        assertEquals(
            "setContentView must run exactly once:\n${contentViews.joinToString("\n")}",
            1,
            contentViews.size,
        )
        val onCreate = sourceBlock(source, "override fun onCreate(savedInstanceState: Bundle?)")
        assertTrue("onCreate inflates the shell once",
            onCreate.contains("setContentView(R.layout.activity_shell)"))
        val render = sourceBlock(source, "private fun render()")
        assertFalse("render swaps children; it never resets the content view", render.contains("setContentView"))
        assertTrue("render inflates the new child with alpha 0", render.contains("incoming.alpha = 0f"))
        assertTrue("render drops the old child immediately", render.contains("contentContainer.removeAllViews()"))
        assertTrue("the incoming child fades in on its own animator",
            render.contains("incoming.animate().alpha(1f)"))
        assertTrue("the screen binding follows the swap", render.contains("wire(screen)"))
    }

    @Test
    fun `window insets attach once on the shell root`() {
        val source = mainActivitySource()
        val sites = source.lines().filter { it.contains("setOnApplyWindowInsetsListener") }
        assertEquals(
            "exactly one insets listener in MainActivity:\n${sites.joinToString("\n")}",
            1,
            sites.size,
        )
        val wireShell = sourceBlock(source, "private fun wireShell()")
        assertTrue("edge-to-edge runs once in wireShell",
            wireShell.contains("WindowCompat.setDecorFitsSystemWindows(window, false)"))
        assertTrue("the insets listener lives on the shell root",
            wireShell.contains("setOnApplyWindowInsetsListener"))
        assertTrue("the attach-state requestApplyInsets dance moved to the shell",
            wireShell.contains("requestApplyInsets") && wireShell.contains("addOnAttachStateChangeListener"))
        val wire = sourceBlock(source, "private fun wire(screen: Int)")
        assertFalse("wire(screen) must not re-attach insets", wire.contains("setOnApplyWindowInsetsListener"))
        assertFalse("wire(screen) must not re-run edge-to-edge", wire.contains("setDecorFitsSystemWindows"))
    }

    @Test
    fun `dock shows on four screens hides on the two flow screens and maps the pill`() {
        for (screen in listOf(
            com.clonetheapp.R.layout.screen_home,
            com.clonetheapp.R.layout.screen_picker,
            com.clonetheapp.R.layout.screen_history,
            com.clonetheapp.R.layout.screen_settings,
        )) {
            assertTrue("dock visible on screen $screen", dockVisibleFor(screen))
        }
        for (screen in listOf(com.clonetheapp.R.layout.screen_form, com.clonetheapp.R.layout.screen_result)) {
            assertFalse("dock gone on screen $screen", dockVisibleFor(screen))
        }
        assertEquals(0, dockIndexFor(com.clonetheapp.R.layout.screen_home))
        assertEquals(1, dockIndexFor(com.clonetheapp.R.layout.screen_picker))
        assertEquals(2, dockIndexFor(com.clonetheapp.R.layout.screen_history))
        assertEquals(3, dockIndexFor(com.clonetheapp.R.layout.screen_settings))
        assertEquals("no pill mapping while the dock is hidden",
            -1, dockIndexFor(com.clonetheapp.R.layout.screen_form))
        assertEquals("no pill mapping while the dock is hidden",
            -1, dockIndexFor(com.clonetheapp.R.layout.screen_result))
        val render = sourceBlock(mainActivitySource(), "private fun render()")
        assertTrue("render recomputes the dock every pass",
            render.contains("syncDockVisibility(dockVisibleFor(screen))"))
        assertTrue("render recomputes the pill every pass", render.contains("syncDockPill(screen)"))
    }

    @Test
    fun `dock screens drop the visual back affordance while hardware back stays keyed`() {
        val source = mainActivitySource()
        assertFalse("the picker toolbar must not wire a back icon", source.contains("R.id.toolbar_picker"))
        assertFalse("the settings toolbar must not wire a back icon", source.contains("R.id.toolbar_settings"))
        assertFalse("history must not wire a top back button", source.contains("R.id.btn_history_back"))
        // D20: only the visual affordance goes; hardware back semantics are untouched.
        val render = sourceBlock(source, "private fun render()")
        assertTrue("homeBack stays keyed to picker/settings",
            render.contains("homeBack.isEnabled = screen == R.layout.screen_picker"))
        assertTrue("history back keeps closing history",
            source.contains("HomeBackAction.HistoryBack -> vm.closeHistory()"))
        assertTrue("picker back keeps returning to landing",
            source.contains("HomeBackAction.PickerBack -> vm.homeScreen = HomeScreen.LANDING"))
        assertTrue("settings back keeps returning to landing",
            source.contains("HomeBackAction.SettingsBack -> vm.homeScreen = HomeScreen.LANDING"))
    }

    @Test
    fun `settings wiring routes output folder key backup with a title-only toolbar`() {
        val source = mainActivitySource()
        val wireSettings = sourceBlock(source, "private fun wireSettings()")
        // Scope addition: no back arrow on a dock screen; the dock is the chrome.
        assertFalse(
            "the settings toolbar must not wire a back icon",
            wireSettings.contains("R.id.toolbar_settings"),
        )
        assertTrue(
            "output folder entry uses the SAF tree route",
            wireSettings.contains("R.id.settings_output_folder") && wireSettings.contains("vm.chooseOutputFolder()"),
        )
        assertTrue(
            "key backup entry opens the dialog",
            wireSettings.contains("R.id.settings_key_backup") && wireSettings.contains("KeyBackupDialog.show(this, vm)"),
        )
        assertTrue("render dispatches the settings screen", source.contains("R.layout.screen_settings -> Unit"))
        assertTrue("wire dispatches the settings screen", source.contains("R.layout.screen_settings -> wireSettings()"))
        assertTrue(
            "hardware back from settings returns to landing",
            source.contains("HomeBackAction.SettingsBack -> vm.homeScreen = HomeScreen.LANDING"),
        )
    }

    @Test
    fun `picker row subtitle formats packageName and versionName`() {
        val source = mainActivitySource()
        val getView = sourceBlock(
            source,
            "override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {",
        )
        val normalized = getView.replace(Regex("\\s+"), " ")
        assertTrue(
            "row subtitle must format packageName and entry.versionName with app_subtitle_versioned",
            normalized.contains(
                "txt_app_subtitle).text = entry.versionName?.let { " +
                    "context.getString(R.string.app_subtitle_versioned, entry.packageName, it) } " +
                    "?: entry.packageName",
            ),
        )
    }

    @Test
    fun `form validation message is null for a valid clone package`() {
        assertEquals(null, formValidationMessage("com.foo2", PackageNameValidator::isValidClonePackage))
    }

    @Test
    fun `form validation message reports invalid clone packages`() {
        assertEquals(
            INVALID_PACKAGE_MESSAGE,
            formValidationMessage("com.Foo", PackageNameValidator::isValidClonePackage),
        )
        assertEquals(
            INVALID_PACKAGE_MESSAGE,
            formValidationMessage("android.foo", PackageNameValidator::isValidClonePackage),
        )
        assertEquals(
            INVALID_PACKAGE_MESSAGE,
            formValidationMessage("", PackageNameValidator::isValidClonePackage),
        )
    }

    @Test
    fun `form switch is read through the CompoundButton seam`() {
        val source = sequenceOf(
            File("src/main/java/com/clonetheapp/ui/MainActivity.kt"),
            File("app/src/main/java/com/clonetheapp/ui/MainActivity.kt"),
        ).first { it.isFile }.readText()
        assertTrue("the switch must be read as a CompoundButton",
            source.contains("CompoundButton>(R.id.swt_keep_label)"))
        assertFalse("no CheckBox lookup may remain for the form switch",
            source.contains("R.id.chk_keep_label"))
        assertFalse("no findViewById<CheckBox> may remain",
            source.contains("findViewById<CheckBox>"))
    }

    @Test
    fun `history reload is active only on history and resume re syncs launch state first`() {
        assertTrue(historyReloadActive(com.clonetheapp.R.layout.screen_history))
        for (screen in listOf(
            com.clonetheapp.R.layout.screen_home,
            com.clonetheapp.R.layout.screen_picker,
            com.clonetheapp.R.layout.screen_form,
            com.clonetheapp.R.layout.screen_result,
            com.clonetheapp.R.layout.screen_settings,
        )) {
            assertFalse("screen $screen must not reload history on resume", historyReloadActive(screen))
        }
        val onResume = sourceBlock(mainActivitySource(), "override fun onResume()")
        val refreshAt = onResume.indexOf("vm.refreshCloneLaunchState()")
        val historyAt = onResume.indexOf("vm.loadHistory()")
        assertTrue("onResume must call refreshCloneLaunchState", refreshAt >= 0)
        assertTrue("onResume must reload history", historyAt >= 0)
        assertTrue("launch refresh must come before the history reload", refreshAt < historyAt)
        assertTrue("onResume must gate loadHistory on historyReloadActive",
            onResume.contains("historyReloadActive(currentScreen)"))
        assertTrue("onResume must keep the home refresh gate",
            onResume.contains("homeRefreshActive(currentScreen)"))
    }

    @Test
    fun `reconciled suffix renders on the done artifact line`() {
        assertEquals(
            "/fake/Photos.apks (2 members) (verified installed)",
            doneArtifactLine("/fake/Photos.apks (2 members)", reconciled = true, verifiedSuffix = "(verified installed)"),
        )
        assertEquals("/fake/Photos.apks (2 members)", doneArtifactLine("/fake/Photos.apks (2 members)", reconciled = false, verifiedSuffix = "(verified installed)"))
    }
}
