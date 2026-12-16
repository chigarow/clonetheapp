package com.clonetheapp.tear

import com.clonetheapp.domain.CloneState
import com.clonetheapp.ui.CloneLaunchState
import com.clonetheapp.ui.CloneViewModel
import com.clonetheapp.ui.FakeInstalled
import com.clonetheapp.ui.pickSource
import com.clonetheapp.ui.vm
import dev.tear.host.Choice
import dev.tear.host.HostCtx
import dev.tear.host.HostError
import dev.tear.host.Sent
import dev.tear.host.TearHostApp
import dev.tear.host.TearTest
import dev.tear.host.World
import dev.tear.host.assertCond
import dev.tear.host.json.JsonArray
import dev.tear.host.json.JsonLong
import dev.tear.host.json.JsonObject
import dev.tear.host.json.JsonString
import dev.tear.host.json.JsonValue
import dev.tear.host.json.jsonArr
import dev.tear.host.json.jsonLong
import dev.tear.host.json.jsonObj
import dev.tear.host.json.jsonStr
import dev.tear.host.wire.TestInfo

internal data class LaunchSnapshot(
    val stateKind: String = "",
    val launchState: String = CloneLaunchState.UNKNOWN.name,
    val openInFlightPackages: List<String> = emptyList(),
    val openDeliveries: Map<String, Long> = emptyMap(),
)

/**
 * Real [CloneViewModel] over the extracted VM fixtures (Unconfined, inline callbacks),
 * driven by named JSON actions against a mutable installed world. The host owns the
 * prelude world (com.foo2 + com.other1 + com.other2 installed AND launchable) and the
 * episode package it submitted; world-install/world-uninstall mutate the same sets
 * FakeInstalled reads at call time.
 */
class CloneLaunchFlowHostApp : TearHostApp {
    private val installed = mutableSetOf("com.foo2", "com.other1", "com.other2")
    private val launchable = mutableSetOf("com.foo2", "com.other1", "com.other2")
    private val world = FakeInstalled(installedPackages = installed, launchablePackages = launchable)

    val deliveries = LinkedHashMap<String, Long>()
    var episodePkg = "com.foo2"
        private set

    val vm: CloneViewModel = vm(installed = world).also {
        it.onOpenRequested = { pkg, _ -> deliveries[pkg] = (deliveries[pkg] ?: 0L) + 1L }
        it.pickSource()
        it.submit(episodePkg, "Photos 2", keepOriginalLabel = false)
    }

    fun isLaunchable(pkg: String): Boolean = pkg in launchable

    fun expectedLaunchState(pkg: String): String = when {
        pkg in launchable -> CloneLaunchState.LAUNCHABLE.name
        pkg in installed -> CloneLaunchState.INSTALLED_UNLAUNCHABLE.name
        else -> CloneLaunchState.ABSENT.name
    }

    private fun stateKind(): String = when (vm.state) {
        is CloneState.Idle -> "Idle"
        is CloneState.SourceReady -> "SourceReady"
        is CloneState.FormConfirmed -> "FormConfirmed"
        is CloneState.Running -> "Running"
        is CloneState.InstallPending -> "InstallPending"
        is CloneState.Done -> "Done"
        is CloneState.Failed -> "Failed"
    }

    internal fun snapshot(): LaunchSnapshot = LaunchSnapshot(
        stateKind = stateKind(),
        launchState = vm.cloneLaunchState.name,
        openInFlightPackages = vm.openInFlightPackages.sorted(),
        openDeliveries = deliveries.toMap(),
    )

    override fun act(action: JsonValue): JsonValue {
        val obj = action as? JsonObject ?: throw HostError.defect("invalid action")
        val op = (obj.entries["op"] as? JsonString)?.value ?: throw HostError.defect("invalid action")
        val pkgArg = (obj.entries["pkg"] as? JsonString)?.value
        when (op) {
            "open" -> vm.openClone()
            "open-pkg" -> vm.openClone(pkgArg ?: throw HostError.defect("invalid action"))
            "sync" -> vm.refreshCloneLaunchState()
            "world-install" -> {
                installed += episodePkg
                launchable += episodePkg
            }
            "world-uninstall" -> {
                installed -= episodePkg
                launchable -= episodePkg
            }
            "open-fail" -> vm.onOpenLaunchFailed(pkgArg)
            "new-episode" -> {
                vm.cancel()
                episodePkg = "com.foo3" // absent from the prelude world
                vm.pickSource()
                vm.submit(episodePkg, "Photos 3", keepOriginalLabel = false)
            }
            else -> throw HostError.defect("invalid action")
        }
        return observe()
    }

    override fun observe(): JsonValue = jsonObj(
        "stateKind" to jsonStr(stateKind()),
        "launchState" to jsonStr(vm.cloneLaunchState.name),
        "openInFlightPackages" to jsonArr(vm.openInFlightPackages.sorted().map { jsonStr(it) }),
        "openDeliveries" to jsonObj(deliveries.entries.associate { (pkg, n) -> pkg to jsonLong(n) }),
    )
}

/** Oracle mirror synced from each reply snapshot after its transition asserts. */
class CloneLaunchFlowModelState {
    internal var snap: LaunchSnapshot = LaunchSnapshot()
    internal val attempts = LinkedHashMap<String, Long>()

    internal fun sync(s: LaunchSnapshot) {
        snap = s
    }
}

/**
 * Launch-flow model: debounce, state gate, world re-sync and scoped open-failure
 * against the real retained CloneViewModel. Five named invariants are asserted in
 * reply; quiet checks re-assert the global guard discipline.
 */
class CloneLaunchFlowModel : TearTest<CloneLaunchFlowModelState> {
    override fun info(): TestInfo = TestInfo(
        id = "launch-flow",
        description = "post-install launch flow invariants on the real CloneViewModel",
        maxSteps = 12,
        hosts = listOf("launch"),
    )

    override fun hosts(): Map<String, (HostCtx) -> TearHostApp> =
        mapOf("launch" to { _ -> CloneLaunchFlowHostApp() })

    override fun state(): CloneLaunchFlowModelState = CloneLaunchFlowModelState()

    override fun encodeState(state: CloneLaunchFlowModelState): JsonValue = jsonObj(
        "launchState" to jsonStr(state.snap.launchState),
        "guard" to jsonLong(state.snap.openInFlightPackages.size.toLong()),
        "deliveries" to jsonLong(state.snap.openDeliveries.values.sum()),
    )

    override fun choices(w: World<CloneLaunchFlowModelState>): List<Choice> {
        fun exact(op: String, weight: Int? = null): Choice = Choice.exact(jsonObj("op" to jsonStr(op)), weight)
        fun pkgExact(op: String, pkg: String, weight: Int? = null): Choice =
            Choice.exact(jsonObj("op" to jsonStr(op), "pkg" to jsonStr(pkg)), weight)
        val snap = w.app<CloneLaunchFlowHostApp>("launch").snapshot()
        val openWeight = if (snap.launchState == CloneLaunchState.LAUNCHABLE.name) 3 else 1
        return listOf(
            exact("sync", 3),
            exact("open", openWeight),
            pkgExact("open-pkg", "com.other1", 2),
            pkgExact("open-pkg", "com.other2", 2),
            exact("open-fail", 2),
            pkgExact("open-fail", "com.other1"),
            pkgExact("open-fail", "com.other2"),
            exact("world-uninstall", 2),
            exact("world-install", 2),
            exact("new-episode"),
        )
    }

    override fun act(w: World<CloneLaunchFlowModelState>, action: JsonValue) {
        // Seed pre-action state from the host (its prelude already reached Done).
        w.state.sync(w.app<CloneLaunchFlowHostApp>("launch").snapshot())
        w.send("launch", action)
    }

    override fun reply(w: World<CloneLaunchFlowModelState>, sent: Sent, reply: JsonValue) {
        val obj = sent.action as? JsonObject ?: return
        val op = (obj.entries["op"] as? JsonString)?.value ?: return
        val snap = launchSnapshotFromReply(reply) ?: return
        val pre = w.state.snap
        val host = w.app<CloneLaunchFlowHostApp>("launch")

        when (op) {
            "open", "open-pkg" -> {
                val pkg = if (op == "open") host.episodePkg
                    else (obj.entries["pkg"] as? JsonString)?.value ?: return
                w.state.attempts.merge(pkg, 1L, Long::plus)
                val explicit = op == "open-pkg"
                val gateOpen = explicit ||
                    (pre.stateKind == "Done" && pre.launchState == CloneLaunchState.LAUNCHABLE.name)
                val preCount = pre.openDeliveries[pkg] ?: 0L
                val postCount = snap.openDeliveries[pkg] ?: 0L
                when {
                    !gateOpen -> assertCond(
                        snap.openDeliveries == pre.openDeliveries &&
                            snap.openInFlightPackages == pre.openInFlightPackages,
                        "result-open-needs-launchable",
                        "$op pkg=$pkg state=${pre.stateKind}/${pre.launchState} " +
                            "deliveries=$postCount guard=${snap.openInFlightPackages}",
                    )
                    pkg in pre.openInFlightPackages -> assertCond(
                        snap.openDeliveries == pre.openDeliveries &&
                            snap.openInFlightPackages == pre.openInFlightPackages,
                        "open-debounced",
                        "$op pkg=$pkg already in flight; deliveries=$postCount (was $preCount) " +
                            "guard=${snap.openInFlightPackages}",
                    )
                    host.isLaunchable(pkg) -> assertCond(
                        postCount == preCount + 1 &&
                            snap.openInFlightPackages == pre.openInFlightPackages + pkg,
                        "open-debounced",
                        "$op pkg=$pkg deliveries=$postCount (was $preCount) " +
                            "guard=${snap.openInFlightPackages}",
                    )
                    else -> assertCond(
                        snap.openDeliveries == pre.openDeliveries &&
                            snap.openInFlightPackages == pre.openInFlightPackages,
                        "result-open-needs-launchable",
                        "$op pkg=$pkg null intent; deliveries=$postCount " +
                            "guard=${snap.openInFlightPackages}",
                    )
                }
            }
            "sync" -> {
                val expected = host.expectedLaunchState(host.episodePkg)
                assertCond(
                    snap.launchState == expected,
                    "sync-reflects-world",
                    "sync -> ${snap.launchState} expected $expected (episode=${host.episodePkg})",
                )
                assertCond(
                    snap.openInFlightPackages.isEmpty(),
                    "sync-rearms",
                    "sync left guard=${snap.openInFlightPackages}",
                )
            }
            "open-fail" -> {
                val pkg = (obj.entries["pkg"] as? JsonString)?.value ?: host.episodePkg
                if (pkg == host.episodePkg) {
                    assertCond(
                        snap.openInFlightPackages.isEmpty(),
                        "sync-rearms",
                        "open-fail($pkg) left guard=${snap.openInFlightPackages}",
                    )
                    val expected = host.expectedLaunchState(host.episodePkg)
                    assertCond(
                        snap.launchState == expected,
                        "sync-reflects-world",
                        "open-fail($pkg) -> ${snap.launchState} expected $expected",
                    )
                } else {
                    assertCond(
                        snap.launchState == pre.launchState &&
                            pkg !in snap.openInFlightPackages &&
                            snap.openInFlightPackages == pre.openInFlightPackages.filter { it != pkg },
                        "open-fail-scoped",
                        "open-fail($pkg) launch=${snap.launchState} (was ${pre.launchState}) " +
                            "guard=${snap.openInFlightPackages} (was ${pre.openInFlightPackages})",
                    )
                }
            }
            "new-episode" -> {
                val expected = host.expectedLaunchState(host.episodePkg)
                assertCond(
                    snap.launchState == expected,
                    "sync-reflects-world",
                    "new-episode -> ${snap.launchState} expected $expected (episode=${host.episodePkg})",
                )
                assertCond(
                    snap.openInFlightPackages.isEmpty(),
                    "sync-rearms",
                    "new-episode left guard=${snap.openInFlightPackages}",
                )
            }
            // world-install/world-uninstall: the world moves, the VM does not; only a
            // later sync may publish it, and that sync is where it is asserted.
        }
        w.state.sync(snap)
    }

    override fun check(w: World<CloneLaunchFlowModelState>) {
        val snap = w.app<CloneLaunchFlowHostApp>("launch").snapshot()
        val attempts = w.state.attempts
        assertCond(
            snap.openDeliveries.all { (pkg, n) -> n <= (attempts[pkg] ?: 0L) },
            "open-debounced",
            "deliveries without a matching open: deliveries=${snap.openDeliveries} attempts=$attempts",
        )
        assertCond(
            snap.openInFlightPackages.all { (snap.openDeliveries[it] ?: 0L) >= 1L },
            "open-debounced",
            "guard without a delivery: guard=${snap.openInFlightPackages} " +
                "deliveries=${snap.openDeliveries}",
        )
    }
}

private fun launchSnapshotFromReply(reply: JsonValue): LaunchSnapshot? {
    val obj = reply as? JsonObject ?: return null
    fun str(name: String, def: String = ""): String = (obj.entries[name] as? JsonString)?.value ?: def
    fun strings(name: String): List<String> =
        (obj.entries[name] as? JsonArray)?.items?.mapNotNull { (it as? JsonString)?.value } ?: emptyList()
    val deliveries = (obj.entries["openDeliveries"] as? JsonObject)?.entries
        ?.mapNotNull { (pkg, v) -> (v as? JsonLong)?.let { pkg to it.value } }
        ?.toMap() ?: emptyMap()
    return LaunchSnapshot(
        stateKind = str("stateKind"),
        launchState = str("launchState", CloneLaunchState.UNKNOWN.name),
        openInFlightPackages = strings("openInFlightPackages"),
        openDeliveries = deliveries,
    )
}
