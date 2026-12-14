package com.clonetheapp.tear

import com.clonetheapp.adapters.ExportOutcome
import com.clonetheapp.domain.CloneState
import com.clonetheapp.ui.CloneViewModel
import com.clonetheapp.ui.FakeKeyBackupManager
import com.clonetheapp.ui.FakeOutputStore
import com.clonetheapp.ui.FakeSaf
import com.clonetheapp.ui.instantRun
import com.clonetheapp.ui.keyBackupControls
import com.clonetheapp.ui.pickSource
import com.clonetheapp.ui.vm
import dev.tear.host.Choice
import dev.tear.host.HostCtx
import dev.tear.host.HostError
import dev.tear.host.TearHostApp
import dev.tear.host.TearTest
import dev.tear.host.World
import dev.tear.host.assertCond
import dev.tear.host.json.JsonArray
import dev.tear.host.json.JsonBool
import dev.tear.host.json.JsonLong
import dev.tear.host.json.JsonObject
import dev.tear.host.json.JsonString
import dev.tear.host.json.JsonULong
import dev.tear.host.json.JsonValue
import dev.tear.host.json.jsonArr
import dev.tear.host.json.jsonBool
import dev.tear.host.json.jsonLong
import dev.tear.host.json.jsonObj
import dev.tear.host.json.jsonStr
import dev.tear.host.wire.TestInfo

internal data class VmSnapshot(
    val stateKind: String = "",
    val exportInFlight: Boolean = false,
    val exportCalls: Long = 0L,
    val heldExports: Long = 0L,
    val keyBackupBusy: Boolean = false,
    val hasPendingImport: Boolean = false,
    val awaitingPick: Boolean = false,
    val heldKey: Long = 0L,
    val launchCount: Long = 0L,
    val importUris: List<String> = emptyList(),
    val results: List<String> = emptyList(),
    val controlsExport: Boolean = true,
    val controlsImport: Boolean = true,
)

/** Real [CloneViewModel] over the extracted fixtures (Unconfined, held callbacks), driven by named JSON actions. */
class CloneViewModelHostApp : TearHostApp {
    internal val output = FakeOutputStore().apply { holdExport = true }
    internal val managers = mutableListOf(FakeKeyBackupManager())
    val results = mutableListOf<String>()
    var awaitingPick = false
        private set

    val vm: CloneViewModel = vm(output = output, keyBackupManager = managers.single()).also {
        it.pickSource()
        it.submit("com.foo2", "Photos 2", keepOriginalLabel = false)
    }

    private fun record(result: Result<Unit>) {
        results += if (result.isSuccess) "success" else "failure:" + (result.exceptionOrNull()?.message ?: "")
    }

    private fun releaseKey(success: Boolean) {
        val result: Result<Unit> =
            if (success) Result.success(Unit) else Result.failure(IllegalStateException("boom"))
        for (m in managers.asReversed()) if (m.exportHeld) {
            m.releaseExport(result)
            awaitingPick = false
            return
        }
        for (m in managers.asReversed()) if (m.importHeld) {
            m.releaseImport(result)
            awaitingPick = false
            return
        }
    }

    fun stateKind(): String = when (vm.state) {
        is CloneState.Idle -> "Idle"
        is CloneState.SourceReady -> "SourceReady"
        is CloneState.FormConfirmed -> "FormConfirmed"
        is CloneState.Running -> "Running"
        is CloneState.InstallPending -> "InstallPending"
        is CloneState.Done -> "Done"
        is CloneState.Failed -> "Failed"
    }

    internal fun snapshot(): VmSnapshot {
        val controls = keyBackupControls(vm.keyBackupBusy)
        return VmSnapshot(
            stateKind = stateKind(),
            exportInFlight = vm.exportInFlight,
            exportCalls = output.exportCalls.toLong(),
            heldExports = output.heldExports.size.toLong(),
            keyBackupBusy = vm.keyBackupBusy,
            hasPendingImport = vm.hasPendingKeyBackupImport,
            awaitingPick = awaitingPick,
            heldKey = managers.sumOf { (if (it.exportHeld) 1 else 0) + (if (it.importHeld) 1 else 0) }.toLong(),
            launchCount = managers.sumOf { it.launchCount }.toLong(),
            importUris = managers.mapNotNull { it.importUri as? String },
            results = results.toList(),
            controlsExport = controls.exportEnabled,
            controlsImport = controls.importEnabled,
        )
    }

    override fun act(action: JsonValue): JsonValue {
        val obj = action as? JsonObject ?: throw HostError.defect("invalid action")
        val op = (obj.entries["op"] as? JsonString)?.value ?: throw HostError.defect("invalid action")
        when (op) {
            "export" -> vm.export()
            "export-done" -> output.releaseExport()
            "key-backup-export" -> vm.startKeyBackupExport("secret".toCharArray()) { record(it) }
            "key-backup-import" -> {
                val before = managers.sumOf { it.launchCount }
                vm.startKeyBackupImport("secret".toCharArray()) { record(it) }
                if (managers.sumOf { it.launchCount } > before) awaitingPick = true
            }
            "key-backup-picked" -> {
                val wasAwaiting = awaitingPick
                vm.onKeyBackupPicked("content://key-backup.bin")
                if (wasAwaiting) awaitingPick = false
            }
            "key-backup-done" -> releaseKey(success = true)
            "key-backup-fail" -> releaseKey(success = false)
            "cancel-pick" -> {
                val wasAwaiting = awaitingPick
                vm.onKeyBackupPicked(null)
                if (wasAwaiting) awaitingPick = false
            }
            "rebind" -> {
                val fresh = FakeKeyBackupManager()
                managers += fresh
                vm.rebind(FakeSaf(), output, fresh, instantRun)
            }
            else -> throw HostError.defect("invalid action")
        }
        return observe()
    }

    override fun observe(): JsonValue {
        val s = snapshot()
        return jsonObj(
            "stateKind" to jsonStr(s.stateKind),
            "exportInFlight" to jsonBool(s.exportInFlight),
            "exportCalls" to jsonLong(s.exportCalls),
            "heldExports" to jsonLong(s.heldExports),
            "keyBackupBusy" to jsonBool(s.keyBackupBusy),
            "hasPendingImport" to jsonBool(s.hasPendingImport),
            "awaitingPick" to jsonBool(s.awaitingPick),
            "heldKey" to jsonLong(s.heldKey),
            "launchCount" to jsonLong(s.launchCount),
            "importUris" to jsonArr(s.importUris.map { jsonStr(it) }),
            "results" to jsonArr(s.results.map { jsonStr(it) }),
            "controlsExport" to jsonBool(s.controlsExport),
            "controlsImport" to jsonBool(s.controlsImport),
        )
    }
}

/** Oracle mirror synced from each reply snapshot after its transition asserts. */
class CloneViewModelModelState {
    internal var snap: VmSnapshot = VmSnapshot()

    internal fun sync(s: VmSnapshot) {
        snap = s
    }
}

/**
 * VM single-flight model: export and key-backup operations against the real
 * retained CloneViewModel with held callbacks fired deterministically.
 * Five named invariants are asserted in reply; quiet checks re-assert the
 * global ones.
 */
class CloneViewModelModel : TearTest<CloneViewModelModelState> {
    override fun info(): TestInfo = TestInfo(
        id = "vm-single-flight",
        description = "export and key-backup single-flight invariants on the real CloneViewModel",
        maxSteps = 12,
        hosts = listOf("vm"),
    )

    override fun hosts(): Map<String, (HostCtx) -> TearHostApp> =
        mapOf("vm" to { _ -> CloneViewModelHostApp() })

    override fun state(): CloneViewModelModelState = CloneViewModelModelState()

    override fun encodeState(state: CloneViewModelModelState): JsonValue = jsonObj(
        "busy" to jsonBool(state.snap.keyBackupBusy),
        "exportInFlight" to jsonBool(state.snap.exportInFlight),
        "results" to jsonLong(state.snap.results.size.toLong()),
    )

    override fun choices(w: World<CloneViewModelModelState>): List<Choice> {
        fun exact(op: String, weight: Int? = null): Choice = Choice.exact(jsonObj("op" to jsonStr(op)), weight)
        val snap = w.app<CloneViewModelHostApp>("vm").snapshot()
        val list = mutableListOf(exact("rebind", 2))
        if (snap.stateKind == "Done") {
            list += exact("export", 2)
            if (snap.heldExports > 0) list += exact("export-done", 3) else list += exact("export-done")
        }
        if (!snap.keyBackupBusy) {
            list += exact("key-backup-export", 2)
            list += exact("key-backup-import", 2)
        } else {
            list += exact("key-backup-export")
            if (snap.awaitingPick) {
                list += exact("key-backup-picked", 3)
                list += exact("cancel-pick", 2)
            } else {
                list += exact("key-backup-picked")
                list += exact("cancel-pick")
            }
            if (snap.heldKey > 0) {
                list += exact("key-backup-done", 3)
                list += exact("key-backup-fail", 2)
            } else {
                list += exact("key-backup-done")
            }
        }
        return list
    }

    override fun act(w: World<CloneViewModelModelState>, action: JsonValue) {
        // Seed pre-action state from the host (its prelude already reached Done).
        w.state.sync(w.app<CloneViewModelHostApp>("vm").snapshot())
        w.send("vm", action)
    }

    override fun reply(w: World<CloneViewModelModelState>, sent: dev.tear.host.Sent, reply: JsonValue) {
        val obj = sent.action as? JsonObject ?: return
        val op = (obj.entries["op"] as? JsonString)?.value ?: return
        val snap = vmSnapshotFromReply(reply) ?: return
        val pre = w.state.snap

        when (op) {
            "export" -> {
                val expectedCalls = pre.exportCalls +
                    if (!pre.exportInFlight && pre.stateKind == "Done") 1L else 0L
                assertCond(
                    snap.exportCalls == expectedCalls &&
                        (!pre.exportInFlight || snap.exportCalls == pre.exportCalls) &&
                        (pre.exportInFlight || pre.stateKind != "Done" || snap.exportInFlight),
                    "export-single-flight",
                    "pre inFlight=${pre.exportInFlight} state=${pre.stateKind} calls=${pre.exportCalls} " +
                        "post calls=${snap.exportCalls} inFlight=${snap.exportInFlight}",
                )
            }
            "export-done" -> {
                if (pre.heldExports > 0) {
                    assertCond(
                        !snap.exportInFlight && snap.heldExports == pre.heldExports - 1,
                        "export-single-flight",
                        "callback left inFlight=${snap.exportInFlight} held=${snap.heldExports} (was ${pre.heldExports})",
                    )
                } else {
                    assertCond(
                        snap.exportCalls == pre.exportCalls && snap.exportInFlight == pre.exportInFlight &&
                            snap.results == pre.results,
                        "stale-generation-never-lands",
                        "stale export-done changed calls=${snap.exportCalls} (was ${pre.exportCalls}) " +
                            "inFlight=${snap.exportInFlight} (was ${pre.exportInFlight})",
                    )
                }
            }
            "rebind" -> assertCond(
                snap.keyBackupBusy == pre.keyBackupBusy &&
                    snap.hasPendingImport == pre.hasPendingImport &&
                    snap.awaitingPick == pre.awaitingPick &&
                    snap.results == pre.results,
                "busy-survives-rebind",
                "rebind busy=${snap.keyBackupBusy} (was ${pre.keyBackupBusy}) pending=${snap.hasPendingImport} " +
                    "(was ${pre.hasPendingImport}) awaiting=${snap.awaitingPick} (was ${pre.awaitingPick})",
            )
            "key-backup-done", "key-backup-fail" -> {
                if (pre.heldKey > 0) {
                    val expected = if (op == "key-backup-done") "success" else "failure:boom"
                    assertCond(
                        !snap.keyBackupBusy && !snap.hasPendingImport &&
                            snap.results.size == pre.results.size + 1 && snap.results.lastOrNull() == expected,
                        "busy-cleared-on-done-and-fail",
                        "$op busy=${snap.keyBackupBusy} pending=${snap.hasPendingImport} results=${snap.results}",
                    )
                } else {
                    assertCond(
                        snap.results == pre.results && snap.keyBackupBusy == pre.keyBackupBusy,
                        "stale-generation-never-lands",
                        "stale $op results=${snap.results} (was ${pre.results}) busy=${snap.keyBackupBusy}",
                    )
                }
            }
            "key-backup-picked" -> {
                if (pre.awaitingPick) {
                    assertCond(
                        snap.keyBackupBusy && snap.heldKey == 1L &&
                            "content://key-backup.bin" in snap.importUris,
                        "busy-cleared-on-done-and-fail",
                        "picked uri=${snap.importUris} busy=${snap.keyBackupBusy} heldKey=${snap.heldKey}",
                    )
                } else {
                    assertCond(
                        snap.importUris == pre.importUris && snap.results == pre.results &&
                            snap.keyBackupBusy == pre.keyBackupBusy,
                        "stale-generation-never-lands",
                        "stale picked uri=${snap.importUris} (was ${pre.importUris}) results=${snap.results}",
                    )
                }
            }
            "cancel-pick" -> {
                if (pre.awaitingPick) {
                    assertCond(
                        !snap.keyBackupBusy && !snap.hasPendingImport &&
                            snap.controlsExport && snap.controlsImport &&
                            snap.results.size == pre.results.size + 1 &&
                            snap.results.lastOrNull()?.startsWith("failure:") == true,
                        "cancel-pick-re-enables",
                        "cancel-pick busy=${snap.keyBackupBusy} pending=${snap.hasPendingImport} " +
                            "controls=${snap.controlsExport}/${snap.controlsImport} results=${snap.results}",
                    )
                } else {
                    assertCond(
                        snap.results == pre.results && snap.keyBackupBusy == pre.keyBackupBusy &&
                            snap.importUris == pre.importUris,
                        "stale-generation-never-lands",
                        "stray cancel-pick results=${snap.results} busy=${snap.keyBackupBusy}",
                    )
                }
            }
        }
        w.state.sync(snap)
    }

    override fun check(w: World<CloneViewModelModelState>) {
        val snap = w.app<CloneViewModelHostApp>("vm").snapshot()
        val controls = keyBackupControls(snap.keyBackupBusy)
        assertCond(
            snap.controlsExport == controls.exportEnabled && snap.controlsImport == controls.importEnabled &&
                controls.exportEnabled == !snap.keyBackupBusy && controls.importEnabled == !snap.keyBackupBusy,
            "cancel-pick-re-enables",
            "busy=${snap.keyBackupBusy} controls=${snap.controlsExport}/${snap.controlsImport}",
        )
        assertCond(
            !snap.keyBackupBusy || snap.hasPendingImport || snap.heldKey > 0,
            "busy-survives-rebind",
            "busy without pending import or held key callback: $snap",
        )
        assertCond(
            !snap.exportInFlight || snap.heldExports > 0,
            "export-single-flight",
            "exportInFlight without a held export callback: $snap",
        )
    }
}

private fun vmSnapshotFromReply(reply: JsonValue): VmSnapshot? {
    val obj = reply as? JsonObject ?: return null
    fun long(name: String, def: Long = 0L): Long = when (val v = obj.entries[name]) {
        is JsonLong -> v.value
        is JsonULong -> v.value.toLong()
        else -> def
    }
    fun strings(name: String): List<String> =
        (obj.entries[name] as? JsonArray)?.items?.mapNotNull { (it as? JsonString)?.value } ?: emptyList()
    fun bool(name: String): Boolean = (obj.entries[name] as? JsonBool)?.value == true
    fun str(name: String): String = (obj.entries[name] as? JsonString)?.value ?: ""
    return VmSnapshot(
        stateKind = str("stateKind"),
        exportInFlight = bool("exportInFlight"),
        exportCalls = long("exportCalls"),
        heldExports = long("heldExports"),
        keyBackupBusy = bool("keyBackupBusy"),
        hasPendingImport = bool("hasPendingImport"),
        awaitingPick = bool("awaitingPick"),
        heldKey = long("heldKey"),
        launchCount = long("launchCount"),
        importUris = strings("importUris"),
        results = strings("results"),
        controlsExport = bool("controlsExport"),
        controlsImport = bool("controlsImport"),
    )
}
