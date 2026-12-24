package gallerybridge.app

import android.content.ContentUris
import android.content.Context
import android.database.Cursor
import android.graphics.Bitmap
import android.net.Uri
import android.os.SystemClock
import android.provider.MediaStore
import android.provider.MediaStore.Files.FileColumns
import android.provider.MediaStore.MediaColumns
import android.util.Size
import androidx.core.content.contentValuesOf
import gallerybridge.core.GalleryStore
import gallerybridge.core.MediaKind
import gallerybridge.core.MediaMover
import gallerybridge.core.Photo
import gallerybridge.core.PhotoDates
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.time.ZoneId

/** The phone's real gallery. */
class MediaStoreGallery(context: Context) : GalleryStore, MediaMover {
    private val resolver = context.contentResolver
    private val files = MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL)

    private var cache: List<Photo> = emptyList()
    private var cachedAt = Long.MIN_VALUE

    /** One tool call reads the list several times, so it is kept for a few seconds. */
    @Synchronized
    override fun all(): List<Photo> {
        val now = SystemClock.elapsedRealtime()
        if (cachedAt == Long.MIN_VALUE || now - cachedAt > CACHE_MS) {
            cache = query(null, null, ::readPhoto)
            cachedAt = now
        }
        return cache
    }

    @Synchronized
    fun refresh() {
        cachedAt = Long.MIN_VALUE
    }

    override fun thumbnail(photo: Photo): ByteArray? {
        val bitmap = bitmap(photo.id, THUMBNAIL_PX) ?: return null
        val scale = THUMBNAIL_PX.toFloat() / maxOf(bitmap.width, bitmap.height)
        val small = if (scale < 1) {
            Bitmap.createScaledBitmap(
                bitmap,
                (bitmap.width * scale).toInt().coerceAtLeast(1),
                (bitmap.height * scale).toInt().coerceAtLeast(1),
                true,
            )
        } else {
            bitmap
        }
        // Re-encoding also drops the original's metadata, such as where it was taken.
        return ByteArrayOutputStream().also { small.compress(Bitmap.CompressFormat.JPEG, 70, it) }.toByteArray()
    }

    fun bitmap(photoId: Long, px: Int): Bitmap? = try {
        uri(photoId)?.let { resolver.loadThumbnail(it, Size(px, px), null) }
    } catch (e: IOException) {
        null
    }

    override fun open(photo: Photo): InputStream? = uri(photo.id)?.let(resolver::openInputStream)

    override fun locate(photoId: Long): MediaMover.Location? =
        find(photoId) { MediaMover.Location(it.path(), it.string(MediaColumns.DISPLAY_NAME)) }

    override fun move(photoId: Long, toPath: String, name: String) {
        val uri = uri(photoId) ?: throw IOException("ไม่มีรูปนี้ในเครื่องแล้ว")
        val values = contentValuesOf(MediaColumns.RELATIVE_PATH to toPath, MediaColumns.DISPLAY_NAME to name)
        if (resolver.update(uri, values, null, null) != 1) throw IOException("Android ไม่ยอมย้ายไฟล์")
    }

    /**
     * The photo's address on its own storage volume. The generic "external" address would make
     * Android look for the new folder on internal storage when the photo is on an SD card.
     */
    fun uri(photoId: Long): Uri? = find(photoId) {
        val volume = it.string(MediaColumns.VOLUME_NAME)
        val collection = when (it.kind()) {
            MediaKind.IMAGE -> MediaStore.Images.Media.getContentUri(volume)
            MediaKind.VIDEO -> MediaStore.Video.Media.getContentUri(volume)
        }
        ContentUris.withAppendedId(collection, photoId)
    }

    private fun <T : Any> find(photoId: Long, read: (Cursor) -> T): T? =
        query("${FileColumns._ID} = ?", photoId, read).firstOrNull()

    private fun <T> query(where: String?, argument: Long?, read: (Cursor) -> T): List<T> {
        val media = "${FileColumns.MEDIA_TYPE} IN (${FileColumns.MEDIA_TYPE_IMAGE}, ${FileColumns.MEDIA_TYPE_VIDEO})"
        val selection = if (where == null) media else "$media AND $where"
        val arguments = argument?.let { arrayOf(it.toString()) }
        return resolver.query(files, COLUMNS, selection, arguments, null)?.use { cursor ->
            buildList(cursor.count) { while (cursor.moveToNext()) add(read(cursor)) }
        }.orEmpty()
    }

    private fun readPhoto(row: Cursor): Photo {
        val name = row.string(MediaColumns.DISPLAY_NAME)
        val modified = row.long(MediaColumns.DATE_MODIFIED) * 1000
        val taken = row.long(MediaColumns.DATE_TAKEN).takeIf { it > 0 }
            ?: PhotoDates.fromName(name, ZoneId.systemDefault(), System.currentTimeMillis())
        return Photo(
            id = row.long(FileColumns._ID),
            kind = row.kind(),
            name = name,
            relativePath = row.path(),
            takenAtMs = taken ?: modified,
            dateGuessed = taken == null,
            modifiedAtMs = modified,
            sizeBytes = row.long(MediaColumns.SIZE),
            width = row.long(MediaColumns.WIDTH).toInt(),
            height = row.long(MediaColumns.HEIGHT).toInt(),
        )
    }

    private fun Cursor.string(column: String): String = getString(getColumnIndexOrThrow(column)).orEmpty()
    private fun Cursor.long(column: String): Long = getLong(getColumnIndexOrThrow(column))
    private fun Cursor.path(): String = string(MediaColumns.RELATIVE_PATH).ifEmpty { "/" }
    private fun Cursor.kind(): MediaKind =
        if (long(FileColumns.MEDIA_TYPE) == FileColumns.MEDIA_TYPE_VIDEO.toLong()) MediaKind.VIDEO else MediaKind.IMAGE

    private companion object {
        const val CACHE_MS = 5_000L
        const val THUMBNAIL_PX = 384
        val COLUMNS = arrayOf(
            FileColumns._ID, FileColumns.MEDIA_TYPE, MediaColumns.DISPLAY_NAME, MediaColumns.RELATIVE_PATH,
            MediaColumns.DATE_TAKEN, MediaColumns.DATE_MODIFIED, MediaColumns.SIZE, MediaColumns.WIDTH,
            MediaColumns.HEIGHT, MediaColumns.VOLUME_NAME,
        )
    }
}
