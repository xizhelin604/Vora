/*
 * Spektrafilm for Android — defensive Camera2 CaptureRequest & DNG parameter policies. GPLv3.
 * Film modeling powered by spektrafilm.
 *
 * Pure-JVM helpers ensuring every advanced CaptureRequest parameter (lens shading map, AF/AE
 * modes, metering regions, EV compensation, ISO, shutter exposure time, zoom ratio / crop region)
 * is capability-gated and clamped against the active lens's CameraCharacteristics.
 */
package com.spectrafilm.app.camera

import android.hardware.camera2.CaptureRequest
import android.os.Build
import android.view.KeyEvent
import com.spectrafilm.app.CameraCaptureFormat
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToInt

internal sealed interface CameraZoomControl {
    data object None : CameraZoomControl
    data class ZoomRatio(val ratio: Float) : CameraZoomControl
    data class CropRegion(val rect: SensorRect) : CameraZoomControl
}

internal enum class VolumeKeyShutterAction {
    /** Pass event untouched to Android system (normal volume popup & media volume control). */
    PASS_THROUGH,
    /** Consume key event to block system volume UI without re-firing shutter (e.g. long-press repeat). */
    CONSUME_ONLY,
    /** Consume key event AND trigger camera shutter capture. */
    TRIGGER_SHUTTER,
}

/**
 * Pure-JVM policy for hardware volume-key shutter interception.
 * Guarantees that volume keys are ONLY intercepted when the camera viewfinder is foreground-active,
 * the setting is enabled, and no blocking sheet/panel/review overlay is open.
 */
internal object CameraVolumeShutterPolicy {
    fun evaluate(
        enabled: Boolean,
        isCameraForegroundActive: Boolean,
        hasBlockingOverlay: Boolean,
        keyCode: Int,
        action: Int,
        repeatCount: Int,
    ): VolumeKeyShutterAction {
        val isVolumeKey = keyCode == KeyEvent.KEYCODE_VOLUME_UP ||
            keyCode == KeyEvent.KEYCODE_VOLUME_DOWN
        if (!isVolumeKey || !enabled || !isCameraForegroundActive || hasBlockingOverlay) {
            return VolumeKeyShutterAction.PASS_THROUGH
        }
        if (action != KeyEvent.ACTION_DOWN) {
            return VolumeKeyShutterAction.PASS_THROUGH
        }
        return if (repeatCount == 0) {
            VolumeKeyShutterAction.TRIGGER_SHUTTER
        } else {
            // Suppress system volume popup while key is held down, without burst-firing shutter.
            VolumeKeyShutterAction.CONSUME_ONLY
        }
    }
}

/**
 * Pure-JVM per-lens capture format resolution combining user preference (RAW vs JPG) and
 * active lens RAW_SENSOR capability.
 */
internal data class ResolvedPerLensCaptureMode(
    val effectiveFormat: LensCaptureFormat,
    val isRaw: Boolean,
    val captureSize: PixelSize,
    val autoDowngradedToJpeg: Boolean,
)

internal object CameraCaptureFormatPolicy {
    fun resolve(
        lens: ProbedLensSpec,
        preferredFormat: CameraCaptureFormat,
    ): ResolvedPerLensCaptureMode {
        val resolvedLens = lens.withCaptureFormatPreference(preferredFormat)
        val downgraded = preferredFormat.isRawPreferred && !resolvedLens.isRaw
        return ResolvedPerLensCaptureMode(
            effectiveFormat = resolvedLens.captureFormat,
            isRaw = resolvedLens.isRaw,
            captureSize = resolvedLens.captureSize,
            autoDowngradedToJpeg = downgraded,
        )
    }
}

internal data class FlashAeConfig(
    val aeMode: Int?,
    val flashMode: Int?,
)

internal object CameraRequestPolicy {

    /**
     * Only request STATISTICS_LENS_SHADING_MAP_MODE_ON when capturing RAW AND the active lens
     * explicitly declares ON in STATISTICS_INFO_AVAILABLE_LENS_SHADING_MAP_MODES.
     */
    fun shouldEnableLensShadingMap(isRaw: Boolean, supportsLensShadingMapOn: Boolean): Boolean =
        isRaw && supportsLensShadingMapOn

    fun selectContinuousAfMode(availableAfModes: Set<Int>): Int? = when {
        availableAfModes.isEmpty() -> CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE
        CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE in availableAfModes ->
            CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE
        CaptureRequest.CONTROL_AF_MODE_AUTO in availableAfModes ->
            CaptureRequest.CONTROL_AF_MODE_AUTO
        CaptureRequest.CONTROL_AF_MODE_OFF in availableAfModes ->
            CaptureRequest.CONTROL_AF_MODE_OFF
        else -> null
    }

    fun selectTapFocusAfMode(availableAfModes: Set<Int>): Int? = when {
        availableAfModes.isEmpty() -> CaptureRequest.CONTROL_AF_MODE_AUTO
        CaptureRequest.CONTROL_AF_MODE_AUTO in availableAfModes ->
            CaptureRequest.CONTROL_AF_MODE_AUTO
        CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE in availableAfModes ->
            CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE
        else -> null
    }

    fun selectAwbAutoMode(availableAwbModes: Set<Int>): Int? = when {
        availableAwbModes.isEmpty() -> CaptureRequest.CONTROL_AWB_MODE_AUTO
        CaptureRequest.CONTROL_AWB_MODE_AUTO in availableAwbModes ->
            CaptureRequest.CONTROL_AWB_MODE_AUTO
        else -> null
    }

    fun selectFlashAndAe(
        flashAvailable: Boolean,
        availableAeModes: Set<Int>,
        flashMode: CameraFlashMode,
        isStillCapture: Boolean,
    ): FlashAeConfig {
        fun hasAe(mode: Int): Boolean = availableAeModes.isEmpty() || mode in availableAeModes
        val fallbackOn = if (hasAe(CaptureRequest.CONTROL_AE_MODE_ON)) CaptureRequest.CONTROL_AE_MODE_ON else null

        if (!flashAvailable) {
            return FlashAeConfig(
                aeMode = fallbackOn,
                flashMode = CaptureRequest.FLASH_MODE_OFF,
            )
        }
        return when (flashMode) {
            CameraFlashMode.OFF -> FlashAeConfig(
                aeMode = fallbackOn,
                flashMode = CaptureRequest.FLASH_MODE_OFF,
            )
            CameraFlashMode.AUTO -> {
                if (hasAe(CaptureRequest.CONTROL_AE_MODE_ON_AUTO_FLASH)) {
                    FlashAeConfig(aeMode = CaptureRequest.CONTROL_AE_MODE_ON_AUTO_FLASH, flashMode = null)
                } else {
                    FlashAeConfig(aeMode = fallbackOn, flashMode = CaptureRequest.FLASH_MODE_OFF)
                }
            }
            CameraFlashMode.ON -> {
                if (isStillCapture && hasAe(CaptureRequest.CONTROL_AE_MODE_ON_ALWAYS_FLASH)) {
                    FlashAeConfig(aeMode = CaptureRequest.CONTROL_AE_MODE_ON_ALWAYS_FLASH, flashMode = null)
                } else {
                    FlashAeConfig(aeMode = fallbackOn, flashMode = CaptureRequest.FLASH_MODE_OFF)
                }
            }
        }
    }

    /**
     * Converts requested EV offset to clamped AE compensation steps, or null when the lens
     * does not support AE exposure compensation.
     */
    fun clampEvCompensationSteps(
        evOffset: Float,
        minStep: Int,
        maxStep: Int,
        stepSize: Float,
    ): Int? {
        if (stepSize <= 0f || maxStep <= minStep) return null
        val raw = (evOffset / stepSize).roundToInt()
        return raw.coerceIn(minStep, maxStep)
    }

    /**
     * Dynamically bounds user-visible EV slider limits to the active lens's hardware AE range,
     * capped to [-uiMaxAbsEv, +uiMaxAbsEv]. Returns null if AE compensation is unsupported.
     */
    fun computeEvSliderRange(
        minStep: Int,
        maxStep: Int,
        stepSize: Float,
        uiMaxAbsEv: Float = 2.0f,
    ): ClosedFloatingPointRange<Float>? {
        if (stepSize <= 0f || maxStep <= minStep) return null
        val hwMin = (minStep * stepSize).coerceAtLeast(-uiMaxAbsEv)
        val hwMax = (maxStep * stepSize).coerceAtMost(uiMaxAbsEv)
        if (hwMax <= hwMin + 0.05f) return null
        return hwMin..hwMax
    }

    fun clampIso(requestedIso: Int, isoRange: IntRange?): Int? {
        val range = isoRange ?: return null
        if (range.first > range.last || range.first <= 0) return null
        return requestedIso.coerceIn(range.first, range.last)
    }

    fun clampExposureTimeNs(requestedNs: Long, exposureRangeNs: LongRange?): Long? {
        val range = exposureRangeNs ?: return null
        if (range.first > range.last || range.first <= 0L) return null
        return requestedNs.coerceIn(range.first, range.last)
    }

    /**
     * Computes hardware zoom control for both logical multi-cam streams and physical single-lens
     * digital zoom:
     *  - API 30+ (Android 11+): CONTROL_ZOOM_RATIO clamped strictly inside CONTROL_ZOOM_RATIO_RANGE.
     *    For non-LOGICAL_ZOOM physical lenses, lower bound is at least 1.0f so invalid <1x ratios
     *    are never requested on a physical sub-sensor.
     *  - API <= 29 (Android 10 and below): centered SCALER_CROP_REGION inside activeArray clamped
     *    to [1f, maxDigitalZoom] with strict bounds clamping inside activeArray.
     */
    fun computeZoomControl(
        openStrategy: LensOpenStrategy,
        requestedZoomRatio: Float,
        zoomRatioMin: Float,
        zoomRatioMax: Float,
        maxDigitalZoom: Float,
        activeArray: SensorRect,
        sdkInt: Int = Build.VERSION.SDK_INT,
    ): CameraZoomControl {
        val safeRequested = if (requestedZoomRatio.isFinite() && requestedZoomRatio > 0f) {
            requestedZoomRatio
        } else {
            1f
        }
        val isLogicalZoom = openStrategy == LensOpenStrategy.LOGICAL_ZOOM

        if (sdkInt >= Build.VERSION_CODES.R) {
            val rawLo = zoomRatioMin.takeIf { it.isFinite() && it > 0f } ?: 1f
            val lo = if (isLogicalZoom) rawLo else max(1f, rawLo)
            val hi = zoomRatioMax.takeIf { it.isFinite() && it >= lo } ?: max(lo, maxDigitalZoom.coerceAtLeast(1f))
            val clamped = safeRequested.coerceIn(lo, hi)
            if (!isLogicalZoom && abs(clamped - 1f) < 0.001f) {
                return CameraZoomControl.ZoomRatio(1f.coerceIn(lo, hi))
            }
            return CameraZoomControl.ZoomRatio(clamped)
        }

        val effectiveZoom = safeRequested.coerceIn(1f, maxDigitalZoom.coerceAtLeast(1f))
        return CameraZoomControl.CropRegion(
            computeCenteredCropRegion(activeArray = activeArray, zoomRatio = effectiveZoom),
        )
    }

    /**
     * Pure centered `SCALER_CROP_REGION` calculation for Android 10 (API 29) and below.
     * Strictly clamps width, height, and edges within [activeArray] so HAL never throws
     * IllegalArgumentException on out-of-bounds crop rectangles.
     */
    fun computeCenteredCropRegion(
        activeArray: SensorRect,
        zoomRatio: Float,
    ): SensorRect {
        if (activeArray.width <= 2 || activeArray.height <= 2) {
            return activeArray
        }
        val safeZoom = if (zoomRatio.isFinite() && zoomRatio > 1.001f) zoomRatio else 1f
        if (safeZoom <= 1.001f) {
            return activeArray
        }
        val cropW = (activeArray.width / safeZoom).roundToInt().coerceIn(2, activeArray.width)
        val cropH = (activeArray.height / safeZoom).roundToInt().coerceIn(2, activeArray.height)
        val maxLeft = (activeArray.right - cropW).coerceAtLeast(activeArray.left)
        val maxTop = (activeArray.bottom - cropH).coerceAtLeast(activeArray.top)
        val left = (activeArray.left + (activeArray.width - cropW) / 2).coerceIn(activeArray.left, maxLeft)
        val top = (activeArray.top + (activeArray.height - cropH) / 2).coerceIn(activeArray.top, maxTop)
        return SensorRect(
            left = left,
            top = top,
            right = (left + cropW).coerceIn(left + 2, activeArray.right),
            bottom = (top + cropH).coerceIn(top + 2, activeArray.bottom),
        )
    }
}

internal enum class FocalBarMode {
    /** Single rear lens -> compact single-lens capsule supporting slide-to-zoom (Architecture C). */
    SINGLE_LENS_DIGITAL,
    /** 2–3 rear lenses with ample row width -> standard 56.dp equal-width pills. */
    STANDARD,
    /** 4+ rear lenses or narrow screen (<= 370.dp) -> compact pills with horizontal scroll when needed. */
    COMPACT_SCROLLABLE,
}

internal data class FocalBarLayoutSpec(
    val mode: FocalBarMode,
    val itemWidthDp: Int,
    val itemSpacingDp: Int,
    val horizontalPaddingDp: Int,
    val fontSizeSp: Float,
    val scrollable: Boolean,
)

internal object FocalBarLayoutPolicy {
    fun compute(rearLensCount: Int, rowWidthDp: Float): FocalBarLayoutSpec {
        if (rearLensCount <= 1) {
            return FocalBarLayoutSpec(
                mode = FocalBarMode.SINGLE_LENS_DIGITAL,
                itemWidthDp = 64,
                itemSpacingDp = 0,
                horizontalPaddingDp = 8,
                fontSizeSp = 12.5f,
                scrollable = false,
            )
        }
        // Reserve non-compressible space for left EV pill (~56dp), right 原图 pill (~56dp),
        // outer padding (24dp) and symmetric center clearance (20dp).
        val maxCenterWidthDp = (rowWidthDp - 156f).coerceAtLeast(106f)
        val standardTotalDp = rearLensCount * 56 + (rearLensCount - 1) * 2 + 10
        val needsCompact = rearLensCount >= 4 || rowWidthDp <= 370f || standardTotalDp > maxCenterWidthDp
        return if (!needsCompact) {
            FocalBarLayoutSpec(
                mode = FocalBarMode.STANDARD,
                itemWidthDp = 56,
                itemSpacingDp = 2,
                horizontalPaddingDp = 5,
                fontSizeSp = 12.5f,
                scrollable = false,
            )
        } else {
            val compactItemW = if (rowWidthDp <= 365f) 46 else 48
            val compactTotalDp = rearLensCount * compactItemW + (rearLensCount - 1) * 2 + 8
            FocalBarLayoutSpec(
                mode = FocalBarMode.COMPACT_SCROLLABLE,
                itemWidthDp = compactItemW,
                itemSpacingDp = 2,
                horizontalPaddingDp = 4,
                fontSizeSp = 11.5f,
                scrollable = compactTotalDp > maxCenterWidthDp,
            )
        }
    }
}
