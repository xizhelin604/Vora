/*
 * Spektrafilm for Android — universal multi-cam continuous zoom engine. GPLv3.
 * Film modeling powered by spektrafilm.
 *
 * Pure-JVM mapping from continuous 35mm-equivalent focal length -> (physical lens index,
 * Camera2 hardware zoom ratio, residual digital crop ratio) adapting automatically across all
 * three Android multi-camera hardware architectures:
 *   - Architecture A (LOGICAL_SINGLE_STREAM): single logical multi-cam stream with wide
 *     CONTROL_ZOOM_RATIO_RANGE (< 1.0x ultrawide or seamless logical tele) — zero camera reopen.
 *   - Architecture B (PHYSICAL_MULTI_CAMERA): distinct physical rear camera IDs [L0, L1, ...]
 *     sorted by focal length, bridged seamlessly by in-lens digital zoom with ±5% cross-lens
 *     hysteresis and 180ms switch debounce to eliminate error=2 thrashing.
 *   - Architecture C (SINGLE_LENS_DIGITAL): single rear lens gracefully degrading to smooth
 *     digital zoom while keeping the zoom bar and classic street-focal tick marks intact.
 */
package com.spectrafilm.app.camera

import android.os.Build
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

internal enum class MultiCamZoomArchitecture {
    /** Architecture A: logical multi-cam single-stream seamless hardware zoom. */
    LOGICAL_SINGLE_STREAM,
    /** Architecture B: distinct physical rear camera IDs with continuous bridged segments. */
    PHYSICAL_MULTI_CAMERA,
    /** Architecture C: single exposed rear camera with smooth digital zoom degradation. */
    SINGLE_LENS_DIGITAL,
}

/**
 * Pure-JVM lens descriptor feeding [CameraZoomEngine] so all three architectures, boundary
 * clamps, and hysteresis transitions are exhaustively unit-testable on the JVM.
 */
internal data class ZoomLensDescriptor(
    val index: Int,
    val cameraId: String,
    val sessionKey: String,
    val openStrategy: LensOpenStrategy,
    val equiv35mmMm: Float,
    val logicalZoomRatio: Float = 1f,
    val zoomRatioMin: Float = 1f,
    val zoomRatioMax: Float = 1f,
    val maxDigitalZoom: Float = 1f,
    val supportsRaw: Boolean = true,
) {
    fun hwMinZoom(sdkInt: Int = Build.VERSION.SDK_INT): Float {
        if (openStrategy != LensOpenStrategy.LOGICAL_ZOOM) return 1f
        return if (sdkInt >= Build.VERSION_CODES.R) {
            zoomRatioMin.takeIf { it.isFinite() && it > 0.1f } ?: 1f
        } else {
            1f
        }
    }

    fun hwMaxZoom(sdkInt: Int = Build.VERSION.SDK_INT): Float {
        val minZoom = hwMinZoom(sdkInt)
        val raw = if (sdkInt >= Build.VERSION_CODES.R) {
            max(zoomRatioMax, maxDigitalZoom)
        } else {
            maxDigitalZoom
        }
        val valid = raw.takeIf { it.isFinite() && it >= 1f } ?: 1f
        return max(minZoom, valid)
    }

    companion object {
        fun fromLensInfo(index: Int, lens: CameraLensInfo): ZoomLensDescriptor = ZoomLensDescriptor(
            index = index,
            cameraId = lens.cameraId,
            sessionKey = lens.sessionKey,
            openStrategy = lens.openStrategy,
            equiv35mmMm = lens.equiv35mmMm,
            logicalZoomRatio = lens.logicalZoomRatio,
            zoomRatioMin = lens.zoomRatioRange.first,
            zoomRatioMax = lens.zoomRatioRange.second,
            maxDigitalZoom = lens.maxDigitalZoom,
            supportsRaw = lens.supportsRaw,
        )

        fun fromProbedSpec(index: Int, spec: ProbedLensSpec): ZoomLensDescriptor = ZoomLensDescriptor(
            index = index,
            cameraId = spec.cameraId,
            sessionKey = spec.sessionKey,
            openStrategy = spec.openStrategy,
            equiv35mmMm = spec.equiv35mmMm,
            logicalZoomRatio = spec.logicalZoomRatio,
            zoomRatioMin = spec.zoomRatioMin,
            zoomRatioMax = spec.zoomRatioMax,
            maxDigitalZoom = spec.maxDigitalZoom,
            supportsRaw = spec.supportsRaw,
        )
    }
}

internal data class ZoomLandmark(
    val equiv35mmMm: Float,
    val label: String,
    /** True when this landmark corresponds to a native optical / probed preset focal length. */
    val isPhysicalOptical: Boolean,
    /** Lens index in [ZoomPlan.lenses] if [isPhysicalOptical], else -1. */
    val physicalLensIndex: Int = -1,
)

internal data class ZoomPlan(
    val architecture: MultiCamZoomArchitecture,
    val lenses: List<ZoomLensDescriptor>,
    val minEquiv35mm: Float,
    val maxEquiv35mm: Float,
    /** Logical 1.0x base focal length (used by Architecture A). */
    val logicalBaseEquiv35mm: Float,
    val landmarks: List<ZoomLandmark>,
    val hysteresisFraction: Float = CameraZoomEngine.DEFAULT_HYSTERESIS_FRACTION,
    val downwardHysteresisFraction: Float = CameraZoomEngine.DEFAULT_DOWNWARD_HYSTERESIS_FRACTION,
    val crossLensDebounceMs: Long = CameraZoomEngine.DEFAULT_CROSS_LENS_DEBOUNCE_MS,
) {
    val supportsContinuousZoom: Boolean
        get() = lenses.isNotEmpty() && maxEquiv35mm > minEquiv35mm * 1.04f

    /** Maps a 35mm-equivalent focal length onto logarithmic slider progress `[0f, 1f]`. */
    fun focalToProgress(equiv35mm: Float): Float {
        if (maxEquiv35mm <= minEquiv35mm * 1.001f) return 0f
        val clamped = equiv35mm.coerceIn(minEquiv35mm, maxEquiv35mm)
        val lo = ln(minEquiv35mm.toDouble())
        val hi = ln(maxEquiv35mm.toDouble())
        return ((ln(clamped.toDouble()) - lo) / (hi - lo)).toFloat().coerceIn(0f, 1f)
    }

    /** Maps logarithmic slider progress `[0f, 1f]` back to 35mm-equivalent focal length. */
    fun progressToFocal(progress: Float): Float {
        if (maxEquiv35mm <= minEquiv35mm * 1.001f) return minEquiv35mm
        val p = progress.coerceIn(0f, 1f).toDouble()
        val lo = ln(minEquiv35mm.toDouble())
        val hi = ln(maxEquiv35mm.toDouble())
        return exp(lo + (hi - lo) * p).toFloat().coerceIn(minEquiv35mm, maxEquiv35mm)
    }
}

internal data class ZoomMappingResult(
    /** Target lens index inside [ZoomPlan.lenses]. */
    val targetLensIndex: Int,
    /** Hardware zoom ratio to send via CONTROL_ZOOM_RATIO (API 30+) or SCALER_CROP_REGION (API <= 29). */
    val hardwareZoomRatio: Float,
    /** Effective digital crop magnification on top of the active physical sensor (>= 1.0f). */
    val digitalCropRatio: Float,
    /** Achieved 35mm-equivalent focal length after hardware & quality clamping. */
    val resolvedEquiv35mm: Float,
    /** True when transitioning from [currentLensIndex] requires switching the active Camera2 device/session. */
    val requiresCameraSwitch: Boolean,
) {
    val resolvedEquiv35mmInt: Int get() = resolvedEquiv35mm.roundToInt().coerceAtLeast(1)
}

internal object CameraZoomEngine {
    /** Upward +5% hysteresis band when bridging upward into a longer physical lens. */
    const val DEFAULT_HYSTERESIS_FRACTION = 0.05f
    /** Tight downward 1.5% hysteresis band (98.5% native focal) so high-focal lenses never stick at 1.0x. */
    const val DEFAULT_DOWNWARD_HYSTERESIS_FRACTION = 0.015f
    /** Short debounce (135ms) before triggering a serialized close -> onClosed -> open physical lens switch. */
    const val DEFAULT_CROSS_LENS_DEBOUNCE_MS = 135L
    /** Quality-preserving digital zoom cap for the longest/sole lens segment (4.0x). */
    const val MAX_TOP_DIGITAL_ZOOM = 4.0f
    /** Maximum in-lens bridge digital zoom allowed to seamlessly reach the next physical lens (5.0x). */
    const val MAX_BRIDGE_DIGITAL_ZOOM = 5.0f
    /** Classic street / documentary 35mm-equivalent landmarks highlighted on the zoom ruler. */
    val CLASSIC_FOCALS_MM: List<Int> = listOf(24, 28, 35, 50, 85, 135)

    fun buildPlan(
        lenses: List<ZoomLensDescriptor>,
        sdkInt: Int = Build.VERSION.SDK_INT,
        hysteresisFraction: Float = DEFAULT_HYSTERESIS_FRACTION,
        downwardHysteresisFraction: Float = DEFAULT_DOWNWARD_HYSTERESIS_FRACTION,
        crossLensDebounceMs: Long = DEFAULT_CROSS_LENS_DEBOUNCE_MS,
    ): ZoomPlan {
        if (lenses.isEmpty()) {
            return ZoomPlan(
                architecture = MultiCamZoomArchitecture.SINGLE_LENS_DIGITAL,
                lenses = emptyList(),
                minEquiv35mm = 24f,
                maxEquiv35mm = 24f,
                logicalBaseEquiv35mm = 24f,
                landmarks = emptyList(),
                hysteresisFraction = hysteresisFraction,
                downwardHysteresisFraction = downwardHysteresisFraction,
                crossLensDebounceMs = crossLensDebounceMs,
            )
        }

        val allLogicalSingleSession = lenses.all { it.openStrategy == LensOpenStrategy.LOGICAL_ZOOM } &&
            lenses.map { it.sessionKey }.distinct().size == 1
        val soleWideLogical = lenses.size == 1 &&
            lenses[0].openStrategy == LensOpenStrategy.LOGICAL_ZOOM &&
            lenses[0].hwMinZoom(sdkInt) < 0.95f

        val architecture = when {
            allLogicalSingleSession || soleWideLogical -> MultiCamZoomArchitecture.LOGICAL_SINGLE_STREAM
            lenses.size >= 2 -> MultiCamZoomArchitecture.PHYSICAL_MULTI_CAMERA
            else -> MultiCamZoomArchitecture.SINGLE_LENS_DIGITAL
        }

        val logicalBaseEquiv = when (architecture) {
            MultiCamZoomArchitecture.LOGICAL_SINGLE_STREAM -> {
                val ref = lenses.first()
                val r = ref.logicalZoomRatio.takeIf { it.isFinite() && it > 0.1f } ?: 1f
                (ref.equiv35mmMm / r).coerceAtLeast(1f)
            }
            else -> lenses.first().equiv35mmMm.coerceAtLeast(1f)
        }

        val (minEquiv, maxEquiv) = when (architecture) {
            MultiCamZoomArchitecture.LOGICAL_SINGLE_STREAM -> {
                val ref = lenses.first()
                val hwMin = ref.hwMinZoom(sdkInt)
                val maxPresetRatio = lenses.maxOf { it.logicalZoomRatio.coerceAtLeast(1f) }
                // Allow seamless zoom up to min(hwMax, max(4.0x, maxPresetRatio * 4.0x)) capped reasonably at 12x.
                val qualityCapRatio = min(ref.hwMaxZoom(sdkInt), min(12.0f, max(MAX_TOP_DIGITAL_ZOOM, maxPresetRatio * MAX_TOP_DIGITAL_ZOOM)))
                val lo = (logicalBaseEquiv * hwMin).coerceAtLeast(1f)
                val hi = max(lo, logicalBaseEquiv * qualityCapRatio)
                lo to hi
            }
            MultiCamZoomArchitecture.PHYSICAL_MULTI_CAMERA -> {
                val first = lenses.first()
                val last = lenses.last()
                val lo = first.equiv35mmMm.coerceAtLeast(1f)
                val topCap = min(last.hwMaxZoom(sdkInt), MAX_TOP_DIGITAL_ZOOM)
                val hi = max(lo, last.equiv35mmMm * topCap)
                lo to hi
            }
            MultiCamZoomArchitecture.SINGLE_LENS_DIGITAL -> {
                val sole = lenses.first()
                val lo = sole.equiv35mmMm.coerceAtLeast(1f)
                val cap = min(sole.hwMaxZoom(sdkInt), MAX_TOP_DIGITAL_ZOOM)
                val hi = max(lo, sole.equiv35mmMm * cap)
                lo to hi
            }
        }

        val landmarks = buildLandmarks(
            lenses = lenses,
            minEquiv = minEquiv,
            maxEquiv = maxEquiv,
        )

        return ZoomPlan(
            architecture = architecture,
            lenses = lenses,
            minEquiv35mm = minEquiv,
            maxEquiv35mm = maxEquiv,
            logicalBaseEquiv35mm = logicalBaseEquiv,
            landmarks = landmarks,
            hysteresisFraction = hysteresisFraction.coerceIn(0f, 0.25f),
            downwardHysteresisFraction = downwardHysteresisFraction.coerceIn(0f, 0.25f),
            crossLensDebounceMs = crossLensDebounceMs.coerceAtLeast(0L),
        )
    }

    /**
     * Maps a requested continuous 35mm-equivalent focal length onto the exact active lens and
     * hardware zoom ratio according to [plan.architecture].
     *
     * When [applyHysteresis] is true (continuous scrubbing / pinch), Architecture B enforces the
     * symmetric ±[ZoomPlan.hysteresisFraction] dead-band around every physical lens transition
     * boundary to prevent rapid back-and-forth camera reopens. When [applyHysteresis] is false
     * (direct tap on a physical lens pill or explicit snap), the exact optical lens is chosen.
     */
    fun mapTargetFocal(
        plan: ZoomPlan,
        targetEquiv35mm: Float,
        currentLensIndex: Int,
        applyHysteresis: Boolean = true,
        sdkInt: Int = Build.VERSION.SDK_INT,
    ): ZoomMappingResult {
        if (plan.lenses.isEmpty()) {
            return ZoomMappingResult(
                targetLensIndex = 0,
                hardwareZoomRatio = 1f,
                digitalCropRatio = 1f,
                resolvedEquiv35mm = targetEquiv35mm.coerceAtLeast(1f),
                requiresCameraSwitch = false,
            )
        }

        val safeTarget = if (targetEquiv35mm.isFinite() && targetEquiv35mm > 0f) {
            targetEquiv35mm.coerceIn(plan.minEquiv35mm, plan.maxEquiv35mm)
        } else {
            plan.minEquiv35mm
        }
        val safeCur = currentLensIndex.coerceIn(0, plan.lenses.lastIndex)

        return when (plan.architecture) {
            MultiCamZoomArchitecture.LOGICAL_SINGLE_STREAM -> {
                val ref = plan.lenses[safeCur]
                val hwMin = ref.hwMinZoom(sdkInt)
                val maxAllowedRatio = (plan.maxEquiv35mm / plan.logicalBaseEquiv35mm).coerceAtLeast(hwMin)
                val hwMax = max(hwMin, min(ref.hwMaxZoom(sdkInt), maxAllowedRatio))
                val hwZoom = (safeTarget / plan.logicalBaseEquiv35mm).coerceIn(hwMin, hwMax)
                val achievedEquiv = plan.logicalBaseEquiv35mm * hwZoom
                // Highlight the nearest logical preset pill for UI feedback; never triggers camera reopen.
                val nearestIdx = plan.lenses.indices.minByOrNull { idx ->
                    abs(plan.lenses[idx].equiv35mmMm - achievedEquiv)
                } ?: safeCur
                val digitalCrop = if (hwZoom > 1.01f) hwZoom else 1f
                ZoomMappingResult(
                    targetLensIndex = nearestIdx,
                    hardwareZoomRatio = hwZoom,
                    digitalCropRatio = digitalCrop,
                    resolvedEquiv35mm = achievedEquiv,
                    requiresCameraSwitch = false,
                )
            }

            MultiCamZoomArchitecture.SINGLE_LENS_DIGITAL -> {
                val sole = plan.lenses[0]
                val maxZoom = max(1f, min(sole.hwMaxZoom(sdkInt), MAX_TOP_DIGITAL_ZOOM))
                val ratio = (safeTarget / sole.equiv35mmMm.coerceAtLeast(1f)).coerceIn(1f, maxZoom)
                val achievedEquiv = sole.equiv35mmMm * ratio
                ZoomMappingResult(
                    targetLensIndex = 0,
                    hardwareZoomRatio = ratio,
                    digitalCropRatio = if (ratio > 1.01f) ratio else 1f,
                    resolvedEquiv35mm = achievedEquiv,
                    requiresCameraSwitch = false,
                )
            }

            MultiCamZoomArchitecture.PHYSICAL_MULTI_CAMERA -> {
                val targetIdx = resolvePhysicalLensIndex(
                    plan = plan,
                    targetEquiv35mm = safeTarget,
                    currentLensIndex = safeCur,
                    applyHysteresis = applyHysteresis,
                    sdkInt = sdkInt,
                )
                val lens = plan.lenses[targetIdx]
                val isTopLens = targetIdx == plan.lenses.lastIndex
                val qualityCap = if (isTopLens) MAX_TOP_DIGITAL_ZOOM else MAX_BRIDGE_DIGITAL_ZOOM
                val maxZoom = max(1f, min(lens.hwMaxZoom(sdkInt), qualityCap))
                val ratio = (safeTarget / lens.equiv35mmMm.coerceAtLeast(1f)).coerceIn(1f, maxZoom)
                val achievedEquiv = lens.equiv35mmMm * ratio
                ZoomMappingResult(
                    targetLensIndex = targetIdx,
                    hardwareZoomRatio = ratio,
                    digitalCropRatio = if (ratio > 1.01f) ratio else 1f,
                    resolvedEquiv35mm = achievedEquiv,
                    requiresCameraSwitch = targetIdx != safeCur,
                )
            }
        }
    }

    /**
     * Direct snap to a physical/preset lens at its native optical 1.0x framing (no hysteresis).
     */
    fun snapToLens(
        plan: ZoomPlan,
        lensIndex: Int,
        currentLensIndex: Int,
        sdkInt: Int = Build.VERSION.SDK_INT,
    ): ZoomMappingResult {
        if (plan.lenses.isEmpty()) {
            return mapTargetFocal(plan, 24f, 0, applyHysteresis = false, sdkInt = sdkInt)
        }
        val idx = lensIndex.coerceIn(0, plan.lenses.lastIndex)
        val lens = plan.lenses[idx]
        val hwZoom = if (plan.architecture == MultiCamZoomArchitecture.LOGICAL_SINGLE_STREAM) {
            lens.logicalZoomRatio.coerceIn(lens.hwMinZoom(sdkInt), lens.hwMaxZoom(sdkInt))
        } else {
            1f
        }
        return ZoomMappingResult(
            targetLensIndex = idx,
            hardwareZoomRatio = hwZoom,
            digitalCropRatio = 1f,
            resolvedEquiv35mm = lens.equiv35mmMm,
            requiresCameraSwitch = plan.architecture == MultiCamZoomArchitecture.PHYSICAL_MULTI_CAMERA &&
                idx != currentLensIndex,
        )
    }

    /**
     * Finds the nearest landmark within [toleranceFraction] of [equiv35mm], used for light
     * haptic ticks when scrubbing across optical & classic documentary focal lengths.
     */
    fun findCrossedLandmark(
        plan: ZoomPlan,
        prevEquiv35mm: Float,
        nextEquiv35mm: Float,
    ): ZoomLandmark? {
        if (plan.landmarks.isEmpty() || abs(nextEquiv35mm - prevEquiv35mm) < 0.05f) return null
        val lo = min(prevEquiv35mm, nextEquiv35mm)
        val hi = max(prevEquiv35mm, nextEquiv35mm)
        return plan.landmarks.firstOrNull { lm ->
            lm.equiv35mmMm in lo..hi && abs(lm.equiv35mmMm - prevEquiv35mm) > 0.05f
        }
    }

    private fun resolvePhysicalLensIndex(
        plan: ZoomPlan,
        targetEquiv35mm: Float,
        currentLensIndex: Int,
        applyHysteresis: Boolean,
        sdkInt: Int,
    ): Int {
        val lenses = plan.lenses
        if (!applyHysteresis) {
            var chosen = 0
            for (i in 1..lenses.lastIndex) {
                if (targetEquiv35mm + 0.05f >= lenses[i].equiv35mmMm) {
                    chosen = i
                } else {
                    break
                }
            }
            return chosen
        }

        val h = plan.hysteresisFraction
        var idx = currentLensIndex.coerceIn(0, lenses.lastIndex)

        // Stepping upward toward longer telephoto lenses requires crossing boundary * (1 + h),
        // unless the current lens hits its hardware/quality digital zoom ceiling first.
        while (idx < lenses.lastIndex) {
            val cur = lenses[idx]
            val next = lenses[idx + 1]
            val curReach = cur.equiv35mmMm * min(cur.hwMaxZoom(sdkInt), MAX_BRIDGE_DIGITAL_ZOOM)
            val upThreshold = min(next.equiv35mmMm * (1f + h), curReach)
            if (targetEquiv35mm >= upThreshold - 1e-3f) {
                idx++
            } else {
                break
            }
        }

        // Stepping downward toward wider lenses uses a tight downward hysteresis (~98.5% native
        // focal) because the current physical lens cannot optically zoom below 1.0x.
        val downH = plan.downwardHysteresisFraction
        while (idx > 0) {
            val cur = lenses[idx]
            val downThreshold = cur.equiv35mmMm * (1f - downH)
            if (targetEquiv35mm <= downThreshold + 1e-3f) {
                idx--
            } else {
                break
            }
        }

        return idx
    }

    private fun buildLandmarks(
        lenses: List<ZoomLensDescriptor>,
        minEquiv: Float,
        maxEquiv: Float,
    ): List<ZoomLandmark> {
        val result = mutableListOf<ZoomLandmark>()
        // 1. Add all native physical/probed optical focal lengths first (highest priority).
        lenses.forEachIndexed { idx, lens ->
            if (lens.equiv35mmMm in (minEquiv - 0.5f)..(maxEquiv + 0.5f)) {
                val rounded = lens.equiv35mmMm.roundToInt().coerceAtLeast(1)
                result.add(
                    ZoomLandmark(
                        equiv35mmMm = lens.equiv35mmMm,
                        label = "${rounded}mm",
                        isPhysicalOptical = true,
                        physicalLensIndex = idx,
                    ),
                )
            }
        }
        // 2. Add classic documentary focal lengths that sit inside the range and do not crowd a physical lens.
        for (classic in CLASSIC_FOCALS_MM) {
            val f = classic.toFloat()
            if (f < minEquiv * 1.02f || f > maxEquiv * 0.99f) continue
            val crowdsExisting = result.any { existing ->
                abs(existing.equiv35mmMm - f) / max(existing.equiv35mmMm, f) < 0.08f
            }
            if (!crowdsExisting) {
                result.add(
                    ZoomLandmark(
                        equiv35mmMm = f,
                        label = "${classic}mm",
                        isPhysicalOptical = false,
                        physicalLensIndex = -1,
                    ),
                )
            }
        }
        return result.sortedBy { it.equiv35mmMm }
    }
}

/**
 * Pure-JVM timestamp-driven debounce tracker for Architecture B cross-physical-lens switches.
 * Prevents rapid scrubbing back and forth across a lens boundary from firing overlapping
 * Camera2 open/close cycles while ensuring a deliberate cross-lens scrub commits promptly
 * after [debounceMs] (default 180ms) or immediately on finger release.
 */
internal class CrossLensSwitchDebouncer(
    val debounceMs: Long = CameraZoomEngine.DEFAULT_CROSS_LENS_DEBOUNCE_MS,
) {
    private var pendingLensIndex: Int? = null
    private var pendingSinceMs: Long = 0L

    /**
     * Records the latest desired lens index at [nowMs].
     * Returns the lens index to commit right now, or null while still debouncing or unchanged.
     */
    fun update(activeLensIndex: Int, desiredLensIndex: Int, nowMs: Long): Int? {
        if (desiredLensIndex == activeLensIndex) {
            clear()
            return null
        }
        if (pendingLensIndex != desiredLensIndex) {
            pendingLensIndex = desiredLensIndex
            pendingSinceMs = nowMs
            return if (debounceMs <= 0L) {
                clear()
                desiredLensIndex
            } else {
                null
            }
        }
        return if (nowMs - pendingSinceMs >= debounceMs) {
            clear()
            desiredLensIndex
        } else {
            null
        }
    }

    /** Immediately flushes any pending cross-lens switch (e.g. when the user lifts their finger). */
    fun flushOnRelease(activeLensIndex: Int): Int? {
        val target = pendingLensIndex
        clear()
        return target?.takeIf { it != activeLensIndex }
    }

    fun pendingTarget(): Int? = pendingLensIndex

    fun clear() {
        pendingLensIndex = null
        pendingSinceMs = 0L
    }
}
