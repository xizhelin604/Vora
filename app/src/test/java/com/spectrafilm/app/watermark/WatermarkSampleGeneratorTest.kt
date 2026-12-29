/*
 * Spektrafilm for Android — gated visual acceptance sample generator for Vora Watermark System v1. GPLv3.
 *
 * Skipped during normal `./gradlew :app:testDebugUnitTest` runs.
 * Invoke explicitly with `-Dvora.generateSamples=true` to render high-resolution samples into
 * `<repo>/watermark-preview-samples/` (untracked, never committed to git).
 */
package com.spectrafilm.app.watermark

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.Shader
import android.graphics.Typeface
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.io.FileOutputStream
import kotlin.math.sin

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35])
class WatermarkSampleGeneratorTest {

    @Test
    fun generateAcceptanceSamples() {
        assumeTrue(
            "Sample generation runs only when VORA_GENERATE_WATERMARK_SAMPLES=1",
            System.getenv("VORA_GENERATE_WATERMARK_SAMPLES") == "1",
        )
        val context = RuntimeEnvironment.getApplication()
        val outDir = resolveOutputDir()
        outDir.mkdirs()

        // High-res photographic gradient & scenic compositions (portrait 1200x1600, landscape 1600x1200,
        // plus a bright-bottom landscape to showcase Class E adaptive dark-ink text switching).
        val portrait = createGoldenHourPhoto(1200, 1600)
        val landscape = createCoastalAlpinePhoto(1600, 1200)
        val brightBottomLandscape = createBrightSandPhoto(1600, 1200)

        val standardMeta = WatermarkPhotoMetadata(
            filmName = "Warm Negative 200",
            dateTimeRaw = "2026:12:29 15:32:00",
            equivFocalLength35mm = 35,
            aperture = 2.0,
            exposureTimeSec = 0.004,
            iso = 200,
            cameraModel = "Vora M1",
            lensModel = "35mm f/2",
            lightboxFrameNumber = 14,
        )

        try {
            val festiveNewYear2027 = FestiveWatermarkCalendar.resolveForRendering(FestiveDate(2026, 12, 29))
            // 1. All built-in styles × Portrait + Landscape (F1/F2/F3 portrait samples use 2026-12-29 -> 2027 New Year)
            for (tpl in WatermarkTemplateId.BUILT_IN_STYLES) {
                val cfg = WatermarkConfig(
                    templateId = tpl,
                    enabledFields = WatermarkField.defaultFor(tpl),
                    signature = if (tpl == WatermarkTemplateId.C1_SIGNATURE_CENTER || tpl == WatermarkTemplateId.A4_POLAROID) "Alex Lin" else "",
                )
                saveSample(outDir, "${tpl.id}_portrait.jpg", context, portrait, cfg, standardMeta, festiveNewYear2027)
                if (!tpl.isFestive) {
                    saveSample(outDir, "${tpl.id}_landscape.jpg", context, landscape, cfg, standardMeta, festiveNewYear2027)
                }
            }

            // Explicit wide-border & colour variant showcase samples
            saveSample(
                outDir,
                "a1_split_silver_gray_portrait.jpg",
                context,
                portrait,
                WatermarkConfig(
                    templateId = WatermarkTemplateId.A1_SPLIT,
                    textColor = WatermarkTextColorOption.SILVER_GRAY,
                ),
                standardMeta,
            )
            saveSample(
                outDir,
                "a1_split_sampled_color_portrait.jpg",
                context,
                portrait,
                WatermarkConfig(
                    templateId = WatermarkTemplateId.A1_SPLIT,
                    textColor = WatermarkTextColorOption.PHOTO_SAMPLED,
                ),
                standardMeta,
            )
            saveSample(
                outDir,
                "a4_polaroid_portrait_1x1.jpg",
                context,
                portrait,
                WatermarkConfig(
                    templateId = WatermarkTemplateId.A4_POLAROID,
                    enabledFields = WatermarkField.CORE_DEFAULT_SET + WatermarkField.SIGNATURE,
                    signature = "Alex Lin · Summer",
                    a4Crop = A4AspectCrop.SQUARE_1X1,
                ),
                standardMeta,
            )

            // Extra C1 English user signature proof (Caveat 500 handwriting)
            saveSample(
                outDir,
                "c1_signature_center_latin_signature.jpg",
                context,
                portrait,
                WatermarkConfig(
                    templateId = WatermarkTemplateId.C1_SIGNATURE_CENTER,
                    enabledFields = WatermarkField.CORE_DEFAULT_SET + WatermarkField.SIGNATURE,
                    signature = "Alex Lin · Studio",
                ),
                standardMeta,
            )

            // Extra E2 adaptive contrast proof: bright bottom -> dark ink text without dark scrim
            saveSample(
                outDir,
                "e2_overlay_center_bright_bottom_dark_ink.jpg",
                context,
                brightBottomLandscape,
                WatermarkConfig(WatermarkTemplateId.E2_OVERLAY_CENTER),
                standardMeta,
            )

            // Extra D1 explicit 6x6 and 6x7 crop samples
            saveSample(
                outDir,
                "d1_medium_format_crop_6x6.jpg",
                context,
                landscape,
                WatermarkConfig(WatermarkTemplateId.D1_MEDIUM_FORMAT, d1Crop = D1AspectCrop.SQUARE_6X6),
                standardMeta,
            )
            saveSample(
                outDir,
                "d1_medium_format_crop_6x7.jpg",
                context,
                landscape,
                WatermarkConfig(WatermarkTemplateId.D1_MEDIUM_FORMAT, d1Crop = D1AspectCrop.RECT_6X7),
                standardMeta,
            )

            // 2. Extreme regression cases
            // 2a. All fields enabled (verifies shrink + low-priority omission + omittedFields reporting)
            val allFieldsCfg = WatermarkConfig(
                templateId = WatermarkTemplateId.A1_SPLIT,
                enabledFields = WatermarkField.entries.toSet(),
                signature = "Alex Studio",
                customLocation = "Shanghai Bund Waterfront District",
            )
            val allFieldsMeta = standardMeta.copy(
                filmName = "Classic Warm Negative 400",
                cameraModel = "Vora Digital Rangefinder Pro",
                lensModel = "35mm f/1.4 Aspherical Prime",
            )
            val allFieldsA1 = saveSample(outDir, "reg_all_fields_a1_portrait.jpg", context, portrait, allFieldsCfg, allFieldsMeta)
            val allFieldsA2 = saveSample(
                outDir,
                "reg_all_fields_a2_portrait.jpg",
                context,
                portrait,
                allFieldsCfg.copy(templateId = WatermarkTemplateId.A2_CENTER),
                allFieldsMeta,
            )

            // 2b. Film name ONLY (verifies empty-slot collapse across A1, A3, C1, D1)
            val filmOnlyFields = setOf(WatermarkField.FILM_NAME)
            saveSample(
                outDir,
                "reg_film_only_a1.jpg",
                context,
                portrait,
                WatermarkConfig(WatermarkTemplateId.A1_SPLIT, enabledFields = filmOnlyFields),
                standardMeta,
            )
            saveSample(
                outDir,
                "reg_film_only_a3_collapsed_top.jpg",
                context,
                portrait,
                WatermarkConfig(WatermarkTemplateId.A3_TOP_WORDMARK, enabledFields = filmOnlyFields),
                standardMeta,
            )
            saveSample(
                outDir,
                "reg_params_only_c1_collapsed_bar.jpg",
                context,
                landscape,
                WatermarkConfig(
                    WatermarkTemplateId.C1_SIGNATURE_CENTER,
                    enabledFields = setOf(WatermarkField.ISO, WatermarkField.SHUTTER),
                ),
                standardMeta,
            )
            saveSample(
                outDir,
                "reg_film_only_d1_no_leading_space.jpg",
                context,
                landscape,
                WatermarkConfig(WatermarkTemplateId.D1_MEDIUM_FORMAT, enabledFields = filmOnlyFields),
                standardMeta,
            )

            // 2c. Missing EXIF + ISO 65535 overflow interception (must hide ISO, zero "--" placeholders)
            val missingExifMeta = WatermarkPhotoMetadata(
                filmName = "Silver Mono 400",
                iso = 65535,
                aperture = 0.2,
                equivFocalLength35mm = 3,
                exposureTimeSec = 120.0,
                dateTimeRaw = "0000:00:00 00:00:00",
                lightboxFrameNumber = null,
            )
            saveSample(
                outDir,
                "reg_missing_exif_iso65535_a1.jpg",
                context,
                portrait,
                WatermarkConfig(WatermarkTemplateId.A1_SPLIT),
                missingExifMeta,
            )
            saveSample(
                outDir,
                "reg_missing_exif_iso65535_d1.jpg",
                context,
                landscape,
                WatermarkConfig(WatermarkTemplateId.D1_MEDIUM_FORMAT),
                missingExifMeta,
            )

            // 2d. Long Chinese signature & long Chinese custom preset name (C1 & A1 anti-tofu check)
            val cjkMeta = standardMeta.copy(
                filmName = "日落橘海暖调胶片典藏自定义预设",
            )
            saveSample(
                outDir,
                "reg_cjk_long_preset_a1.jpg",
                context,
                portrait,
                WatermarkConfig(WatermarkTemplateId.A1_SPLIT),
                cjkMeta,
            )
            saveSample(
                outDir,
                "reg_cjk_long_signature_c1.jpg",
                context,
                portrait,
                WatermarkConfig(
                    templateId = WatermarkTemplateId.C1_SIGNATURE_CENTER,
                    enabledFields = WatermarkField.CORE_DEFAULT_SET + WatermarkField.SIGNATURE,
                    signature = "林熙哲 · 胶片暗房手作纪实影像",
                ),
                cjkMeta,
            )

            // Write a concise manifest listing all generated samples and overflow/omitted field audit.
            val summary = buildString {
                appendLine("Vora Watermark System v1 — Visual Acceptance Samples")
                appendLine("Output directory: ${outDir.absolutePath}")
                appendLine("reg_all_fields_a1_portrait omittedFields: ${allFieldsA1?.omittedFields}")
                appendLine("reg_all_fields_a2_portrait omittedFields: ${allFieldsA2?.omittedFields}")
            }
            File(outDir, "MANIFEST.txt").writeText(summary)
        } finally {
            portrait.recycle()
            landscape.recycle()
            brightBottomLandscape.recycle()
        }
    }

    @Test
    fun generateFestivePortraitSamples() {
        assumeTrue(
            "Festive sample generation runs only when VORA_GENERATE_FESTIVE_SAMPLES=1",
            System.getenv("VORA_GENERATE_FESTIVE_SAMPLES") == "1",
        )
        val context = RuntimeEnvironment.getApplication()
        val outDir = resolveOutputDir()
        outDir.mkdirs()

        val portrait = createGoldenHourPhoto(1200, 1600)
        val standardMeta = WatermarkPhotoMetadata(
            filmName = "Warm Negative 200",
            dateTimeRaw = "2026:12:29 15:32:00",
            equivFocalLength35mm = 35,
            aperture = 2.0,
            exposureTimeSec = 0.004,
            iso = 200,
            cameraModel = "Vora M1",
            lensModel = "35mm f/2",
            lightboxFrameNumber = 14,
        )
        val festiveNewYear2027 = FestiveWatermarkCalendar.resolveForRendering(FestiveDate(2026, 12, 29))
        val mascotBmp = WatermarkAssetCache.getBitmap(context, WatermarkAssetCache.F3_NAINI_ASSET)
        requireNotNull(mascotBmp) {
            "F3 mascot '${WatermarkAssetCache.F3_NAINI_ASSET}' failed to decode"
        }
        try {
            for (tpl in WatermarkTemplateId.byCategory(WatermarkCategory.FESTIVE_LIMITED)) {
                val cfg = WatermarkConfig(
                    templateId = tpl,
                    enabledFields = WatermarkField.defaultFor(tpl),
                )
                saveSample(outDir, "${tpl.id}_portrait.jpg", context, portrait, cfg, standardMeta, festiveNewYear2027)
            }
        } finally {
            portrait.recycle()
        }
    }

    private fun saveSample(
        outDir: File,
        fileName: String,
        context: android.content.Context,
        photo: Bitmap,
        config: WatermarkConfig,
        metadata: WatermarkPhotoMetadata,
        festiveContext: FestiveContext = FestiveWatermarkCalendar.resolveForRendering(),
    ): WatermarkLayout? {
        val result = WatermarkRenderer.render(
            context = context,
            photo = photo,
            config = config,
            metadata = metadata,
            festiveContext = festiveContext,
        ) ?: return null
        try {
            FileOutputStream(File(outDir, fileName)).use { fos ->
                result.bitmap.compress(Bitmap.CompressFormat.JPEG, 96, fos)
            }
            return result.layout
        } finally {
            if (result.bitmap !== photo && !result.bitmap.isRecycled) result.bitmap.recycle()
        }
    }

    private fun resolveOutputDir(): File {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir != null) {
            if (File(dir, "settings.gradle.kts").isFile) {
                return File(dir, "watermark-preview-samples")
            }
            dir = dir.parentFile
        }
        return File("watermark-preview-samples").absoluteFile
    }

    /** Rich warm golden-hour sunset over deep sea & silhouette headland (great for B1/B2 5-color extraction). */
    private fun createGoldenHourPhoto(w: Int, h: Int): Bitmap {
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        val skyPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            shader = LinearGradient(
                0f, 0f, 0f, h * 0.62f,
                intArrayOf(0xFF1D3557.toInt(), 0xFF457B9D.toInt(), 0xFFE9A15A.toInt(), 0xFFF4D399.toInt()),
                floatArrayOf(0f, 0.35f, 0.74f, 1f),
                Shader.TileMode.CLAMP,
            )
        }
        c.drawRect(0f, 0f, w.toFloat(), h * 0.62f, skyPaint)

        // Glowing low sun
        val sunPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            shader = RadialGradient(
                w * 0.64f, h * 0.48f, w * 0.32f,
                intArrayOf(0xFFFFF5DC.toInt(), 0x99F2B866.toInt(), 0x00E9A15A),
                floatArrayOf(0f, 0.35f, 1f),
                Shader.TileMode.CLAMP,
            )
        }
        c.drawCircle(w * 0.64f, h * 0.48f, w * 0.32f, sunPaint)

        // Deep teal/indigo ocean reflection
        val seaPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            shader = LinearGradient(
                0f, h * 0.62f, 0f, h.toFloat(),
                intArrayOf(0xFF8C5D3C.toInt(), 0xFF2B4154.toInt(), 0xFF15202B.toInt()),
                floatArrayOf(0f, 0.32f, 1f),
                Shader.TileMode.CLAMP,
            )
        }
        c.drawRect(0f, h * 0.62f, w.toFloat(), h.toFloat(), seaPaint)

        // Subtle sunlit water shimmer bands
        val shimmerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x44F7D79C }
        for (i in 0 until 18) {
            val y = h * (0.64f + i * 0.017f)
            val halfW = w * (0.18f - i * 0.007f).coerceAtLeast(0.03f)
            c.drawRect(w * 0.64f - halfW, y, w * 0.64f + halfW, y + 4f, shimmerPaint)
        }

        // Foreground headland silhouette
        val hillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF1A1E24.toInt() }
        val hill = android.graphics.Path().apply {
            moveTo(0f, h * 0.72f)
            cubicTo(w * 0.20f, h * 0.56f, w * 0.36f, h * 0.60f, w * 0.52f, h * 0.66f)
            lineTo(0f, h * 0.66f)
            close()
        }
        c.drawPath(hill, hillPaint)
        return bmp
    }

    /** Crisp coastal alpine dusk with warm terracotta cliffs, emerald pine, and azure sky. */
    private fun createCoastalAlpinePhoto(w: Int, h: Int): Bitmap {
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        val sky = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            shader = LinearGradient(
                0f, 0f, 0f, h * 0.55f,
                intArrayOf(0xFF264653.toInt(), 0xFF5D8AA8.toInt(), 0xFFE9C46A.toInt()),
                floatArrayOf(0f, 0.55f, 1f),
                Shader.TileMode.CLAMP,
            )
        }
        c.drawRect(0f, 0f, w.toFloat(), h * 0.55f, sky)

        val range1 = android.graphics.Path().apply {
            moveTo(0f, h * 0.58f)
            var x = 0
            while (x <= w) {
                val t = x.toFloat() / w
                val y = h * (0.44f + 0.09f * sin(t * 7.2f) + 0.04f * sin(t * 17.5f))
                lineTo(x.toFloat(), y)
                x += 24
            }
            val yEnd = h * (0.44f + 0.09f * sin(7.2f) + 0.04f * sin(17.5f))
            lineTo(w.toFloat(), yEnd)
            lineTo(w.toFloat(), h.toFloat())
            lineTo(0f, h.toFloat())
            close()
        }
        c.drawPath(range1, Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF2A5C55.toInt() })

        val ground = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            shader = LinearGradient(
                0f, h * 0.60f, w.toFloat(), h.toFloat(),
                intArrayOf(0xFFC86D4B.toInt(), 0xFF7B432E.toInt(), 0xFF2E221D.toInt()),
                floatArrayOf(0f, 0.5f, 1f),
                Shader.TileMode.CLAMP,
            )
        }
        c.drawRect(0f, h * 0.62f, w.toFloat(), h.toFloat(), ground)
        return bmp
    }

    /** Bright minimalist sand & sky frame (bright bottom 0.12S -> verifies Class E dark-ink text without scrim). */
    private fun createBrightSandPhoto(w: Int, h: Int): Bitmap {
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        val bg = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            shader = LinearGradient(
                0f, 0f, 0f, h.toFloat(),
                intArrayOf(0xFF9EC5DB.toInt(), 0xFFD9E6EE.toInt(), 0xFFF3EFE6.toInt(), 0xFFEBE4D6.toInt()),
                floatArrayOf(0f, 0.45f, 0.72f, 1f),
                Shader.TileMode.CLAMP,
            )
        }
        c.drawRect(0f, 0f, w.toFloat(), h.toFloat(), bg)
        return bmp
    }
}
