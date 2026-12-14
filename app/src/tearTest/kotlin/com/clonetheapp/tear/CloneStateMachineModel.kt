package com.clonetheapp.tear

import com.clonetheapp.core.container.CloneArtifact
import com.clonetheapp.domain.CloneEvent
import com.clonetheapp.domain.CloneState
import com.clonetheapp.domain.CloneStateMachine
import com.clonetheapp.domain.SourceSummary
import dev.tear.host.Choice
import dev.tear.host.HostCtx
import dev.tear.host.HostError
import dev.tear.host.TearHostApp
import dev.tear.host.TearTest
import dev.tear.host.World
import dev.tear.host.assertCond
import dev.tear.host.connectAndServe
import dev.tear.host.json.JsonArray
import dev.tear.host.json.JsonBool
import dev.tear.host.json.JsonObject
import dev.tear.host.json.JsonParser
import dev.tear.host.json.JsonString
import dev.tear.host.json.JsonValue
import dev.tear.host.json.JsonWriter
import dev.tear.host.json.jsonArr
import dev.tear.host.json.jsonBool
import dev.tear.host.json.jsonInt
import dev.tear.host.json.jsonLong
import dev.tear.host.json.jsonObj
import dev.tear.host.json.jsonStr
import dev.tear.host.serveTests
import dev.tear.host.serveTestsOn
import dev.tear.host.wire.TestInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.ArrayDeque

// ponytail: IntentSender cannot be constructed on the JVM (android stub jar), so
// user-action-ready is exercised with a null sender; acceptance and state shape are
// machine-observable, carrying of a real sender stays device-verified (see
// CloneStateMachine InstallPending doc). Upgrade path: androidTest tear host.

private val summary = SourceSummary("com.foo", "Photos", resolvedLabel = "Photos")
private val artifact = CloneArtifact.SingleApk(File("clone.apk"))

/** One fresh real [CloneStateMachine] per trial, driven by named JSON actions. */
class CloneHostApp : TearHostApp {
    val machine = CloneStateMachine()

    fun stateKind(): String = when (machine.state) {
        is CloneState.Idle -> "Idle"
        is CloneState.SourceReady -> "SourceReady"
        is CloneState.FormConfirmed -> "FormConfirmed"
        is CloneState.Running -> "Running"
        is CloneState.InstallPending -> "InstallPending"
        is CloneState.Done -> "Done"
        is CloneState.Failed -> "Failed"
    }

    private fun preludeToRunning() {
        machine.dispatch(CloneEvent.FilePicked(summary))
        machine.dispatch(CloneEvent.FormSubmitted("com.foo2", "Photos 2", keepOriginalLabel = false))
        machine.dispatch(CloneEvent.Progress("run", 40))
    }

    override fun act(action: JsonValue): JsonValue {
        val op = ((action as? JsonObject)?.entries?.get("op") as? JsonString)?.value
            ?: throw HostError.defect("invalid action")
        when (op) {
            "preludeToRunning" -> preludeToRunning()
            "preludeToDone" -> {
                preludeToRunning()
                machine.dispatch(CloneEvent.Succeeded(artifact))
            }
            "succeed" -> machine.dispatch(CloneEvent.Succeeded(artifact))
            "installRequested" -> machine.dispatch(CloneEvent.InstallRequested)
            "installCompleted" -> machine.dispatch(CloneEvent.InstallCompleted())
            "userActionReady" -> machine.dispatch(CloneEvent.InstallUserActionReady(null))
            "cancel" -> machine.dispatch(CloneEvent.Canceled)
            else -> throw HostError.defect("invalid action")
        }
        return observe()
    }

    override fun observe(): JsonValue = jsonObj(
        "state" to jsonStr(stateKind()),
        "keepScreenOn" to jsonBool(machine.keepScreenOn),
    )
}

/** Oracle state: pre-action state per sent id, plus the reusable-sender flags. */
class CloneModelState {
    val preBySent: MutableMap<String, String> = LinkedHashMap()
    var readyFromRunning: Boolean = false
    var completedAfterReady: Boolean = false
}

/**
 * Pass-1 model test (tear SKILL.md working style): one host, install-lifecycle actions with
 * illegal probes, invariants (a) keepScreenOn iff Running (checked at quiet) and (b)
 * transition legality (checked in reply against the pre-action state).
 */
class CloneStateMachineModel : TearTest<CloneModelState> {
    override fun info(): TestInfo = TestInfo(
        id = "clone-state-machine",
        description = "install lifecycle invariants on the real CloneStateMachine",
        maxSteps = 10,
        hosts = listOf("machine"),
    )

    override fun hosts(): Map<String, (HostCtx) -> TearHostApp> =
        mapOf("machine" to { _ -> CloneHostApp() })

    override fun state(): CloneModelState = CloneModelState()

    override fun encodeState(state: CloneModelState): JsonValue =
        jsonObj("sent" to jsonInt(state.preBySent.size))

    override fun choices(w: World<CloneModelState>): List<Choice> {
        fun exact(op: String, weight: Int? = null): Choice =
            Choice.exact(jsonObj("op" to jsonStr(op)), weight)
        return when (w.app<CloneHostApp>("machine").stateKind()) {
            "Idle" -> listOf(
                exact("preludeToRunning", 2),
                exact("preludeToDone"),
                exact("installRequested"),
                exact("installCompleted"),
            )
            "Running" -> listOf(
                exact("userActionReady", 2),
                exact("succeed", 2),
                exact("installRequested"),
                exact("installCompleted"),
                exact("cancel"),
            )
            "Done" -> listOf(
                exact("installRequested", 2),
                exact("installCompleted"),
                exact("cancel"),
            )
            "InstallPending" -> listOf(
                exact("userActionReady", 2),
                exact("installCompleted", 2),
                exact("installRequested"),
                exact("cancel"),
            )
            else -> listOf(exact("cancel", 2), exact("installRequested"))
        }
    }

    override fun act(w: World<CloneModelState>, action: JsonValue) {
        val pre = w.app<CloneHostApp>("machine").stateKind()
        val sent = w.send("machine", action)
        w.state.preBySent[sent.id] = pre
    }

    override fun reply(
        w: World<CloneModelState>,
        sent: dev.tear.host.Sent,
        reply: JsonValue,
    ) {
        val pre = w.state.preBySent.remove(sent.id) ?: return
        val op = ((sent.action as? JsonObject)?.entries?.get("op") as? JsonString)?.value
        val post = w.app<CloneHostApp>("machine").stateKind()
        when (op) {
            "installRequested" -> {
                assertCond(
                    post == if (pre == "Done") "InstallPending" else pre,
                    "install-requested-legality",
                    "InstallRequested from $pre led to $post",
                )
                if (pre == "Done" && w.state.readyFromRunning) {
                    assertCond(
                        post == "InstallPending",
                        "user-action-ready-reusable-by-next-install-requested",
                        "ready-from-running sender was not reusable: $post",
                    )
                    w.state.readyFromRunning = false
                    w.state.completedAfterReady = true
                }
            }
            "installCompleted" -> {
                assertCond(
                    post == if (pre == "InstallPending") "Done" else pre,
                    "install-completed-legality",
                    "InstallCompleted from $pre led to $post",
                )
                if (pre == "InstallPending" && w.state.completedAfterReady) {
                    assertCond(
                        post == "Done",
                        "user-action-ready-cleared-after-install-completed",
                        "completed episode did not land in Done: $post",
                    )
                    w.state.completedAfterReady = false
                }
            }
            "userActionReady" -> {
                assertCond(
                    pre != "Running" || post == "Running",
                    "user-action-ready-from-running-stays-running",
                    "ready from Running led to $post",
                )
                assertCond(
                    pre != "InstallPending" || post == "InstallPending",
                    "user-action-ready-from-install-pending-stays-pending",
                    "ready from InstallPending led to $post",
                )
                if (pre == "Running") w.state.readyFromRunning = true
            }
            "cancel" -> assertCond(post == "Idle", "cancel-always-idle", "Canceled from $pre led to $post")
        }
    }

    override fun check(w: World<CloneModelState>) {
        val app = w.app<CloneHostApp>("machine")
        assertCond(
            app.machine.keepScreenOn == (app.machine.state is CloneState.Running),
            "keep-screen-on-running-only",
            "keepScreenOn=${app.machine.keepScreenOn} in ${app.stateKind()}",
        )
    }
}

/** Host entry point: dials tear at args[0] with token args[1], or serves on the tear channel. */
fun main(args: Array<String>) {
    val models = listOf(CloneStateMachineModel(), InstallEpisodeModel(), HistoryStoreModel(), CloneViewModelModel())
    val target = args.firstOrNull() ?: System.getenv("TEAR_SOCKET")
    if (target != null) {
        connectAndServe(models, target, token = args.getOrNull(1))
    } else {
        serveTests(models)
    }
}

/**
 * JUnit 4 driver inside the existing test task: scripted frames through serveTestsOn
 * (LedgerHostTest pattern), no tear binary and no second runner in :app.
 */
class CloneStateMachineTearTest {
    @Test
    fun `describe lists the clone model`() {
        val frames = Frames()
        val describe = frames.describe()
        val replies = serve(frames)
        val info = ((replies.getValue(describe)["result"] as JsonObject)
            .entries["tests"] as JsonArray).items.first() as JsonObject
        assertEquals("clone-state-machine", (info.entries["id"] as JsonString).value)
        assertEquals(10L, ((info.entries["maxSteps"] as? dev.tear.host.json.JsonLong)?.value))
    }

    @Test
    fun `baseline install lifecycle passes every quiet check`() {
        val frames = Frames()
        val open = frames.open()
        val boot = frames.check()
        frames.act(op("preludeToRunning"))
        frames.reply()
        val running = frames.check()
        frames.act(op("userActionReady"))
        frames.reply()
        frames.act(op("succeed"))
        frames.reply()
        frames.act(op("installRequested"))
        frames.reply()
        frames.act(op("userActionReady"))
        frames.reply()
        frames.act(op("installCompleted"))
        frames.reply()
        val done = frames.check()
        frames.act(op("cancel"))
        frames.reply()
        val idle = frames.check()
        frames.close()
        val replies = serve(frames)
        assertTrue("boot check: ${replies[boot]}", replies.getValue(boot).ok())
        assertTrue("running check: ${replies[running]}", replies.getValue(running).ok())
        assertTrue("done check: ${replies[done]}", replies.getValue(done).ok())
        assertTrue("idle check: ${replies[idle]}", replies.getValue(idle).ok())
        assertTrue("open: ${replies[open]}", replies.getValue(open).ok())
        assertTrue(
            "every frame reply ok: ${replies.values.filter { !it.ok() }}",
            replies.values.all { it.ok() },
        )
    }

    @Test
    fun `invalid action is a defect`() {
        val frames = Frames()
        frames.open()
        val bad = frames.act(jsonObj("op" to jsonStr("bogus")))
        val replies = serve(frames)
        val reply = replies.getValue(bad)
        assertFalse(reply.ok())
        val error = reply.entries["error"] as JsonObject
        assertEquals("defect", (error.entries["kind"] as JsonString).value)
        assertEquals("invalid action", (error.entries["message"] as JsonString).value)
    }

    private fun op(name: String): JsonObject = jsonObj("op" to jsonStr(name))

    private fun serve(frames: Frames): Map<Long, JsonObject> {
        val queue = ArrayDeque(frames.lines)
        val written = ArrayList<String>()
        serveTestsOn(CloneStateMachineModel(), { queue.pollFirst() }, { line -> written.add(line) })
        return written.associate { line ->
            val reply = JsonParser.parse(line) as JsonObject
            (reply.entries["id"] as dev.tear.host.json.JsonLong).value to reply
        }
    }

    private fun JsonObject.ok(): Boolean = (entries["ok"] as? JsonBool)?.value == true

    private class Frames {
        private var nextId = 1L
        val lines = ArrayList<String>()

        fun describe(): Long = add("describe")

        fun open(): Long = add(
            "open",
            mapOf(
                "test" to jsonStr("clone-state-machine"),
                "seed" to jsonStr("7"),
                "nowNs" to jsonStr("1"),
                "nodes" to jsonArr(jsonStr("app")),
                "urls" to JsonObject.EMPTY,
                "dataDir" to jsonStr(""),
                "bug" to dev.tear.host.json.JsonNull,
                "restart" to jsonBool(false),
            ),
        )

        fun act(action: JsonValue): Long = add(
            "act",
            mapOf(
                "node" to jsonStr("app"),
                "nowNs" to jsonStr("1"),
                "action" to action,
                "schedules" to JsonObject.EMPTY,
            ),
        )

        fun reply(): Long = add(
            "reply",
            mapOf("node" to jsonStr("app"), "nowNs" to jsonStr("1"), "calls" to JsonArray.EMPTY),
        )

        fun check(): Long = add("check", mapOf("nowNs" to jsonStr("1"), "calls" to JsonArray.EMPTY))

        fun close(): Long = add("close")

        private fun add(opName: String, fields: Map<String, JsonValue> = emptyMap()): Long {
            val id = nextId++
            val entries = LinkedHashMap<String, JsonValue>()
            entries["v"] = jsonInt(4)
            entries["id"] = jsonLong(id)
            entries["op"] = jsonStr(opName)
            entries.putAll(fields)
            lines.add(JsonWriter.write(JsonObject(entries)))
            return id
        }
    }
}
