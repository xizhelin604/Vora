/*
 * Spektrafilm for Android — universal Android Camera2 dynamic capability prober. GPLv3.
 * Film modeling powered by spektrafilm.
 *
 * Replaces all device-specific camera assumptions with pure capability-driven probing:
 *  1. Enumerates cameraIdList + API 28+ physicalCameraIds, grouped by rear / front facing.
 *  2. Filters out invalid / hidden auxiliary sensors (focal <= 0, aperture <= 0, missing sensor
 *     physical size, resolution < 4MP, or unopenable sensors).
 *  3. Computes 35mm-equivalent focal length dynamically via
 *     `focalLength * 43.2666f / hypot(sensorWidthMm, sensorHeightMm)` and deduplicates lenses
 *     within 10% relative focal length (preferring direct physical RAW sensors).
 *  4. Supports dual capture strategy: direct physical sub-camera (or parent+setPhysicalCameraId)
 *     when openable, with automatic fallback to logical main camera + CONTROL_ZOOM_RATIO /
 *     SCALER_CROP_REGION when OEMs lock down physical sub-cameras.
 *  5. Per-lens RAW_SENSOR vs 4:3 JPEG graceful fallback, preferring 12MP-16MP binned RAW sizes
 *     on 50MP/200MP devices to prevent DNG OOM.
 */
package com.spectrafilm.app.camera

import android.content.Context
import android.graphics.ImageFormat
import android.graphics.Rect
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.os.Build
import android.util.Range
import android.util.Size
import com.spectrafilm.app.CameraCaptureFormat
import com.spectrafilm.app.Diag
import java.util.Locale
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.roundToInt

internal enum class LensCaptureFormat {
    RAW_DNG,
    JPEG_FALLBACK,
}

internal enum class LensOpenStrategy {
    /** Open cameraId directly via CameraManager.openCamera(cameraId). */
    DIRECT_PHYSICAL,
    /** Open parentLogicalId and bind OutputConfiguration.setPhysicalCameraId(cameraId). */
    LOGICAL_PARENT_PHYSICAL,
    /** Open parentLogicalId (logical multi-cam) and apply CONTROL_ZOOM_RATIO / SCALER_CROP_REGION. */
    LOGICAL_ZOOM,
}

internal enum class ProbedLensFacing {
    BACK,
    FRONT,
    EXTERNAL,
    UNKNOWN,
}

internal data class PixelSize(val width: Int, val height: Int) {
    val pixels: Long get() = width.toLong() * height.toLong()
    val megapixels: Float get() = pixels / 1_000_000f
    val aspectRatio: Float get() = if (height > 0) width.toFloat() / height.toFloat() else 0f
}

internal data class SensorRect(
    val left: Int,
    val top: Int,
    val right: Int,
    val bottom: Int,
) {
    val width: Int get() = (right - left).coerceAtLeast(0)
    val height: Int get() = (bottom - top).coerceAtLeast(0)

    fun toAndroidRect(): Rect = Rect(left, top, right, bottom)
}

/**
 * Pure-JVM representation of one Camera2 camera's static characteristics so the entire
 * probing, filtering, deduplication, RAW/JPEG sizing, and fallback strategy logic is
 * exhaustively unit-testable without an Android device.
 */
internal data class ProbedCameraDescriptor(
    val cameraId: String,
    val facing: ProbedLensFacing,
    val isInCameraIdList: Boolean,
    val isLogicalMultiCamera: Boolean,
    val physicalCameraIds: List<String> = emptyList(),
    val focalLengthsMm: List<Float>,
    val apertures: List<Float>,
    val sensorPhysicalWidthMm: Float?,
    val sensorPhysicalHeightMm: Float?,
    val hasRawCapability: Boolean,
    val rawOutputSizes: List<PixelSize>,
    val jpegOutputSizes: List<PixelSize>,
    val previewOutputSizes: List<PixelSize>,
    val sensorOrientation: Int = 90,
    val activeArraySize: SensorRect? = null,
    val aeCompensationMin: Int = 0,
    val aeCompensationMax: Int = 0,
    val aeCompensationStep: Float = 0f,
    val isoMin: Int? = null,
    val isoMax: Int? = null,
    val exposureTimeMinNs: Long? = null,
    val exposureTimeMaxNs: Long? = null,
    val supportsLensShadingMapOn: Boolean = false,
    val availableAfModes: Set<Int> = emptySet(),
    val availableAeModes: Set<Int> = emptySet(),
    val availableAwbModes: Set<Int> = emptySet(),
    val maxAfRegions: Int = 0,
    val maxAeRegions: Int = 0,
    val flashAvailable: Boolean = false,
    val zoomRatioMin: Float = 1f,
    val zoomRatioMax: Float = 1f,
    val maxDigitalZoom: Float = 1f,
    /** False when the OEM or HAL blocks direct opening / independent streaming on this ID. */
    val openable: Boolean = true,
    /** False when an OEM blocks OutputConfiguration.setPhysicalCameraId for this sub-camera. */
    val physicalStreamSupported: Boolean = true,
)

/**
 * Pure-JVM probed lens specification (mirrors [CameraLensInfo] without android.util.Size / Rect
 * dependencies so JVM tests can inspect every probed field directly).
 */
internal data class ProbedLensSpec(
    val cameraId: String,
    val parentLogicalId: String?,
    val openStrategy: LensOpenStrategy,
    val logicalZoomRatio: Float,
    val logicalFallback: ProbedLensSpec?,
    val isFront: Boolean,
    val focalLengthMm: Float,
    val equiv35mmMm: Float,
    val equiv35mmInt: Int,
    val aperture: Float,
    val zoomLabel: String,
    val focalLabel: String,
    val captureFormat: LensCaptureFormat,
    val captureSize: PixelSize,
    val previewSize: PixelSize,
    /** Whether this lens's hardware stream configuration natively supports >=4MP RAW_SENSOR. */
    val supportsRaw: Boolean = captureFormat == LensCaptureFormat.RAW_DNG,
    /** Preferred binned 4:3 RAW_SENSOR size when [supportsRaw] is true, else null. */
    val rawCaptureSize: PixelSize? = if (captureFormat == LensCaptureFormat.RAW_DNG) captureSize else null,
    /** Highest-quality 4:3 (or largest) JPEG capture size supported by this lens. */
    val jpegCaptureSize: PixelSize = captureSize,
    val sensorOrientation: Int,
    val activeArraySize: SensorRect,
    val aeCompensationMin: Int,
    val aeCompensationMax: Int,
    val aeCompensationStep: Float,
    val isoRange: IntRange?,
    val exposureTimeRangeNs: LongRange?,
    val supportsLensShadingMapOn: Boolean,
    val availableAfModes: Set<Int>,
    val availableAeModes: Set<Int>,
    val availableAwbModes: Set<Int>,
    val maxAfRegions: Int,
    val maxAeRegions: Int,
    val flashAvailable: Boolean,
    val zoomRatioMin: Float,
    val zoomRatioMax: Float,
    val maxDigitalZoom: Float,
) {
    val isRaw: Boolean get() = captureFormat == LensCaptureFormat.RAW_DNG
    val effectiveOpenId: String
        get() = when (openStrategy) {
            LensOpenStrategy.DIRECT_PHYSICAL -> cameraId
            LensOpenStrategy.LOGICAL_PARENT_PHYSICAL -> parentLogicalId ?: cameraId
            LensOpenStrategy.LOGICAL_ZOOM -> parentLogicalId ?: cameraId
        }
    val effectivePhysicalId: String?
        get() = if (openStrategy == LensOpenStrategy.LOGICAL_PARENT_PHYSICAL) cameraId else null
    val lensKey: String get() = "$cameraId:${openStrategy.name}:${equiv35mmInt}"
    val sessionKey: String
        get() = "$effectiveOpenId:${effectivePhysicalId ?: "none"}:${captureFormat.name}:${captureSize.width}x${captureSize.height}"

    /**
     * Resolves this lens against the user's [preferred] capture format (RAW vs JPEG) on a
     * per-lens basis: lenses without RAW_SENSOR capability never attempt to open a RAW stream
     * and automatically downgrade to their valid JPEG size.
     */
    fun withCaptureFormatPreference(preferred: CameraCaptureFormat): ProbedLensSpec {
        val wantRaw = preferred.isRawPreferred && supportsRaw && rawCaptureSize != null
        val targetFormat = if (wantRaw) LensCaptureFormat.RAW_DNG else LensCaptureFormat.JPEG_FALLBACK
        val targetSize = if (wantRaw) rawCaptureSize else jpegCaptureSize
        return copy(
            captureFormat = targetFormat,
            captureSize = targetSize,
            logicalFallback = logicalFallback?.withCaptureFormatPreference(preferred),
        )
    }

    fun toCameraLensInfo(): CameraLensInfo = CameraLensInfo(
        cameraId = cameraId,
        parentLogicalId = parentLogicalId,
        openStrategy = openStrategy,
        logicalZoomRatio = logicalZoomRatio,
        logicalFallbackLens = logicalFallback?.toCameraLensInfo(),
        isFront = isFront,
        focalLengthMm = focalLengthMm,
        equiv35mmMm = equiv35mmMm,
        equiv35mmInt = equiv35mmInt,
        aperture = aperture,
        zoomLabel = zoomLabel,
        focalLabel = focalLabel,
        captureFormat = captureFormat,
        captureSize = Size(captureSize.width, captureSize.height),
        previewSize = Size(previewSize.width, previewSize.height),
        supportsRaw = supportsRaw,
        rawCaptureSize = rawCaptureSize?.let { Size(it.width, it.height) },
        jpegCaptureSize = Size(jpegCaptureSize.width, jpegCaptureSize.height),
        sensorOrientation = sensorOrientation,
        activeArraySize = activeArraySize.toAndroidRect(),
        aeCompensationRange = Range(aeCompensationMin, aeCompensationMax),
        aeCompensationStep = aeCompensationStep,
        isoRange = isoRange,
        exposureTimeRangeNs = exposureTimeRangeNs,
        supportsLensShadingMapOn = supportsLensShadingMapOn,
        availableAfModes = availableAfModes,
        availableAeModes = availableAeModes,
        availableAwbModes = availableAwbModes,
        maxAfRegions = maxAfRegions,
        maxAeRegions = maxAeRegions,
        flashAvailable = flashAvailable,
        zoomRatioRange = zoomRatioMin to zoomRatioMax,
        maxDigitalZoom = maxDigitalZoom,
    )
}

internal data class ProbedCatalogResult(
    val rearLenses: List<ProbedLensSpec>,
    val defaultRearIndex: Int,
    val frontLens: ProbedLensSpec?,
)

internal data class CameraLensInfo(
    val cameraId: String,
    /** Logical multi-camera parent ID if this is a physical sub-camera or logical-zoom preset. */
    val parentLogicalId: String?,
    val openStrategy: LensOpenStrategy,
    val logicalZoomRatio: Float = 1f,
    /** Pre-computed logical-zoom fallback if opening a physical sub-camera fails at runtime. */
    val logicalFallbackLens: CameraLensInfo? = null,
    val isFront: Boolean,
    val focalLengthMm: Float,
    val equiv35mmMm: Float,
    val equiv35mmInt: Int,
    val aperture: Float,
    val zoomLabel: String,
    val focalLabel: String,
    val captureFormat: LensCaptureFormat,
    val captureSize: Size,
    val previewSize: Size,
    /** Whether this specific lens's HAL declares usable >=4MP RAW_SENSOR output. */
    val supportsRaw: Boolean = captureFormat == LensCaptureFormat.RAW_DNG,
    /** Preferred binned RAW_SENSOR output size when [supportsRaw] is true, else null. */
    val rawCaptureSize: Size? = if (captureFormat == LensCaptureFormat.RAW_DNG) captureSize else null,
    /** Highest-quality 4:3 (or largest) JPEG output size supported by this lens. */
    val jpegCaptureSize: Size = captureSize,
    val sensorOrientation: Int,
    val activeArraySize: Rect,
    val aeCompensationRange: Range<Int>,
    val aeCompensationStep: Float,
    val isoRange: IntRange?,
    val exposureTimeRangeNs: LongRange?,
    val supportsLensShadingMapOn: Boolean,
    val availableAfModes: Set<Int>,
    val availableAeModes: Set<Int>,
    val availableAwbModes: Set<Int>,
    val maxAfRegions: Int,
    val maxAeRegions: Int,
    val flashAvailable: Boolean,
    val zoomRatioRange: Pair<Float, Float>,
    val maxDigitalZoom: Float,
) {
    val isRaw: Boolean get() = captureFormat == LensCaptureFormat.RAW_DNG
    val captureMegapixels: Float get() = (captureSize.width * captureSize.height) / 1_000_000f
    val effectiveOpenId: String
        get() = when (openStrategy) {
            LensOpenStrategy.DIRECT_PHYSICAL -> cameraId
            LensOpenStrategy.LOGICAL_PARENT_PHYSICAL -> parentLogicalId ?: cameraId
            LensOpenStrategy.LOGICAL_ZOOM -> parentLogicalId ?: cameraId
        }
    val effectivePhysicalId: String?
        get() = if (openStrategy == LensOpenStrategy.LOGICAL_PARENT_PHYSICAL) cameraId else null
    val lensKey: String get() = "$cameraId:${openStrategy.name}:$equiv35mmInt"
    val sessionKey: String
        get() = "$effectiveOpenId:${effectivePhysicalId ?: "none"}:${captureFormat.name}:${captureSize.width}x${captureSize.height}"
    val supportsEvCompensation: Boolean
        get() = aeCompensationStep > 0f && aeCompensationRange.upper > aeCompensationRange.lower

    /** True when the user prefers RAW, but this specific lens lacks RAW_SENSOR and auto-downgrades to JPG. */
    fun isAutoDowngradedToJpeg(preferred: CameraCaptureFormat): Boolean =
        preferred.isRawPreferred && (!supportsRaw || rawCaptureSize == null)

    /**
     * Returns a copy of this lens configured for [preferred] capture format using its own
     * per-lens capability and validated output size (never requesting RAW_SENSOR on non-RAW lenses).
     */
    fun withCaptureFormatPreference(preferred: CameraCaptureFormat): CameraLensInfo {
        val wantRaw = preferred.isRawPreferred && supportsRaw && rawCaptureSize != null
        val targetFormat = if (wantRaw) LensCaptureFormat.RAW_DNG else LensCaptureFormat.JPEG_FALLBACK
        val targetSize = if (wantRaw) rawCaptureSize else jpegCaptureSize
        return copy(
            captureFormat = targetFormat,
            captureSize = targetSize,
            logicalFallbackLens = logicalFallbackLens?.withCaptureFormatPreference(preferred),
        )
    }
}

internal data class CameraLensCatalogResult(
    val rearLenses: List<CameraLensInfo>,
    val defaultRearIndex: Int,
    val frontLens: CameraLensInfo?,
)

internal object CameraCapabilityProber {

    internal const val FULL_FRAME_DIAG_MM = 43.2666f
    internal const val MIN_VALID_MEGAPIXELS = 4_000_000L
    internal const val DEDUP_RELATIVE_TOLERANCE = 0.10f
    internal const val PREFERRED_RAW_MIN_PIXELS = 12_000_000L
    internal const val PREFERRED_RAW_MAX_PIXELS = 16_500_000L
    internal const val FALLBACK_RAW_MIN_PIXELS = 8_000_000L

    fun probe(context: Context): CameraLensCatalogResult {
        val cm = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
        val descriptors = readDescriptors(cm)
        val probed = probeDescriptors(descriptors)
        val result = CameraLensCatalogResult(
            rearLenses = probed.rearLenses.map { it.toCameraLensInfo() },
            defaultRearIndex = probed.defaultRearIndex,
            frontLens = probed.frontLens?.toCameraLensInfo(),
        )
        Diag.i(
            "CameraCapabilityProber rear=${
                result.rearLenses.joinToString {
                    "${it.cameraId}:${it.focalLabel}(${it.zoomLabel},${it.captureFormat},${it.openStrategy}," +
                        "${it.captureSize.width}x${it.captureSize.height},zoom=${String.format(Locale.US, "%.2f", it.logicalZoomRatio)})"
                }
            } front=${
                result.frontLens?.let {
                    "${it.cameraId}:${it.focalLabel}(${it.captureFormat},${it.captureSize.width}x${it.captureSize.height})"
                } ?: "none"
            }",
        )
        return result
    }

    /**
     * Pure-JVM probing pipeline operating solely on [ProbedCameraDescriptor]s.
     */
    internal fun probeDescriptors(
        descriptors: List<ProbedCameraDescriptor>,
        sdkInt: Int = Build.VERSION.SDK_INT,
    ): ProbedCatalogResult {
        if (descriptors.isEmpty()) {
            return ProbedCatalogResult(emptyList(), 0, null)
        }
        val byId = descriptors.associateBy { it.cameraId }

        // Map each physical camera ID to its logical parent ID (if any).
        val physicalToLogicalParent = LinkedHashMap<String, String>()
        for (d in descriptors) {
            if (d.facing == ProbedLensFacing.BACK && d.isLogicalMultiCamera) {
                for (pid in d.physicalCameraIds) {
                    physicalToLogicalParent.putIfAbsent(pid, d.cameraId)
                }
            }
        }

        // Build validated base specs for all openable logical back cameras (needed for fallback).
        val logicalRearSpecs = LinkedHashMap<String, CandidateLens>()
        for (d in descriptors) {
            if (d.facing != ProbedLensFacing.BACK || !d.isLogicalMultiCamera || !d.openable) continue
            buildCandidate(
                desc = d,
                parentLogicalId = null,
                openStrategy = LensOpenStrategy.DIRECT_PHYSICAL,
                isPhysicalSubCamera = false,
            )?.let { logicalRearSpecs[d.cameraId] = it }
        }

        // Collect all valid rear candidates (physical sub-cameras + standalone + logical).
        val directOrPhysicalRear = mutableListOf<CandidateLens>()
        val blockedPhysicalTargets = mutableListOf<BlockedPhysicalHint>()

        for (d in descriptors) {
            if (d.facing != ProbedLensFacing.BACK) continue
            val parentId = physicalToLogicalParent[d.cameraId]
            val isPhysicalSub = parentId != null

            if (isPhysicalSub) {
                val parentDesc = byId[parentId]
                val strategy = when {
                    d.openable -> LensOpenStrategy.DIRECT_PHYSICAL
                    sdkInt >= Build.VERSION_CODES.P &&
                        d.physicalStreamSupported &&
                        parentDesc != null &&
                        parentDesc.openable -> LensOpenStrategy.LOGICAL_PARENT_PHYSICAL
                    else -> null
                }
                if (strategy != null) {
                    buildCandidate(
                        desc = d,
                        parentLogicalId = parentId,
                        openStrategy = strategy,
                        isPhysicalSubCamera = true,
                    )?.let { directOrPhysicalRear.add(it) }
                } else {
                    // Physical camera cannot be opened directly or streamed via parent:
                    // record its real 35mm focal length so logical-zoom fallback can target it.
                    computeValidEquiv35mm(d)?.let { eq ->
                        val maxPx = maxCapturePixels(d)
                        if (maxPx >= MIN_VALID_MEGAPIXELS) {
                            blockedPhysicalTargets.add(
                                BlockedPhysicalHint(
                                    parentLogicalId = parentId,
                                    equiv35mmMm = eq,
                                    aperture = d.apertures.firstOrNull() ?: 2.0f,
                                ),
                            )
                        }
                    }
                }
            } else if (d.openable) {
                buildCandidate(
                    desc = d,
                    parentLogicalId = null,
                    openStrategy = LensOpenStrategy.DIRECT_PHYSICAL,
                    isPhysicalSubCamera = false,
                )?.let { directOrPhysicalRear.add(it) }
            }
        }

        // Deduplicate rear candidates within 10% relative focal length.
        val dedupedPhysical = deduplicateCandidates(directOrPhysicalRear)

        // Check whether an OEM blocked physical sub-cameras behind a logical multi-camera:
        // Case A: blockedPhysicalTargets exist for a logical parent, and no distinct physical lens
        //         covers those focal lengths -> synthesize LOGICAL_ZOOM presets for them.
        // Case B: Only a single logical multi-camera survived, with wide zoom range (e.g. <=0.8x
        //         or >=2.0x) and no physical sub-cameras exposed -> synthesize LOGICAL_ZOOM presets.
        val finalRearCandidates = mutableListOf<CandidateLens>()
        finalRearCandidates.addAll(dedupedPhysical)

        for (hint in blockedPhysicalTargets) {
            val logicalBase = logicalRearSpecs[hint.parentLogicalId] ?: continue
            val alreadyCovered = finalRearCandidates.any {
                withinRelativeTolerance(it.equiv35mmMm, hint.equiv35mmMm, DEDUP_RELATIVE_TOLERANCE)
            }
            if (!alreadyCovered) {
                synthesizeLogicalZoomCandidate(
                    logicalBase = logicalBase,
                    targetEquiv35mm = hint.equiv35mmMm,
                    sdkInt = sdkInt,
                )?.let { finalRearCandidates.add(it) }
            }
        }

        // If after physical probing we only have 1 rear camera and it is a logical multi-camera
        // (or supports ultrawide zoom < 0.85x) with no exposed physical sub-cameras, derive clean
        // logical zoom focal points clamped to its supported zoom range.
        if (finalRearCandidates.size == 1) {
            val sole = finalRearCandidates[0]
            val soleDesc = byId[sole.cameraId]
            if (soleDesc != null && (soleDesc.isLogicalMultiCamera || soleDesc.zoomRatioMin <= 0.80f)) {
                val synthesized = synthesizeLogicalPresetsFromRange(sole, sdkInt)
                if (synthesized.size > 1) {
                    finalRearCandidates.clear()
                    finalRearCandidates.addAll(synthesized)
                }
            }
        }

        var sortedRear = deduplicateCandidates(finalRearCandidates).sortedBy { it.equiv35mmMm }
        if (sortedRear.isEmpty()) {
            // P1-3: Fallback basic JPEG lens if every rear camera was filtered out due to missing HAL tags.
            val fallbackRear = descriptors
                .filter { it.facing == ProbedLensFacing.BACK && it.openable }
                .sortedWith(
                    compareByDescending<ProbedCameraDescriptor> { it.isInCameraIdList }
                        .thenByDescending { maxCapturePixels(it) },
                )
                .firstNotNullOfOrNull { d ->
                    buildFallbackCandidate(desc = d, isFront = false)
                }
            if (fallbackRear != null) {
                sortedRear = listOf(fallbackRear)
            }
        }

        // Determine the 1x primary wide reference focal length (closest to 24mm within 19..34mm).
        val mainCandidate = sortedRear
            .filter { it.equiv35mmMm in 19f..34f }
            .minByOrNull { abs(it.equiv35mmMm - 24f) }
            ?: sortedRear.firstOrNull()
        val refFocalMm = mainCandidate?.equiv35mmMm?.takeIf { it > 1f } ?: 24f

        val rearSpecs = sortedRear.map { cand ->
            val fallbackLogical = if (cand.openStrategy != LensOpenStrategy.LOGICAL_ZOOM && cand.parentLogicalId != null) {
                logicalRearSpecs[cand.parentLogicalId]?.let { logicalBase ->
                    synthesizeLogicalZoomCandidate(
                        logicalBase = logicalBase,
                        targetEquiv35mm = cand.equiv35mmMm,
                        sdkInt = sdkInt,
                    )?.toProbedLensSpec(
                        zoomLabel = formatZoomLabel(cand.equiv35mmMm, refFocalMm),
                        logicalFallback = null,
                    )
                }
            } else {
                null
            }
            cand.toProbedLensSpec(
                zoomLabel = formatZoomLabel(cand.equiv35mmMm, refFocalMm),
                logicalFallback = fallbackLogical,
            )
        }
        val defaultIdx = rearSpecs.indexOfFirst { it.lensKey == mainCandidate?.lensKey }.coerceAtLeast(0)

        // Probe front camera(s): filter invalid ones, prefer RAW then highest resolution.
        val frontCandidates = descriptors
            .filter { it.facing == ProbedLensFacing.FRONT && it.openable }
            .mapNotNull { d ->
                buildCandidate(
                    desc = d,
                    parentLogicalId = null,
                    openStrategy = LensOpenStrategy.DIRECT_PHYSICAL,
                    isPhysicalSubCamera = false,
                    isFront = true,
                )
            }
        val bestFront = frontCandidates
            .sortedWith(
                compareByDescending<CandidateLens> { it.isRaw }
                    .thenBy { if (it.aperture > 0.1f) it.aperture else Float.MAX_VALUE }
                    .thenByDescending { it.captureSize.pixels },
            )
            .firstOrNull()
            ?: descriptors
                .filter { it.facing == ProbedLensFacing.FRONT && it.openable }
                .sortedWith(
                    compareByDescending<ProbedCameraDescriptor> { it.isInCameraIdList }
                        .thenByDescending { maxCapturePixels(it) },
                )
                .firstNotNullOfOrNull { d ->
                    buildFallbackCandidate(desc = d, isFront = true)
                }
        val bestFrontSpec = bestFront?.toProbedLensSpec(zoomLabel = "1x", logicalFallback = null)

        return ProbedCatalogResult(
            rearLenses = rearSpecs,
            defaultRearIndex = defaultIdx,
            frontLens = bestFrontSpec,
        )
    }

    internal fun computeEquiv35mm(
        focalLengthMm: Float,
        sensorWidthMm: Float,
        sensorHeightMm: Float,
    ): Float {
        val diag = hypot(sensorWidthMm.toDouble(), sensorHeightMm.toDouble())
        if (diag <= 0.0) return 0f
        return (focalLengthMm * (FULL_FRAME_DIAG_MM.toDouble() / diag)).toFloat()
    }

    internal fun withinRelativeTolerance(a: Float, b: Float, tolerance: Float = DEDUP_RELATIVE_TOLERANCE): Boolean {
        val denom = max(a, b)
        if (denom <= 0f) return true
        return abs(a - b) / denom <= tolerance
    }

    /**
     * Selects the safest, highest-quality RAW_SENSOR size for DNG capture:
     *  1. Prefer 4:3 sizes when available.
     *  2. Prefer standard binned 12MP–16MP RAW sizes (avoids 50MP/200MP DNG OOM).
     *  3. Otherwise pick the size >= 8MP closest to the 12MP–16MP band.
     *  4. Otherwise pick the largest available size.
     */
    internal fun selectPreferredRawSize(sizes: List<PixelSize>): PixelSize? {
        val valid = sizes.filter { it.width > 0 && it.height > 0 }
        if (valid.isEmpty()) return null

        val aspect4x3 = valid.filter { abs(it.aspectRatio - 4f / 3f) < 0.08f }
        val pool = if (aspect4x3.isNotEmpty()) aspect4x3 else valid

        val inSweetSpot = pool.filter { it.pixels in PREFERRED_RAW_MIN_PIXELS..PREFERRED_RAW_MAX_PIXELS }
        if (inSweetSpot.isNotEmpty()) {
            // Prefer largest within the 12MP–16MP binned band (e.g., 4096x3072 = 12.6MP).
            return inSweetSpot.maxByOrNull { it.pixels }
        }

        val atLeast8Mp = pool.filter { it.pixels >= FALLBACK_RAW_MIN_PIXELS }
        if (atLeast8Mp.isNotEmpty()) {
            return atLeast8Mp.minByOrNull { size ->
                when {
                    size.pixels < PREFERRED_RAW_MIN_PIXELS -> PREFERRED_RAW_MIN_PIXELS - size.pixels
                    size.pixels > PREFERRED_RAW_MAX_PIXELS -> size.pixels - PREFERRED_RAW_MAX_PIXELS
                    else -> 0L
                }
            }
        }

        return pool.maxByOrNull { it.pixels }
    }

    /**
     * Selects highest-quality 4:3 JPEG capture size for non-RAW lenses, falling back to largest JPEG.
     */
    internal fun selectPreferredJpegSize(sizes: List<PixelSize>): PixelSize? {
        val valid = sizes.filter { it.width > 0 && it.height > 0 }
        if (valid.isEmpty()) return null
        val sorted = valid.sortedByDescending { it.pixels }
        return sorted.firstOrNull { abs(it.aspectRatio - 4f / 3f) < 0.08f } ?: sorted.first()
    }

    /**
     * Selects a crisp 4:3 viewfinder preview buffer near 1440x1080 (<= 1920x1440).
     */
    internal fun selectOptimalPreviewSize(sizes: List<PixelSize>, captureSize: PixelSize): PixelSize {
        val valid = sizes.filter { it.width > 0 && it.height > 0 }
        if (valid.isEmpty()) return PixelSize(1440, 1080)
        val targetAspect = captureSize.aspectRatio.takeIf { it > 0.1f } ?: (4f / 3f)
        val matchingAspect = valid.filter { s ->
            abs(s.aspectRatio - targetAspect) < 0.08f && s.width <= 1920 && s.height <= 1440
        }
        val pool = when {
            matchingAspect.isNotEmpty() -> matchingAspect
            else -> valid.filter { it.width <= 1920 }.ifEmpty { valid }
        }
        return pool.minByOrNull { abs(it.width - 1440) + abs(it.height - 1080) } ?: valid.first()
    }

    internal fun formatZoomLabel(equiv35mm: Float, refFocalMm: Float): String {
        val ratio = equiv35mm / refFocalMm.coerceAtLeast(1f)
        return when {
            abs(ratio - 1f) < 0.10f -> "1x"
            else -> {
                val rounded = (ratio * 10f).roundToInt() / 10f
                if (abs(rounded - rounded.roundToInt()) < 0.05f && rounded >= 1f) {
                    "${rounded.roundToInt()}x"
                } else {
                    String.format(Locale.US, "%.1fx", rounded.coerceAtLeast(0.1f))
                }
            }
        }
    }

    private data class BlockedPhysicalHint(
        val parentLogicalId: String,
        val equiv35mmMm: Float,
        val aperture: Float,
    )

    private data class CandidateLens(
        val cameraId: String,
        val parentLogicalId: String?,
        val openStrategy: LensOpenStrategy,
        val logicalZoomRatio: Float,
        val isPhysicalSubCamera: Boolean,
        val isLogicalWrapper: Boolean,
        val isFront: Boolean,
        val focalLengthMm: Float,
        val equiv35mmMm: Float,
        val aperture: Float,
        val isRaw: Boolean,
        val captureSize: PixelSize,
        val rawCaptureSize: PixelSize?,
        val jpegCaptureSize: PixelSize,
        val previewSize: PixelSize,
        val sensorOrientation: Int,
        val activeArraySize: SensorRect,
        val aeCompensationMin: Int,
        val aeCompensationMax: Int,
        val aeCompensationStep: Float,
        val isoRange: IntRange?,
        val exposureTimeRangeNs: LongRange?,
        val supportsLensShadingMapOn: Boolean,
        val availableAfModes: Set<Int>,
        val availableAeModes: Set<Int>,
        val availableAwbModes: Set<Int>,
        val maxAfRegions: Int,
        val maxAeRegions: Int,
        val flashAvailable: Boolean,
        val zoomRatioMin: Float,
        val zoomRatioMax: Float,
        val maxDigitalZoom: Float,
    ) {
        val equiv35mmInt: Int get() = equiv35mmMm.roundToInt().coerceAtLeast(1)
        val lensKey: String get() = "$cameraId:${openStrategy.name}:$equiv35mmInt"

        fun toProbedLensSpec(
            zoomLabel: String,
            logicalFallback: ProbedLensSpec?,
        ): ProbedLensSpec = ProbedLensSpec(
            cameraId = cameraId,
            parentLogicalId = parentLogicalId,
            openStrategy = openStrategy,
            logicalZoomRatio = logicalZoomRatio,
            logicalFallback = logicalFallback,
            isFront = isFront,
            focalLengthMm = focalLengthMm,
            equiv35mmMm = equiv35mmMm,
            equiv35mmInt = equiv35mmInt,
            aperture = aperture,
            zoomLabel = zoomLabel,
            focalLabel = "${equiv35mmInt}mm",
            captureFormat = if (isRaw) LensCaptureFormat.RAW_DNG else LensCaptureFormat.JPEG_FALLBACK,
            captureSize = captureSize,
            previewSize = previewSize,
            supportsRaw = isRaw && rawCaptureSize != null,
            rawCaptureSize = rawCaptureSize,
            jpegCaptureSize = jpegCaptureSize,
            sensorOrientation = sensorOrientation,
            activeArraySize = activeArraySize,
            aeCompensationMin = aeCompensationMin,
            aeCompensationMax = aeCompensationMax,
            aeCompensationStep = aeCompensationStep,
            isoRange = isoRange,
            exposureTimeRangeNs = exposureTimeRangeNs,
            supportsLensShadingMapOn = supportsLensShadingMapOn,
            availableAfModes = availableAfModes,
            availableAeModes = availableAeModes,
            availableAwbModes = availableAwbModes,
            maxAfRegions = maxAfRegions,
            maxAeRegions = maxAeRegions,
            flashAvailable = flashAvailable,
            zoomRatioMin = zoomRatioMin,
            zoomRatioMax = zoomRatioMax,
            maxDigitalZoom = maxDigitalZoom,
        )
    }

    private fun computeValidEquiv35mm(desc: ProbedCameraDescriptor): Float? {
        val focal = desc.focalLengthsMm.firstOrNull() ?: return null
        if (focal <= 0.1f) return null
        // Allow missing LENS_INFO_AVAILABLE_APERTURES (empty list), but still reject explicit 0f auxiliary sensors.
        if (desc.apertures.isNotEmpty() && desc.apertures.first() <= 0.1f) return null
        val sw = desc.sensorPhysicalWidthMm ?: return null
        val sh = desc.sensorPhysicalHeightMm ?: return null
        if (sw <= 0.1f || sh <= 0.1f) return null
        val equiv = computeEquiv35mm(focal, sw, sh)
        if (!equiv.isFinite() || equiv <= 1f || equiv > 2000f) return null
        return equiv
    }

    private fun maxCapturePixels(desc: ProbedCameraDescriptor): Long {
        val rawMax = if (desc.hasRawCapability) desc.rawOutputSizes.maxOfOrNull { it.pixels } ?: 0L else 0L
        val jpegMax = desc.jpegOutputSizes.maxOfOrNull { it.pixels } ?: 0L
        return max(rawMax, jpegMax)
    }

    private fun buildCandidate(
        desc: ProbedCameraDescriptor,
        parentLogicalId: String?,
        openStrategy: LensOpenStrategy,
        isPhysicalSubCamera: Boolean,
        isFront: Boolean = false,
    ): CandidateLens? {
        val focal = desc.focalLengthsMm.firstOrNull() ?: return null
        val aperture = when {
            desc.apertures.isEmpty() -> 0f
            desc.apertures.first() > 0.1f -> desc.apertures.first()
            else -> return null
        }
        val equiv35 = computeValidEquiv35mm(desc) ?: return null

        val rawSize = if (desc.hasRawCapability) selectPreferredRawSize(desc.rawOutputSizes) else null
        val jpegSize = selectPreferredJpegSize(desc.jpegOutputSizes)

        val supportsRaw = rawSize != null && rawSize.pixels >= MIN_VALID_MEGAPIXELS
        val captureSize = when {
            supportsRaw -> rawSize
            jpegSize != null && jpegSize.pixels >= MIN_VALID_MEGAPIXELS -> jpegSize
            else -> return null // Filter out < 4MP auxiliary / depth / macro filler cameras.
        }
        val effectiveJpegSize = jpegSize ?: captureSize

        val previewSize = selectOptimalPreviewSize(desc.previewOutputSizes, captureSize)
        val activeArray = desc.activeArraySize?.takeIf { it.width > 0 && it.height > 0 }
            ?: SensorRect(0, 0, captureSize.width, captureSize.height)

        val isoRange = if (desc.isoMin != null && desc.isoMax != null && desc.isoMax >= desc.isoMin && desc.isoMin > 0) {
            desc.isoMin..desc.isoMax
        } else null
        val expRange = if (desc.exposureTimeMinNs != null && desc.exposureTimeMaxNs != null &&
            desc.exposureTimeMaxNs >= desc.exposureTimeMinNs && desc.exposureTimeMinNs > 0L
        ) {
            desc.exposureTimeMinNs..desc.exposureTimeMaxNs
        } else null

        val minZoom = desc.zoomRatioMin.takeIf { it.isFinite() && it > 0f } ?: 1f
        val maxZoom = max(
            minZoom,
            desc.zoomRatioMax.takeIf { it.isFinite() && it >= minZoom }
                ?: desc.maxDigitalZoom.coerceAtLeast(1f),
        )

        return CandidateLens(
            cameraId = desc.cameraId,
            parentLogicalId = parentLogicalId,
            openStrategy = openStrategy,
            logicalZoomRatio = 1f,
            isPhysicalSubCamera = isPhysicalSubCamera,
            isLogicalWrapper = desc.isLogicalMultiCamera,
            isFront = isFront,
            focalLengthMm = focal,
            equiv35mmMm = equiv35,
            aperture = aperture,
            isRaw = supportsRaw,
            captureSize = captureSize,
            rawCaptureSize = if (supportsRaw) rawSize else null,
            jpegCaptureSize = effectiveJpegSize,
            previewSize = previewSize,
            sensorOrientation = desc.sensorOrientation,
            activeArraySize = activeArray,
            aeCompensationMin = desc.aeCompensationMin,
            aeCompensationMax = desc.aeCompensationMax.coerceAtLeast(desc.aeCompensationMin),
            aeCompensationStep = desc.aeCompensationStep.coerceAtLeast(0f),
            isoRange = isoRange,
            exposureTimeRangeNs = expRange,
            supportsLensShadingMapOn = desc.supportsLensShadingMapOn,
            availableAfModes = desc.availableAfModes,
            availableAeModes = desc.availableAeModes,
            availableAwbModes = desc.availableAwbModes,
            maxAfRegions = desc.maxAfRegions.coerceAtLeast(0),
            maxAeRegions = desc.maxAeRegions.coerceAtLeast(0),
            flashAvailable = desc.flashAvailable,
            zoomRatioMin = minZoom,
            zoomRatioMax = maxZoom,
            maxDigitalZoom = desc.maxDigitalZoom.coerceAtLeast(1f),
        )
    }

    private fun buildFallbackCandidate(
        desc: ProbedCameraDescriptor,
        isFront: Boolean,
    ): CandidateLens? {
        val jpegSize = selectPreferredJpegSize(desc.jpegOutputSizes) ?: return null
        val focal = desc.focalLengthsMm.firstOrNull { it.isFinite() && it > 0.1f }
            ?: if (isFront) 3.5f else 4.5f
        val aperture = desc.apertures.firstOrNull { it.isFinite() && it > 0.1f } ?: 0f
        val defaultEquiv = if (isFront) 24f else 26f
        val equiv35 = computeValidEquiv35mm(desc) ?: defaultEquiv
        val previewSize = selectOptimalPreviewSize(desc.previewOutputSizes, jpegSize)
        val activeArray = desc.activeArraySize?.takeIf { it.width > 0 && it.height > 0 }
            ?: SensorRect(0, 0, jpegSize.width, jpegSize.height)
        val isoRange = if (desc.isoMin != null && desc.isoMax != null && desc.isoMax >= desc.isoMin && desc.isoMin > 0) {
            desc.isoMin..desc.isoMax
        } else null
        val expRange = if (desc.exposureTimeMinNs != null && desc.exposureTimeMaxNs != null &&
            desc.exposureTimeMaxNs >= desc.exposureTimeMinNs && desc.exposureTimeMinNs > 0L
        ) {
            desc.exposureTimeMinNs..desc.exposureTimeMaxNs
        } else null
        val minZoom = desc.zoomRatioMin.takeIf { it.isFinite() && it > 0f } ?: 1f
        val maxZoom = max(
            minZoom,
            desc.zoomRatioMax.takeIf { it.isFinite() && it >= minZoom }
                ?: desc.maxDigitalZoom.coerceAtLeast(1f),
        )
        return CandidateLens(
            cameraId = desc.cameraId,
            parentLogicalId = null,
            openStrategy = LensOpenStrategy.DIRECT_PHYSICAL,
            logicalZoomRatio = 1f,
            isPhysicalSubCamera = false,
            isLogicalWrapper = desc.isLogicalMultiCamera,
            isFront = isFront,
            focalLengthMm = focal,
            equiv35mmMm = equiv35,
            aperture = aperture,
            isRaw = false,
            captureSize = jpegSize,
            rawCaptureSize = null,
            jpegCaptureSize = jpegSize,
            previewSize = previewSize,
            sensorOrientation = desc.sensorOrientation,
            activeArraySize = activeArray,
            aeCompensationMin = desc.aeCompensationMin,
            aeCompensationMax = desc.aeCompensationMax.coerceAtLeast(desc.aeCompensationMin),
            aeCompensationStep = desc.aeCompensationStep.coerceAtLeast(0f),
            isoRange = isoRange,
            exposureTimeRangeNs = expRange,
            supportsLensShadingMapOn = false,
            availableAfModes = desc.availableAfModes,
            availableAeModes = desc.availableAeModes,
            availableAwbModes = desc.availableAwbModes,
            maxAfRegions = desc.maxAfRegions.coerceAtLeast(0),
            maxAeRegions = desc.maxAeRegions.coerceAtLeast(0),
            flashAvailable = desc.flashAvailable,
            zoomRatioMin = minZoom,
            zoomRatioMax = maxZoom,
            maxDigitalZoom = desc.maxDigitalZoom.coerceAtLeast(1f),
        )
    }

    /**
     * Deduplicate lenses whose 35mm-equivalent focal lengths are within 10% relative tolerance.
     * Preference order:
     *   1. RAW_SENSOR over JPEG_FALLBACK
     *   2. Direct physical sub-camera over logical-parent physical over logical-zoom over logical wrapper
     *   3. Larger aperture (smaller f-number)
     *   4. Higher capture resolution
     */
    private fun deduplicateCandidates(candidates: List<CandidateLens>): List<CandidateLens> {
        val sorted = candidates.sortedBy { it.equiv35mmMm }
        val result = mutableListOf<CandidateLens>()
        for (cand in sorted) {
            val existingIdx = result.indexOfFirst {
                withinRelativeTolerance(it.equiv35mmMm, cand.equiv35mmMm, DEDUP_RELATIVE_TOLERANCE)
            }
            if (existingIdx < 0) {
                result.add(cand)
            } else if (isCandidatePreferred(cand, result[existingIdx])) {
                result[existingIdx] = cand
            }
        }
        return result
    }

    private fun isCandidatePreferred(candidate: CandidateLens, current: CandidateLens): Boolean {
        if (candidate.isRaw != current.isRaw) return candidate.isRaw
        val candRank = strategyPriority(candidate)
        val curRank = strategyPriority(current)
        if (candRank != curRank) return candRank > curRank
        if (candidate.aperture > 0.1f && current.aperture > 0.1f && abs(candidate.aperture - current.aperture) > 0.05f) {
            return candidate.aperture < current.aperture
        }
        return candidate.captureSize.pixels > current.captureSize.pixels
    }

    private fun strategyPriority(c: CandidateLens): Int = when {
        c.openStrategy == LensOpenStrategy.DIRECT_PHYSICAL && !c.isLogicalWrapper -> 4
        c.openStrategy == LensOpenStrategy.LOGICAL_PARENT_PHYSICAL -> 3
        c.openStrategy == LensOpenStrategy.DIRECT_PHYSICAL && c.isLogicalWrapper -> 2
        else -> 1 // LOGICAL_ZOOM
    }

    private fun synthesizeLogicalZoomCandidate(
        logicalBase: CandidateLens,
        targetEquiv35mm: Float,
        sdkInt: Int,
    ): CandidateLens? {
        val minAllowed = (if (sdkInt >= Build.VERSION_CODES.R) logicalBase.zoomRatioMin else 1f)
            .takeIf { it.isFinite() && it > 0f } ?: 1f
        val maxAllowed = max(
            minAllowed,
            if (sdkInt >= Build.VERSION_CODES.R) {
                logicalBase.zoomRatioMax.takeIf { it.isFinite() } ?: minAllowed
            } else {
                logicalBase.maxDigitalZoom.coerceAtLeast(1f)
            },
        )
        val rawRatio = targetEquiv35mm / logicalBase.equiv35mmMm.coerceAtLeast(1f)
        val clampedRatio = rawRatio.coerceIn(minAllowed, maxAllowed)
        // If clamped zoom cannot meaningfully reach the requested focal length (>25% off), skip.
        val achievedEquiv = logicalBase.equiv35mmMm * clampedRatio
        if (abs(achievedEquiv - targetEquiv35mm) / max(achievedEquiv, targetEquiv35mm) > 0.25f) {
            return null
        }
        return logicalBase.copy(
            parentLogicalId = logicalBase.cameraId,
            openStrategy = LensOpenStrategy.LOGICAL_ZOOM,
            logicalZoomRatio = clampedRatio,
            equiv35mmMm = achievedEquiv,
        )
    }

    private fun synthesizeLogicalPresetsFromRange(
        logicalBase: CandidateLens,
        sdkInt: Int,
    ): List<CandidateLens> {
        val minZoom = (if (sdkInt >= Build.VERSION_CODES.R) logicalBase.zoomRatioMin else 1f)
            .takeIf { it.isFinite() && it > 0f } ?: 1f
        val maxZoom = max(
            minZoom,
            if (sdkInt >= Build.VERSION_CODES.R) {
                logicalBase.zoomRatioMax.takeIf { it.isFinite() } ?: minZoom
            } else {
                logicalBase.maxDigitalZoom.coerceAtLeast(1f)
            },
        )
        val ratios = mutableListOf<Float>()
        if (minZoom <= 0.80f) {
            ratios.add(minZoom)
        }
        ratios.add(1.0f.coerceIn(minZoom, maxZoom))
        if (logicalBase.isLogicalWrapper && maxZoom >= 2.0f) {
            ratios.add(2.0f)
        }
        return ratios.map { ratio ->
            logicalBase.copy(
                parentLogicalId = logicalBase.cameraId,
                openStrategy = LensOpenStrategy.LOGICAL_ZOOM,
                logicalZoomRatio = ratio,
                equiv35mmMm = logicalBase.equiv35mmMm * ratio,
            )
        }
    }

    internal fun hasRequiredDngCharacteristics(c: CameraCharacteristics): Boolean {
        val caps = c.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES) ?: return false
        if (CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_RAW !in caps) return false
        return c.get(CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT) != null &&
            c.get(CameraCharacteristics.SENSOR_INFO_WHITE_LEVEL) != null &&
            c.get(CameraCharacteristics.SENSOR_BLACK_LEVEL_PATTERN) != null &&
            c.get(CameraCharacteristics.SENSOR_COLOR_TRANSFORM1) != null &&
            c.get(CameraCharacteristics.SENSOR_REFERENCE_ILLUMINANT1) != null
    }

    private fun readDescriptors(cm: CameraManager): List<ProbedCameraDescriptor> {
        val listedIds = runCatching { cm.cameraIdList.toList() }.getOrDefault(emptyList())
        val listedSet = listedIds.toSet()
        val seen = LinkedHashMap<String, ProbedCameraDescriptor>()

        fun extract(id: String): ProbedCameraDescriptor? {
            seen[id]?.let { return it }
            val c = runCatching { cm.getCameraCharacteristics(id) }.getOrNull() ?: return null
            val facing = when (c.get(CameraCharacteristics.LENS_FACING)) {
                CameraCharacteristics.LENS_FACING_BACK -> ProbedLensFacing.BACK
                CameraCharacteristics.LENS_FACING_FRONT -> ProbedLensFacing.FRONT
                CameraCharacteristics.LENS_FACING_EXTERNAL -> ProbedLensFacing.EXTERNAL
                else -> ProbedLensFacing.UNKNOWN
            }
            val caps = c.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES)?.toSet().orEmpty()
            val isLogical = CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_LOGICAL_MULTI_CAMERA in caps
            val physicalIds = if (isLogical && Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                runCatching { c.physicalCameraIds.sorted() }.getOrDefault(emptyList())
            } else {
                emptyList()
            }
            val focals = c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.toList().orEmpty()
            val apertures = c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_APERTURES)?.toList().orEmpty()
            val physSize = c.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE)
            val map = c.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            val hasRawCap = hasRequiredDngCharacteristics(c)
            val rawSizes = map?.getOutputSizes(ImageFormat.RAW_SENSOR)
                ?.map { PixelSize(it.width, it.height) }
                .orEmpty()
            val jpegSizes = map?.getOutputSizes(ImageFormat.JPEG)
                ?.map { PixelSize(it.width, it.height) }
                .orEmpty()
            val previewSizes = map?.getOutputSizes(SurfaceTexture::class.java)
                ?.map { PixelSize(it.width, it.height) }
                .orEmpty()

            val orientation = c.get(CameraCharacteristics.SENSOR_ORIENTATION)
                ?: if (facing == ProbedLensFacing.FRONT) 270 else 90
            val activeRect = c.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE)
                ?.let { SensorRect(it.left, it.top, it.right, it.bottom) }

            val aeRange = c.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE)
            val aeStep = c.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_STEP)?.toFloat()
                ?.takeIf { it.isFinite() && it > 0f } ?: 0f
            val isoRange = c.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE)
            val expRange = c.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE)
            val shadingModes = c.get(CameraCharacteristics.STATISTICS_INFO_AVAILABLE_LENS_SHADING_MAP_MODES)
                ?.toSet().orEmpty()
            val supportsShadingOn = CameraCharacteristics.STATISTICS_LENS_SHADING_MAP_MODE_ON in shadingModes

            val afModes = c.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES)?.toSet().orEmpty()
            val aeModes = c.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_MODES)?.toSet().orEmpty()
            val awbModes = c.get(CameraCharacteristics.CONTROL_AWB_AVAILABLE_MODES)?.toSet().orEmpty()
            val maxAfRegions = c.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AF) ?: 0
            val maxAeRegions = c.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AE) ?: 0
            val flash = c.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) ?: false

            val maxDigitalZoom = c.get(CameraCharacteristics.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM)
                ?.takeIf { it.isFinite() && it >= 1f } ?: 1f
            val zoomRange = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                c.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE)?.let { it.lower to it.upper }
                    ?: (1f to maxDigitalZoom)
            } else {
                1f to maxDigitalZoom
            }

            val descriptor = ProbedCameraDescriptor(
                cameraId = id,
                facing = facing,
                isInCameraIdList = id in listedSet,
                isLogicalMultiCamera = isLogical,
                physicalCameraIds = physicalIds,
                focalLengthsMm = focals,
                apertures = apertures,
                sensorPhysicalWidthMm = physSize?.width,
                sensorPhysicalHeightMm = physSize?.height,
                hasRawCapability = hasRawCap,
                rawOutputSizes = rawSizes,
                jpegOutputSizes = jpegSizes,
                previewOutputSizes = previewSizes,
                sensorOrientation = orientation,
                activeArraySize = activeRect,
                aeCompensationMin = aeRange?.lower ?: 0,
                aeCompensationMax = aeRange?.upper ?: 0,
                aeCompensationStep = aeStep,
                isoMin = isoRange?.lower,
                isoMax = isoRange?.upper,
                exposureTimeMinNs = expRange?.lower,
                exposureTimeMaxNs = expRange?.upper,
                supportsLensShadingMapOn = supportsShadingOn,
                availableAfModes = afModes,
                availableAeModes = aeModes,
                availableAwbModes = awbModes,
                maxAfRegions = maxAfRegions,
                maxAeRegions = maxAeRegions,
                flashAvailable = flash,
                zoomRatioMin = zoomRange.first,
                zoomRatioMax = zoomRange.second,
                maxDigitalZoom = maxDigitalZoom,
                openable = true,
                physicalStreamSupported = true,
            )
            seen[id] = descriptor
            return descriptor
        }

        for (id in listedIds) {
            val desc = extract(id) ?: continue
            for (pid in desc.physicalCameraIds) {
                extract(pid)
            }
        }
        return seen.values.toList()
    }
}
