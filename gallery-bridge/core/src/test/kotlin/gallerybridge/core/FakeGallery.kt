package gallerybridge.core

import java.io.InputStream
import java.time.LocalDateTime
import java.time.ZoneOffset

/** An in-memory phone that behaves like MediaStore: it renames on a clash and can refuse a move. */
class FakeGallery : GalleryStore, MediaMover {
    val photos = linkedMapOf<Long, Photo>()
    private val bytes = mutableMapOf<Long, ByteArray>()
    val refuse = mutableSetOf<Long>()
    var thumbnailBytes = ByteArray(9_000) { 1 }

    fun add(
        id: Long, path: String, name: String = "IMG_$id.jpg", taken: String = "2025-03-01T10:00",
        content: String = "content-$id", kind: MediaKind = MediaKind.IMAGE,
    ) {
        val ms = LocalDateTime.parse(taken).toInstant(ZoneOffset.UTC).toEpochMilli()
        bytes[id] = content.toByteArray()
        photos[id] = Photo(id, kind, name, path, ms, false, ms, content.length.toLong(), 4000, 3000)
    }

    override fun all() = photos.values.toList()
    override fun thumbnail(photo: Photo): ByteArray? = thumbnailBytes
    override fun open(photo: Photo): InputStream? = bytes[photo.id]?.inputStream()

    override fun locate(photoId: Long) = photos[photoId]?.let { MediaMover.Location(it.relativePath, it.name) }

    override fun move(photoId: Long, toPath: String, name: String) {
        if (photoId in refuse) throw SecurityException("no access")
        var free = name
        var n = 1
        while (photos.values.any { it.id != photoId && it.relativePath == toPath && it.name == free }) {
            free = name.replaceBeforeLast('.', "${name.substringBeforeLast('.')} (${n++})")
        }
        photos[photoId] = photos.getValue(photoId).copy(relativePath = toPath, name = free)
    }
}
