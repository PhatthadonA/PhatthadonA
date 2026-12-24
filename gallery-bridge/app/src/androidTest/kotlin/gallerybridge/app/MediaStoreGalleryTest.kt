package gallerybridge.app

import android.content.ContentValues
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.net.Uri
import android.provider.MediaStore
import android.provider.MediaStore.MediaColumns
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import gallerybridge.core.Move
import gallerybridge.core.PlanRunner
import gallerybridge.core.PlanStatus
import gallerybridge.core.PlanStore
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/** Checks what only a real Android can tell: how MediaStore behaves when files move. */
@RunWith(AndroidJUnit4::class)
class MediaStoreGalleryTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val gallery = MediaStoreGallery(context)
    private val plansFile = File(context.cacheDir, "test-plans.json").also { it.delete() }
    private val store = PlanStore(plansFile)
    private val created = mutableListOf<Uri>()

    // Photos the test makes itself, so Android lets it move them without asking.
    private fun insert(path: String, name: String, takenAt: Long = 1_700_000_000_000): Long {
        val values = ContentValues().apply {
            put(MediaColumns.RELATIVE_PATH, path)
            put(MediaColumns.DISPLAY_NAME, name)
            put(MediaColumns.MIME_TYPE, "image/jpeg")
            put(MediaColumns.IS_PENDING, 1)
            put(MediaColumns.DATE_TAKEN, takenAt)
        }
        val uri = context.contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)!!
        created += uri
        context.contentResolver.openOutputStream(uri)!!.use {
            Bitmap.createBitmap(1200, 800, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.RED) }
                .compress(Bitmap.CompressFormat.JPEG, 90, it)
        }
        context.contentResolver.update(uri, ContentValues().apply { put(MediaColumns.IS_PENDING, 0) }, null, null)
        return uri.lastPathSegment!!.toLong()
    }

    @After
    fun cleanUp() {
        created.forEach { context.contentResolver.delete(it, null, null) }
    }

    @Test
    fun planMovesRealFilesAndUndoPutsThemBack() {
        val clash = insert("Pictures/ทดสอบ GB/", "same.jpg")
        val a = insert("DCIM/GBTest/", "same.jpg")
        val b = insert("DCIM/GBTest/", "other.jpg")
        fun move(id: Long, name: String) = Move(id, name, "DCIM/GBTest/", "Pictures/ทดสอบ GB/")
        val before = gallery.all().associateBy { it.id }

        val runner = PlanRunner(store, gallery)
        val plan = store.add("t", "", listOf(move(a, "same.jpg"), move(b, "other.jpg")), 0)
        val applied = runner.apply(plan.id)
        assertEquals(applied.moves.toString(), 2, applied.movedCount)
        gallery.refresh()
        val after = gallery.all().associateBy { it.id }
        assertEquals("Pictures/ทดสอบ GB/", after.getValue(b).relativePath)
        assertEquals(before.getValue(clash).name, after.getValue(clash).name)
        assertTrue(after.getValue(a).name != "same.jpg")
        for (id in listOf(a, b)) {
            assertEquals(before.getValue(id).takenAtMs, after.getValue(id).takenAtMs)
            assertEquals(before.getValue(id).sizeBytes, after.getValue(id).sizeBytes)
            assertTrue(gallery.open(after.getValue(id))!!.use { it.readBytes().isNotEmpty() })
        }

        val undone = runner.undo(plan.id)
        assertEquals(undone.moves.toString(), PlanStatus.UNDONE, undone.status)
        gallery.refresh()
        val restored = gallery.all().associateBy { it.id }
        for (id in listOf(a, b, clash)) {
            assertEquals(before.getValue(id).relativePath, restored.getValue(id).relativePath)
            assertEquals(before.getValue(id).name, restored.getValue(id).name)
        }
    }

    @Test
    fun thumbnailsAreSmallJpegs() {
        val id = insert("DCIM/GBTest/", "thumb.jpg")
        val bytes = gallery.thumbnail(gallery.all().single { it.id == id })!!
        val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
        assertTrue("${bitmap.width}x${bitmap.height}", maxOf(bitmap.width, bitmap.height) <= 384)
    }
}
