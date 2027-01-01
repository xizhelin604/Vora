/* Vora — native Canvas and EXIF regression tests. GPLv3. */
package com.spectrafilm.app.contactsheet

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import androidx.core.net.toUri
import androidx.exifinterface.media.ExifInterface
import com.spectrafilm.app.camera.CapturedPhotoRecord
import com.spectrafilm.app.camera.DevelopStatus
import com.spectrafilm.app.camera.PhotoOrigin
import com.spectrafilm.app.watermark.WatermarkPaletteTokens
import java.io.File
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ContactSheetRenderTest {
    private val context get() = RuntimeEnvironment.getApplication()

    @Test fun importedPlaceholderDoesNotPrintAStock() {
        val imported = CapturedPhotoRecord("1", "", "", false, "", 0, 0, DevelopStatus.READY,
            origin = PhotoOrigin.IMPORTED)
        assertEquals("", imported.sheetFilm())
        assertEquals("Alpine", imported.copy(filmDisplayName = "Alpine").sheetFilm())
        assertEquals("Clear", imported.copy(origin = PhotoOrigin.CAMERA).sheetFilm())
    }

    @Test fun sampledSourceHonoursExifBeforeFitting() {
        val file = File(context.cacheDir, "cs-rotated.jpg")
        val source = Bitmap.createBitmap(1200, 800, Bitmap.Config.ARGB_8888)
        file.outputStream().use { source.compress(Bitmap.CompressFormat.JPEG, 95, it) }
        source.recycle()
        ExifInterface(file).apply {
            setAttribute(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_ROTATE_90.toString())
            saveAttributes()
        }
        val preview = decodeSheetPhoto(context, file.toUri(), 480)
        assertEquals(320, preview.width)
        assertEquals(480, preview.height)
        preview.recycle()
    }

    @Test fun straightCornersWaxSpectrumAndSerialRelease() {
        val renderer = ContactSheetRenderer(context, listOf("Clear", "", "Mono"), SheetStyle(), 1, "", 0)
        val layout = renderer.layout
        val page = Bitmap.createBitmap(PRINT_WIDTH, layout.printHeight, Bitmap.Config.ARGB_8888)
        var previous: Bitmap? = null
        renderer.draw(Canvas(page), Bitmap::recycle) {
            assertTrue(previous?.isRecycled != false)
            Bitmap.createBitmap(60, 80, Bitmap.Config.ARGB_8888).also { it.eraseColor(Color.WHITE); previous = it }
        }
        assertTrue(previous!!.isRecycled)
        val first = layout.slots.first()
        assertEquals(Color.WHITE, page.getPixel(first.x.toInt(), first.y.toInt()))
        assertEquals(0xff0e0e0e.toInt(), page.getPixel(0, 0))
        val y = (first.y + first.h / 2).toInt()
        assertTrue((first.x.toInt()..first.right.toInt()).any { page.getPixel(it, y) == 0xffd93829.toInt() })
        WatermarkPaletteTokens.SPECTRAL_STRIP_COLORS.forEachIndexed { i, color ->
            assertEquals(color, page.getPixel(PRINT_WIDTH * (i * 2 + 1) / 12, page.height - 1))
        }
        page.recycle()
        System.getenv("VORA_CS_SAMPLES")?.let { samples(File(it)) }
    }

    /** Opt-in prints from the repository's photographic fixtures, with their old mats removed. */
    private fun samples(out: File) {
        require(out.canonicalFile.toPath().startsWith(File(checkNotNull(System.getProperty("java.io.tmpdir"))).canonicalFile.toPath()) ||
            out.canonicalFile.toPath().startsWith(File("/tmp").canonicalFile.toPath()))
        out.mkdirs()
        val assets = File("../docs/assets")
        fun crop(name: String, x: Int, y: Int, w: Int, h: Int): Bitmap {
            val src = BitmapFactory.decodeFile(File(assets, "$name.jpg").absolutePath)
            return Bitmap.createBitmap(src, x, y, w, h).also { src.recycle() }
        }
        val frames = listOf(
            crop("single1", 72, 72, 1654, 1100), crop("wall", 4, 4, 810, 1006),
            crop("wall", 6, 1050, 808, 1005), crop("single2", 67, 67, 1500, 996),
            crop("single3", 74, 74, 1134, 1510), crop("wall", 1668, 4, 810, 1006),
            crop("wall", 849, 1050, 790, 1005), crop("wall", 849, 6, 790, 1005),
            crop("samples", 550, 725, 503, 683),
        )
        val films = listOf("Clear", "Alpine", "Mono", "Negative", "", "Clear", "Alpine", "Negative", "")
        fun print(name: String, count: Int, style: SheetStyle, marks: Int, note: String,
                  arrangement: PrintArrangement = PrintArrangement()) {
            val renderer = ContactSheetRenderer(context, films.take(count), style, marks, note, 1798761600000,
                ratios = frames.take(count).map { it.width.toFloat() / it.height }, arrangement = arrangement)
            val page = Bitmap.createBitmap(PRINT_WIDTH, renderer.layout.printHeight, Bitmap.Config.ARGB_8888)
            renderer.draw(Canvas(page)) { frames[it] }
            File(out, "cs_$name.jpg").outputStream().use { assertTrue(page.compress(Bitmap.CompressFormat.JPEG, 96, it)) }
            page.recycle()
        }
        val warm = SheetStyle(warm = true, scattered = true)
        val auto = ScatteredPrints(List(6) { 1.5f }, warm, 0)
        fun pose(i: Int, x: Float, y: Float, width: Float, angle: Float) =
            PrintPose(x, y, width / auto.prints[i].paper.w, angle)
        print("free_6", 6, warm, 0, "The high pass", PrintArrangement(poses = mapOf(
            0 to pose(0, .337f, .226f, 1640f, -6f),
            1 to pose(1, .762f, .205f, 1000f, 10f),
            2 to pose(2, .228f, .51f, 1080f, 9f),
            3 to pose(3, .68f, .54f, 1540f, -4f),
            4 to pose(4, .285f, .815f, 1280f, -9f),
            5 to pose(5, .75f, .828f, 1090f, 7f),
        ), layers = listOf(4, 5, 2, 3, 0, 1)))
        print("dark_6_default", 6, SheetStyle(), 9, "The high pass")
        print("dark_9_sprockets", 9, SheetStyle(sprockets = true), 82, "")
        print("warm_6_original_ratio", 6, SheetStyle(warm = true, originalRatio = true), 0, "山野来信")
        print("warm_6_sprockets_ratio", 6, SheetStyle(true, true, true), 0, "First light")
        print("scatter_warm_6", 6, SheetStyle(warm = true, scattered = true), 0, "The high pass")
        print("scatter_dark_6", 6, SheetStyle(scattered = true), 9, "The high pass")
        print("scatter_warm_original", 6, SheetStyle(true, false, true, true), 0, "山野来信")
        print("scatter_dark_9", 9, SheetStyle(sprockets = true, scattered = true), 82, "")
        frames.forEach(Bitmap::recycle)
    }
}
