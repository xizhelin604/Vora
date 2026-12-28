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
import kotlin.math.max
import kotlin.math.min

internal data class AutoExposureDecision(
    val enableAutoExposure: Boolean,
    val effectiveMeteredEv: Float,
)

internal data class NormalizationStats(
    val autoWbTemp: Float,
    val autoWbTint: Float,
    val meteredEv: Float,
    val highlightGuardEv: Float,
    val elapsedMs: Long,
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

    /**
     * Fast (~5ms) strided prepass to compute per-photo Auto-WB and 99.5th-percentile luma.
     * When [isMonochrome] is true (e.g. Tri-X 400 B&W), WB/Tint are locked at 0 while still
     * collecting `p995Luma` for highlight-guard exposure protection.
     */
    fun computeAutoWb(
        linearImage: LinearImage,
        baseWbTemp: Float = GrainDefaultLook.BASE_WB_TEMP,
        baseWbTint: Float = GrainDefaultLook.BASE_WB_TINT,
        isMonochrome: Boolean = false,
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
        val finalEv = (baseEv + cleanCalib.exposureOffsetEv).coerceIn(-2.0f, 2.0f)
        state.exposureCompensationEv = finalEv
        state.baselineExposureEv = finalEv
        state.autoNormExposureEv = 0f

        val elapsedMs = (System.nanoTime() - startedNs) / 1_000_000L
        return NormalizedLookResult(
            params = state,
            stats = NormalizationStats(
                autoWbTemp = if (isBw) 0f else wb.autoWbTemp,
                autoWbTint = if (isBw) 0f else wb.autoWbTint,
                meteredEv = aeDecision.effectiveMeteredEv,
                highlightGuardEv = highlightGuardEv,
                elapsedMs = elapsedMs,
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
    ): NormalizedLookResult {
        val t0 = System.nanoTime()
        val wb = computeAutoWb(
            linearImage = linearImage,
            baseWbTemp = selection.baseWbTemp,
            baseWbTint = selection.baseWbTint,
            isMonochrome = selection.isMonochrome,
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
