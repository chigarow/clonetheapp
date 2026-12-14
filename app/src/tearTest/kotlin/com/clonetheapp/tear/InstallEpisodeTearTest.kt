package com.clonetheapp.tear

import dev.tear.host.json.JsonArray
import dev.tear.host.json.JsonBool
import dev.tear.host.json.JsonLong
import dev.tear.host.json.JsonObject
import dev.tear.host.json.JsonParser
import dev.tear.host.json.JsonString
import dev.tear.host.json.JsonValue
import dev.tear.host.json.JsonWriter
import dev.tear.host.json.jsonArr
import dev.tear.host.json.jsonBool
import dev.tear.host.json.jsonLong
import dev.tear.host.json.jsonObj
import dev.tear.host.json.jsonStr
import dev.tear.host.serveTestsOn
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.ArrayDeque

/**
 * JUnit 4 driver inside the existing test task: scripted frames through serveTestsOn
 * (CloneStateMachineTearTest pattern), no tear binary and no second runner in :app.
 */
class InstallEpisodeTearTest {

    @Test
    fun `describe lists the install episode model`() {
        val frames = Frames()
        val describe = frames.describe()
        val replies = serve(frames)
        val info = ((replies.getValue(describe)["result"] as JsonObject)
            .entries["tests"] as JsonArray).items.first() as JsonObject
        assertEquals("install-episode", (info.entries["id"] as JsonString).value)
        assertEquals(10L, ((info.entries["maxSteps"] as? JsonLong)?.value))
        assertEquals(2L, ((info.entries["concurrency"] as? JsonLong)?.value))
    }

    @Test
    fun `baseline episode lifecycle passes every reply and check`() {
        val frames = Frames()
        frames.open()
        val boot = frames.check()
        // Stale claim: claim, cancel, then start the queued claim.
        step(frames, jsonObj("op" to jsonStr("claim")))
        step(frames, jsonObj("op" to jsonStr("cancel")))
        step(frames, jsonObj("op" to jsonStr("startPending")))
        // Live episode: prelude, foreign status ignored, pending once, reconcile preserves.
        step(frames, jsonObj("op" to jsonStr("prelude")))
        step(frames, jsonObj("op" to jsonStr("reconcile")))
        step(frames, onStatus("foreign", "success"))
        step(frames, onStatus("own", "pending"))
        step(frames, onStatus("own", "pending"))
        step(frames, jsonObj("op" to jsonStr("reconcile")))
        val awaiting = frames.check()
        // Cancel abandons exactly once; second cancel and late status are no-ops.
        step(frames, jsonObj("op" to jsonStr("cancel")))
        step(frames, jsonObj("op" to jsonStr("cancel")))
        step(frames, onStatus("own", "success"))
        // Terminal success clears the journal.
        step(frames, jsonObj("op" to jsonStr("prelude")))
        step(frames, onStatus("own", "success"))
        // Terminal failure is typed.
        step(frames, jsonObj("op" to jsonStr("prelude")))
        step(frames, onStatus("own", "failure"))
        // Session-path failures are typed, none raw.
        step(frames, jsonObj("op" to jsonStr("failCreate")))
        step(frames, jsonObj("op" to jsonStr("failWrite")))
        // Two claims race: oldest queued claim is stale, latest is current.
        step(frames, jsonObj("op" to jsonStr("claim")))
        step(frames, jsonObj("op" to jsonStr("claim")))
        step(frames, jsonObj("op" to jsonStr("startPending")))
        step(frames, jsonObj("op" to jsonStr("startLatest")))
        step(frames, onStatus("own", "policy"))
        val done = frames.check()
        frames.close()
        val replies = serve(frames)
        assertTrue("boot check: ${replies[boot]}", replies.getValue(boot).ok())
        assertTrue("awaiting check: ${replies[awaiting]}", replies.getValue(awaiting).ok())
        assertTrue("done check: ${replies[done]}", replies.getValue(done).ok())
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

    private fun onStatus(session: String, kind: String): JsonObject = jsonObj(
        "op" to jsonStr("onStatus"),
        "session" to jsonStr(session),
        "kind" to jsonStr(kind),
    )

    private fun step(frames: Frames, action: JsonObject) {
        frames.act(action)
        frames.reply()
    }

    private fun serve(frames: Frames): Map<Long, JsonObject> {
        val queue = ArrayDeque(frames.lines)
        val written = ArrayList<String>()
        serveTestsOn(InstallEpisodeModel(), { queue.pollFirst() }, { line -> written.add(line) })
        return written.associate { line ->
            val reply = JsonParser.parse(line) as JsonObject
            (reply.entries["id"] as JsonLong).value to reply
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
                "test" to jsonStr("install-episode"),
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
            entries["v"] = dev.tear.host.json.jsonInt(4)
            entries["id"] = jsonLong(id)
            entries["op"] = jsonStr(opName)
            entries.putAll(fields)
            lines.add(JsonWriter.write(JsonObject(entries)))
            return id
        }
    }
}
