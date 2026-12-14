package com.clonetheapp.tear

import com.clonetheapp.adapters.CloneHistoryStore
import com.clonetheapp.adapters.HistoryEntry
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
import java.io.File
import java.nio.file.Files
import java.util.UUID

internal data class HistorySnapshot(
    val keys: List<String> = emptyList(),
    val updateds: List<Long> = emptyList(),
    val createds: List<Long> = emptyList(),
    val originals: List<String> = emptyList(),
    val lastInstalls: List<String> = emptyList(),
    val labels: List<String> = emptyList(),
    val tempStaleExists: Boolean = false,
    val tempFreshExists: Boolean = false,
    val tempUnrelatedExists: Boolean = false,
    val cloneTempCount: Long = 0L,
    val lastOp: String = "",
    val lastKey: String = "",
    val lastIncomingCreated: Long = 0L,
    val lastIncomingOriginal: String = "",
    val lastIncomingLastInstall: String = "",
    val lastPreExists: Boolean = false,
    val lastPreCreated: Long = 0L,
    val lastPreOriginal: String = "",
    val lastPreLastInstall: String = "",
    val lastMarkStatus: String = "",
    val corruptKind: String = "",
    val failedWriteThrew: Boolean = false,
    val failedWriteTempCount: Long = 0L,
    val lastFileUnchanged: Boolean = true,
)

/** Real [CloneHistoryStore] over a per-trial temp dir under HostCtx.dataDir (or a fresh temp dir when blank). */
class HistoryStoreHostApp(ctx: HostCtx) : TearHostApp {
    // Unique temp dir per trial: tear may reuse ctx.dataDir across trials in a batch.
    private val dir: File = if (ctx.dataDir.isNotBlank()) {
        File(ctx.dataDir, "history-store-" + UUID.randomUUID().toString()).apply { mkdirs() }
    } else {
        Files.createTempDirectory("history-store-tear").toFile()
    }
    private val file: File = CloneHistoryStore.fileFor(dir)
    private var store = CloneHistoryStore(file)
    private var counter: Long = 100L
    private var seq: Long = 0L

    private var lastOp: String = ""
    private var lastKey: String = ""
    private var lastIncomingCreated: Long = 0L
    private var lastIncomingOriginal: String = ""
    private var lastIncomingLastInstall: String = ""
    private var lastPreExists: Boolean = false
    private var lastPreCreated: Long = 0L
    private var lastPreOriginal: String = ""
    private var lastPreLastInstall: String = ""
    private var lastMarkStatus: String = ""
    private var corruptKind: String = ""
    private var failedWriteThrew: Boolean = false
    private var failedWriteTempCount: Long = 0L
    private var lastFileUnchanged: Boolean = true

    private fun makeEntry(key: String, original: String, lastInstall: String, label: String = "Original"): HistoryEntry {
        seq += 1
        return HistoryEntry(
            clonePackage = key,
            originalPackage = original,
            originalLabel = "Original",
            labelLiteral = label,
            keepOriginalLabel = false,
            sourceKind = "installed",
            sourceVersionCode = 7L,
            createdAtMs = 500L + seq * 13,
            updatedAtMs = counter++,
            lastInstall = lastInstall,
        )
    }

    private fun capturePre(key: String) {
        val pre = store.list().firstOrNull { it.clonePackage == key }
        lastPreExists = pre != null
        lastPreCreated = pre?.createdAtMs ?: 0L
        lastPreOriginal = pre?.originalPackage ?: ""
        lastPreLastInstall = pre?.lastInstall ?: ""
    }

    private fun cloneTempFiles(): List<File> =
        dir.listFiles().orEmpty().filter { it.name.startsWith("clone-history-") && it.name.endsWith(".tmp") }

    private fun cleanupPlanted() {
        for (name in listOf("clone-history-stale.tmp", "clone-history-fresh.tmp", "keep.tmp")) {
            val f = File(dir, name)
            if (f.isFile) f.delete()
        }
    }

    private fun fileTextOrNull(): String? =
        if (file.isFile) runCatching { file.readText() }.getOrNull() else null

    internal fun snapshot(): HistorySnapshot {
        val entries = store.list()
        return HistorySnapshot(
            keys = entries.map { it.clonePackage },
            updateds = entries.map { it.updatedAtMs },
            createds = entries.map { it.createdAtMs },
            originals = entries.map { it.originalPackage },
            lastInstalls = entries.map { it.lastInstall },
            labels = entries.map { it.labelLiteral ?: "<null>" },
            tempStaleExists = File(dir, "clone-history-stale.tmp").exists(),
            tempFreshExists = File(dir, "clone-history-fresh.tmp").exists(),
            tempUnrelatedExists = File(dir, "keep.tmp").exists(),
            cloneTempCount = cloneTempFiles().size.toLong(),
            lastOp = lastOp,
            lastKey = lastKey,
            lastIncomingCreated = lastIncomingCreated,
            lastIncomingOriginal = lastIncomingOriginal,
            lastIncomingLastInstall = lastIncomingLastInstall,
            lastPreExists = lastPreExists,
            lastPreCreated = lastPreCreated,
            lastPreOriginal = lastPreOriginal,
            lastPreLastInstall = lastPreLastInstall,
            lastMarkStatus = lastMarkStatus,
            corruptKind = corruptKind,
            failedWriteThrew = failedWriteThrew,
            failedWriteTempCount = failedWriteTempCount,
            lastFileUnchanged = lastFileUnchanged,
        )
    }

    override fun act(action: JsonValue): JsonValue {
        val obj = action as? JsonObject ?: throw HostError.defect("invalid action")
        val op = (obj.entries["op"] as? JsonString)?.value ?: throw HostError.defect("invalid action")
        lastOp = op
        lastKey = ""
        lastIncomingCreated = 0L
        lastIncomingOriginal = ""
        lastIncomingLastInstall = ""
        lastPreExists = false
        lastPreCreated = 0L
        lastPreOriginal = ""
        lastPreLastInstall = ""
        lastMarkStatus = ""
        corruptKind = ""
        failedWriteThrew = false
        failedWriteTempCount = 0L
        cleanupPlanted()
        val beforeText = fileTextOrNull()
        when (op) {
            "upsertA" -> doUpsert(makeEntry("a", "com.original", "none"))
            "upsertB" -> doUpsert(makeEntry("b", "com.original", "none"))
            "upsertApending" -> doUpsert(makeEntry("a", "com.original", "pending"))
            "upsertBpending" -> doUpsert(makeEntry("b", "com.original", "pending"))
            "upsertAalt" -> doUpsert(makeEntry("a", "com.other", "none", label = "Alt"))
            "markApending" -> doMark("a", "pending")
            "markAinstalled" -> doMark("a", "installed")
            "markBfailed" -> doMark("b", "failed")
            "markMissing" -> doMark("missing", "failed")
            "removeA" -> doRemove("a")
            "removeB" -> doRemove("b")
            "removeMissing" -> doRemove("missing")
            "clear" -> store.clear()
            "restart" -> store = CloneHistoryStore(file)
            "corruptMalformed" -> {
                corruptKind = "malformed"
                val valid = fileTextOrNull() ?: "[]"
                val body = valid.removeSurrounding("[", "]")
                file.writeText(if (body.isBlank()) """[{"clonePackage":null}]""" else """[$body,{"clonePackage":null}]""")
            }
            "corruptUnterminated" -> {
                corruptKind = "unterminated"
                val valid = fileTextOrNull() ?: ""
                val marker = "\"labelLiteral\":\"Original\""
                if (valid.contains(marker)) {
                    file.writeText(valid.replaceFirst(marker, "\"labelLiteral\":\"Original"))
                } else {
                    file.writeText("""[{"clonePackage":"a","originalPac""")
                }
            }
            "sweepTemps" -> {
                dir.mkdirs()
                val old = System.currentTimeMillis() - 11 * 60_000
                File(dir, "clone-history-stale.tmp").apply { writeText("x"); setLastModified(old) }
                File(dir, "clone-history-fresh.tmp").apply { writeText("x") }
                File(dir, "keep.tmp").apply { writeText("x"); setLastModified(old) }
                store = CloneHistoryStore(file)
                val probe = makeEntry("probe", "com.original", "none")
                lastKey = "probe"
                store.upsert(probe)
                store.remove("probe")
            }
            "failWrite" -> {
                val backup = fileTextOrNull()
                file.delete()
                file.mkdirs()
                val probe = makeEntry("probefail", "com.original", "none")
                lastKey = "probefail"
                try {
                    store.upsert(probe)
                    failedWriteThrew = false
                } catch (e: Exception) {
                    failedWriteThrew = true
                    failedWriteTempCount = cloneTempFiles().size.toLong()
                }
                file.delete()
                if (backup != null) file.writeText(backup)
            }
            else -> throw HostError.defect("invalid action")
        }
        lastFileUnchanged = beforeText == fileTextOrNull()
        return observe()
    }

    private fun doUpsert(entry: HistoryEntry) {
        lastKey = entry.clonePackage
        lastIncomingCreated = entry.createdAtMs
        lastIncomingOriginal = entry.originalPackage
        lastIncomingLastInstall = entry.lastInstall
        capturePre(entry.clonePackage)
        store.upsert(entry)
    }

    private fun doMark(key: String, status: String) {
        lastKey = key
        lastMarkStatus = status
        capturePre(key)
        store.markInstall(key, status)
    }

    private fun doRemove(key: String) {
        lastKey = key
        capturePre(key)
        store.remove(key)
    }

    override fun observe(): JsonValue {
        val s = snapshot()
        return jsonObj(
            "keys" to jsonArr(s.keys.map { jsonStr(it) }),
            "updateds" to jsonArr(s.updateds.map { jsonLong(it) }),
            "createds" to jsonArr(s.createds.map { jsonLong(it) }),
            "originals" to jsonArr(s.originals.map { jsonStr(it) }),
            "lastInstalls" to jsonArr(s.lastInstalls.map { jsonStr(it) }),
            "labels" to jsonArr(s.labels.map { jsonStr(it) }),
            "tempStaleExists" to jsonBool(s.tempStaleExists),
            "tempFreshExists" to jsonBool(s.tempFreshExists),
            "tempUnrelatedExists" to jsonBool(s.tempUnrelatedExists),
            "cloneTempCount" to jsonLong(s.cloneTempCount),
            "lastOp" to jsonStr(s.lastOp),
            "lastKey" to jsonStr(s.lastKey),
            "lastIncomingCreated" to jsonLong(s.lastIncomingCreated),
            "lastIncomingOriginal" to jsonStr(s.lastIncomingOriginal),
            "lastIncomingLastInstall" to jsonStr(s.lastIncomingLastInstall),
            "lastPreExists" to jsonBool(s.lastPreExists),
            "lastPreCreated" to jsonLong(s.lastPreCreated),
            "lastPreOriginal" to jsonStr(s.lastPreOriginal),
            "lastPreLastInstall" to jsonStr(s.lastPreLastInstall),
            "lastMarkStatus" to jsonStr(s.lastMarkStatus),
            "corruptKind" to jsonStr(s.corruptKind),
            "failedWriteThrew" to jsonBool(s.failedWriteThrew),
            "failedWriteTempCount" to jsonLong(s.failedWriteTempCount),
            "lastFileUnchanged" to jsonBool(s.lastFileUnchanged),
        )
    }
}

/** Oracle mirror synced from each reply snapshot after its transition asserts. */
class HistoryStoreModelState {
    var keys: List<String> = emptyList()
    var updateds: List<Long> = emptyList()
    var createds: List<Long> = emptyList()
    var originals: List<String> = emptyList()
    var lastInstalls: List<String> = emptyList()
    var labels: List<String> = emptyList()

    internal fun sync(s: HistorySnapshot) {
        keys = s.keys
        updateds = s.updateds
        createds = s.createds
        originals = s.originals
        lastInstalls = s.lastInstalls
        labels = s.labels
    }

    fun lastInstallOf(key: String): String? {
        val idx = keys.indexOf(key)
        return if (idx >= 0) lastInstalls.getOrElse(idx) { "" } else null
    }
}

/**
 * History-store model: real CloneHistoryStore driven by named actions against a
 * per-trial temp file. Nine named invariants are asserted in reply; the
 * descending-list invariant is also re-asserted at quiet check.
 */
class HistoryStoreModel : TearTest<HistoryStoreModelState> {
    override fun info(): TestInfo = TestInfo(
        id = "history-store",
        description = "history store invariants on the real CloneHistoryStore",
        maxSteps = 12,
        hosts = listOf("history"),
        concurrency = 2,
    )

    override fun hosts(): Map<String, (HostCtx) -> TearHostApp> =
        mapOf("history" to { ctx -> HistoryStoreHostApp(ctx) })

    override fun state(): HistoryStoreModelState = HistoryStoreModelState()

    override fun encodeState(state: HistoryStoreModelState): JsonValue = jsonObj(
        "entries" to jsonLong(state.keys.size.toLong()),
        "keys" to jsonArr(state.keys.map { jsonStr(it) }),
    )

    override fun choices(w: World<HistoryStoreModelState>): List<Choice> {
        fun exact(op: String, weight: Int? = null): Choice = Choice.exact(jsonObj("op" to jsonStr(op)), weight)
        val snap = w.app<HistoryStoreHostApp>("history").snapshot()
        return if (snap.keys.isEmpty()) {
            listOf(
                exact("upsertA", 3),
                exact("upsertB", 2),
                exact("upsertApending"),
                exact("clear"),
                exact("restart"),
            )
        } else {
            listOf(
                exact("upsertA", 3),
                exact("upsertB", 2),
                exact("upsertApending", 2),
                exact("upsertBpending"),
                exact("upsertAalt"),
                exact("markApending", 2),
                exact("markAinstalled"),
                exact("markBfailed"),
                exact("markMissing"),
                exact("removeA"),
                exact("removeB"),
                exact("removeMissing"),
                exact("restart", 2),
                exact("corruptMalformed", 2),
                exact("corruptUnterminated"),
                exact("sweepTemps"),
                exact("failWrite"),
                exact("clear"),
            )
        }
    }

    override fun act(w: World<HistoryStoreModelState>, action: JsonValue) {
        w.send("history", action)
    }

    override fun reply(w: World<HistoryStoreModelState>, sent: dev.tear.host.Sent, reply: JsonValue) {
        val obj = sent.action as? JsonObject ?: return
        val op = (obj.entries["op"] as? JsonString)?.value ?: return
        val snap = historySnapshotFromReply(reply) ?: return
        val st = w.state
        val preKeys = st.keys
        val postIdx = snap.keys.indexOf(snap.lastKey)

        when (op) {
            "upsertA", "upsertB", "upsertApending", "upsertBpending", "upsertAalt" -> {
                if (snap.lastPreExists) {
                    val expectedCreated = if (snap.lastPreOriginal == snap.lastIncomingOriginal) {
                        snap.lastPreCreated
                    } else {
                        snap.lastIncomingCreated
                    }
                    assertCond(
                        postIdx >= 0 && snap.createds.getOrElse(postIdx) { -1L } == expectedCreated,
                        "created-preserved-same-package",
                        "upsert key=${snap.lastKey} preOriginal=${snap.lastPreOriginal} " +
                            "incomingOriginal=${snap.lastIncomingOriginal} created=${snap.createds} expected=$expectedCreated",
                    )
                }
                if (snap.lastPreExists && snap.lastPreLastInstall == "pending") {
                    assertCond(
                        postIdx >= 0 && snap.lastInstalls.getOrElse(postIdx) { "" } == "pending",
                        "pending-survives-upsert",
                        "upsert key=${snap.lastKey} incoming=${snap.lastIncomingLastInstall} " +
                            "lastInstalls=${snap.lastInstalls} keys=${snap.keys}",
                    )
                }
                if (snap.lastPreExists && snap.lastPreLastInstall in setOf("installed", "failed")) {
                    assertCond(
                        postIdx >= 0 && snap.lastInstalls.getOrElse(postIdx) { "" } == snap.lastIncomingLastInstall,
                        "stale-outcomes-reset",
                        "upsert key=${snap.lastKey} preLastInstall=${snap.lastPreLastInstall} " +
                            "incoming=${snap.lastIncomingLastInstall} lastInstalls=${snap.lastInstalls}",
                    )
                }
            }
            "markApending", "markAinstalled", "markBfailed", "markMissing" -> {
                if (!snap.lastPreExists) {
                    val preByKey = preKeys.zip(st.lastInstalls).toMap()
                    val postByKey = snap.keys.zip(snap.lastInstalls).toMap()
                    assertCond(
                        snap.lastKey !in preKeys && postByKey == preByKey && snap.lastFileUnchanged,
                        "markinstall-missing-noop",
                        "markInstall missing key=${snap.lastKey} status=${snap.lastMarkStatus} " +
                            "pre=$preByKey post=$postByKey fileUnchanged=${snap.lastFileUnchanged}",
                    )
                } else {
                    assertCond(
                        postIdx >= 0 && snap.lastInstalls.getOrElse(postIdx) { "" } == snap.lastMarkStatus,
                        "markinstall-missing-noop",
                        "markInstall existing key=${snap.lastKey} expected=${snap.lastMarkStatus} " +
                            "lastInstalls=${snap.lastInstalls} keys=${snap.keys}",
                    )
                }
            }
            "removeA", "removeB", "removeMissing" -> {
                val expected = preKeys.filter { it != snap.lastKey }
                assertCond(
                    snap.keys == expected,
                    "remove-clear-empty",
                    "remove key=${snap.lastKey} pre=$preKeys post=${snap.keys}",
                )
            }
            "clear" -> assertCond(
                snap.keys.isEmpty(),
                "remove-clear-empty",
                "clear left keys=${snap.keys}",
            )
            "restart" -> assertCond(
                snap.keys == preKeys && snap.keys.zip(snap.lastInstalls).toMap() ==
                    preKeys.zip(st.lastInstalls).toMap(),
                "list-desc-by-updated",
                "restart lost entries pre=$preKeys post=${snap.keys}",
            )
            "corruptMalformed" -> assertCond(
                snap.keys == preKeys,
                "malformed-records-skipped-unterminated-voids",
                "malformed record changed keys pre=$preKeys post=${snap.keys}",
            )
            "corruptUnterminated" -> assertCond(
                snap.keys.isEmpty(),
                "malformed-records-skipped-unterminated-voids",
                "unterminated file should void whole store, keys=${snap.keys} (was $preKeys)",
            )
            "sweepTemps" -> assertCond(
                !snap.tempStaleExists && snap.tempFreshExists && snap.tempUnrelatedExists &&
                    snap.keys == preKeys,
                "tempsweep-age-only",
                "sweep staleExists=${snap.tempStaleExists} freshExists=${snap.tempFreshExists} " +
                    "unrelatedExists=${snap.tempUnrelatedExists} keys=${snap.keys} (was $preKeys)",
            )
            "failWrite" -> assertCond(
                snap.failedWriteThrew && snap.failedWriteTempCount == 0L,
                "failed-write-deletes-temp",
                "failWrite threw=${snap.failedWriteThrew} tempCount=${snap.failedWriteTempCount} " +
                    "cloneTemps=${snap.cloneTempCount}",
            )
        }
        st.sync(snap)
    }

    override fun check(w: World<HistoryStoreModelState>) {
        val snap = w.app<HistoryStoreHostApp>("history").snapshot()
        assertCond(
            snap.updateds.zipWithNext().all { (a, b) -> a >= b },
            "list-desc-by-updated",
            "updateds=${snap.updateds} keys=${snap.keys}",
        )
        assertCond(
            snap.keys.size == snap.keys.toSet().size,
            "list-desc-by-updated",
            "duplicate keys=${snap.keys}",
        )
    }
}

private fun historySnapshotFromReply(reply: JsonValue): HistorySnapshot? {
    val obj = reply as? JsonObject ?: return null
    fun long(name: String, def: Long = 0L): Long = when (val v = obj.entries[name]) {
        is JsonLong -> v.value
        is JsonULong -> v.value.toLong()
        else -> def
    }
    fun longs(name: String): List<Long> =
        (obj.entries[name] as? JsonArray)?.items?.mapNotNull {
            when (it) {
                is JsonLong -> it.value
                is JsonULong -> it.value.toLong()
                else -> null
            }
        } ?: emptyList()
    fun strings(name: String): List<String> =
        (obj.entries[name] as? JsonArray)?.items?.mapNotNull { (it as? JsonString)?.value } ?: emptyList()
    fun bool(name: String): Boolean = (obj.entries[name] as? JsonBool)?.value == true
    fun str(name: String): String = (obj.entries[name] as? JsonString)?.value ?: ""
    return HistorySnapshot(
        keys = strings("keys"),
        updateds = longs("updateds"),
        createds = longs("createds"),
        originals = strings("originals"),
        lastInstalls = strings("lastInstalls"),
        labels = strings("labels"),
        tempStaleExists = bool("tempStaleExists"),
        tempFreshExists = bool("tempFreshExists"),
        tempUnrelatedExists = bool("tempUnrelatedExists"),
        cloneTempCount = long("cloneTempCount"),
        lastOp = str("lastOp"),
        lastKey = str("lastKey"),
        lastIncomingCreated = long("lastIncomingCreated"),
        lastIncomingOriginal = str("lastIncomingOriginal"),
        lastIncomingLastInstall = str("lastIncomingLastInstall"),
        lastPreExists = bool("lastPreExists"),
        lastPreCreated = long("lastPreCreated"),
        lastPreOriginal = str("lastPreOriginal"),
        lastPreLastInstall = str("lastPreLastInstall"),
        lastMarkStatus = str("lastMarkStatus"),
        corruptKind = str("corruptKind"),
        failedWriteThrew = bool("failedWriteThrew"),
        failedWriteTempCount = long("failedWriteTempCount"),
        lastFileUnchanged = bool("lastFileUnchanged"),
    )
}
