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
 * (CloneViewModelTearTest pattern), no tear binary and no second runner in :app.
 */
class CloneLaunchFlowTearTest {

    @Test
    fun `describe lists the launch flow model`() {
        val frames = Frames()
        val describe = frames.describe()
        val replies = serve(frames)
        val info = ((replies.getValue(describe)["result"] as JsonObject)
            .entries["tests"] as JsonArray).items.first() as JsonObject
        assertEquals("launch-flow", (info.entries["id"] as JsonString).value)
        assertEquals(12L, ((info.entries["maxSteps"] as? JsonLong)?.value))
    }

    @Test
    fun `launch flow debounce and world re sync passes every reply and check`() {
        val frames = Frames()
        frames.open()
        val boot = frames.check()
        // SYNC FIRST: the initial UNKNOWN state cannot false-fail the first counted open.
        val sync1 = step(frames, op("sync"))
        val open1 = step(frames, op("open"))
        val open2 = step(frames, op("open"))
        // A sync re-arms the guard; the next open delivers again.
        val sync2 = step(frames, op("sync"))
        val open3 = step(frames, op("open"))
        // Uninstall the episode package and re-sync: ABSENT, so the result open stops.
        step(frames, op("world-uninstall"))
        val sync3 = step(frames, op("sync"))
        val open4 = step(frames, op("open"))
        // Restore launchability WITHOUT syncing: the stale ABSENT state gate must hold.
        step(frames, op("world-install"))
        val open5 = step(frames, op("open"))
        val sync4 = step(frames, op("sync"))
        // An episode-package failure re-arms and re-syncs.
        val failEpisode = step(frames, op("open-fail"))
        // History packages open by name; their failures clear only their own guard.
        val openOther1 = step(frames, op("open-pkg", "com.other1"))
        val failOther1 = step(frames, op("open-fail", "com.other1"))
        val openOther2 = step(frames, op("open-pkg", "com.other2"))
        // A new episode starts absent (com.foo3 is not installed) with a free guard.
        val newEpisode = step(frames, op("new-episode"))
        val done = frames.check()
        frames.close()
        val replies = serve(frames)

        assertTrue("boot check: ${replies[boot]}", replies.getValue(boot).ok())
        assertTrue("done check: ${replies[done]}", replies.getValue(done).ok())
        assertTrue(
            "every frame reply ok: ${replies.values.filter { !it.ok() }}",
            replies.values.all { it.ok() },
        )
        // sync -> LAUNCHABLE before any counted open.
        assertEquals("LAUNCHABLE", strOf(resultOf(replies.getValue(sync1)), "launchState"))
        // open/open -> exactly one delivery per guard cycle; sync re-arms; open -> two.
        assertEquals(1L, deliveriesOf(resultOf(replies.getValue(open1)))["com.foo2"] ?: -1L)
        assertEquals(1L, deliveriesOf(resultOf(replies.getValue(open2)))["com.foo2"] ?: -1L)
        assertTrue(
            stringsOf(resultOf(replies.getValue(open2)), "openInFlightPackages")
                .contains("com.foo2"),
        )
        assertTrue(stringsOf(resultOf(replies.getValue(sync2)), "openInFlightPackages").isEmpty())
        assertEquals(2L, deliveriesOf(resultOf(replies.getValue(open3)))["com.foo2"] ?: -1L)
        // world-uninstall + sync -> ABSENT; the open delivers nothing.
        assertEquals("ABSENT", strOf(resultOf(replies.getValue(sync3)), "launchState"))
        assertEquals(2L, deliveriesOf(resultOf(replies.getValue(open4)))["com.foo2"] ?: -1L)
        // world-install WITHOUT sync -> still no delivery: the state gate holds.
        assertEquals(2L, deliveriesOf(resultOf(replies.getValue(open5)))["com.foo2"] ?: -1L)
        // sync -> LAUNCHABLE again; an episode-package open-fail re-arms and re-syncs.
        assertEquals("LAUNCHABLE", strOf(resultOf(replies.getValue(sync4)), "launchState"))
        assertTrue(stringsOf(resultOf(replies.getValue(failEpisode)), "openInFlightPackages").isEmpty())
        assertEquals(
            "LAUNCHABLE",
            strOf(resultOf(replies.getValue(failEpisode)), "launchState"),
        )
        // open-pkg("com.other1") delivers; its failure frees only the guard.
        assertEquals(1L, deliveriesOf(resultOf(replies.getValue(openOther1)))["com.other1"] ?: -1L)
        assertTrue(stringsOf(resultOf(replies.getValue(failOther1)), "openInFlightPackages").isEmpty())
        assertEquals(
            "LAUNCHABLE",
            strOf(resultOf(replies.getValue(failOther1)), "launchState"),
        )
        // open-pkg("com.other2") delivers.
        assertEquals(1L, deliveriesOf(resultOf(replies.getValue(openOther2)))["com.other2"] ?: -1L)
        // new-episode -> ABSENT with a free guard for com.foo3.
        assertEquals("ABSENT", strOf(resultOf(replies.getValue(newEpisode)), "launchState"))
        assertTrue(stringsOf(resultOf(replies.getValue(newEpisode)), "openInFlightPackages").isEmpty())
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

    private fun resultOf(reply: JsonObject): JsonObject =
        (reply.entries["result"] as? JsonObject) ?: reply

    private fun strOf(result: JsonObject, key: String): String =
        (result.entries[key] as? JsonString)?.value ?: ""

    private fun stringsOf(result: JsonObject, key: String): List<String> =
        (result.entries[key] as? JsonArray)?.items?.mapNotNull { (it as? JsonString)?.value } ?: emptyList()

    private fun deliveriesOf(result: JsonObject): Map<String, Long> {
        val obj = result.entries["openDeliveries"] as? JsonObject ?: return emptyMap()
        return obj.entries.mapNotNull { (pkg, v) -> (v as? JsonLong)?.let { pkg to it.value } }.toMap()
    }

    private fun op(name: String, pkg: String? = null): JsonObject =
        if (pkg == null) jsonObj("op" to jsonStr(name))
        else jsonObj("op" to jsonStr(name), "pkg" to jsonStr(pkg))

    private fun step(frames: Frames, action: JsonObject): Long {
        val actId = frames.act(action)
        frames.reply()
        return actId
    }

    private fun serve(frames: Frames): Map<Long, JsonObject> {
        val queue = ArrayDeque(frames.lines)
        val written = ArrayList<String>()
        serveTestsOn(CloneLaunchFlowModel(), { queue.pollFirst() }, { line -> written.add(line) })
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
                "test" to jsonStr("launch-flow"),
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
