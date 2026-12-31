/*
 * Spektrafilm for Android — per-photo auto exposure & white balance normalizer. GPLv3.
 * Film modeling powered by spektrafilm.
 *
 * Pre-engine normalization applied once per newly captured or imported photo so that every frame
 * enters the spectral film pipeline with a consistent, clean exposure and white balance baseline,
 * while preserving scene atmosphere and storing the result + Baseline Offset v1 anchors in the
 * photo's non-destructive sidecar recipe so user dial adjustments layer predictably on top.
 *
 * Never touches engine/spektra-core/cpp; runs purely on the decoded linear ProPhoto LinearImage
 * and calls the engine's read-only metering API [SpektraEngine.meterExposureEv].
 */
package com.spectrafilm.app

import com.spectrafilm.engine.LinearImage
import com.spectrafilm.engine.SpektraEngine
import java.nio.ByteOrder
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min

internal data class AutoExposureDecision(
    val enableAutoExposure: Boolean,
    val effectiveMeteredEv: Float,
)

internal data class HighContrastMeteringStats(
    val cwMeanLuma: Float,
    val cwGeoLumaClip90: Float,
    val p50Luma: Float,
    val p95Luma: Float,
    val p995Luma: Float,
)

internal data class NormalizationStats(
    val autoWbTemp: Float,
    val autoWbTint: Float,
    val meteredEv: Float,
    val highlightGuardEv: Float,
    val elapsedMs: Long,
    val highContrastLiftEv: Float = 0f,
)

internal data class NormalizedLookResult(
    val params: ParamsState,
    val stats: NormalizationStats,
)

internal data class AutoWbPrepass(
    val autoWbTemp: Float,
    val autoWbTint: Float,
    val totalWbTemp: Float,
    val totalWbTint: Float,
    val p995Luma: Float,
)

internal object AutoNormalizer {

    // Damping keeps natural scene warmth (golden hour, tungsten cafe) while removing harsh
    // cross-lens color casts and fluorescent green spikes.
    private const val WB_DAMPING = 0.60f
    private const val MAX_AUTO_TEMP = 35f
    private const val MAX_AUTO_TINT = 25f
    private const val TARGET_SAMPLE_EDGE = 192
    private const val LN2 = 0.6931471805599453
    private const val HIGH_CONTRAST_SKEW_THRESHOLD_EV = 1.50f
    private const val HIGH_CONTRAST_LIFT_SLOPE = 0.45f
    private const val HIGH_CONTRAST_MAX_LIFT_EV = 0.85f
    private const val SHOULDER_TARGET_P95_LUMA = 1.35f
    private const val NATURAL_MAX_P50_LUMA = 0.14f

    /**
     * Fast (~5ms) strided prepass to compute per-photo Auto-WB and 99.5th-percentile luma.
     * - When [isMonochrome] is true (e.g. Tri-X 400 B&W), WB/Tint are locked at 0.
     * - When [trustAsShotWb] is true (camera-captured or imported RAW with `WhiteBalance.AS_SHOT`
     *   and a valid DNG `AsShotNeutral` tag), gray-world Auto-WB is bypassed (`autoWbTemp = 0f`,
     *   `autoWbTint = 0f`) so warm indoor / sunset scenes are never pulled cold-cyan, preserving
     *   `AsShotNeutral` plus the preset's own `[baseWbTemp]/[baseWbTint]`.
     */
    fun computeAutoWb(
        linearImage: LinearImage,
        baseWbTemp: Float = GrainDefaultLook.BASE_WB_TEMP,
        baseWbTint: Float = GrainDefaultLook.BASE_WB_TINT,
        isMonochrome: Boolean = false,
        trustAsShotWb: Boolean = false,
    ): AutoWbPrepass {
        val sample = sampleLinearStats(linearImage)
        if (isMonochrome) {
            return AutoWbPrepass(
                autoWbTemp = 0f,
                autoWbTint = 0f,
                totalWbTemp = 0f,
                totalWbTint = 0f,
                p995Luma = sample.p995Luma,
            )
        }
        if (trustAsShotWb) {
            return AutoWbPrepass(
                autoWbTemp = 0f,
                autoWbTint = 0f,
                totalWbTemp = baseWbTemp.coerceIn(-100f, 100f),
                totalWbTint = baseWbTint.coerceIn(-100f, 100f),
                p995Luma = sample.p995Luma,
            )
        }
        val (autoTemp, autoTint) = if (sample.weightSum > 1e-4) {
            val meanR = (sample.sumR / sample.weightSum).toFloat()
            val meanG = (sample.sumG / sample.weightSum).toFloat()
            val meanB = (sample.sumB / sample.weightSum).toFloat()
            val (rawTemp, rawTint) = CreativeWhiteBalance.solveNeutral(meanR, meanG, meanB)
            val dampedTemp = (rawTemp * WB_DAMPING).coerceIn(-MAX_AUTO_TEMP, MAX_AUTO_TEMP)
            val dampedTint = (rawTint * WB_DAMPING).coerceIn(-MAX_AUTO_TINT, MAX_AUTO_TINT)
            dampedTemp to dampedTint
        } else {
            0f to 0f
        }
        return AutoWbPrepass(
            autoWbTemp = autoTemp,
            autoWbTint = autoTint,
            totalWbTemp = (autoTemp + baseWbTemp).coerceIn(-100f, 100f),
            totalWbTint = (autoTint + baseWbTint).coerceIn(-100f, 100f),
            p995Luma = sample.p995Luma,
        )
    }

    /**
     * Finalize the normalized Baseline Offset v1 film look by metering (for RAW only, and strictly
     * without injecting negative EV underexposure) on the already WB-corrected [postWbLinearImage].
     *
     * Pure single-frame camera metering contract:
     *   - JPG frames are already exposed by the device Camera2 AE + user manual EV dial, so
     *     secondary engine auto-exposure is strictly disabled (`autoExposure = false`, `meteredEv = 0`).
     *   - RAW frames only lift genuinely dark linear sensor data (`rawMeteredEv > 0`); bright-sky
     *     or high-contrast scenes where middle-grey metering would return negative EV NEVER trigger
     *     automatic underexposure (`autoExposure = false`, `meteredEv = 0`).
     *   - No hidden negative highlight-guard EV is ever injected (`highlightGuardEv = 0`,
     *     `autoNormExposureEv = 0`); highlights roll off naturally through each film stock's shoulder.
     */
    fun buildNormalizedGrainLookFromPostWb(
        engine: SpektraEngine,
        postWbLinearImage: LinearImage,
        wb: AutoWbPrepass,
        startedNs: Long = System.nanoTime(),
        selection: GrainFilmSelection = GrainFilmLibrary.defaultSelection(),
        lensCalibration: LensCalibrationOffset = LensCalibrationOffset.ZERO,
        isRaw: Boolean = true,
    ): NormalizedLookResult {
        val state = GrainFilmLibrary.createParamsState(selection)
        val isBw = selection.isMonochrome
        val cleanCalib = lensCalibration.clamped()
        val finalWbTemp = if (isBw) 0f else wb.totalWbTemp
        val finalWbTint = if (isBw) 0f else wb.totalWbTint

        state.lensCalibExposureEv = cleanCalib.exposureOffsetEv
        state.lensCalibWbTemp = if (isBw) 0f else cleanCalib.tempOffset
        state.lensCalibWbTint = if (isBw) 0f else cleanCalib.tintOffset

        state.creativeWbTemp = finalWbTemp
        state.creativeWbTint = finalWbTint
        state.baselineWbTemp = finalWbTemp
        state.baselineWbTint = finalWbTint
        state.autoNormWbTemp = if (isBw) 0f else wb.autoWbTemp
        state.autoNormWbTint = if (isBw) 0f else wb.autoWbTint

        val rawMeteredEv = if (isRaw) {
            runCatching {
                val meterParams = if (selection.isRicohNegative) {
                    RicohNegativePipeline.neutralDevelopParams(state)
                } else {
                    state.toParams()
                }
                engine.meterExposureEv(postWbLinearImage, meterParams).toFloat()
            }.getOrDefault(0f)
        } else {
            0f
        }
        val aeDecision = resolveAutoExposureDecision(isRaw = isRaw, rawMeteredEv = rawMeteredEv)
        state.autoExposure = aeDecision.enableAutoExposure

        val baseEv = selection.baseExposureEv
        val highlightGuardEv = 0f
        val highContrastLiftEv = if (isRaw) {
            val meterStats = sampleHighContrastMeteringStats(postWbLinearImage)
            computeHighContrastShadowLiftEv(
                stats = meterStats,
                effectiveEngineEv = aeDecision.effectiveMeteredEv,
                baseEv = baseEv + cleanCalib.exposureOffsetEv,
            )
        } else {
            0f
        }
        val finalEv = (baseEv + highContrastLiftEv + cleanCalib.exposureOffsetEv).coerceIn(-2.0f, 2.0f)
        state.exposureCompensationEv = finalEv
        state.baselineExposureEv = finalEv
        state.autoNormExposureEv = highContrastLiftEv

        val elapsedMs = (System.nanoTime() - startedNs) / 1_000_000L
        return NormalizedLookResult(
            params = state,
            stats = NormalizationStats(
                autoWbTemp = if (isBw) 0f else wb.autoWbTemp,
                autoWbTint = if (isBw) 0f else wb.autoWbTint,
                meteredEv = aeDecision.effectiveMeteredEv,
                highlightGuardEv = highlightGuardEv,
                elapsedMs = elapsedMs,
                highContrastLiftEv = highContrastLiftEv,
            ),
        )
    }

    /**
     * Compute per-photo Auto-WB + WYSIWYG exposure normalization on [linearImage] and return a
     * ready Baseline Offset v1 [ParamsState].
     */
    fun buildNormalizedGrainLook(
        engine: SpektraEngine,
        linearImage: LinearImage,
        selection: GrainFilmSelection = GrainFilmLibrary.defaultSelection(),
        isRaw: Boolean = true,
        trustAsShotWb: Boolean = false,
    ): NormalizedLookResult {
        val t0 = System.nanoTime()
        val wb = computeAutoWb(
            linearImage = linearImage,
            baseWbTemp = selection.baseWbTemp,
            baseWbTint = selection.baseWbTint,
            isMonochrome = selection.isMonochrome,
            trustAsShotWb = trustAsShotWb,
        )
        return buildNormalizedGrainLookFromPostWb(
            engine = engine,
            postWbLinearImage = linearImage,
            wb = wb,
            startedNs = t0,
            selection = selection,
            isRaw = isRaw,
        )
    }

    /**
     * Pure JVM-testable high-contrast shadow-lift calibration run AFTER GainMap + BaselineExposure.
     *
     * The engine's `center_weighted` linear arithmetic mean is pulled up by bright skies (top 10%
     * luminance), under-exposing shadowed foregrounds on dusk / backlit RAW scenes. Comparing the
     * arithmetic mean against the p90-clipped center-weighted geometric mean measures this skew:
     *   - Normal / balanced scenes (`skewEv <= 1.5 EV`) receive 0 EV lift (natural film contrast).
     *   - High-contrast scenes (`skewEv > 1.5 EV`) receive a gentle lift (`<= +0.85 EV`) bounded by:
     *       1. Highlight shoulder headroom (`projected p95 <= 1.35`) so skies never clip flat white.
     *       2. Midtone ceiling (`projected p50 <= 0.14`) so indoor / dim scenes never wash out grey.
     */
    internal fun computeHighContrastShadowLiftEv(
        stats: HighContrastMeteringStats,
        effectiveEngineEv: Float,
        baseEv: Float,
    ): Float {
        if (!stats.cwMeanLuma.isFinite() || !stats.cwGeoLumaClip90.isFinite() ||
            stats.cwMeanLuma <= 1e-6f || stats.cwGeoLumaClip90 <= 1e-6f
        ) {
            return 0f
        }
        val skewEv = (ln(stats.cwMeanLuma.toDouble() / stats.cwGeoLumaClip90.toDouble()) / LN2).toFloat()
        if (!skewEv.isFinite() || skewEv <= HIGH_CONTRAST_SKEW_THRESHOLD_EV) return 0f

        val rawLift = ((skewEv - HIGH_CONTRAST_SKEW_THRESHOLD_EV) * HIGH_CONTRAST_LIFT_SLOPE)
            .coerceIn(0f, HIGH_CONTRAST_MAX_LIFT_EV)
        val baseTotalEv = effectiveEngineEv + baseEv

        val headroomP95 = if (stats.p95Luma > 1e-5f) {
            ((ln(SHOULDER_TARGET_P95_LUMA.toDouble() / stats.p95Luma.toDouble()) / LN2).toFloat() - baseTotalEv)
                .coerceAtLeast(0f)
        } else {
            HIGH_CONTRAST_MAX_LIFT_EV
        }
        val headroomP50 = if (stats.p50Luma > 1e-5f) {
            ((ln(NATURAL_MAX_P50_LUMA.toDouble() / stats.p50Luma.toDouble()) / LN2).toFloat() - baseTotalEv)
                .coerceAtLeast(0f)
        } else {
            HIGH_CONTRAST_MAX_LIFT_EV
        }
        return min(rawLift, min(headroomP95, headroomP50)).coerceIn(0f, HIGH_CONTRAST_MAX_LIFT_EV)
    }

    internal fun sampleHighContrastMeteringStats(image: LinearImage): HighContrastMeteringStats {
        val w = image.width
        val h = image.height
        val step = max(1, max(w, h) / TARGET_SAMPLE_EDGE)
        val maxSamples = ((w / step) + 1) * ((h / step) + 1)
        val lumas = FloatArray(maxSamples)
        val weights = FloatArray(maxSamples)
        var count = 0
        var cwSum = 0.0
        var cwWeightSum = 0.0

        image.acquireDataLease().use { lease ->
            val fb = lease.data.order(ByteOrder.nativeOrder()).asFloatBuffer()
            val rowStride = w * 3
            val rowBuf = FloatArray(rowStride)
            val invHalfW = 2.0 / max(1, w - 1).toDouble()
            val invHalfH = 2.0 / max(1, h - 1).toDouble()
            var y = 0
            while (y < h) {
                fb.position(y * rowStride)
                fb.get(rowBuf, 0, rowStride)
                val ny = y * invHalfH - 1.0
                val ny2 = ny * ny
                var x = 0
                while (x < w) {
                    val idx = x * 3
                    val r = rowBuf[idx]
                    val g = rowBuf[idx + 1]
                    val b = rowBuf[idx + 2]
                    if (r.isFinite() && g.isFinite() && b.isFinite()) {
                        val luma = max(0f, 0.28804f * r + 0.71187f * g + 0.00009f * b)
                        val nx = x * invHalfW - 1.0
                        val cw = exp(-2.0 * (nx * nx + ny2))
                        cwSum += luma * cw
                        cwWeightSum += cw
                        if (count < maxSamples) {
                            lumas[count] = luma
                            weights[count] = cw.toFloat()
                            count++
                        }
                    }
                    x += step
                }
                y += step
            }
        }
        if (count < 8 || cwWeightSum <= 1e-6) {
            return HighContrastMeteringStats(0f, 0f, 0f, 0f, 0f)
        }
        val sorted = lumas.copyOf(count)
        sorted.sort()
        val p50 = sorted[((count - 1) * 0.50f).toInt().coerceIn(0, count - 1)]
        val p90 = sorted[((count - 1) * 0.90f).toInt().coerceIn(0, count - 1)]
        val p95 = sorted[((count - 1) * 0.95f).toInt().coerceIn(0, count - 1)]
        val p995 = sorted[((count - 1) * 0.995f).toInt().coerceIn(0, count - 1)]

        val clipCeil = max(p90, 0.01f)
        var logSum = 0.0
        var logWeightSum = 0.0
        for (i in 0 until count) {
            val l = lumas[i]
            if (l > 1e-4f && l <= clipCeil) {
                val cw = weights[i].toDouble()
                logSum += ln(l.toDouble()) * cw
                logWeightSum += cw
            }
        }
        val cwMean = (cwSum / cwWeightSum).toFloat()
        val cwGeo = if (logWeightSum > 1e-6) exp(logSum / logWeightSum).toFloat() else p50
        return HighContrastMeteringStats(
            cwMeanLuma = cwMean,
            cwGeoLumaClip90 = cwGeo,
            p50Luma = p50,
            p95Luma = p95,
            p995Luma = p995,
        )
    }

    /**
     * Pure JVM-testable auto-exposure gate:
     *   - JPG (`!isRaw`): never runs secondary auto-exposure (`enableAutoExposure = false`, `0f`),
     *     preserving device Camera2 AE + manual EV dial WYSIWYG.
     *   - RAW (`isRaw`): only lifts genuinely under-lit linear RAW frames (`rawMeteredEv > 0f`);
     *     never injects negative EV underexposure on bright-sky / high-contrast scenes.
     */
    internal fun resolveAutoExposureDecision(
        isRaw: Boolean,
        rawMeteredEv: Float,
    ): AutoExposureDecision {
        if (!isRaw) return AutoExposureDecision(enableAutoExposure = false, effectiveMeteredEv = 0f)
        if (!rawMeteredEv.isFinite() || rawMeteredEv <= 0f) {
            return AutoExposureDecision(enableAutoExposure = false, effectiveMeteredEv = 0f)
        }
        return AutoExposureDecision(enableAutoExposure = true, effectiveMeteredEv = rawMeteredEv)
    }

    /**
     * Legacy highlight-guard entry point kept strictly neutral (`0f`): bright skies and high-key
     * scenes rely on Camera2 metering + film shoulder roll-off without hidden negative EV backoff.
     */
    internal fun computeHighlightGuardEv(p995Luma: Float, plannedEv: Float): Float = 0f

    private data class LinearSampleStats(
        val sumR: Double,
        val sumG: Double,
        val sumB: Double,
        val weightSum: Double,
        val p995Luma: Float,
    )

    /**
     * Single-pass strided sampling over [image] (linear ProPhoto RGB):
     * - Rejects dark sensor noise (< 0.005) and clipped highlights (> 0.92).
     * - Downweights strongly saturated regions so large blue skies / foliage / sunsets do not
     *   drag white balance into muddy grey.
     * - Collects luminance histogram for 99.5th-percentile highlight protection.
     */
    private fun sampleLinearStats(image: LinearImage): LinearSampleStats {
        val w = image.width
        val h = image.height
        val step = max(1, max(w, h) / TARGET_SAMPLE_EDGE)
        val lumaList = FloatArray(((w / step) + 1) * ((h / step) + 1))
        var lumaCount = 0

        var sumR = 0.0
        var sumG = 0.0
        var sumB = 0.0
        var weightSum = 0.0

        image.acquireDataLease().use { lease ->
            val fb = lease.data.order(ByteOrder.nativeOrder()).asFloatBuffer()
            val rowStride = w * 3
            val rowBuf = FloatArray(rowStride)
            var y = 0
            while (y < h) {
                fb.position(y * rowStride)
                fb.get(rowBuf, 0, rowStride)
                var x = 0
                while (x < w) {
                    val idx = x * 3
                    val r = rowBuf[idx]
                    val g = rowBuf[idx + 1]
                    val b = rowBuf[idx + 2]
                    if (r.isFinite() && g.isFinite() && b.isFinite()) {
                        val hi = max(r, max(g, b))
                        val lo = min(r, min(g, b))
                        val luma = 0.28804f * r + 0.71187f * g + 0.00009f * b
                        if (lumaCount < lumaList.size && luma > 0f) {
                            lumaList[lumaCount++] = luma
                        }
                        if (hi in 0.005f..0.92f && lo >= 0f) {
                            val sat = (hi - lo) / (hi + 1e-5f)
                            // Strong weight for near-neutrals, smooth decay for vivid colors.
                            val weight = exp((-sat * 3.6f).toDouble()) * (0.25 + 0.75 * luma.coerceIn(0f, 1f))
                            sumR += r * weight
                            sumG += g * weight
                            sumB += b * weight
                            weightSum += weight
                        }
                    }
                    x += step
                }
                y += step
            }
        }

        val p995 = if (lumaCount > 8) {
            val trimmed = lumaList.copyOf(lumaCount)
            trimmed.sort()
            trimmed[((lumaCount - 1) * 0.995f).toInt().coerceIn(0, lumaCount - 1)]
        } else {
            0f
        }

        return LinearSampleStats(sumR, sumG, sumB, weightSum, p995)
    }
}
