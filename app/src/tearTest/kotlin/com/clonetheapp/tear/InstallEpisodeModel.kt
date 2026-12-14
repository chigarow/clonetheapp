package com.clonetheapp.tear

import android.content.pm.PackageInstaller
import com.clonetheapp.adapters.FakeSessions
import com.clonetheapp.adapters.InstallOutcome
import com.clonetheapp.adapters.InstallSessionCoordinator
import com.clonetheapp.adapters.SessionJournal
import com.clonetheapp.core.error.ErrorCode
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
import java.io.IOException
import java.nio.file.Files
import java.util.ArrayDeque

private val episodePinnedCodes: Set<String> = ErrorCode.entries.map { it.name }.toSet()

internal data class EpisodeSnapshot(
    val lastClaim: Long = -1L,
    val claims: List<Long> = emptyList(),
    val queuedClaims: List<Long> = emptyList(),
    val createdCount: Int = 0,
    val commitCount: Int = 0,
    val outcomeCount: Int = 0,
    val outcomes: List<String> = emptyList(),
    val failedCodes: List<String> = emptyList(),
    val abandoned: List<Int> = emptyList(),
    val journalIds: List<Int> = emptyList(),
    val journalStates: List<String> = emptyList(),
    val aliveIds: List<Int> = emptyList(),
    val ownSessionId: Int = -1,
    val pendingSessions: List<Int> = emptyList(),
    val lastStartStale: Boolean = false,
    val lastStartClaimed: Long = -1L,
    val rawEscapeCount: Int = 0,
    val lastRawEscape: String = "",
)

/** Real [InstallSessionCoordinator] over FakeSessions + a temp SessionJournal, driven by named JSON actions. */
class InstallEpisodeHostApp(ctx: HostCtx) : TearHostApp {
    // Fresh temp dir per trial: tear reuses ctx.dataDir across trials in a batch, and a
    // journal left by a past trial would pose as live state for this trial's provider.
    private val dir: File = Files.createTempDirectory("install-episode-tear").toFile()
    private val member: File = File(dir, "base.apk").apply { writeBytes(byteArrayOf(1, 2, 3)) }

    val provider = FakeSessions()
    val journal = SessionJournal(File(dir, "install-sessions.json"))
    private val coordinator = InstallSessionCoordinator(provider, journal)
    val outcomes = mutableListOf<InstallOutcome>()
    val claims = mutableListOf<Long>()
    val queuedClaims = ArrayDeque<Long>()
    var ownSessionId: Int = -1
    var lastSessionId: Int = -1
    val pendingSessions = mutableListOf<Int>()
    var rawEscapeCount: Int = 0
    var lastRawEscape: String = ""

    // Host mirror of the coordinator episode token: claim() returns it, cancelActive() bumps it.
    private var mirrorEpoch: Long = 0L
    private var lastStartStale: Boolean = false
    private var lastStartClaimed: Long = -1L

    internal fun snapshot(): EpisodeSnapshot {
        val entries = journal.read()
        return EpisodeSnapshot(
            lastClaim = claims.lastOrNull() ?: -1L,
            claims = claims.toList(),
            queuedClaims = queuedClaims.toList(),
            createdCount = provider.createdCount,
            commitCount = provider.commitCount,
            outcomeCount = outcomes.size,
            outcomes = outcomes.map { episodeOutcomeKind(it) },
            failedCodes = outcomes.filterIsInstance<InstallOutcome.Failed>().map { it.code.name },
            abandoned = provider.abandoned.toList(),
            journalIds = entries.map { it.sessionId },
            journalStates = entries.map { it.state.name },
            aliveIds = provider.sessions.keys.toList(),
            ownSessionId = ownSessionId,
            pendingSessions = pendingSessions.toList(),
            lastStartStale = lastStartStale,
            lastStartClaimed = lastStartClaimed,
            rawEscapeCount = rawEscapeCount,
            lastRawEscape = lastRawEscape,
        )
    }

    private fun claimToken(): Long {
        val token = coordinator.claim()
        claims += token
        mirrorEpoch = token
        queuedClaims.addLast(token)
        return token
    }

    private fun doStart(claimed: Long, failMode: String?) {
        lastStartStale = claimed != mirrorEpoch
        lastStartClaimed = claimed
        val createdBefore = provider.createdCount
        val sessionsBefore = provider.sessions.keys.toSet()
        val abandonedBefore = provider.abandoned.toSet()
        var startedSessionId = -1
        val record: (InstallOutcome) -> Unit = { outcome ->
            outcomes += outcome
            if (outcome is InstallOutcome.PendingUserAction) {
                pendingSessions += if (startedSessionId >= 0) startedSessionId else ownSessionId
            }
            if ((outcome is InstallOutcome.Success || outcome is InstallOutcome.Failed) &&
                startedSessionId >= 0 && ownSessionId == startedSessionId
            ) ownSessionId = -1
        }
        try {
            when (failMode) {
                "create" -> {
                    provider.createFailure = IOException("create boom")
                    try {
                        coordinator.start(claimed, listOf(member), "com.clone", record)
                    } finally {
                        provider.createFailure = null
                    }
                }
                "write" -> {
                    provider.failWriteOn = member.name
                    provider.failWriteThrowable = IllegalStateException("session dead")
                    try {
                        coordinator.start(claimed, listOf(member), "com.clone", record)
                    } finally {
                        provider.failWriteOn = null
                    }
                }
                else -> coordinator.start(claimed, listOf(member), "com.clone", record)
            }
        } catch (t: Throwable) {
            rawEscapeCount += 1
            lastRawEscape = t.javaClass.name + ":" + (t.message ?: "")
        }
        if (provider.createdCount > createdBefore) {
            val candidates = (provider.sessions.keys - sessionsBefore) + (provider.abandoned - abandonedBefore)
            val created = candidates.lastOrNull() ?: provider.createdCount
            startedSessionId = created
            lastSessionId = created
            ownSessionId = if (created in journal.read().map { it.sessionId }) created else -1
        }
    }

    override fun act(action: JsonValue): JsonValue {
        val obj = action as? JsonObject ?: throw HostError.defect("invalid action")
        val op = (obj.entries["op"] as? JsonString)?.value ?: throw HostError.defect("invalid action")
        lastStartStale = false
        lastStartClaimed = -1L
        when (op) {
            "prelude" -> doStart(claimToken().also { queuedClaims.remove(it) }, null)
            "claim" -> claimToken()
            "startPending" -> queuedClaims.pollFirst()?.let { doStart(it, null) }
            "startLatest" -> queuedClaims.pollLast()?.let { doStart(it, null) }
            "failCreate" -> doStart(claimToken().also { queuedClaims.remove(it) }, "create")
            "failWrite" -> doStart(claimToken().also { queuedClaims.remove(it) }, "write")
            "cancel" -> {
                try {
                    coordinator.cancelActive()
                } catch (t: Throwable) {
                    rawEscapeCount += 1
                    lastRawEscape = t.javaClass.name + ":" + (t.message ?: "")
                }
                mirrorEpoch += 1
                ownSessionId = -1
            }
            "reconcile" -> try {
                coordinator.reconcile()
            } catch (t: Throwable) {
                rawEscapeCount += 1
                lastRawEscape = t.javaClass.name + ":" + (t.message ?: "")
            }
            "onStatus" -> {
                val sessionSel = (obj.entries["session"] as? JsonString)?.value
                    ?: throw HostError.defect("invalid action")
                val kind = (obj.entries["kind"] as? JsonString)?.value
                    ?: throw HostError.defect("invalid action")
                val sid = when (sessionSel) {
                    "own" -> if (ownSessionId >= 0) ownSessionId else lastSessionId
                    "foreign" -> if (lastSessionId >= 0) lastSessionId + 900000 else 999
                    else -> throw HostError.defect("invalid action")
                }
                val (status, message) = when (kind) {
                    "pending" -> PackageInstaller.STATUS_PENDING_USER_ACTION to null
                    "success" -> PackageInstaller.STATUS_SUCCESS to null
                    "failure" -> PackageInstaller.STATUS_FAILURE to "boom"
                    "storage" -> PackageInstaller.STATUS_FAILURE_STORAGE to null
                    "policy" -> PackageInstaller.STATUS_FAILURE_BLOCKED to
                        "INSTALL_FAILED_POLICY_BLOCKED_BY_ADMIN"
                    else -> throw HostError.defect("invalid action")
                }
                try {
                    coordinator.onStatus(status, message, null, sid)
                } catch (t: Throwable) {
                    rawEscapeCount += 1
                    lastRawEscape = t.javaClass.name + ":" + (t.message ?: "")
                }
            }
            else -> throw HostError.defect("invalid action")
        }
        if (ownSessionId >= 0 && ownSessionId !in journal.read().map { it.sessionId }) ownSessionId = -1
        return observe()
    }

    override fun observe(): JsonValue {
        val s = snapshot()
        return jsonObj(
            "lastClaim" to jsonLong(s.lastClaim),
            "claims" to jsonArr(s.claims.map { jsonLong(it) }),
            "queuedClaims" to jsonArr(s.queuedClaims.map { jsonLong(it) }),
            "createdCount" to jsonLong(s.createdCount.toLong()),
            "commitCount" to jsonLong(s.commitCount.toLong()),
            "outcomeCount" to jsonLong(s.outcomeCount.toLong()),
            "outcomes" to jsonArr(s.outcomes.map { jsonStr(it) }),
            "failedCodes" to jsonArr(s.failedCodes.map { jsonStr(it) }),
            "abandoned" to jsonArr(s.abandoned.map { jsonLong(it.toLong()) }),
            "journalIds" to jsonArr(s.journalIds.map { jsonLong(it.toLong()) }),
            "journalStates" to jsonArr(s.journalStates.map { jsonStr(it) }),
            "aliveIds" to jsonArr(s.aliveIds.map { jsonLong(it.toLong()) }),
            "ownSessionId" to jsonLong(s.ownSessionId.toLong()),
            "pendingSessions" to jsonArr(s.pendingSessions.map { jsonLong(it.toLong()) }),
            "lastStartStale" to jsonBool(s.lastStartStale),
            "lastStartClaimed" to jsonLong(s.lastStartClaimed),
            "rawEscapeCount" to jsonLong(s.rawEscapeCount.toLong()),
            "lastRawEscape" to jsonStr(s.lastRawEscape),
        )
    }

    private fun episodeOutcomeKind(outcome: InstallOutcome): String = when (outcome) {
        is InstallOutcome.PendingUserAction -> "PendingUserAction"
        is InstallOutcome.Success -> "Success"
        is InstallOutcome.Failed -> "Failed:" + outcome.code.name
    }
}

/** Oracle mirror synced from each reply snapshot after its transition asserts; reply order is execution order, so concurrent rounds stay sequential here. */
class InstallEpisodeModelState {
    var lastClaim: Long = -1L
    var claims: List<Long> = emptyList()
    var queuedClaims: List<Long> = emptyList()
    var createdCount: Int = 0
    var commitCount: Int = 0
    var outcomeCount: Int = 0
    var outcomes: List<String> = emptyList()
    var failedCodes: List<String> = emptyList()
    var abandoned: List<Int> = emptyList()
    var journalIds: List<Int> = emptyList()
    var journalStates: List<String> = emptyList()
    var aliveIds: List<Int> = emptyList()
    var ownSessionId: Int = -1
    var pendingSessions: List<Int> = emptyList()
    var rawEscapeCount: Int = 0

    internal fun sync(s: EpisodeSnapshot) {
        lastClaim = s.lastClaim
        claims = s.claims
        queuedClaims = s.queuedClaims
        createdCount = s.createdCount
        commitCount = s.commitCount
        outcomeCount = s.outcomeCount
        outcomes = s.outcomes
        failedCodes = s.failedCodes
        abandoned = s.abandoned
        journalIds = s.journalIds
        journalStates = s.journalStates
        aliveIds = s.aliveIds
        ownSessionId = s.ownSessionId
        pendingSessions = s.pendingSessions
        rawEscapeCount = s.rawEscapeCount
    }
}

/**
 * Install-episode model (pass 1): claim/onStatus/cancel/reconcile against the real
 * InstallSessionCoordinator. Eight named invariants are asserted in reply; quiet
 * checks re-assert the global ones. Setup prelude (claimStart) reaches a live
 * committed session before status actions are offered.
 */
class InstallEpisodeModel : TearTest<InstallEpisodeModelState> {
    override fun info(): TestInfo = TestInfo(
        id = "install-episode",
        description = "install episode invariants on the real InstallSessionCoordinator",
        maxSteps = 10,
        hosts = listOf("episode"),
        concurrency = 2,
    )

    override fun hosts(): Map<String, (HostCtx) -> TearHostApp> =
        mapOf("episode" to { ctx -> InstallEpisodeHostApp(ctx) })

    override fun state(): InstallEpisodeModelState = InstallEpisodeModelState()

    override fun encodeState(state: InstallEpisodeModelState): JsonValue = jsonObj(
        "created" to jsonLong(state.createdCount.toLong()),
        "outcomes" to jsonLong(state.outcomeCount.toLong()),
        "own" to jsonLong(state.ownSessionId.toLong()),
        "lastClaim" to jsonLong(state.lastClaim),
    )

    override fun choices(w: World<InstallEpisodeModelState>): List<Choice> {
        fun exact(op: String, weight: Int? = null): Choice = Choice.exact(jsonObj("op" to jsonStr(op)), weight)
        fun status(session: String, kind: String, weight: Int? = null): Choice =
            Choice.exact(jsonObj("op" to jsonStr("onStatus"), "session" to jsonStr(session), "kind" to jsonStr(kind)), weight)
        val snap = w.app<InstallEpisodeHostApp>("episode").snapshot()
        return when {
            snap.ownSessionId >= 0 -> mutableListOf(
                status("own", "pending", 2),
                status("own", "success", 2),
                status("own", "failure"),
                status("own", "storage"),
                status("own", "policy"),
                status("foreign", "pending"),
                status("foreign", "success"),
                exact("cancel", 2),
                exact("reconcile", 2),
                exact("claim"),
            ).apply { if (snap.queuedClaims.isNotEmpty()) add(0, exact("startPending", 2)) }
            snap.queuedClaims.isNotEmpty() -> listOf(
                exact("startPending", 3),
                exact("startLatest", 2),
                exact("claim", 2),
                exact("cancel", 2),
                exact("reconcile"),
            )
            else -> listOf(
                exact("prelude", 3),
                exact("claim", 2),
                exact("failCreate"),
                exact("failWrite"),
                exact("cancel"),
                exact("reconcile"),
            )
        }
    }

    override fun act(w: World<InstallEpisodeModelState>, action: JsonValue) {
        w.send("episode", action)
    }

    override fun reply(w: World<InstallEpisodeModelState>, sent: dev.tear.host.Sent, reply: JsonValue) {
        val obj = sent.action as? JsonObject ?: return
        val op = (obj.entries["op"] as? JsonString)?.value ?: return
        val snap = episodeSnapshotFromReply(reply) ?: return
        val st = w.state
        val preOwn = st.ownSessionId
        val preCreated = st.createdCount
        val preCommits = st.commitCount
        val preOutcomes = st.outcomeCount
        val preAbandoned = st.abandoned.size
        val preJournal = st.journalIds
        val prePending = st.pendingSessions

        if (op in setOf("prelude", "claim", "failCreate", "failWrite")) {
            assertCond(
                snap.lastClaim > st.lastClaim,
                "claim-token-monotonic",
                "claim moved ${st.lastClaim} -> ${snap.lastClaim}",
            )
        }

        when (op) {
            "startPending", "startLatest" -> {
                if (snap.lastStartStale) {
                    assertCond(
                        snap.createdCount == preCreated && snap.outcomeCount == preOutcomes &&
                            snap.commitCount == preCommits,
                        "stale-claim-no-session-no-outcome",
                        "stale claim ${snap.lastStartClaimed} created=${snap.createdCount} (was $preCreated) " +
                            "outcomes=${snap.outcomeCount} (was $preOutcomes)",
                    )
                } else if (snap.lastStartClaimed >= 0) {
                    assertCond(
                        snap.createdCount == preCreated + 1,
                        "stale-claim-no-session-no-outcome",
                        "current claim ${snap.lastStartClaimed} created=${snap.createdCount} (was $preCreated)",
                    )
                }
            }
            "cancel" -> {
                val hadLive = preOwn >= 0
                val delta = snap.abandoned.size - preAbandoned
                assertCond(
                    delta == (if (hadLive) 1 else 0) &&
                        snap.abandoned.toSet().size == snap.abandoned.size &&
                        snap.outcomeCount == preOutcomes &&
                        (!hadLive || snap.abandoned.lastOrNull() == preOwn) &&
                        (!hadLive || preOwn !in snap.journalIds),
                    "cancel-abandons-exactly-once",
                    "cancel delta=$delta hadLive=$hadLive preOwn=$preOwn abandoned=${snap.abandoned} " +
                        "outcomes=${snap.outcomeCount} (was $preOutcomes) journal=${snap.journalIds}",
                )
            }
            "onStatus" -> {
                val sessionSel = (obj.entries["session"] as? JsonString)?.value
                val kind = (obj.entries["kind"] as? JsonString)?.value
                val isOwnLive = sessionSel == "own" && preOwn >= 0
                if (!isOwnLive) {
                    assertCond(
                        snap.outcomeCount == preOutcomes && snap.createdCount == preCreated &&
                            snap.journalIds == preJournal,
                        "status-only-own-session",
                        "foreign/stale status session=$sessionSel kind=$kind outcomes=" +
                            "${snap.outcomeCount} (was $preOutcomes) journal=${snap.journalIds} (was $preJournal)",
                    )
                } else when (kind) {
                    "pending" -> {
                        val wasPending = preOwn in prePending
                        val pendingDelta = snap.pendingSessions.count { it == preOwn } -
                            prePending.count { it == preOwn }
                        val idx = snap.journalIds.indexOf(preOwn)
                        val jState = if (idx >= 0) snap.journalStates.getOrElse(idx) { "" } else ""
                        assertCond(
                            pendingDelta == (if (wasPending) 0 else 1) &&
                                snap.outcomes.count { it == "PendingUserAction" } ==
                                    st.outcomes.count { it == "PendingUserAction" } + (if (wasPending) 0 else 1) &&
                                idx >= 0 && jState == "ACTIVE",
                            "pending-user-action-once-journal-active",
                            "pending delta=$pendingDelta wasPending=$wasPending journal=${snap.journalIds} state=$jState",
                        )
                    }
                    "success", "failure", "storage", "policy" -> {
                        val expected = when (kind) {
                            "success" -> "Success"
                            "storage" -> "Failed:INSUFFICIENT_STORAGE"
                            "policy" -> "Failed:INSTALL_POLICY_BLOCKED"
                            else -> "Failed:INSTALL_SESSION_FAILED"
                        }
                        assertCond(
                            snap.outcomeCount == preOutcomes + 1 &&
                                snap.outcomes.lastOrNull() == expected &&
                                preOwn !in snap.journalIds,
                            "terminal-clears-journal",
                            "terminal kind=$kind outcomes=${snap.outcomes} journal=${snap.journalIds} session=$preOwn",
                        )
                        if (kind != "success") {
                            assertCond(
                                snap.failedCodes.lastOrNull() in episodePinnedCodes && snap.rawEscapeCount == 0,
                                "session-failures-typed",
                                "failedCodes=${snap.failedCodes} raw=${snap.rawEscapeCount}",
                            )
                        }
                    }
                }
            }
            "reconcile" -> {
                val preserved = preJournal.filter { it in snap.aliveIds }
                assertCond(
                    preserved.all { it in snap.journalIds } && snap.outcomeCount == preOutcomes,
                    "reconcile-preserves-awaiting",
                    "reconcile preserved=$preserved journal=${snap.journalIds} (was $preJournal) alive=${snap.aliveIds}",
                )
            }
            "failCreate" -> {
                assertCond(
                    snap.outcomeCount == preOutcomes + 1 &&
                        snap.failedCodes.lastOrNull() in episodePinnedCodes &&
                        snap.createdCount == preCreated && snap.rawEscapeCount == 0,
                    "session-failures-typed",
                    "failCreate outcomes=${snap.outcomes} failed=${snap.failedCodes} raw=${snap.rawEscapeCount}",
                )
            }
            "failWrite" -> {
                assertCond(
                    snap.outcomeCount == preOutcomes + 1 &&
                        snap.failedCodes.lastOrNull() in episodePinnedCodes &&
                        snap.createdCount == preCreated + 1 && snap.rawEscapeCount == 0,
                    "session-failures-typed",
                    "failWrite outcomes=${snap.outcomes} failed=${snap.failedCodes} raw=${snap.rawEscapeCount}",
                )
            }
        }
        st.sync(snap)
    }

    override fun check(w: World<InstallEpisodeModelState>) {
        val snap = w.app<InstallEpisodeHostApp>("episode").snapshot()
        assertCond(
            snap.claims.zipWithNext().all { (a, b) -> b > a },
            "claim-token-monotonic",
            "claims=${snap.claims}",
        )
        assertCond(
            snap.abandoned.toSet().size == snap.abandoned.size,
            "cancel-abandons-exactly-once",
            "abandoned=${snap.abandoned}",
        )
        assertCond(
            snap.failedCodes.all { it in episodePinnedCodes } && snap.rawEscapeCount == 0,
            "session-failures-typed",
            "failed=${snap.failedCodes} raw=${snap.rawEscapeCount}:${snap.lastRawEscape}",
        )
        assertCond(
            snap.journalIds.all { it in snap.aliveIds },
            "terminal-clears-journal",
            "journal=${snap.journalIds} alive=${snap.aliveIds}",
        )
        assertCond(
            snap.pendingSessions.size == snap.pendingSessions.toSet().size,
            "pending-user-action-once-journal-active",
            "pendingSessions=${snap.pendingSessions}",
        )
    }
}

private fun episodeSnapshotFromReply(reply: JsonValue): EpisodeSnapshot? {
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
    return EpisodeSnapshot(
        lastClaim = long("lastClaim", -1L),
        claims = longs("claims"),
        queuedClaims = longs("queuedClaims"),
        createdCount = long("createdCount").toInt(),
        commitCount = long("commitCount").toInt(),
        outcomeCount = long("outcomeCount").toInt(),
        outcomes = strings("outcomes"),
        failedCodes = strings("failedCodes"),
        abandoned = longs("abandoned").map { it.toInt() },
        journalIds = longs("journalIds").map { it.toInt() },
        journalStates = strings("journalStates"),
        aliveIds = longs("aliveIds").map { it.toInt() },
        ownSessionId = long("ownSessionId", -1L).toInt(),
        pendingSessions = longs("pendingSessions").map { it.toInt() },
        lastStartStale = (obj.entries["lastStartStale"] as? JsonBool)?.value == true,
        lastStartClaimed = long("lastStartClaimed", -1L),
        rawEscapeCount = long("rawEscapeCount").toInt(),
        lastRawEscape = (obj.entries["lastRawEscape"] as? JsonString)?.value ?: "",
    )
}
