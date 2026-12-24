package gallerybridge.core

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import java.security.MessageDigest
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeParseException
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap

sealed interface Content {
    data class Text(val text: String) : Content
    data class Jpeg(val base64: String) : Content
}

class Tool(
    val name: String,
    val title: String,
    val description: String,
    val inputSchema: JsonObject,
    val readOnly: Boolean,
    val run: (JsonObject) -> List<Content>,
)

/**
 * The tools Claude can call. None of them changes a photo: the only one that writes anything,
 * propose_plan, stores a proposal that the owner approves or rejects in the app.
 */
class GalleryTools(
    private val gallery: GalleryStore,
    private val plans: PlanStore,
    private val privacy: () -> Privacy,
    private val zone: () -> ZoneId = ZoneId::systemDefault,
    private val nowMs: () -> Long = System::currentTimeMillis,
) {
    private val dateTime = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")
    private val hashes = ConcurrentHashMap<Triple<Long, Long, Long>, String>()

    val all: List<Tool> = listOf(
        Tool(
            "gallery_summary", "Gallery summary",
            "Overview of the phone's gallery: totals, and counts per album and per month. Start here.",
            schema {}, readOnly = true,
        ) { text(summary()) },
        Tool(
            "search_photos", "Search photos",
            "List photos and videos that match every given filter, newest first, with id, date, size and album. " +
                "date_guessed means the real date is unknown and the file's date is shown, so do not group by it alone. " +
                "Uses metadata only; to judge what a photo shows, call get_thumbnails.",
            schema {
                filterProperties()
                property("limit", "integer", "Results per page, 1-$MAX_PAGE. Default 50.")
                property("offset", "integer", "Results to skip. Use next_offset from the previous page.")
            },
            readOnly = true,
        ) { text(search(it)) },
        Tool(
            "get_thumbnails", "Look at photos",
            "Small previews of up to $MAX_THUMBNAILS photos, so you can see what they show. " +
                "Works only when the owner has turned previews on in the app.",
            schema(required = listOf("photo_ids")) { idsProperty("photo_ids") },
            readOnly = true,
        ) { thumbnails(it) },
        Tool(
            "find_duplicates", "Find duplicates",
            "Groups of files that are byte-for-byte identical. Does not find edited or resized copies. " +
                "Reading a large gallery can take several calls: repeat while complete is false.",
            schema { property("album", "string", "Only look in this album (name or path).") },
            readOnly = true,
        ) { text(duplicates(it)) },
        Tool(
            "propose_plan", "Propose a plan",
            "Propose moving photos into albums. NOTHING MOVES until the owner approves the plan in the app on the phone, " +
                "and they can undo it there afterwards. An album that does not exist is created. " +
                "At most $MAX_PLAN photos per plan. Photos cannot be deleted; to suggest removals, move them to an album " +
                "such as \"To review\" so the owner can delete them.",
            schema(required = listOf("title", "moves")) {
                property("title", "string", "Short title the owner will see, in the owner's language.")
                property("reason", "string", "One or two sentences on why, in the owner's language.")
                putJsonObject("moves") {
                    put("type", "array")
                    put("description", "One entry per destination album. Give photo_ids, or filter to take every match.")
                    putJsonObject("items") {
                        put("type", "object")
                        putJsonObject("properties") {
                            property("to_album", "string", "Album name, or the path of an existing album such as \"DCIM/Trips/\".")
                            idsProperty("photo_ids")
                            putJsonObject("filter") {
                                put("type", "object")
                                put("description", "Same filters as search_photos.")
                                putJsonObject("properties") { filterProperties() }
                            }
                        }
                        putJsonArray("required") { add("to_album") }
                    }
                }
            },
            readOnly = false,
        ) { text(propose(it)) },
        Tool(
            "list_plans", "List plans",
            "Recent plans and whether the owner has approved them.",
            schema {}, readOnly = true,
        ) { text(planList()) },
    )

    private fun visible(): List<Photo> {
        val rules = privacy()
        return gallery.all().filter { rules.allows(it.relativePath) }
    }

    private fun summary(): JsonObject {
        val photos = visible()
        return buildJsonObject {
            put("images", photos.count { it.kind == MediaKind.IMAGE })
            put("videos", photos.count { it.kind == MediaKind.VIDEO })
            put("total_mb", mb(photos.sumOf { it.sizeBytes }))
            putJsonArray("albums") {
                photos.groupBy { it.relativePath }.entries.sortedByDescending { it.value.size }.forEach { (path, items) ->
                    addJsonObject {
                        put("name", Albums.nameOf(path))
                        put("path", path)
                        put("count", items.size)
                        put("mb", mb(items.sumOf { it.sizeBytes }))
                        if (!Albums.isMovable(path)) put("movable", false)
                    }
                }
            }
            putJsonObject("count_by_month") {
                photos.groupingBy { date(it).toString().take(7) }.eachCount().toSortedMap(reverseOrder())
                    .forEach { (month, count) -> put(month, count) }
            }
            photos.count { it.dateGuessed }.let { if (it > 0) put("date_guessed_count", it) }
            if (privacy().blockedAlbums.isNotEmpty()) put("note", "The owner has hidden some albums; they are not counted here.")
            put("previews_allowed", privacy().allowThumbnails)
        }
    }

    private fun search(args: JsonObject): JsonObject {
        val limit = (args.long("limit") ?: 50).coerceIn(1, MAX_PAGE.toLong()).toInt()
        val offset = (args.long("offset") ?: 0).coerceIn(0, Int.MAX_VALUE.toLong()).toInt()
        val matches = filter(args).sortedByDescending { it.takenAtMs }
        val page = matches.drop(offset).take(limit)
        return buildJsonObject {
            put("total", matches.size)
            if (offset + page.size < matches.size) put("next_offset", offset + page.size)
            putJsonArray("photos") { page.forEach { add(describe(it)) } }
        }
    }

    private fun filter(args: JsonObject): List<Photo> {
        val unknown = args.keys - FILTERS - setOf("limit", "offset")
        // Ignoring a misspelt filter would silently match far too much.
        if (unknown.isNotEmpty()) throw ToolException("Unknown filter: ${unknown.joinToString()}")
        val album = args.string("album")
        val from = args.date("date_from")
        val to = args.date("date_to")
        val name = args.string("name_contains")
        val kind = args.string("type")?.let {
            when (it) {
                "image" -> MediaKind.IMAGE
                "video" -> MediaKind.VIDEO
                else -> throw ToolException("type must be \"image\" or \"video\".")
            }
        }
        val screenshots = args.boolean("screenshot")
        val minMb = args.long("min_mb")
        return visible().filter { photo ->
            (album == null || inAlbum(photo, album)) &&
                (from == null || date(photo) >= from) &&
                (to == null || date(photo) <= to) &&
                (name == null || photo.name.contains(name, ignoreCase = true)) &&
                (kind == null || photo.kind == kind) &&
                (screenshots == null || isScreenshot(photo) == screenshots) &&
                (minMb == null || photo.sizeBytes >= minMb * 1_000_000)
        }
    }

    private fun thumbnails(args: JsonObject): List<Content> {
        if (!privacy().allowThumbnails) {
            throw ToolException("Previews are off. The owner can turn on \"ให้ Claude ดูภาพย่อ\" in the app's privacy settings.")
        }
        val ids = args.ids("photo_ids")
        if (ids.isEmpty()) throw ToolException("photo_ids is empty.")
        if (ids.size > MAX_THUMBNAILS) throw ToolException("At most $MAX_THUMBNAILS photos per call.")
        val photos = lookup(ids)
        val content = mutableListOf<Content>()
        var budget = THUMBNAIL_CHARS
        photos.forEachIndexed { index, photo ->
            val base64 = gallery.thumbnail(photo)?.let { Base64.getEncoder().encodeToString(it) }
            if (base64 == null) {
                content += Content.Text("Photo ${photo.id}: no preview available.")
                return@forEachIndexed
            }
            if (base64.length > budget && index > 0) {
                val left = photos.drop(index).joinToString { it.id.toString() }
                content += Content.Text("Reply size limit reached. Ask again for: $left")
                return content
            }
            budget -= base64.length
            content += Content.Text(describe(photo).toString())
            content += Content.Jpeg(base64)
        }
        return content
    }

    private fun duplicates(args: JsonObject): JsonObject {
        val album = args.string("album")
        val deadline = System.nanoTime() + HASH_BUDGET_NS
        var skipped = 0
        val groups = visible()
            .filter { it.sizeBytes > 0 && (album == null || inAlbum(it, album)) }
            .groupBy { it.sizeBytes }.values.filter { it.size > 1 }
            .flatMap { sameSize ->
                sameSize.mapNotNull { photo ->
                    val key = Triple(photo.id, photo.sizeBytes, photo.modifiedAtMs)
                    val hash = hashes[key] ?: if (System.nanoTime() < deadline) hash(photo)?.also { hashes[key] = it } else null.also { skipped++ }
                    hash?.let { it to photo }
                }.groupBy({ it.first }, { it.second }).values.filter { it.size > 1 }
            }
            .sortedByDescending { it[0].sizeBytes * (it.size - 1) }
        return buildJsonObject {
            put("complete", skipped == 0)
            if (skipped > 0) put("files_not_read_yet", skipped)
            put("groups_total", groups.size)
            put("reclaimable_mb", mb(groups.sumOf { it[0].sizeBytes * (it.size - 1) }))
            if (groups.size > MAX_GROUPS) put("note", "Showing the $MAX_GROUPS groups that waste the most space.")
            putJsonArray("groups") {
                groups.take(MAX_GROUPS).forEach { group -> add(JsonArray(group.sortedBy { it.takenAtMs }.map(::describe))) }
            }
        }
    }

    private fun hash(photo: Photo): String? = try {
        gallery.open(photo)?.use { input ->
            val digest = MessageDigest.getInstance("SHA-256")
            val buffer = ByteArray(1 shl 16)
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                digest.update(buffer, 0, read)
            }
            Base64.getEncoder().encodeToString(digest.digest())
        }
    } catch (e: java.io.IOException) {
        null // Deleted or unmounted while we were reading: not a duplicate we can vouch for.
    }

    private fun propose(args: JsonObject): JsonObject {
        val title = args.string("title")?.trim()?.take(120)?.ifEmpty { null } ?: throw ToolException("title is required.")
        val entries = (args["moves"] as? JsonArray)?.map { it as? JsonObject ?: throw ToolException("Each move must be an object.") }
        if (entries.isNullOrEmpty()) throw ToolException("moves is required.")

        val moves = LinkedHashMap<Long, Move>()
        var alreadyThere = 0
        val notMovable = mutableListOf<Photo>()
        for (entry in entries) {
            val toPath = destination(entry.string("to_album") ?: throw ToolException("to_album is required."))
            val filter = entry["filter"] as? JsonObject
            val photos = when {
                entry["photo_ids"] != null && filter != null -> throw ToolException("Give photo_ids or filter, not both.")
                entry["photo_ids"] != null -> lookup(entry.ids("photo_ids"))
                filter.isNullOrEmpty() -> throw ToolException("Give photo_ids, or a filter with at least one condition.")
                else -> filter(filter)
            }
            for (photo in photos) {
                when {
                    photo.relativePath == toPath -> alreadyThere++
                    !Albums.isMovable(photo.relativePath) -> notMovable += photo
                    else -> {
                        val previous = moves.put(photo.id, Move(photo.id, photo.name, photo.relativePath, toPath))
                        if (previous != null && previous.toPath != toPath) {
                            throw ToolException("Photo ${photo.id} is sent to two albums: ${previous.toPath} and $toPath")
                        }
                    }
                }
            }
        }
        if (moves.size > MAX_PLAN) throw ToolException("That is ${moves.size} photos; a plan can hold $MAX_PLAN. Split it.")
        if (moves.isEmpty()) {
            throw ToolException("Nothing to move: $alreadyThere already there, ${notMovable.size} in folders Android does not let apps move photos back to.")
        }
        val plan = plans.add(title, args.string("reason")?.trim()?.take(500).orEmpty(), moves.values.toList(), nowMs())
        return buildJsonObject {
            put("plan_id", plan.id)
            put("status", "PENDING")
            put("photos", plan.moves.size)
            if (alreadyThere > 0) put("already_there", alreadyThere)
            if (notMovable.isNotEmpty()) {
                put("left_out", notMovable.size)
                put("left_out_reason", "In folders outside DCIM and Pictures, which cannot be moved reversibly: " +
                    notMovable.map { it.relativePath }.distinct().take(5).joinToString())
            }
            put("next", "Nothing has moved. Ask the owner to open the app and approve the plan.")
        }
    }

    private fun destination(album: String): String {
        val visiblePaths = visible().map { it.relativePath }.distinct()
        val existing = if ('/' in album) {
            val path = album.trim().trimEnd('/') + "/"
            visiblePaths.filter { it == path }.ifEmpty { throw ToolException("There is no album at \"$album\". Use a plain name to create one.") }
        } else {
            visiblePaths.filter { Albums.nameOf(it).equals(album.trim(), ignoreCase = true) && Albums.isMovable(it) }
        }
        if (existing.size > 1) throw ToolException("Several albums are called \"$album\". Use the path: ${existing.joinToString()}")
        val path = existing.singleOrNull() ?: Albums.newAlbumPath(album)
        if (!Albums.isMovable(path)) throw ToolException("Android does not let apps move photos into \"$path\".")
        if (!privacy().allows(path)) throw ToolException("The album name \"$album\" cannot be used. Choose another.")
        return path
    }

    private fun planList(): JsonObject = buildJsonObject {
        putJsonArray("plans") {
            plans.list().take(20).forEach { plan ->
                addJsonObject {
                    put("plan_id", plan.id)
                    put("title", plan.title)
                    put("status", plan.status.name)
                    put("created", format(plan.createdAtMs))
                    put("photos", plan.moves.size)
                    if (plan.status == PlanStatus.APPLIED) put("moved", plan.movedCount)
                    if (plan.failedCount > 0) {
                        put("failed", plan.failedCount)
                        putJsonArray("errors") { plan.moves.mapNotNull { it.error }.distinct().take(3).forEach { add(it) } }
                    }
                }
            }
        }
    }

    /** Hidden photos get the same answer as missing ones, so their existence does not leak. */
    private fun lookup(ids: List<Long>): List<Photo> {
        val byId = visible().associateBy { it.id }
        val missing = ids.filter { it !in byId }
        if (missing.isNotEmpty()) throw ToolException("No such photo: ${missing.take(10).joinToString()}")
        return ids.distinct().map { byId.getValue(it) }
    }

    private fun describe(photo: Photo): JsonObject = buildJsonObject {
        put("id", photo.id)
        put("name", photo.name)
        put("album", photo.relativePath)
        put("taken", format(photo.takenAtMs))
        if (photo.dateGuessed) put("date_guessed", true)
        put("mb", mb(photo.sizeBytes))
        put("px", "${photo.width}x${photo.height}")
        if (photo.kind == MediaKind.VIDEO) put("type", "video")
    }

    private fun inAlbum(photo: Photo, album: String): Boolean =
        if ('/' in album) photo.relativePath.trimEnd('/').equals(album.trim().trimEnd('/'), ignoreCase = true)
        else photo.albumName.equals(album.trim(), ignoreCase = true)

    private fun isScreenshot(photo: Photo): Boolean =
        "screenshot" in photo.relativePath.lowercase() || photo.name.startsWith("screenshot", ignoreCase = true)

    private fun date(photo: Photo): LocalDate = Instant.ofEpochMilli(photo.takenAtMs).atZone(zone()).toLocalDate()
    private fun format(ms: Long): String = dateTime.format(Instant.ofEpochMilli(ms).atZone(zone()))
    private fun mb(bytes: Long): Double = Math.round(bytes / 10_000.0) / 100.0
    private fun text(json: JsonObject): List<Content> = listOf(Content.Text(json.toString()))

    companion object {
        const val MAX_PAGE = 200
        const val MAX_PLAN = 1000
        const val MAX_THUMBNAILS = 12
        private const val MAX_GROUPS = 50

        /** Claude cuts tool results at about 150,000 characters; this leaves room for the captions. */
        private const val THUMBNAIL_CHARS = 120_000
        private const val HASH_BUDGET_NS = 60_000_000_000L
        private val FILTERS = setOf("album", "date_from", "date_to", "name_contains", "type", "screenshot", "min_mb")

        private fun JsonObjectBuilder.filterProperties() {
            property("album", "string", "Album name, or path such as \"DCIM/Camera/\".")
            property("date_from", "string", "First day, YYYY-MM-DD.")
            property("date_to", "string", "Last day (included), YYYY-MM-DD.")
            property("name_contains", "string", "Text in the file name.")
            property("type", "string", "\"image\" or \"video\".")
            property("screenshot", "boolean", "true for screenshots only, false to leave them out.")
            property("min_mb", "integer", "Smallest file size in MB.")
        }
    }
}

private fun schema(required: List<String> = emptyList(), properties: JsonObjectBuilder.() -> Unit): JsonObject =
    buildJsonObject {
        put("type", "object")
        putJsonObject("properties", properties)
        if (required.isNotEmpty()) putJsonArray("required") { required.forEach { add(it) } }
    }

private fun JsonObjectBuilder.property(name: String, type: String, description: String) {
    putJsonObject(name) {
        put("type", type)
        put("description", description)
    }
}

private fun JsonObjectBuilder.idsProperty(name: String) {
    putJsonObject(name) {
        put("type", "array")
        put("description", "Photo ids from search_photos.")
        putJsonObject("items") { put("type", "integer") }
    }
}

private fun JsonObject.primitive(key: String): JsonPrimitive? = when (val value: JsonElement? = this[key]) {
    null, JsonNull -> null
    is JsonPrimitive -> value
    else -> throw ToolException("$key has the wrong type.")
}

private fun JsonObject.string(key: String): String? = primitive(key)?.contentOrNull

private fun JsonObject.long(key: String): Long? =
    primitive(key)?.let { it.longOrNull ?: throw ToolException("$key must be a whole number.") }

private fun JsonObject.boolean(key: String): Boolean? =
    primitive(key)?.let { it.booleanOrNull ?: throw ToolException("$key must be true or false.") }

private fun JsonObject.date(key: String): LocalDate? = string(key)?.let {
    try {
        LocalDate.parse(it)
    } catch (e: DateTimeParseException) {
        throw ToolException("$key must look like 2025-03-31.")
    }
}

private fun JsonObject.ids(key: String): List<Long> =
    (this[key] as? JsonArray ?: throw ToolException("$key must be a list of photo ids."))
        .map { (it as? JsonPrimitive)?.longOrNull ?: throw ToolException("$key must be a list of photo ids.") }
