/* Vora — QR-only ZXing path. GPLv3. */
package com.spectrafilm.app

import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.common.GlobalHistogramBinarizer
import com.google.zxing.PlanarYUVLuminanceSource
import com.google.zxing.ReaderException
import com.google.zxing.common.BitMatrix
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeReader
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel
import com.google.zxing.qrcode.encoder.Encoder
import com.spectrafilm.app.contactsheet.decodeSheetPhoto
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal object RecipeQr {
    /** Return modules, including four white modules on every edge. */
    fun modules(code: String): BitMatrix {
        val level = if (code.length <= 300) ErrorCorrectionLevel.Q else ErrorCorrectionLevel.M
        val qr = Encoder.encode(code, level).matrix
        val bits = BitMatrix(qr.width + 8)
        for (y in 0 until qr.height) for (x in 0 until qr.width) {
            if (qr[x, y].toInt() == 1) bits.set(x + 4, y + 4)
        }
        return bits
    }

    suspend fun scan(context: Context, uri: Uri): RecipeRead = withContext(Dispatchers.IO) {
        try {
            val image = decodeSheetPhoto(context, uri, 1600)
            try {
                read(context, image)
            } finally {
                image.recycle()
            }
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            RecipeRead.Error.NOT_VORA
        } catch (_: OutOfMemoryError) {
            RecipeRead.Error.NOT_VORA
        }
    }

    fun read(context: Context, image: Bitmap): RecipeRead {
        val w = image.width
        val h = image.height
        if (minOf(w, h) < 32 || maxOf(w, h) > 3200) return RecipeRead.Error.NOT_VORA
        // Allocate only the crop being searched. Avoid a second full ARGB frame.
        fun search(left: Int, top: Int): RecipeRead {
            val width = w - left
            val height = h - top
            val line = IntArray(width)
            val luma = ByteArray(width * height)
            for (y in 0 until height) {
                image.getPixels(line, 0, width, left, top + y, width, 1)
                for (x in line.indices) {
                    val c = line[x]
                    luma[y * width + x] = (((c ushr 16 and 255) + (c ushr 7 and 510) + (c and 255)) shr 2).toByte()
                }
            }
            val source = PlanarYUVLuminanceSource(luma, width, height, 0, 0, width, height, false)
            val reader = QRCodeReader()
            fun read(bits: BinaryBitmap, pure: Boolean = false): RecipeRead = try {
                val hints = if (pure) mapOf(DecodeHintType.PURE_BARCODE to true) else emptyMap()
                decodeRecipe(context, reader.decode(bits, hints).text)
            } catch (_: ReaderException) {
                RecipeRead.Error.NOT_VORA
            }
            val result = read(BinaryBitmap(HybridBinarizer(source)))
            if (result != RecipeRead.Error.NOT_VORA || left == 0) return result
            // A square Vora print has a known, isolated white QR tile. A global threshold
            // avoids local JPEG ringing, and pure mode bypasses distorted finder patterns.
            if (w == h) {
                val unit = w / 2048f
                val side = (560 * unit).toInt()
                val tile = source.crop((1424 * unit).toInt() - left, (1409 * unit).toInt() - top, side, side)
                val pure = read(BinaryBitmap(GlobalHistogramBinarizer(tile)), pure = true)
                if (pure != RecipeRead.Error.NOT_VORA) return pure
            }
            return read(BinaryBitmap(GlobalHistogramBinarizer(source)))
        }
        var error = RecipeRead.Error.NOT_VORA
        for ((x, y) in listOf(w * 2 / 3 to h * 2 / 3, 0 to h / 2, 0 to 0)) {
            when (val result = search(x, y)) {
                is RecipeRead.Valid -> return result
                is RecipeRead.Error -> if (result != RecipeRead.Error.NOT_VORA) error = result
            }
        }
        return error
    }
}

/** Both manual text and image routes must validate native profile references before import. */
internal fun decodeRecipe(context: Context, text: String): RecipeRead {
    val decoded = RecipeCodec.decode(text)
    if (decoded !is RecipeRead.Valid) return decoded
    val look = decoded.recipe.look
    if (StockCatalog.entry(context, look.filmProfile)?.kind != "film" ||
        StockCatalog.entry(context, look.printProfile)?.kind !in setOf("print_film", "print_paper") ||
        SilverPrint.isMismatched(look.filmProfile, look.printProfile)
    ) return RecipeRead.Error.INVALID
    return decoded
}
