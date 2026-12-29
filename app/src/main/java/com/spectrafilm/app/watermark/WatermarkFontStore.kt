/*
 * Spektrafilm for Android — static OFL watermark font loader & Android Paint measurer. GPLv3.
 * Film modeling powered by spektrafilm.
 *
 * Loads the 6 static subsetted OFL fonts from `app/src/main/assets/fonts/` (protected from
 * `isShrinkResources`) once per process and provides real Paint-backed width and cap-height
 * measurements so preview and full-resolution export share one identical layout engine.
 */
package com.spectrafilm.app.watermark

import android.content.Context
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.Typeface
import java.util.concurrent.ConcurrentHashMap

internal object WatermarkFontStore {
    private val cache = ConcurrentHashMap<WatermarkFontRole, Typeface>()

    /**
     * Resolves the bundled static [Typeface] for [role], or falls back to the system sans-serif
     * typeface when [cjkFallback] is true (prevents tofu on CJK characters, including Caveat 500).
     */
    fun typeface(context: Context?, role: WatermarkFontRole, cjkFallback: Boolean): Typeface {
        if (cjkFallback) {
            return if (role.isBoldFallback) {
                Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
            } else {
                Typeface.create(Typeface.SANS_SERIF, Typeface.NORMAL)
            }
        }
        cache[role]?.let { return it }
        val loaded = context?.applicationContext?.assets?.let { assets ->
            runCatching { Typeface.createFromAsset(assets, role.assetPath) }.getOrNull()
        } ?: fallbackSystemFace(role)
        cache[role] = loaded
        return loaded
    }

    private fun fallbackSystemFace(role: WatermarkFontRole): Typeface = when (role) {
        WatermarkFontRole.MANROPE_REGULAR -> Typeface.create(Typeface.SANS_SERIF, Typeface.NORMAL)
        WatermarkFontRole.MANROPE_SEMIBOLD -> Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
        WatermarkFontRole.SOURCE_SERIF_ITALIC -> Typeface.create(Typeface.SERIF, Typeface.ITALIC)
        WatermarkFontRole.IBM_PLEX_MONO_REGULAR -> Typeface.create(Typeface.MONOSPACE, Typeface.NORMAL)
        WatermarkFontRole.IBM_PLEX_MONO_SEMIBOLD -> Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
        WatermarkFontRole.CAVEAT_MEDIUM -> Typeface.create(Typeface.SERIF, Typeface.ITALIC)
    }

    /** Configures [paint] identically for measurement and Canvas drawing. */
    fun configurePaint(
        paint: Paint,
        context: Context?,
        role: WatermarkFontRole,
        textSizePx: Float,
        letterSpacingEm: Float,
        tabularNums: Boolean,
        cjkFallback: Boolean,
    ) {
        paint.reset()
        paint.flags = Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG
        paint.typeface = typeface(context, role, cjkFallback)
        paint.textSize = textSizePx.coerceAtLeast(1f)
        paint.letterSpacing = if (cjkFallback) 0f else letterSpacingEm
        // Straight ASCII quotes required for OpenType tabular numerals.
        paint.fontFeatureSettings = if (tabularNums) "tnum" else null
    }
}

/** Real Android [Paint]-backed text measurer using bundled static OFL fonts. */
internal class AndroidWatermarkTextMeasurer(private val context: Context?) : WatermarkTextMeasurer {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val bounds = Rect()

    override fun measureWidth(
        text: String,
        fontRole: WatermarkFontRole,
        textSizePx: Float,
        letterSpacingEm: Float,
        tabularNums: Boolean,
        cjkFallback: Boolean,
    ): Float {
        if (text.isEmpty()) return 0f
        WatermarkFontStore.configurePaint(
            paint = paint,
            context = context,
            role = fontRole,
            textSizePx = textSizePx,
            letterSpacingEm = letterSpacingEm,
            tabularNums = tabularNums,
            cjkFallback = cjkFallback,
        )
        return paint.measureText(text)
    }

    override fun measureCapHeight(
        fontRole: WatermarkFontRole,
        textSizePx: Float,
        cjkFallback: Boolean,
    ): Float {
        WatermarkFontStore.configurePaint(
            paint = paint,
            context = context,
            role = fontRole,
            textSizePx = textSizePx,
            letterSpacingEm = 0f,
            tabularNums = false,
            cjkFallback = cjkFallback,
        )
        val probe = if (cjkFallback) "永" else "H"
        paint.getTextBounds(probe, 0, probe.length, bounds)
        val h = bounds.height().toFloat()
        return if (h > 0.5f) {
            h
        } else {
            val fm = paint.fontMetrics
            (-fm.ascent * 0.72f).coerceAtLeast(1f)
        }
    }
}
