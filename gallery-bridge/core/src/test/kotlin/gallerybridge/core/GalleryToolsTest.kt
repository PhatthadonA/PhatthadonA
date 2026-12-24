package gallerybridge.core

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File
import java.time.ZoneId
import java.time.ZoneOffset
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class GalleryToolsTest {
    private val gallery = FakeGallery()
    private val file = File.createTempFile("plans", ".json").also { it.delete(); it.deleteOnExit() }
    private val plans = PlanStore(file)
    private val runner = PlanRunner(plans, gallery)
    private var privacy = Privacy(allowThumbnails = true)
    private var zone: ZoneId = ZoneOffset.UTC
    private val tools = GalleryTools(gallery, plans, { privacy }, { zone })

    private fun raw(tool: String, args: String = "{}") =
        tools.all.single { it.name == tool }.run(Json.parseToJsonElement(args).jsonObject)

    private fun call(tool: String, args: String = "{}"): JsonObject =
        Json.parseToJsonElement((raw(tool, args).single() as Content.Text).text).jsonObject

    private fun total(args: String) = call("search_photos", args).getValue("total").jsonPrimitive.int
    private fun propose(moves: String) = call("propose_plan", """{"title":"t","moves":$moves}""")
    private fun fails(block: () -> Unit) = assertFailsWith<ToolException> { block() }.message!!
    private fun path(id: Long) = gallery.photos.getValue(id).relativePath

    @Test
    fun `filters combine and pages do not overlap`() {
        for (i in 1L..5) gallery.add(i, "DCIM/Camera/", taken = "2025-03-0${i}T10:00")
        gallery.add(6, "Pictures/Screenshots/", "Screenshot_6.png")
        gallery.add(7, "DCIM/Camera/", "VID.mp4", kind = MediaKind.VIDEO)
        assertEquals(3, total("""{"date_from":"2025-03-02","date_to":"2025-03-04"}"""))
        assertEquals(1, total("""{"screenshot":true}"""))
        assertEquals(1, total("""{"album":"camera","type":"video"}"""))
        assertEquals(6, total("""{"album":"DCIM/Camera"}"""))

        val first = call("search_photos", """{"limit":4}""")
        val second = call("search_photos", """{"limit":4,"offset":${first["next_offset"]}}""")
        val ids = (first["photos"]!!.jsonArray + second["photos"]!!.jsonArray).map { it.jsonObject["id"] }
        assertEquals(7, ids.distinct().size)
        assertNull(second["next_offset"])
    }

    @Test
    fun `dates follow the phone's time zone`() {
        gallery.add(1, "DCIM/Camera/", taken = "2025-03-01T20:00")
        zone = ZoneId.of("Asia/Bangkok")
        assertEquals(1, total("""{"date_from":"2025-03-02"}"""))
    }

    @Test
    fun `a misspelt filter is an error, not a match for everything`() {
        gallery.add(1, "DCIM/Camera/")
        assertContains(fails { propose("""[{"to_album":"A","filter":{"date_form":"2030-01-01"}}]""") }, "date_form")
        fails { propose("""[{"to_album":"A","filter":{}}]""") }
        fails { propose("""[{"to_album":"A"}]""") }
    }

    @Test
    fun `hidden albums are invisible to every tool`() {
        gallery.add(1, "DCIM/Camera/", content = "same")
        gallery.add(2, "Pictures/Private/", content = "same")
        gallery.add(3, "Pictures/Private/Deep/", content = "same")
        privacy = Privacy(blockedAlbums = setOf("Pictures/Private/"), allowThumbnails = true)
        assertFalse("Private" in call("gallery_summary").toString())
        assertEquals(1, total("{}"))
        assertEquals(0, call("find_duplicates")["groups_total"]!!.jsonPrimitive.int)
        assertEquals(fails { raw("get_thumbnails", """{"photo_ids":[999]}""") }.replace("999", "2"),
            fails { raw("get_thumbnails", """{"photo_ids":[2]}""") })
        fails { propose("""[{"to_album":"A","photo_ids":[2]}]""") }
        fails { propose("""[{"to_album":"Private","photo_ids":[1]}]""") }
    }

    @Test
    fun `previews need permission and stay under the reply limit`() {
        for (i in 1L..12) gallery.add(i, "DCIM/Camera/")
        gallery.thumbnailBytes = ByteArray(30_000)
        val reply = raw("get_thumbnails", """{"photo_ids":[1,2,3,4,5,6]}""")
        assertEquals(3, reply.count { it is Content.Jpeg })
        assertContains((reply.last() as Content.Text).text, "4, 5, 6")
        privacy = Privacy()
        fails { raw("get_thumbnails", """{"photo_ids":[1]}""") }
    }

    @Test
    fun `duplicates compare content, not size`() {
        gallery.add(1, "DCIM/Camera/", content = "aaaa")
        gallery.add(2, "Download/", content = "aaaa")
        gallery.add(3, "DCIM/Camera/", content = "bbbb")
        val result = call("find_duplicates")
        assertTrue(result["complete"]!!.jsonPrimitive.boolean)
        assertEquals(listOf(1, 2), result["groups"]!!.jsonArray.single().jsonArray.map { it.jsonObject["id"]!!.jsonPrimitive.int })
    }

    @Test
    fun `proposing moves nothing, applying moves, undo restores`() {
        gallery.add(1, "DCIM/Camera/", "a.jpg")
        gallery.add(2, "DCIM/Camera/", "b.jpg")
        gallery.add(3, "Pictures/Trip/", "a.jpg")
        gallery.add(4, "Download/", "d.jpg")
        val before = gallery.photos.toMap()
        val reply = propose("""[{"to_album":"trip","photo_ids":[1,2,3,4]}]""")
        assertEquals(2, reply["photos"]!!.jsonPrimitive.int)
        assertEquals(1, reply["left_out"]!!.jsonPrimitive.int)
        assertEquals(before, gallery.photos)

        val id = reply["plan_id"]!!.jsonPrimitive.content
        assertEquals(2, runner.apply(id).movedCount)
        assertEquals("a (1).jpg", gallery.photos.getValue(1).name)
        assertFailsWith<IllegalStateException> { runner.apply(id) }

        // A fresh store reads the history from disk, as after an app restart.
        val undone = PlanRunner(PlanStore(file), gallery).undo(id)
        assertEquals(PlanStatus.UNDONE, undone.status)
        assertEquals(before, gallery.photos)
    }

    @Test
    fun `photos that changed or fail are reported and the rest still move`() {
        for (i in 1L..4) gallery.add(i, "DCIM/Camera/")
        val id = propose("""[{"to_album":"New","photo_ids":[1,2,3,4]}]""")["plan_id"]!!.jsonPrimitive.content
        gallery.photos.remove(1)
        gallery.move(2, "Pictures/Else/", "x.jpg")
        gallery.refuse += 3
        val plan = runner.apply(id)
        assertEquals(1, plan.movedCount)
        assertEquals(3, plan.failedCount)
        assertEquals("Pictures/New/", path(4))

        gallery.refuse += 4
        assertEquals(PlanStatus.APPLIED, runner.undo(id).status)
        gallery.refuse.clear()
        assertEquals(PlanStatus.UNDONE, runner.undo(id).status)
        assertEquals("DCIM/Camera/", path(4))
        assertEquals("Pictures/Else/", path(2))
    }

    @Test
    fun `a move that was cut off before it was recorded can be undone`() {
        gallery.add(1, "DCIM/Camera/")
        gallery.add(2, "DCIM/Camera/")
        val id = propose("""[{"to_album":"New","photo_ids":[1,2]}]""")["plan_id"]!!.jsonPrimitive.content
        plans.update(plans.get(id)!!.copy(status = PlanStatus.APPLIED))
        gallery.move(1, "Pictures/New/", "IMG_1.jpg")
        assertEquals(PlanStatus.UNDONE, runner.undo(id).status)
        assertEquals("DCIM/Camera/", path(1))
        assertEquals("DCIM/Camera/", path(2))
    }

    @Test
    fun `album names cannot escape the Pictures folder`() {
        gallery.add(1, "DCIM/Camera/")
        for (bad in listOf("..", ".hidden", "../../x", "a/b", " ", "a:b", "x".repeat(300))) {
            fails { propose("""[{"to_album":"$bad","photo_ids":[1]}]""") }
        }
        propose("""[{"to_album":"เชียงใหม่ 2025","photo_ids":[1]}]""")
        assertEquals("Pictures/เชียงใหม่ 2025/", plans.list().single().moves.single().toPath)
    }

    @Test
    fun `one photo cannot go to two albums`() {
        gallery.add(1, "DCIM/Camera/")
        fails { propose("""[{"to_album":"A","photo_ids":[1]},{"to_album":"B","photo_ids":[1]}]""") }
        assertTrue(plans.list().isEmpty())
    }

    @Test
    fun `mcp messages`() {
        val server = McpServer(tools.all, "1")
        fun ask(text: String) = Json.parseToJsonElement(server.handle(text)!!).jsonObject
        assertNull(server.handle("""{"jsonrpc":"2.0","method":"notifications/initialized"}"""))
        assertEquals("2025-06-18", ask("""{"id":1,"method":"initialize","params":{"protocolVersion":"2025-06-18"}}""")
            .getValue("result").jsonObject["protocolVersion"]!!.jsonPrimitive.content)
        assertEquals(-32700, ask("{").getValue("error").jsonObject["code"]!!.jsonPrimitive.int)
        assertEquals(-32600, ask("[]").getValue("error").jsonObject["code"]!!.jsonPrimitive.int)
        assertEquals(-32601, ask("""{"id":"x","method":"nope"}""").getValue("error").jsonObject["code"]!!.jsonPrimitive.int)
        val failed = ask("""{"id":2,"method":"tools/call","params":{"name":"get_thumbnails","arguments":{"photo_ids":[5]}}}""")
        assertTrue(failed.getValue("result").jsonObject["isError"]!!.jsonPrimitive.boolean)
    }

    @Test
    fun `dates in file names`() {
        val zone = ZoneId.of("Asia/Bangkok")
        val now = java.time.Instant.parse("2026-01-01T00:00:00Z").toEpochMilli()
        fun date(name: String) = PhotoDates.fromName(name, zone, now)
            ?.let { java.time.Instant.ofEpochMilli(it).atZone(zone).toLocalDateTime().toString() }
        assertEquals("2025-02-14T10:15:30", date("IMG_20250214_101530.jpg"))
        assertEquals("2025-02-14T10:15:30", date("20250214_101530(1).jpg"))
        assertEquals("2025-02-14T10:15:30", date("PXL_20250214_101530123.MP.jpg"))
        assertEquals("2025-02-14T10:15:30", date("Screenshot_2025-02-14-10-15-30-12_abc.png"))
        assertEquals("2025-02-14T12:00", date("IMG-20250214-WA0001.jpg"))
        for (none in listOf("IMG_0001.jpg", "FB_IMG_1739500000000.jpg", "line_1739500000000.jpg", "20259914.jpg", "20990101.jpg", "920250214.jpg")) {
            assertNull(date(none), none)
        }
    }

    @Test
    fun `relay address`() {
        assertEquals("https://x.workers.dev/mcp", RelayUrl.connectorUrl(RelayUrl.parse(" x.workers.dev/ ")!!))
        assertEquals("https://x.workers.dev/mcp", RelayUrl.connectorUrl(RelayUrl.parse("https://x.workers.dev/mcp")!!))
        assertNull(RelayUrl.parse("http://x.workers.dev"))
        assertNull(RelayUrl.parse(""))
    }
}
