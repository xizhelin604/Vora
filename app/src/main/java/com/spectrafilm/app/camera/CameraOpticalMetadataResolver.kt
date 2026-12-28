/*
 * Spektrafilm for Android — precise optical EXIF metadata resolver for multi-lens capture. GPLv3.
 * Film modeling powered by spektrafilm.
 *
 * Ensures that physical focal length, 35mm-equivalent focal length, aperture, and digital zoom
 * ratio recorded in EXIF / Sidecar match the actual capturing physical sensor 100% accurately
 * across direct physical open, parent-bound physical open, and logical-zoom fallback.
 */
package com.spectrafilm.app.camera

import kotlin.math.abs
import kotlin.math.roundToInt

internal data class ResolvedOpticalMetadata(
    /** Physical focal length of the capturing lens in mm (e.g. 6.72mm). */
    val physicalFocalLengthMm: Float,
    /** Effective 35mm-equivalent focal length of the output framing (e.g. 23mm, 100mm). */
    val equivFocalLength35mm: Int,
    /** Aperture f-number of the capturing lens (e.g. 1.75f). */
    val aperture: Float,
    /** Digital crop/zoom ratio applied on top of the active physical sensor (1.0 when optical). */
    val digitalZoomRatio: Float = 1f,
)

internal object CameraOpticalMetadataResolver {

    /**
     * Resolves exact optical EXIF values from the actual capturing sensor's characteristics and
     * CaptureResult, handling both physical lens switches and logical-zoom digital crop fallback.
     *
     * @param resultFocalLengthMm `CaptureResult.LENS_FOCAL_LENGTH` if reported by HAL.
     * @param characteristicsFocalLengthMm Static `LENS_INFO_AVAILABLE_FOCAL_LENGTHS[0]` of the
     *   capturing sensor.
     * @param resultAperture `CaptureResult.LENS_APERTURE` if reported by HAL.
     * @param characteristicsAperture Static `LENS_INFO_AVAILABLE_APERTURES[0]` of the capturing
     *   sensor.
     * @param sensorWidthMm Capturing sensor physical width (mm).
     * @param sensorHeightMm Capturing sensor physical height (mm).
     * @param openStrategy Strategy used for this capture session.
     * @param requestedLogicalZoomRatio Zoom ratio requested when using [LensOpenStrategy.LOGICAL_ZOOM].
     * @param switchedToDistinctPhysicalSensor True when logical multi-camera switched to an
     *   actual physical sub-sensor whose native focal length already reflects the zoom step.
     * @param fallbackLensEquiv35mm Fallback 35mm-equivalent focal length from probed lens spec.
     */
    fun resolve(
        resultFocalLengthMm: Float?,
        characteristicsFocalLengthMm: Float?,
        resultAperture: Float?,
        characteristicsAperture: Float?,
        sensorWidthMm: Float?,
        sensorHeightMm: Float?,
        openStrategy: LensOpenStrategy,
        requestedLogicalZoomRatio: Float = 1f,
        switchedToDistinctPhysicalSensor: Boolean = false,
        fallbackLensFocalMm: Float = 0f,
        fallbackLensEquiv35mm: Int = 0,
        fallbackLensAperture: Float = 0f,
        /** Optional target 35mm-equivalent focal length requested via continuous zoom bar. */
        requestedTargetEquiv35mm: Float? = null,
    ): ResolvedOpticalMetadata {
        val physicalFocal = sequenceOf(resultFocalLengthMm, characteristicsFocalLengthMm, fallbackLensFocalMm)
            .firstOrNull { it != null && it.isFinite() && it > 0.1f }
            ?: 0f
        val aperture = sequenceOf(resultAperture, characteristicsAperture, fallbackLensAperture)
            .firstOrNull { it != null && it.isFinite() && it > 0.1f }
            ?: 0f

        val nativeEquiv35 = if (
            physicalFocal > 0.1f &&
            sensorWidthMm != null && sensorHeightMm != null &&
            sensorWidthMm > 0.1f && sensorHeightMm > 0.1f
        ) {
            CameraCapabilityProber.computeEquiv35mm(physicalFocal, sensorWidthMm, sensorHeightMm)
        } else {
            fallbackLensEquiv35mm.toFloat()
        }

        // Determine digital crop magnification on top of the actual capturing physical sensor:
        //  1. Physical direct/parent-bound lens with continuous digital zoom > 1.01x -> use requested ratio.
        //  2. LOGICAL_ZOOM where HAL stayed on base sensor -> use requested logical zoom ratio.
        //  3. LOGICAL_ZOOM where HAL switched to a distinct physical sub-sensor (e.g. tele) ->
        //     only apply residual digital crop if requestedTargetEquiv35mm exceeds that sensor's native focal.
        val zoomRatio = when {
            openStrategy != LensOpenStrategy.LOGICAL_ZOOM -> {
                if (requestedLogicalZoomRatio.isFinite() && requestedLogicalZoomRatio > 1.01f) {
                    requestedLogicalZoomRatio
                } else {
                    1f
                }
            }
            !switchedToDistinctPhysicalSensor -> {
                if (requestedLogicalZoomRatio.isFinite() &&
                    requestedLogicalZoomRatio > 0.1f &&
                    abs(requestedLogicalZoomRatio - 1f) >= 0.03f
                ) {
                    requestedLogicalZoomRatio
                } else {
                    1f
                }
            }
            requestedTargetEquiv35mm != null &&
                requestedTargetEquiv35mm.isFinite() &&
                nativeEquiv35 > 1f &&
                requestedTargetEquiv35mm / nativeEquiv35 > 1.05f -> {
                requestedTargetEquiv35mm / nativeEquiv35
            }
            else -> 1f
        }

        val effectiveEquiv35 = if (nativeEquiv35 > 1f) {
            (nativeEquiv35 * zoomRatio).roundToInt().coerceAtLeast(1)
        } else {
            fallbackLensEquiv35mm.coerceAtLeast(0)
        }

        return ResolvedOpticalMetadata(
            physicalFocalLengthMm = physicalFocal,
            equivFocalLength35mm = effectiveEquiv35,
            aperture = aperture,
            digitalZoomRatio = if (zoomRatio > 1.01f) zoomRatio else 1f,
        )
    }
}
