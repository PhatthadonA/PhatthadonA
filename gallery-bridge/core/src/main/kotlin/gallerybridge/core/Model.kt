package gallerybridge.core

import java.io.InputStream
import java.time.DateTimeException
import java.time.LocalDateTime
import java.time.ZoneId

enum class MediaKind { IMAGE, VIDEO }

/** One item in the phone's gallery. [relativePath] always ends in "/", e.g. "DCIM/Camera/". */
data class Photo(
    val id: Long,
    val kind: MediaKind,
    val name: String,
    val relativePath: String,
    val takenAtMs: Long,
    /** True when [takenAtMs] is only the file's own date, which changes when a photo is copied. */
    val dateGuessed: Boolean,
    val modifiedAtMs: Long,
    val sizeBytes: Long,
    val width: Int,
    val height: Int,
) {
    val albumName: String get() = Albums.nameOf(relativePath)
}

/** Read access to the gallery. Implemented with MediaStore in the app and with a fake in tests. */
interface GalleryStore {
    fun all(): List<Photo>

    /** A small JPEG preview, or null when one cannot be made. */
    fun thumbnail(photo: Photo): ByteArray?

    fun open(photo: Photo): InputStream?
}

/** What the owner lets Claude see. Read again for every call, so a change applies at once. */
data class Privacy(
    val blockedAlbums: Set<String> = emptySet(),
    val allowThumbnails: Boolean = false,
) {
    fun allows(relativePath: String): Boolean =
        blockedAlbums.none { relativePath.startsWith(it, ignoreCase = true) }
}

/** An error whose message is safe and useful to show to Claude. */
class ToolException(message: String) : Exception(message)

object Albums {
    private val ILLEGAL = Regex("[\\\\/:*?\"<>|\\p{Cntrl}]")

    fun nameOf(relativePath: String): String =
        relativePath.trimEnd('/').substringAfterLast('/').ifEmpty { "(root)" }

    /**
     * Android only lets apps put photos under DCIM and Pictures. Anything outside those two could be
     * moved in but never back, so it is left alone and every move stays reversible.
     */
    fun isMovable(relativePath: String): Boolean =
        relativePath.startsWith("DCIM/") || relativePath.startsWith("Pictures/")

    /** The folder for a new album, after checking the name is a single safe folder name. */
    fun newAlbumPath(rawName: String): String {
        val name = rawName.trim()
        if (name.isEmpty()) throw ToolException("Album name is empty.")
        if (ILLEGAL.containsMatchIn(name)) {
            throw ToolException("Album name \"$name\" contains a character that is not allowed: \\ / : * ? \" < > |")
        }
        // A leading dot hides the folder from the gallery; a trailing one is dropped by some file systems.
        if (name.startsWith(".") || name.endsWith(".")) {
            throw ToolException("Album name \"$name\" may not start or end with a dot.")
        }
        if (name.toByteArray().size > 200) throw ToolException("Album name is too long.")
        return "Pictures/$name/"
    }
}

object PhotoDates {
    private val PATTERN = Regex(
        """(?<!\d)((?:19|20)\d\d)[-_.]?(\d\d)[-_.]?(\d\d)(?:[-_. T]*(\d\d)[-_.]?(\d\d)[-_.]?(\d\d))?(?=\D|\d{3}\D|$)""",
    )

    /**
     * The date in names such as IMG_20250214_101500.jpg or IMG-20250214-WA0001.jpg. Android leaves the
     * date taken empty for screenshots, photos from chat apps and many photos copied from another phone.
     */
    fun fromName(name: String, zone: ZoneId, nowMs: Long): Long? {
        val parts = PATTERN.find(name)?.groupValues?.drop(1)?.map { it.toIntOrNull() } ?: return null
        val (year, month, day) = parts
        val date = try {
            // Noon when the name has no time, so the day survives a change of time zone.
            LocalDateTime.of(year!!, month!!, day!!, parts[3] ?: 12, parts[4] ?: 0, parts[5] ?: 0)
        } catch (e: DateTimeException) {
            return null
        }
        return date.atZone(zone).toInstant().toEpochMilli().takeIf { it <= nowMs + 86_400_000 }
    }
}
