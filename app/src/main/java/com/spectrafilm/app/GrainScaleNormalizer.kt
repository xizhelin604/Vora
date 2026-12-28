/*
 * Spektrafilm for Android — resolution-normalized film grain scaling. GPLv3.
 * Film modeling powered by spektrafilm.
 *
 * Ensures visual parity of film grain size & character between low/medium-resolution interactive
 * editor previews (~1600px–2048px) and full-resolution exports (12MP phone DNGs up to 60MP
 * mirrorless/DSLR RAWs), as well as across non-standard film-gate aspect ratios (e.g. 65:24):
 *
 *   1. In spektrafilm, `grain.blur` is specified in PIXELS rather than physical micrometers.
 *      Leaving it fixed at 0.65 px causes grain clumps to appear large/soft on 1024–1600px
 *      previews and razor-thin on 60MP exports. Scaling `grain.blur` proportionally to the
 *      rendered short edge relative to the 2400px reference short edge (typical 12MP 4:3 frame)
 *      keeps physical grain clump angular size consistent across resolutions while leaving
 *      standard 12MP renders unchanged.
 *   2. `pixel_size_um = film_format_mm * 1000 / max(w, h)` depends on the LONG edge, which would
 *      shrink grain on panoramic crops (65:24). Normalizing `film_format_mm` to the short edge
 *      relative to the 4:3 baseline keeps physical grain density invariant across aspect ratios.
 */
package com.spectrafilm.app

import com.spectrafilm.engine.SpektraParams
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

internal data class NormalizedGrainGeometry(
    val effectiveShortEdgePx: Int,
    val effectiveLongEdgePx: Int,
    val normalizedGrainBlurPx: Float,
    val normalizedFilmFormatMm: Float,
)

internal object GrainScaleNormalizer {
    /** Reference short edge (px) matching a standard 12MP 4:3 frame (3200x2400 / 4000x3000). */
    const val REFERENCE_SHORT_EDGE_PX = 2400f

    /** Reference aspect ratio (4:3) so default phone captures keep exact baseline filmFormatMm. */
    const val REFERENCE_ASPECT_RATIO = 4f / 3f

    /** Minimum & maximum normalized grain blur in pixels (engine threshold is > 0.4 px). */
    const val MIN_NORMALIZED_BLUR_PX = 0.42f
    const val MAX_NORMALIZED_BLUR_PX = 2.60f

    /**
     * Computes resolution- and aspect-normalized grain geometry for an image of dimensions
     * ([imageWidth], [imageHeight]) and optional crop fraction ([cropSizeW], [cropSizeH]).
     */
    fun computeGeometry(
        imageWidth: Int,
        imageHeight: Int,
        baseGrainBlurPx: Float,
        baseFilmFormatMm: Float,
        cropActive: Boolean = false,
        cropSizeW: Float = 1f,
        cropSizeH: Float = 1f,
    ): NormalizedGrainGeometry {
        val effW = if (cropActive && cropSizeW > 0f && cropSizeW <= 1f) {
            (imageWidth * cropSizeW).roundToInt().coerceAtLeast(1)
        } else {
            imageWidth.coerceAtLeast(1)
        }
        val effH = if (cropActive && cropSizeH > 0f && cropSizeH <= 1f) {
            (imageHeight * cropSizeH).roundToInt().coerceAtLeast(1)
        } else {
            imageHeight.coerceAtLeast(1)
        }
        val shortEdge = min(effW, effH)
        val longEdge = max(effW, effH)

        // Normalize pixel-domain grain blur to the rendered short edge so preview and 60MP export
        // produce identical relative grain clump sizes when viewed at equal display size.
        val normalizedBlur = if (baseGrainBlurPx <= 0.4f) {
            baseGrainBlurPx
        } else {
            val shortScale = shortEdge.toFloat() / REFERENCE_SHORT_EDGE_PX
            (baseGrainBlurPx * shortScale).coerceIn(MIN_NORMALIZED_BLUR_PX, MAX_NORMALIZED_BLUR_PX)
        }

        // Keep pixel_size_um anchored to short edge so panoramic crops (e.g. 65:24) do not shrink
        // grain particles compared to 4:3 frames of the same vertical resolution.
        val aspect = longEdge.toFloat() / shortEdge.toFloat()
        val aspectFactor = (aspect / REFERENCE_ASPECT_RATIO).coerceIn(0.85f, 2.25f)
        val safeBaseFormat = if (baseFilmFormatMm.isFinite() && baseFilmFormatMm > 0f) {
            baseFilmFormatMm
        } else {
            35f
        }
        val normalizedFormat = (safeBaseFormat * aspectFactor)
            .coerceIn(OperationalParamLimits.FILM_FORMAT_MM)

        return NormalizedGrainGeometry(
            effectiveShortEdgePx = shortEdge,
            effectiveLongEdgePx = longEdge,
            normalizedGrainBlurPx = normalizedBlur,
            normalizedFilmFormatMm = normalizedFormat,
        )
    }

    /**
     * Returns a copy of [params] with normalized grain blur & short-edge-anchored filmFormatMm
     * for an input linear image of size ([imageWidth], [imageHeight]). Strict no-op when grain
     * is disabled or dimensions are invalid.
     */
    fun applyToSpektraParams(
        params: SpektraParams,
        imageWidth: Int,
        imageHeight: Int,
    ): SpektraParams {
        if (!params.filmRender.grain.active || imageWidth <= 0 || imageHeight <= 0) {
            return params
        }
        val geom = computeGeometry(
            imageWidth = imageWidth,
            imageHeight = imageHeight,
            baseGrainBlurPx = params.filmRender.grain.blur,
            baseFilmFormatMm = params.camera.filmFormatMm,
            cropActive = params.io.crop,
            cropSizeW = params.io.cropSize.first,
            cropSizeH = params.io.cropSize.second,
        )
        return params.copy(
            camera = params.camera.copy(filmFormatMm = geom.normalizedFilmFormatMm),
            filmRender = params.filmRender.copy(
                grain = params.filmRender.grain.copy(blur = geom.normalizedGrainBlurPx),
            ),
        )
    }

    /**
     * Controlled preview decode cap (1600–2048 px) for high-megapixel external RAWs so dial
     * scrubbing stays smooth without OOM while preserving crisp grain & detail accuracy.
     */
    fun previewDecodeCapForRaw(requestedPreviewEdge: Int, isExternalHighResRaw: Boolean): Int {
        if (!isExternalHighResRaw) return requestedPreviewEdge.coerceAtLeast(256)
        return requestedPreviewEdge.coerceIn(1600, MAX_EDGE_PX)
    }

    /**
     * True when [meta] identifies an external camera (mirrorless/DSLR) distinct from the host
     * Android device ([hostMake], [hostModel]).
     */
    fun isExternalCameraSource(
        meta: SourceCameraMetadata,
        hostMake: String? = android.os.Build.MANUFACTURER,
        hostModel: String? = android.os.Build.MODEL,
    ): Boolean {
        val srcModel = meta.model?.trim().orEmpty()
        val srcMake = meta.make?.trim().orEmpty()
        if (srcModel.isEmpty() && srcMake.isEmpty()) return false
        val localModel = hostModel?.trim().orEmpty()
        val localMake = hostMake?.trim().orEmpty()
        if (srcModel.isNotEmpty() && localModel.isNotEmpty() &&
            srcModel.equals(localModel, ignoreCase = true)
        ) {
            return false
        }
        if (srcModel.isEmpty() && srcMake.isNotEmpty() && localMake.isNotEmpty() &&
            srcMake.equals(localMake, ignoreCase = true)
        ) {
            return false
        }
        return true
    }
}
