/*
 * Spektrafilm for Android — non-destructive multi-aspect framing model. GPLv3.
 * Film modeling powered by spektrafilm.
 *
 * Supports four classic film gates without mutating the captured 4:3 RAW/JPEG negative:
 *   - 4:3 (default, full sensor frame)
 *   - 3:2 (classic 35mm Leica / SLR frame, orientation-aware)
 *   - 1:1 (medium-format square frame)
 *   - 65:24 (XPAN panoramic wide gate, always landscape 65:24 in the upright frame)
 *
 * The selected ratio (`input.aspectRatio`) and resolved framing orientation
 * (`input.aspectOrientation`) are stored solely in the photo's Sidecar JSON and resolved
 * into a centered crop across the camera viewfinder overlay (with hysteresis-stabilized
 * device orientation), Lightbox thumbnails, Editor preview/compare/zoom, and full-res exports.
 */
package com.spectrafilm.app

import android.content.Context
import androidx.exifinterface.media.ExifInterface
import com.spectrafilm.engine.SpektraParams
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.roundToInt

internal data class NormalizedFrameRect(
    val left: Float,
    val top: Float,
    val right: Float,
    val bottom: Float,
) {
    val width: Float get() = (right - left).coerceIn(0f, 1f)
    val height: Float get() = (bottom - top).coerceIn(0f, 1f)
    val isFullFrame: Boolean
        get() = left <= 0.001f && top <= 0.001f && right >= 0.999f && bottom >= 0.999f
}

/**
 * Hysteresis-stabilized physical device orientation snap for camera framing & capture EXIF.
 *
 * Prevents viewfinder aspect masks and EXIF capture orientation from oscillating near the 45°
 * diagonal boundaries (e.g. 40°–50°), and guarantees that the viewfinder mask and the shutter's
 * captured EXIF orientation always read the exact same stabilized cardinal angle (0/90/180/270).
 */
internal object DeviceOrientationHysteresis {
    const val DEFAULT_HYSTERESIS_DEG: Int = 15

    fun normalizeCardinal(degrees: Int): Int {
        val norm = ((degrees % 360) + 360) % 360
        return ((norm + 45) / 90 * 90) % 360
    }

    /**
     * Updates [currentSnappedDeg] (0/90/180/270) from raw [OrientationEventListener] [rawDegrees]
     * using ±[hysteresisDeg] dead-band around each 45° boundary.
     * Returns [currentSnappedDeg] unchanged when [rawDegrees] < 0 (device flat / unknown).
     */
    fun snapWithHysteresis(
        rawDegrees: Int,
        currentSnappedDeg: Int,
        hysteresisDeg: Int = DEFAULT_HYSTERESIS_DEG,
    ): Int {
        val current = normalizeCardinal(currentSnappedDeg)
        if (rawDegrees < 0) return current
        val normRaw = ((rawDegrees % 360) + 360) % 360
        val rawDiff = abs(normRaw - current)
        val angularDist = minOf(rawDiff, 360 - rawDiff)
        return if (angularDist >= 45 + hysteresisDeg) {
            ((normRaw + 45) / 90 * 90) % 360
        } else {
            current
        }
    }

    /** True when the phone is physically held horizontally (90° or 270°). */
    fun isLandscapeOrientation(snappedDeg: Int): Boolean {
        val cardinal = normalizeCardinal(snappedDeg)
        return cardinal == 90 || cardinal == 270
    }

    /**
     * Computes physical clockwise device rotation in `[0, 360)` directly from Android
     * `Sensor.TYPE_GRAVITY` / `Sensor.TYPE_ACCELEROMETER` vector `(ax, ay, az)` in m/s²
     * (+X right, +Y up, +Z out of screen):
     *   - Upright portrait (`ax ≈ 0, ay ≈ +9.8`) -> `0°` (`isLandscape = false`)
     *   - CW landscape, top pointing right (`ax ≈ -9.8, ay ≈ 0`) -> `90°` (`isLandscape = true`)
     *   - Upside-down portrait (`ax ≈ 0, ay ≈ -9.8`) -> `180°` (`isLandscape = false`)
     *   - CCW landscape, top pointing left (`ax ≈ +9.8, ay ≈ 0`) -> `270°` (`isLandscape = true`)
     * Returns `-1` (`OrientationEventListener.ORIENTATION_UNKNOWN`) when nearly flat.
     */
    fun orientationDegreesFromGravity(ax: Float, ay: Float, az: Float): Int {
        val horizMagSq = ax * ax + ay * ay
        if (horizMagSq * 4f < az * az) return -1
        val deg = Math.toDegrees(atan2((-ax).toDouble(), ay.toDouble())).roundToInt()
        return ((deg % 360) + 360) % 360
    }
}

/**
 * Non-destructive crop framing orientation stored alongside `input.aspectRatio` in Sidecar JSON.
 *
 * - [AUTO]: default / legacy sidecars — 65:24 frames as wide landscape, 3:2 follows decoded image
 *   orientation, 4:3 & 1:1 are orientation-neutral.
 * - [LANDSCAPE]: crop box has width > height in the upright decoded photo (`longSide : shortSide`).
 * - [PORTRAIT]: crop box has height > width in the upright decoded photo (`shortSide : longSide`).
 */
internal enum class GrainAspectOrientation(val id: String) {
    AUTO("auto"),
    LANDSCAPE("landscape"),
    PORTRAIT("portrait"),
    ;

    /** Flips an explicit orientation when the user manually rotates a photo by ±90° in the editor. */
    fun flippedQuarterTurn(): GrainAspectOrientation = when (this) {
        LANDSCAPE -> PORTRAIT
        PORTRAIT -> LANDSCAPE
        AUTO -> AUTO
    }

    companion object {
        const val DEFAULT_ID: String = "auto"
        val VALID_IDS: Set<String> = entries.mapTo(HashSet()) { it.id }

        fun fromId(raw: String?): GrainAspectOrientation {
            if (raw.isNullOrBlank()) return AUTO
            val trimmed = raw.trim()
            return entries.firstOrNull { it.id.equals(trimmed, ignoreCase = true) } ?: AUTO
        }

        fun sanitize(raw: String?): String = fromId(raw).id

        /**
         * Derives the exact crop orientation to record in Sidecar when capturing a photo,
         * combining the selected [aspectRatio] with the captured file's [exifOrientation] and
         * raw sensor dimensions ([rawWidth] x [rawHeight]).
         */
        fun forCapture(
            aspectRatio: GrainAspectRatio,
            exifOrientation: Int,
            rawWidth: Int,
            rawHeight: Int,
        ): GrainAspectOrientation {
            if (aspectRatio == GrainAspectRatio.R4_3 || aspectRatio == GrainAspectRatio.R1_1) {
                return AUTO
            }
            if (aspectRatio.forceLandscape) {
                return LANDSCAPE
            }
            val swapsAxes = exifOrientation == ExifInterface.ORIENTATION_ROTATE_90 ||
                exifOrientation == ExifInterface.ORIENTATION_ROTATE_270 ||
                exifOrientation == ExifInterface.ORIENTATION_TRANSPOSE ||
                exifOrientation == ExifInterface.ORIENTATION_TRANSVERSE
            val uprightW = if (swapsAxes) rawHeight else rawWidth
            val uprightH = if (swapsAxes) rawWidth else rawHeight
            return if (uprightW >= uprightH) LANDSCAPE else PORTRAIT
        }
    }
}

internal enum class GrainAspectRatio(
    /** Canonical Sidecar JSON value (`input.aspectRatio`). */
    val id: String,
    /** Compact label shown in the camera top bar and editor pill. */
    val label: String,
    /** Optional short film-gate tag (shown in editor picker). */
    val tag: String? = null,
    val longSide: Int,
    val shortSide: Int,
    /** True for XPAN panoramic 65:24 so it always frames as a wide panoramic letterbox. */
    val forceLandscape: Boolean = false,
) {
    R4_3(
        id = "4:3",
        label = "4:3",
        tag = "原图",
        longSide = 4,
        shortSide = 3,
        forceLandscape = false,
    ),
    R3_2(
        id = "3:2",
        label = "3:2",
        tag = null,
        longSide = 3,
        shortSide = 2,
        forceLandscape = false,
    ),
    R1_1(
        id = "1:1",
        label = "1:1",
        tag = null,
        longSide = 1,
        shortSide = 1,
        forceLandscape = false,
    ),
    R65_24(
        id = "65:24",
        label = "65:24",
        tag = "XPAN",
        longSide = 65,
        shortSide = 24,
        forceLandscape = true,
    ),
    ;

    val isDefault: Boolean get() = this == R4_3

    /** Cycle to the next classic aspect gate in order: 4:3 -> 3:2 -> 1:1 -> 65:24 -> 4:3. */
    fun next(): GrainAspectRatio {
        val all = entries
        return all[(ordinal + 1) % all.size]
    }

    /**
     * Target width / height ratio inside an upright container or decoded image of [sourceW] x [sourceH].
     * - 4:3 returns the full native source aspect (zero loss, restores full 4:3 negative).
     * - 1:1 is always square (1.0).
     * - Explicit [GrainAspectOrientation.LANDSCAPE] / [GrainAspectOrientation.PORTRAIT] locks the
     *   long edge to horizontal or vertical respectively.
     * - [GrainAspectOrientation.AUTO]: 65:24 (XPAN) is always wide panoramic 65/24 (~2.7083),
     *   while 3:2 follows the source's orientation (3:2 landscape or 2:3 portrait).
     */
    fun targetWidthOverHeight(
        sourceW: Float,
        sourceH: Float,
        orientation: GrainAspectOrientation = GrainAspectOrientation.AUTO,
    ): Float {
        if (sourceW <= 0f || sourceH <= 0f) return longSide.toFloat() / shortSide.toFloat()
        if (this == R4_3) return sourceW / sourceH
        if (this == R1_1) return 1f
        return when (orientation) {
            GrainAspectOrientation.LANDSCAPE -> longSide.toFloat() / shortSide.toFloat()
            GrainAspectOrientation.PORTRAIT -> shortSide.toFloat() / longSide.toFloat()
            GrainAspectOrientation.AUTO -> {
                if (forceLandscape) {
                    longSide.toFloat() / shortSide.toFloat()
                } else if (sourceH > sourceW) {
                    shortSide.toFloat() / longSide.toFloat()
                } else {
                    longSide.toFloat() / shortSide.toFloat()
                }
            }
        }
    }

    /**
     * Largest centered normalized rectangle `[left, top, right, bottom]` inside `[0, 1]^2`
     * matching this aspect gate for an upright frame of [containerW] x [containerH].
     */
    fun normalizedFrameRect(
        containerW: Float,
        containerH: Float,
        orientation: GrainAspectOrientation = GrainAspectOrientation.AUTO,
    ): NormalizedFrameRect {
        if (this == R4_3 || containerW <= 0f || containerH <= 0f) {
            return FULL_FRAME
        }
        val containerAspect = containerW / containerH
        val targetAspect = targetWidthOverHeight(containerW, containerH, orientation)
        if (abs(targetAspect - containerAspect) < 0.002f) {
            return FULL_FRAME
        }
        val normW: Float
        val normH: Float
        if (targetAspect > containerAspect) {
            // Target is wider than container -> full width, centered vertical band (letterbox).
            normW = 1f
            normH = (containerAspect / targetAspect).coerceIn(0.05f, 1f)
        } else {
            // Target is narrower than container -> full height, centered horizontal band (pillarbox).
            normH = 1f
            normW = (targetAspect / containerAspect).coerceIn(0.05f, 1f)
        }
        val left = ((1f - normW) * 0.5f).coerceIn(0f, 1f)
        val top = ((1f - normH) * 0.5f).coerceIn(0f, 1f)
        return NormalizedFrameRect(
            left = left,
            top = top,
            right = (left + normW).coerceIn(left, 1f),
            bottom = (top + normH).coerceIn(top, 1f),
        )
    }

    /**
     * Centered normalized rectangle in **viewfinder screen coordinates** (`containerW x containerH`),
     * accounting for physical device holding orientation ([isDeviceLandscape]: 90°/270° vs 0°/180°)
     * and UI display orientation ([isDisplayLandscape]).
     *
     * When the UI stays portrait (3:4) while the user holds the phone horizontally (90°/270°),
     * the real-world horizontal axis lies along the viewfinder's vertical long edge, so:
     *   - 65:24 (XPAN) expands along the long edge (screen ratio 24:65, masking left & right)
     *     -> appears as a full-width panoramic cinema frame when held horizontally.
     *   - 3:2 expands along the long edge (screen ratio 2:3, masking left & right).
     *   - 1:1 remains a centered square.
     *   - 4:3 fills the full frame.
     *
     * When held vertically (0°/180°) in portrait UI:
     *   - 4:3 fills 3:4 portrait, 3:2 frames 2:3 portrait, 1:1 frames centered square,
     *     and 65:24 frames a horizontal panoramic letterbox (screen ratio 65:24, masking top & bottom).
     *
     * In every combination, the visible crop area matches the EXIF-uprighted decoded photo 1:1.
     */
    fun viewfinderFrameRect(
        containerW: Float,
        containerH: Float,
        isDeviceLandscape: Boolean,
        isDisplayLandscape: Boolean = false,
    ): NormalizedFrameRect {
        if (this == R4_3 || containerW <= 0f || containerH <= 0f) {
            return FULL_FRAME
        }
        val containerAspect = containerW / containerH
        // Explicit screen-space frame width / height ratio:
        // Portrait UI (isDisplayLandscape == false):
        //   - Portrait hold (isDeviceLandscape == false):
        //       65:24 -> 65/24 (full width, masks top & bottom)
        //       3:2   -> 2/3   (portrait 2:3, masks left & right)
        //       1:1   -> 1.0   (centered square)
        //       4:3   -> 3/4   (full frame)
        //   - Landscape hold (isDeviceLandscape == true):
        //       65:24 -> 24/65 (expands along vertical long edge, masks left & right)
        //       3:2   -> 2/3   (expands along vertical long edge -> 3:2 when held horizontally)
        //       1:1   -> 1.0   (centered square)
        //       4:3   -> 3/4   (full frame -> 4:3 when held horizontally)
        // Landscape UI (isDisplayLandscape == true): inverse display axes.
        val targetScreenAspect = when (this) {
            R4_3 -> containerAspect
            R1_1 -> 1f
            R3_2 -> if (isDisplayLandscape) {
                longSide.toFloat() / shortSide.toFloat()
            } else {
                shortSide.toFloat() / longSide.toFloat()
            }
            R65_24 -> if (isDeviceLandscape == isDisplayLandscape) {
                longSide.toFloat() / shortSide.toFloat()
            } else {
                shortSide.toFloat() / longSide.toFloat()
            }
        }
        if (abs(targetScreenAspect - containerAspect) < 0.002f) {
            return FULL_FRAME
        }
        val normW: Float
        val normH: Float
        if (targetScreenAspect > containerAspect) {
            normW = 1f
            normH = (containerAspect / targetScreenAspect).coerceIn(0.05f, 1f)
        } else {
            normH = 1f
            normW = (targetScreenAspect / containerAspect).coerceIn(0.05f, 1f)
        }
        val left = ((1f - normW) * 0.5f).coerceIn(0f, 1f)
        val top = ((1f - normH) * 0.5f).coerceIn(0f, 1f)
        return NormalizedFrameRect(
            left = left,
            top = top,
            right = (left + normW).coerceIn(left, 1f),
            bottom = (top + normH).coerceIn(top, 1f),
        )
    }

    companion object {
        const val DEFAULT_ID: String = "4:3"
        val FULL_FRAME = NormalizedFrameRect(0f, 0f, 1f, 1f)
        val VALID_IDS: Set<String> = entries.mapTo(HashSet()) { it.id }

        fun fromId(raw: String?): GrainAspectRatio {
            if (raw.isNullOrBlank()) return R4_3
            val trimmed = raw.trim()
            return entries.firstOrNull { it.id.equals(trimmed, ignoreCase = true) } ?: R4_3
        }

        fun sanitize(raw: String?): String = fromId(raw).id

        /**
         * Resolves a Sidecar [aspectRatioId] and [aspectOrientationId] into [SpektraParams.io]
         * centered crop coordinates for an upright decoded image of dimensions [imgW] x [imgH].
         *
         * - When [params.io.crop] is already enabled (explicit freeform crop from CropTool),
         *   the user's custom crop takes precedence untouched.
         * - When [aspectRatioId] is `"4:3"` (default), [params] is returned unchanged so 4:3
         *   renders stay 100% byte-identical.
         */
        fun applyToSpektraParams(
            params: SpektraParams,
            imgW: Int,
            imgH: Int,
            aspectRatioId: String,
            aspectOrientationId: String = GrainAspectOrientation.DEFAULT_ID,
        ): SpektraParams {
            if (params.io.crop || imgW <= 0 || imgH <= 0) return params
            val ratio = fromId(aspectRatioId)
            if (ratio == R4_3) return params
            val orientation = GrainAspectOrientation.fromId(aspectOrientationId)
            val rect = ratio.normalizedFrameRect(imgW.toFloat(), imgH.toFloat(), orientation)
            if (rect.isFullFrame) return params
            val maxDim = maxOf(imgW, imgH).toFloat()
            val sizeX = (rect.width * imgW / maxDim).coerceIn(0.05f, 1f)
            val sizeY = (rect.height * imgH / maxDim).coerceIn(0.05f, 1f)
            return params.copy(
                io = params.io.copy(
                    crop = true,
                    cropCenter = 0.5f to 0.5f,
                    cropSize = sizeX to sizeY,
                ),
            )
        }
    }
}

/** Persists the camera's last selected framing aspect ratio across sessions. */
internal object GrainCameraAspectStore {
    private const val PREFS = "lumi_camera_aspect_prefs"
    private const val KEY_ASPECT_RATIO = "aspect_ratio"

    fun load(context: Context): GrainAspectRatio {
        val raw = context.applicationContext
            .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_ASPECT_RATIO, GrainAspectRatio.DEFAULT_ID)
        return GrainAspectRatio.fromId(raw)
    }

    fun save(context: Context, ratio: GrainAspectRatio) {
        context.applicationContext
            .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_ASPECT_RATIO, ratio.id)
            .apply()
    }
}
