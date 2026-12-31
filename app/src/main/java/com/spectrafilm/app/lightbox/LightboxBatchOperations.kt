/*
 * Spektrafilm for Android — Lightbox multi-select batch operations (edit, export, delete). GPLv3.
 * Film modeling powered by spektrafilm.
 *
 * Core non-destructive batch management for the Vora Lightbox:
 *   1. [LightboxBatchSidecarEditor]: batch-applies presets, full-library film/paper stocks,
 *      optional aspect ratio overrides, first-photo recipe sync, or grading resets to selected
 *      Sidecar JSONs while strictly preserving per-photo hardware capture metadata
 *      (`highlightProtectionEv`, lens calibration offsets, original camera EXIF/optical metadata,
 *      RAW decode parameters, manual rotation, and original source path/timestamp).
 *   2. [executeSerialBatchExport] & [LightboxBatchExportController]: strictly serial, single-flight
 *      full-resolution export to `Pictures/Vora` (`VORA_` prefix) with immediate Bitmap / native
 *      buffer release between frames, coroutine + native cancellation, and per-frame fault isolation.
 *   3. [LightboxBatchDeleter]: IO-thread permanent deletion removing original negatives (app-owned
 *      RAW/JPEG), Sidecar JSONs, full-res render caches, and all hashed thumbnail caches cleanly.
 */
package com.spectrafilm.app.lightbox

import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import com.spectrafilm.app.AppSettings
import com.spectrafilm.app.ColorGrade
import com.spectrafilm.app.ColorManagement
import com.spectrafilm.app.Diag
import com.spectrafilm.app.EXPORT_MAX_EDGE_PX
import com.spectrafilm.app.EngineHolder
import com.spectrafilm.app.ExportFormat
import com.spectrafilm.app.ExportNameTokens
import com.spectrafilm.app.ExportOptions
import com.spectrafilm.app.ExportPhaseSnapshot
import com.spectrafilm.app.ExportSize
import com.spectrafilm.app.ExportSourceDegradedException
import com.spectrafilm.app.ExportTerminalOutcome
import com.spectrafilm.app.ExportWorkRuntime
import com.spectrafilm.app.FilmBorderGeometry
import com.spectrafilm.app.FrameCaptions
import com.spectrafilm.app.FrameSpec
import com.spectrafilm.app.GrainAspectOrientation
import com.spectrafilm.app.GrainAspectRatio
import com.spectrafilm.app.GrainDefaultLook
import com.spectrafilm.app.GrainFilmLibrary
import com.spectrafilm.app.GrainFilmSelection
import com.spectrafilm.app.GrainScaleNormalizer
import com.spectrafilm.app.HALF_DECODE_EDGE_THRESHOLD
import com.spectrafilm.app.NegativeRenderRoute
import com.spectrafilm.app.OutputEncoder
import com.spectrafilm.app.ParamsState
import com.spectrafilm.app.Presets
import com.spectrafilm.app.ProcessDispatchers
import com.spectrafilm.app.Recipes
import com.spectrafilm.app.RicohNegativeGrade
import com.spectrafilm.app.RicohNegativePipeline
import com.spectrafilm.app.SilverPrint
import com.spectrafilm.app.SourceCameraMetadata
import com.spectrafilm.app.SourceDecodeRequest
import com.spectrafilm.app.SourceKind
import com.spectrafilm.app.SourceRotation
import com.spectrafilm.app.StockCatalog
import com.spectrafilm.app.VoraExportFramePrefs
import com.spectrafilm.app.appContainer
import com.spectrafilm.app.attachRenderedGainmap
import com.spectrafilm.app.batchExportBaseName
import com.spectrafilm.app.camera.CameraDevelopQueue
import com.spectrafilm.app.camera.CaptureFilmRoll
import com.spectrafilm.app.camera.CapturedPhotoRecord
import com.spectrafilm.app.captureSceneTapForGainmap
import com.spectrafilm.app.decodeSourceRequest
import com.spectrafilm.app.editor.GrainDialModel
import com.spectrafilm.app.masks.LocalAdjustment
import com.spectrafilm.app.masks.MaskCompositor
import com.spectrafilm.app.readSourceExif
import com.spectrafilm.app.releaseGpuAfterFullResRender
import com.spectrafilm.app.runCancellableNative
import com.spectrafilm.app.saveSimResultAsPng16
import com.spectrafilm.app.saveSimResultAsTiff
import com.spectrafilm.app.saveToGallery
import com.spectrafilm.app.simResultToBitmapGraded
import com.spectrafilm.app.withSkinFoundOn
import com.spectrafilm.engine.AppRenderOutcome
import com.spectrafilm.engine.RenderKind
import com.spectrafilm.engine.SimResult
import com.spectrafilm.engine.SpektraEngine
import com.spectrafilm.libraw.WhiteBalance
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

// ---------------------------------------------------------------------------
// 1. Batch non-destructive Sidecar editing (strict hardware metadata guard)
// ---------------------------------------------------------------------------

internal sealed interface LightboxBatchEditAction {
    /** Apply one of the 4 quick presets (or a full-library [GrainFilmSelection]) + optional aspect override. */
    data class ApplySelection(
        val selection: GrainFilmSelection,
        val aspectOverride: GrainAspectRatio? = null,
    ) : LightboxBatchEditAction

    /** Apply only an explicit film-gate aspect ratio change without altering color grading. */
    data class ApplyAspectOnly(
        val aspectRatio: GrainAspectRatio,
    ) : LightboxBatchEditAction

    /** Sync the first selected photo's creative recipe (preset/film/grain/EV/WB/Tint/HL/Skin) to the rest. */
    data class SyncFromFirst(
        val aspectOverride: GrainAspectRatio? = null,
    ) : LightboxBatchEditAction

    /** Reset selected photos' creative grading parameters back to Vora's initial default state. */
    data object ResetToDefault : LightboxBatchEditAction
}

/**
 * Snapshot of per-photo hardware, capture, and framing metadata that batch editing MUST NEVER
 * overwrite (except `aspectRatio` / `aspectOrientation` / `crop` when the user explicitly selects
 * a concrete target aspect ratio).
 */
internal data class PreservedHardwareMetadata(
    val lensCalibExposureEv: Float,
    val lensCalibWbTemp: Float,
    val lensCalibWbTint: Float,
    val sourceCameraMetadata: SourceCameraMetadata,
    val autoNormExposureEv: Float,
    val autoNormWbTemp: Float,
    val autoNormWbTint: Float,
    val rawWhiteBalance: WhiteBalance,
    val rawTemperature: Float,
    val rawTint: Float,
    val rawHotPixels: Boolean,
    val rawChromaNoise: Float,
    val crop: Boolean,
    val cropCenter: Pair<Float, Float>,
    val cropSize: Pair<Float, Float>,
    val straightenDegrees: Float,
    val aspectRatio: String,
    val aspectOrientation: String,
    val localAdjustments: List<LocalAdjustment>,
)

internal object LightboxBatchSidecarEditor {

    internal fun captureHardwareMetadata(state: ParamsState): PreservedHardwareMetadata =
        PreservedHardwareMetadata(
            lensCalibExposureEv = state.lensCalibExposureEv,
            lensCalibWbTemp = state.lensCalibWbTemp,
            lensCalibWbTint = state.lensCalibWbTint,
            sourceCameraMetadata = state.sourceCameraMetadata,
            autoNormExposureEv = state.autoNormExposureEv,
            autoNormWbTemp = state.autoNormWbTemp,
            autoNormWbTint = state.autoNormWbTint,
            rawWhiteBalance = state.rawWhiteBalance,
            rawTemperature = state.rawTemperature,
            rawTint = state.rawTint,
            rawHotPixels = state.rawHotPixels,
            rawChromaNoise = state.rawChromaNoise,
            crop = state.crop,
            cropCenter = state.cropCenter,
            cropSize = state.cropSize,
            straightenDegrees = state.straightenDegrees,
            aspectRatio = state.aspectRatio,
            aspectOrientation = state.aspectOrientation,
            localAdjustments = state.localAdjustments.toList(),
        )

    internal fun restoreHardwareMetadata(
        target: ParamsState,
        hw: PreservedHardwareMetadata,
        aspectOverride: GrainAspectRatio?,
    ) {
        // Hardware & capture calibration metadata: ALWAYS preserved verbatim.
        target.lensCalibExposureEv = hw.lensCalibExposureEv
        target.lensCalibWbTemp = hw.lensCalibWbTemp
        target.lensCalibWbTint = hw.lensCalibWbTint
        target.sourceCameraMetadata = hw.sourceCameraMetadata
        target.rawWhiteBalance = hw.rawWhiteBalance
        target.rawTemperature = hw.rawTemperature
        target.rawTint = hw.rawTint
        target.rawHotPixels = hw.rawHotPixels
        target.rawChromaNoise = hw.rawChromaNoise
        target.straightenDegrees = hw.straightenDegrees
        target.localAdjustments = hw.localAdjustments

        // Framing: preserve original unless the user explicitly requested a concrete aspect gate.
        if (aspectOverride != null) {
            target.aspectRatio = aspectOverride.id
            target.aspectOrientation = GrainAspectOrientation.DEFAULT_ID
            target.crop = false
            target.cropCenter = 0.5f to 0.5f
            target.cropSize = 0.1f to 0.1f
        } else {
            target.aspectRatio = hw.aspectRatio
            target.aspectOrientation = hw.aspectOrientation
            target.crop = hw.crop
            target.cropCenter = hw.cropCenter
            target.cropSize = hw.cropSize
        }
    }

    /**
     * Batch-apply [selection] (quick preset or full-library film/paper pairing) onto [target],
     * clearing stray Pro-mode look overrides while strictly preserving [target]'s hardware
     * metadata, per-photo auto-normalization, and (unless [aspectOverride] is non-null) framing.
     */
    internal fun applySelectionToState(
        target: ParamsState,
        selection: GrainFilmSelection,
        aspectOverride: GrainAspectRatio? = null,
    ) {
        val hw = captureHardwareMetadata(target)
        clearAuxiliaryCreativeOverrides(target)
        // Ensure target carries its own auto-norm & lens-calib offsets before applyPresetToEditor anchors them.
        target.autoNormExposureEv = hw.autoNormExposureEv
        target.autoNormWbTemp = hw.autoNormWbTemp
        target.autoNormWbTint = hw.autoNormWbTint
        target.lensCalibExposureEv = hw.lensCalibExposureEv
        target.lensCalibWbTemp = hw.lensCalibWbTemp
        target.lensCalibWbTint = hw.lensCalibWbTint
        if (target.baselineVersion < GrainDefaultLook.BASELINE_VERSION) {
            target.baselineVersion = GrainDefaultLook.BASELINE_VERSION
        }
        GrainFilmLibrary.applyPresetToEditor(target, selection)
        // Preserve per-photo autoNorm even when temporarily switching to monochrome so switching
        // back to colour later does not lose the negative's metered white-balance baseline.
        target.autoNormExposureEv = hw.autoNormExposureEv
        target.autoNormWbTemp = hw.autoNormWbTemp
        target.autoNormWbTint = hw.autoNormWbTint
        restoreHardwareMetadata(target, hw, aspectOverride)
    }

    /** Apply only an explicit aspect-ratio override without changing any colour/grading fields. */
    internal fun applyAspectOverrideToState(
        target: ParamsState,
        aspectRatio: GrainAspectRatio,
    ) {
        val hw = captureHardwareMetadata(target)
        restoreHardwareMetadata(target, hw, aspectOverride = aspectRatio)
    }

    /**
     * Sync creative grading parameters from [source] (the first selected negative) onto [target],
     * carrying over preset, film/paper, grain, exposure, WB, Tint, highlights, skin tone, and
     * creative look tweaks while strictly preserving [target]'s own hardware capture metadata
     * (`highlightProtectionEv`, `lensCalib*`, `sourceCameraMetadata`, RAW decode, masks, rotation)
     * and per-photo framing (unless [aspectOverride] is explicitly provided).
     */
    internal fun syncCreativeLookFromSource(
        source: ParamsState,
        target: ParamsState,
        aspectOverride: GrainAspectRatio? = null,
    ) {
        val hw = captureHardwareMetadata(target)
        val isBw = SilverPrint.isSilverFilm(source.filmProfile)

        // 1. Film / paper / preset identity
        target.filmProfile = source.filmProfile
        target.printProfile = source.printProfile
        target.scanFilm = source.scanFilm
        target.paperGrade = source.paperGrade
        target.lastColourPrint = null
        target.grainPresetId = source.grainPresetId
        val baseVersion = com.spectrafilm.app.CameraBaseRender.VERSION
        if (target.baselineVersion != baseVersion) {
            target.baselineVersion = if (source.baselineVersion == baseVersion) GrainDefaultLook.BASELINE_VERSION
                else source.baselineVersion
        }
        target.presetVersion = source.presetVersion

        // 2. Creative look & colour-grade controls
        target.balanceToFilmStock = source.balanceToFilmStock
        target.contrast = source.contrast
        target.saturation = source.saturation
        target.vibrance = source.vibrance
        target.gamutCompress = source.gamutCompress
        target.vignette = source.vignette

        // 3. Camera/enlarger/preflash/scanner/output creative fields
        if (source.baselineVersion != baseVersion && target.baselineVersion != baseVersion) {
            target.autoExposure = source.autoExposure
        }
        target.autoExposureMethod = source.autoExposureMethod
        target.filmFormatMm = source.filmFormatMm
        target.cameraLensBlurUm = source.cameraLensBlurUm
        target.cameraDiffusionState.loadFrom(source.cameraDiffusionState.toParams())
        target.sceneLatitudeActive = source.sceneLatitudeActive
        target.sceneLatitudeHighlightKnee = source.sceneLatitudeHighlightKnee
        target.sceneLatitudeHighlightRoom = source.sceneLatitudeHighlightRoom
        target.sceneLatitudeShadowKnee = source.sceneLatitudeShadowKnee
        target.sceneLatitudeShadowRoom = source.sceneLatitudeShadowRoom
        target.sceneLatitudeRolloff = source.sceneLatitudeRolloff
        target.sceneLatitudeMaxLift = source.sceneLatitudeMaxLift
        target.dateStampActive = source.dateStampActive
        target.dateStampText = source.dateStampText
        target.dateStampCorner = source.dateStampCorner
        target.dateStampHeight = source.dateStampHeight
        target.dateStampMargin = source.dateStampMargin
        target.dateStampExposureEv = source.dateStampExposureEv
        target.dateStampColor = source.dateStampColor

        target.printIlluminant = source.printIlluminant
        target.printExposure = source.printExposure
        target.printExposureCompensation = source.printExposureCompensation
        target.printYFilterShift = source.printYFilterShift
        target.printMFilterShift = source.printMFilterShift
        target.enlargerLensBlur = source.enlargerLensBlur
        target.printDiffusionState.loadFrom(source.printDiffusionState.toParams())

        target.preflashExposure = source.preflashExposure
        target.preflashYFilterShift = source.preflashYFilterShift
        target.preflashMFilterShift = source.preflashMFilterShift

        target.scanLensBlur = source.scanLensBlur
        target.scanWhiteCorrection = source.scanWhiteCorrection
        target.scanWhiteLevel = source.scanWhiteLevel
        target.scanBlackCorrection = source.scanBlackCorrection
        target.scanBlackLevel = source.scanBlackLevel
        target.scanUnsharpMask = source.scanUnsharpMask

        target.outputColorSpace = source.outputColorSpace
        target.savingCctfEncoding = source.savingCctfEncoding
        target.outputGamutCompress = source.outputGamutCompress
        target.inputGamutCompress = source.inputGamutCompress

        // 4. Grain / Halation / Couplers / Glare / Curves / ContrastMask
        target.grainActive = source.grainActive
        target.grainSublayersActive = source.grainSublayersActive
        target.grainParticleAreaUm2 = source.grainParticleAreaUm2
        target.grainParticleScale = source.grainParticleScale
        target.grainParticleScaleLayers = source.grainParticleScaleLayers
        target.grainDensityMin = source.grainDensityMin
        target.grainUniformity = source.grainUniformity
        target.grainBlur = source.grainBlur
        target.grainBlurDyeCloudsUm = source.grainBlurDyeCloudsUm
        target.grainMicroStructure = source.grainMicroStructure
        target.grainNSubLayers = source.grainNSubLayers

        target.halationActive = source.halationActive
        target.halScatterAmount = source.halScatterAmount
        target.halScatterSpatialScale = source.halScatterSpatialScale
        target.halHalationAmount = source.halHalationAmount
        target.halHalationSpatialScale = source.halHalationSpatialScale
        target.halBoostEv = source.halBoostEv
        target.halProtectEv = source.halProtectEv
        target.halBoostRange = source.halBoostRange
        target.halScatterCoreUm = source.halScatterCoreUm
        target.halScatterTailUm = source.halScatterTailUm
        target.halScatterTailWeightPct = source.halScatterTailWeightPct
        target.halHalationStrengthPct = source.halHalationStrengthPct
        target.halFirstSigmaUm = source.halFirstSigmaUm
        target.halNBounces = source.halNBounces
        target.halBounceDecay = source.halBounceDecay
        target.halRenormalize = source.halRenormalize

        target.couplersActive = source.couplersActive
        target.couplersAmount = source.couplersAmount
        target.couplersInhibitionSamelayer = source.couplersInhibitionSamelayer
        target.couplersInhibitionInterlayer = source.couplersInhibitionInterlayer
        target.couplersGammaSamelayer = source.couplersGammaSamelayer
        target.couplersGammaRtoGb = source.couplersGammaRtoGb
        target.couplersGammaGtoRb = source.couplersGammaGtoRb
        target.couplersGammaBtoRg = source.couplersGammaBtoRg
        target.couplersDiffusionSizeUm = source.couplersDiffusionSizeUm
        target.couplersDiffusionTailUm = source.couplersDiffusionTailUm
        target.couplersDiffusionTailWeight = source.couplersDiffusionTailWeight

        target.glareActive = source.glareActive
        target.glarePercent = source.glarePercent
        target.glareRoughness = source.glareRoughness
        target.glareBlur = source.glareBlur

        target.filmGammaFactor = source.filmGammaFactor
        target.printGammaFactor = source.printGammaFactor

        target.morphActive = source.morphActive
        target.morphGammaFactor = source.morphGammaFactor
        target.morphGammaFactorFast = source.morphGammaFactorFast
        target.morphGammaFactorSlow = source.morphGammaFactorSlow
        target.morphGammaFactorRed = source.morphGammaFactorRed
        target.morphGammaFactorGreen = source.morphGammaFactorGreen
        target.morphGammaFactorBlue = source.morphGammaFactorBlue
        target.morphDeveloperExhaustion = source.morphDeveloperExhaustion

        target.contrastMaskActive = source.contrastMaskActive
        target.contrastMaskHighlights = source.contrastMaskHighlights
        target.contrastMaskShadows = source.contrastMaskShadows
        target.contrastMaskCore = source.contrastMaskCore
        target.contrastMaskScale = source.contrastMaskScale

        target.toneCurveActive = source.toneCurveActive
        target.toneCurveMaster = source.toneCurveMaster.toList()
        target.toneCurveRed = source.toneCurveRed.toList()
        target.toneCurveGreen = source.toneCurveGreen.toList()
        target.toneCurveBlue = source.toneCurveBlue.toList()

        // 5. Exposure / WB / Tint / Highlights / Skin Tone — preserve target's per-lens calibration
        //    and per-photo auto-normalization while matching source's preset baseline + user dial delta.
        target.autoNormExposureEv = hw.autoNormExposureEv
        target.autoNormWbTemp = hw.autoNormWbTemp
        target.autoNormWbTint = hw.autoNormWbTint
        if (source.baselineVersion >= GrainDefaultLook.BASELINE_VERSION) {
            val srcPresetBaseEv = source.baselineExposureEv - source.autoNormExposureEv - source.lensCalibExposureEv
            val srcUiEv = source.exposureCompensationEv - source.baselineExposureEv
            val dstBaseEv = (hw.autoNormExposureEv + srcPresetBaseEv + hw.lensCalibExposureEv).coerceIn(-2.0f, 2.0f)
            target.baselineExposureEv = dstBaseEv
            target.exposureCompensationEv = (dstBaseEv + srcUiEv).coerceIn(-3.0f, 3.0f)

            if (isBw) {
                target.baselineWbTemp = 0f
                target.baselineWbTint = 0f
                target.baselineSkinTone = 0f
                target.creativeWbTemp = 0f
                target.creativeWbTint = 0f
                target.skinTone = 0f
            } else {
                val srcPresetBaseWb = source.baselineWbTemp - source.autoNormWbTemp - source.lensCalibWbTemp
                val srcUiWb = source.creativeWbTemp - source.baselineWbTemp
                val dstBaseWb = (hw.autoNormWbTemp + srcPresetBaseWb + hw.lensCalibWbTemp).coerceIn(-100f, 100f)
                target.baselineWbTemp = dstBaseWb
                target.creativeWbTemp = (dstBaseWb + srcUiWb).coerceIn(-100f, 100f)

                val srcPresetBaseTint = source.baselineWbTint - source.autoNormWbTint - source.lensCalibWbTint
                val srcUiTint = source.creativeWbTint - source.baselineWbTint
                val dstBaseTint = (hw.autoNormWbTint + srcPresetBaseTint + hw.lensCalibWbTint).coerceIn(-100f, 100f)
                target.baselineWbTint = dstBaseTint
                target.creativeWbTint = (dstBaseTint + srcUiTint).coerceIn(-100f, 100f)

                target.baselineSkinTone = source.baselineSkinTone
                target.skinTone = source.skinTone.coerceIn(-100f, 100f)
            }
            target.baselineHighlights = source.baselineHighlights
        } else {
            target.baselineExposureEv = 0f
            target.baselineWbTemp = 0f
            target.baselineWbTint = 0f
            target.baselineHighlights = 0f
            target.baselineSkinTone = 0f
            target.exposureCompensationEv = source.exposureCompensationEv.coerceIn(-3.0f, 3.0f)
            target.creativeWbTemp = if (isBw) 0f else source.creativeWbTemp.coerceIn(-100f, 100f)
            target.creativeWbTint = if (isBw) 0f else source.creativeWbTint.coerceIn(-100f, 100f)
            target.skinTone = if (isBw) 0f else source.skinTone.coerceIn(-100f, 100f)
        }

        target.gpuEngine = true
        target.gpuExport = true

        // 6. Unconditionally restore target's hardware metadata & framing guard.
        restoreHardwareMetadata(target, hw, aspectOverride)
    }

    /**
     * Reset all creative grading parameters of [target] back to Vora's initial default state
     * ("Clear", Baseline Offset v1, all 5 single dials at 0, grain 15%) while strictly preserving
     * per-photo hardware metadata (`highlightProtectionEv`, `lensCalib*`, `sourceCameraMetadata`,
     * `autoNorm*`, RAW decode settings, and framing).
     */
    internal fun resetCreativeLookToDefault(target: ParamsState) {
        val hw = captureHardwareMetadata(target)
        val fresh = GrainDefaultLook.createParamsState()
        Presets.decode(Presets.encode(fresh), target)
        // Re-apply per-photo auto-normalization + lens calibration onto the default Clear preset anchor
        // so the photo restores cleanly to its initial developed working point (all 5 dials = 0).
        target.autoNormExposureEv = hw.autoNormExposureEv
        target.autoNormWbTemp = hw.autoNormWbTemp
        target.autoNormWbTint = hw.autoNormWbTint
        target.lensCalibExposureEv = hw.lensCalibExposureEv
        target.lensCalibWbTemp = hw.lensCalibWbTemp
        target.lensCalibWbTint = hw.lensCalibWbTint
        GrainFilmLibrary.applyPresetToEditor(target, GrainFilmLibrary.defaultSelection())
        target.autoNormExposureEv = hw.autoNormExposureEv
        target.autoNormWbTemp = hw.autoNormWbTemp
        target.autoNormWbTint = hw.autoNormWbTint
        restoreHardwareMetadata(target, hw, aspectOverride = null)
    }

    private fun clearAuxiliaryCreativeOverrides(target: ParamsState) {
        target.balanceToFilmStock = false
        target.contrast = 0f
        target.saturation = 0f
        target.vibrance = 0f
        target.gamutCompress = 0f
        target.vignette = 0f
        target.presetVersion = 0
        target.toneCurveActive = false
        target.toneCurveMaster = emptyList()
        target.toneCurveRed = emptyList()
        target.toneCurveGreen = emptyList()
        target.toneCurveBlue = emptyList()
        target.contrastMaskActive = false
        target.contrastMaskHighlights = 0f
        target.contrastMaskShadows = 0f
        target.morphActive = false
        target.glareActive = false
        target.sceneLatitudeActive = false
        target.printExposure = 1f
        target.printIlluminant = "TH-KG3"
        target.enlargerLensBlur = 0f
        target.cameraLensBlurUm = 0f
    }

    /**
     * Persists the batch edit across [records] on [Dispatchers.IO], updates film-roll metadata
     * without touching capture hardware fields, and enqueues sequential low-concurrency background
     * thumbnail refreshes for every affected frame.
     */
    suspend fun applyToRecords(
        context: Context,
        records: List<CapturedPhotoRecord>,
        action: LightboxBatchEditAction,
    ): Int = withContext(Dispatchers.IO) {
        if (records.isEmpty()) return@withContext 0
        val app = context.applicationContext
        CaptureFilmRoll.ensureLoaded(app)

        // When syncing from the first selected photo, load its complete Sidecar state first.
        val sourceState: ParamsState? = if (action is LightboxBatchEditAction.SyncFromFirst) {
            loadStateForRecord(app, records.first()).first
        } else {
            null
        }
        val targetRecords = if (action is LightboxBatchEditAction.SyncFromFirst) {
            records.drop(1)
        } else {
            records
        }
        if (targetRecords.isEmpty()) return@withContext 0

        val updatedIds = ArrayList<String>(targetRecords.size)
        for (record in targetRecords) {
            val uri = runCatching { Uri.parse(record.sourceUri) }.getOrNull() ?: continue
            val recipeKey = Recipes.keyFor(uri) ?: continue
            val (state, rotationDeg, sourceName) = loadStateForRecord(app, record)

            when (action) {
                is LightboxBatchEditAction.ApplySelection ->
                    applySelectionToState(state, action.selection, action.aspectOverride)
                is LightboxBatchEditAction.ApplyAspectOnly ->
                    applyAspectOverrideToState(state, action.aspectRatio)
                is LightboxBatchEditAction.SyncFromFirst ->
                    syncCreativeLookFromSource(
                        source = requireNotNull(sourceState),
                        target = state,
                        aspectOverride = action.aspectOverride,
                    )
                LightboxBatchEditAction.ResetToDefault ->
                    resetCreativeLookToDefault(state)
            }

            val paramsJson = Presets.toJsonString(state)
            val saved = Recipes.saveJson(
                ctx = app,
                key = recipeKey,
                paramsJson = paramsJson,
                sourceName = sourceName,
                rotationDegrees = rotationDeg,
            )
            if (!saved) continue

            val newLabel = GrainFilmLibrary.shortDisplayName(
                app,
                state.filmProfile,
                state.printProfile,
                state.scanFilm,
                state.grainPresetId,
            )
            val newAspect = GrainAspectRatio.sanitize(state.aspectRatio)
            // Update only creative display metadata and clear renderConfigHash so the low-concurrency
            // thumbnail queue recognizes the frame as stale and refreshes its preview bitmap.
            CaptureFilmRoll.updateById(app, record.id) { cur ->
                cur.copy(
                    filmDisplayName = newLabel,
                    aspectRatio = newAspect,
                    renderConfigHash = "",
                    revision = cur.revision + 1L,
                )
            }
            updatedIds.add(record.id)
        }

        if (updatedIds.isNotEmpty()) {
            CameraDevelopQueue.refreshThumbnailsForIds(app, updatedIds)
        }
        updatedIds.size
    }

    internal fun loadStateForRecord(
        app: Context,
        record: CapturedPhotoRecord,
    ): Triple<ParamsState, Int, String> {
        val uri = runCatching { Uri.parse(record.sourceUri) }.getOrNull()
        val key = Recipes.keyFor(uri)
        val doc = Recipes.peek(app, key)
        val state = GrainDefaultLook.createParamsState()
        if (doc != null) {
            Presets.decode(doc.params, state)
            GrainDefaultLook.upgradeLegacyAiry400V1IfNeeded(state)
            GrainDefaultLook.upgradeV1PrintCompensationIfNeeded(state)
        } else {
            state.aspectRatio = GrainAspectRatio.sanitize(record.aspectRatio)
        }
        state.gpuEngine = true
        state.gpuExport = true
        val rotationDeg = doc?.manualRotationDeg ?: 0
        val sourceName = doc?.sourceName?.takeIf { it.isNotBlank() } ?: record.sourceName
        return Triple(state, rotationDeg, sourceName)
    }
}

// ---------------------------------------------------------------------------
// 2. Strictly serial, OOM-safe, cancellable Lightbox batch export
// ---------------------------------------------------------------------------

internal data class LightboxBatchExportProgress(
    val total: Int,
    /** 1-based position of the frame currently exporting ("正在导出 X / N"). */
    val currentIndex: Int,
    val succeededCount: Int,
    val failedCount: Int,
    val currentName: String,
    val finished: Boolean = false,
    val cancelled: Boolean = false,
) {
    val fraction: Float
        get() = if (total <= 0) 0f else ((succeededCount + failedCount).toFloat() / total).coerceIn(0f, 1f)
}

internal data class LightboxBatchExportOutcome(
    val total: Int,
    val succeededCount: Int,
    val failedCount: Int,
    val cancelled: Boolean,
)

/**
 * Pure, JVM-testable strictly serial batch export runner.
 *
 * Guarantees:
 *   - Runs [exportOne] one item at a time in exact selection order (zero parallel decode/OOM risk).
 *   - Checks coroutine cancellation before each frame and propagates clean cancel termination
 *     while accurately reporting already-completed count.
 *   - Isolates per-frame failures (corrupt file, missing grant, decode error) so one bad frame
 *     is skipped and counted in [LightboxBatchExportOutcome.failedCount] without aborting the batch.
 */
internal suspend fun executeSerialBatchExport(
    records: List<CapturedPhotoRecord>,
    onProgress: (LightboxBatchExportProgress) -> Unit,
    exportOne: suspend (record: CapturedPhotoRecord, index: Int, total: Int) -> Unit,
): LightboxBatchExportOutcome {
    val total = records.size
    if (total == 0) {
        return LightboxBatchExportOutcome(total = 0, succeededCount = 0, failedCount = 0, cancelled = false)
    }
    var succeeded = 0
    var failed = 0
    var cancelled = false
    try {
        for ((index, record) in records.withIndex()) {
            currentCoroutineContext().ensureActive()
            onProgress(
                LightboxBatchExportProgress(
                    total = total,
                    currentIndex = index + 1,
                    succeededCount = succeeded,
                    failedCount = failed,
                    currentName = record.sourceName,
                    finished = false,
                    cancelled = false,
                ),
            )
            try {
                exportOne(record, index, total)
                succeeded++
            } catch (cancel: CancellationException) {
                cancelled = true
                throw cancel
            } catch (err: Throwable) {
                failed++
                Diag.w("LightboxBatchExport frame ${index + 1}/$total (${record.sourceName}) failed: ${err.message}")
            }
        }
    } catch (cancel: CancellationException) {
        cancelled = true
        onProgress(
            LightboxBatchExportProgress(
                total = total,
                currentIndex = (succeeded + failed).coerceIn(1, total),
                succeededCount = succeeded,
                failedCount = failed,
                currentName = "",
                finished = true,
                cancelled = true,
            ),
        )
        return LightboxBatchExportOutcome(
            total = total,
            succeededCount = succeeded,
            failedCount = failed,
            cancelled = true,
        )
    }

    onProgress(
        LightboxBatchExportProgress(
            total = total,
            currentIndex = total,
            succeededCount = succeeded,
            failedCount = failed,
            currentName = "",
            finished = true,
            cancelled = false,
        ),
    )
    return LightboxBatchExportOutcome(
        total = total,
        succeededCount = succeeded,
        failedCount = failed,
        cancelled = false,
    )
}

internal enum class LightboxBatchExportStart { STARTED, BUSY, EMPTY }

/**
 * Process-owned coordinator for Lightbox multi-select exports. Executes inside [ExportWorkRuntime]
 * so it is single-flight with Editor/Library exports, backed by the foreground service, and
 * releases GPU + native + Bitmap memory strictly between frames.
 */
internal object LightboxBatchExportController {
    private val _progress = MutableStateFlow<LightboxBatchExportProgress?>(null)
    val progress: StateFlow<LightboxBatchExportProgress?> = _progress.asStateFlow()

    @Volatile private var activeRunId: Long? = null

    fun start(
        context: Context,
        records: List<CapturedPhotoRecord>,
        frameSpec: FrameSpec? = null,
        watermarkConfig: com.spectrafilm.app.watermark.WatermarkConfig? = null,
    ): LightboxBatchExportStart {
        if (records.isEmpty()) return LightboxBatchExportStart.EMPTY
        val app = context.applicationContext
        val settings = AppSettings.from(app)
        val resolvedWatermark = watermarkConfig ?: if (frameSpec == null) {
            VoraExportFramePrefs.readLastWatermark(settings)
        } else {
            com.spectrafilm.app.watermark.WatermarkConfig.NONE
        }
        val resolvedFrame = if (!resolvedWatermark.isNone) {
            FrameSpec.NONE
        } else {
            frameSpec ?: FrameSpec.NONE
        }
        if (watermarkConfig != null) {
            VoraExportFramePrefs.saveLastWatermark(settings, watermarkConfig)
        } else if (frameSpec != null) {
            VoraExportFramePrefs.saveLastFrame(settings, frameSpec)
        }
        val format = if (settings.exportFormat == ExportFormat.SCENE_LINEAR_TIFF) {
            ExportFormat.JPEG
        } else {
            settings.exportFormat
        }
        val effectiveQuality = if (!resolvedWatermark.isNone) {
            maxOf(settings.exportQuality, 95)
        } else {
            settings.exportQuality
        }
        val options = ExportOptions(
            format = format,
            jpegQuality = effectiveQuality,
            size = ExportSize.FULL,
            customLongEdge = 0,
            customName = "",
            border = resolvedFrame.style,
            frame = resolvedFrame.look,
            watermark = resolvedWatermark,
        )
        val keepGps = settings.exportKeepGps
        val startedAtMs = System.currentTimeMillis()
        val batchStamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date(startedAtMs))

        val runId = ExportWorkRuntime.launch(app, format, startedAtMs) {
            _progress.value = LightboxBatchExportProgress(
                total = records.size,
                currentIndex = 1,
                succeededCount = 0,
                failedCount = 0,
                currentName = records.first().sourceName,
                finished = false,
                cancelled = false,
            )
            val engine: SpektraEngine = try {
                withContext(ProcessDispatchers.io) { EngineHolder.get(app) }
            } catch (cancel: CancellationException) {
                _progress.value = LightboxBatchExportProgress(
                    total = records.size,
                    currentIndex = 1,
                    succeededCount = 0,
                    failedCount = 0,
                    currentName = "",
                    finished = true,
                    cancelled = true,
                )
                throw cancel
            } catch (err: Throwable) {
                _progress.value = LightboxBatchExportProgress(
                    total = records.size,
                    currentIndex = 1,
                    succeededCount = 0,
                    failedCount = records.size,
                    currentName = "",
                    finished = true,
                    cancelled = false,
                )
                return@launch ExportTerminalOutcome.Failure(
                    format = format,
                    renderId = 0L,
                    elapsedMs = System.currentTimeMillis() - startedAtMs,
                    cause = err,
                )
            }

            val outcome = executeSerialBatchExport(
                records = records,
                onProgress = { p -> _progress.value = p },
                exportOne = { record, index, total ->
                    try {
                        exportSingleRecordFullRes(
                            app = app,
                            engine = engine,
                            record = record,
                            options = options,
                            keepGps = keepGps,
                            batchStamp = batchStamp,
                            index = index,
                            total = total,
                        )
                    } finally {
                        // Release full-res GPU buffers immediately after each photo to prevent OOM.
                        releaseGpuAfterFullResRender("lightbox batch export")
                    }
                },
            )

            val elapsed = System.currentTimeMillis() - startedAtMs
            when {
                outcome.cancelled -> ExportTerminalOutcome.Cancelled(
                    format = format,
                    renderId = 0L,
                    elapsedMs = elapsed,
                )
                outcome.succeededCount == 0 && outcome.failedCount > 0 -> ExportTerminalOutcome.Failure(
                    format = format,
                    renderId = 0L,
                    elapsedMs = elapsed,
                    cause = IllegalStateException("lightbox batch export: all ${outcome.failedCount} failed"),
                )
                else -> ExportTerminalOutcome.Success(
                    format = format,
                    renderId = 0L,
                    bitmap = null,
                    totalMs = elapsed,
                    phases = ExportPhaseSnapshot(0L, 0L, 0L, 0L, 0L, 0L),
                )
            }
        } ?: return LightboxBatchExportStart.BUSY

        activeRunId = runId
        return LightboxBatchExportStart.STARTED
    }

    fun cancel() {
        val runId = activeRunId ?: return
        ExportWorkRuntime.cancel(runId)
    }

    fun acknowledgeFinished() {
        if (_progress.value?.finished == true) {
            _progress.value = null
            activeRunId = null
        }
    }

    private suspend fun exportSingleRecordFullRes(
        app: Context,
        engine: SpektraEngine,
        record: CapturedPhotoRecord,
        options: ExportOptions,
        keepGps: Boolean,
        batchStamp: String,
        index: Int,
        total: Int,
    ) {
        val io = ProcessDispatchers.io
        val uri = Uri.parse(record.sourceUri)
        val (state, rotationDeg, _) = withContext(io) {
            LightboxBatchSidecarEditor.loadStateForRecord(app, record)
        }
        val descriptor = options.outputDescriptor(
            state.outputColorSpace,
            state.savingCctfEncoding,
            Build.VERSION.SDK_INT,
        ).also { ColorManagement.requireIccBytes(app, it) }

        val baseParams = if (descriptor.engineColorSpace == null) {
            state.toParams()
        } else {
            descriptor.applyTo(state.toParams())
        }
        val cctf = descriptor.engineCctfEncoding ?: false
        val counter = (index + 1).toString().padStart(total.toString().length.coerceAtLeast(2), '0')
        val displayName = if (total <= 1) {
            "VORA_$batchStamp"
        } else {
            "VORA_${batchStamp}_$counter"
        }

        val isOriginal = GrainFilmLibrary.isOriginalLook(state)
        val isNegative = RicohNegativePipeline.isNegativeLook(state)
        val negRoute = RicohNegativePipeline.routeFor(state, isRaw = record.isRaw)
        val negConfig = if (isNegative) RicohNegativePipeline.buildGradeConfig(state) else null
        val stripEdgeLabel = GrainFilmLibrary.exportStripEdgeLabel(state.grainPresetId)
        val (preWbTemp, preWbTint) = RicohNegativePipeline.preEngineCreativeWb(state, record.isRaw)
        val decodeRequest = SourceDecodeRequest(
            context = app,
            uri = uri,
            kind = if (record.isRaw) SourceKind.RAW else SourceKind.PHOTO,
            authorizationRequired = false,
            rawWhiteBalance = state.rawWhiteBalance,
            rawTemperature = state.rawTemperature,
            rawTint = state.rawTint,
            rotation = SourceRotation.fromDegrees(rotationDeg),
            creativeTemp = preWbTemp,
            creativeTint = preWbTint,
            balanceToFilmStock = if (isNegative) false else state.balanceToFilmStock,
            filmProfile = state.filmProfile,
            rawHotPixels = state.rawHotPixels,
            rawChromaNoise = state.rawChromaNoise,
            straightenDegrees = state.straightenDegrees,
            digitalZoomRatio = com.spectrafilm.app.RawDigitalZoomCrop.sanitizeZoomRatio(state.digitalZoomRatio),
            rawSensorFullWidth = state.rawSensorFullWidth,
            rawSensorFullHeight = state.rawSensorFullHeight,
            cameraBase = state.baselineVersion == com.spectrafilm.app.CameraBaseRender.VERSION,
            capture = state.sourceCameraMetadata.cameraBase,
        )

        val savedMeta = state.sourceCameraMetadata.takeUnless { it.isEmpty }
        val overrideOptical = savedMeta != null && !GrainScaleNormalizer.isExternalCameraSource(savedMeta)
        val srcExif = withContext(io) {
            readSourceExif(
                ctx = app,
                sourceUri = uri,
                keepGps = keepGps,
                sidecarMetadata = savedMeta,
                overrideOpticalTags = overrideOptical,
            )
        }

        currentCoroutineContext().ensureActive()
        val image = try {
            decodeSourceRequest(decodeRequest, EXPORT_MAX_EDGE_PX, io).image
        } catch (degraded: ExportSourceDegradedException) {
            Diag.w("LightboxBatchExport full-res decode degraded (${degraded.message}); retrying at ${HALF_DECODE_EDGE_THRESHOLD}px")
            decodeSourceRequest(decodeRequest, HALF_DECODE_EDGE_THRESHOLD, io).image
        }

        val effectiveParams = GrainScaleNormalizer.applyToSpektraParams(
            params = GrainAspectRatio.applyToSpektraParams(
                params = if (isNegative) RicohNegativePipeline.neutralDevelopParams(state, baseParams) else baseParams,
                imgW = image.width,
                imgH = image.height,
                aspectRatioId = state.aspectRatio,
                aspectOrientationId = state.aspectOrientation,
            ),
            imageWidth = image.width,
            imageHeight = image.height,
        )

        if ((isOriginal || negRoute == NegativeRenderRoute.NEGATIVE_JPG_DIGITAL_ONLY) &&
            (descriptor.encoder == OutputEncoder.ANDROID_BITMAP_PNG || descriptor.encoder == OutputEncoder.ANDROID_BITMAP_JPEG)
        ) {
            var bitmap: Bitmap? = null
            try {
                val adjustments = state.localAdjustments.toList().withSkinFoundOn(app, image, effectiveParams.io)
                val graded = try {
                    if (negRoute == NegativeRenderRoute.NEGATIVE_JPG_DIGITAL_ONLY && negConfig != null) {
                        RicohNegativePipeline.renderJpgDirectToBitmap(
                            src = image,
                            params = effectiveParams,
                            config = negConfig,
                            localAdjustments = adjustments,
                        )
                    } else {
                        com.spectrafilm.app.renderOriginalLinearBitmap(
                            src = image,
                            params = effectiveParams,
                            exposureEv = state.exposureCompensationEv,
                            saturation = state.saturation,
                            vibrance = state.vibrance,
                            gamutCompress = state.gamutCompress,
                            localAdjustments = adjustments,
                            skinTone = state.skinTone,
                        )
                    }
                } finally {
                    image.close()
                }
                bitmap = graded
                val effectiveWatermark = options.effectiveWatermark()
                val frameStock = GrainFilmLibrary.exportWatermarkStockName(app, state.filmProfile, state.grainPresetId)
                val finalBitmap = if (!effectiveWatermark.isNone) {
                    val rollFrameNum = CaptureFilmRoll.frameNumberForId(app, record.id)
                    val wmMeta = com.spectrafilm.app.watermark.WatermarkMetadataFormatter.fromExifTags(
                        tags = srcExif.tags,
                        filmName = frameStock,
                        lightboxFrameNumber = rollFrameNum,
                    )
                    com.spectrafilm.app.watermark.WatermarkRenderer.render(
                        context = app,
                        photo = graded,
                        config = effectiveWatermark,
                        metadata = wmMeta,
                        analysisCacheKey = record.id,
                    )?.bitmap ?: graded
                } else {
                    val effectiveFrame = options.effectiveFrame()
                    val frameCaption = FrameCaptions.text(effectiveFrame.look, srcExif.tags, frameStock)
                    val frameNumber = FilmBorderGeometry.frameNumberFor(record.sourceUri)
                    VoraExportFramePrefs.applyFrame(
                        photo = graded,
                        spec = effectiveFrame,
                        frameNumber = frameNumber,
                        caption = frameCaption,
                        defaultEdgeLabel = stripEdgeLabel,
                    ).first
                }
                if (finalBitmap !== graded) {
                    bitmap = finalBitmap
                    runCatching { if (!graded.isRecycled) graded.recycle() }
                }
                withContext(io) {
                    saveToGallery(
                        ctx = app,
                        bmp = finalBitmap,
                        descriptor = descriptor,
                        jpegQuality = options.jpegQuality,
                        sourceExif = srcExif,
                        displayName = displayName,
                    )
                }
            } finally {
                bitmap?.let { runCatching { if (!it.isRecycled) it.recycle() } }
            }
            return
        }

        var sceneTap: com.spectrafilm.app.SceneLuma? = null
        var adjustments: List<LocalAdjustment> = emptyList()
        val res = try {
            adjustments = state.localAdjustments.toList().withSkinFoundOn(app, image, effectiveParams.io)
            runCancellableNative(
                onLateResult = { late ->
                    late.reportOutcome(AppRenderOutcome.CANCELLED)
                    late.close()
                },
            ) { cancellation ->
                engine.simulate(image, effectiveParams, RenderKind.EXPORT, cancellation)
            }.also { rendered ->
                sceneTap = runCatching {
                    captureSceneTapForGainmap(app, image, effectiveParams, rendered.width, rendered.height, descriptor)
                }.getOrNull()
            }
        } finally {
            // Immediately release native LinearImage before grading/encoding to minimize peak RAM.
            image.close()
        }

        var bitmap: Bitmap? = null
        try {
            check(res.colorSpace == descriptor.engineColorSpace) {
                "Engine result color space disagrees with output contract"
            }
            when (descriptor.encoder) {
                OutputEncoder.ANDROID_BITMAP_PNG,
                OutputEncoder.ANDROID_BITMAP_JPEG,
                -> {
                    val graded = if (isNegative && negConfig != null) {
                        RicohNegativePipeline.gradeSimResultToBitmap(
                            res = res,
                            cctfEncoded = cctf,
                            config = negConfig,
                            localAdjustments = adjustments,
                        )
                    } else {
                        simResultToBitmapGraded(
                            res = res,
                            cctfEncoded = cctf,
                            saturation = state.saturation,
                            vibrance = state.vibrance,
                            gamutCompress = state.gamutCompress,
                            localAdjustments = adjustments,
                            skinTone = state.skinTone,
                            vignette = state.vignette,
                        )
                    }
                    bitmap = graded
                    val effectiveWatermark = options.effectiveWatermark()
                    val frameStock = GrainFilmLibrary.exportWatermarkStockName(app, state.filmProfile, state.grainPresetId)
                    val (finalBitmap, borderLayout) = if (!effectiveWatermark.isNone) {
                        val rollFrameNum = CaptureFilmRoll.frameNumberForId(app, record.id)
                        val wmMeta = com.spectrafilm.app.watermark.WatermarkMetadataFormatter.fromExifTags(
                            tags = srcExif.tags,
                            filmName = frameStock,
                            lightboxFrameNumber = rollFrameNum,
                        )
                        val wmRes = com.spectrafilm.app.watermark.WatermarkRenderer.render(
                            context = app,
                            photo = graded,
                            config = effectiveWatermark,
                            metadata = wmMeta,
                            analysisCacheKey = record.id,
                        )
                        (wmRes?.bitmap ?: graded) to wmRes?.layout?.toGainMapBorderLayoutOrNull(graded.width, graded.height)
                    } else {
                        val effectiveFrame = options.effectiveFrame()
                        val frameCaption = FrameCaptions.text(effectiveFrame.look, srcExif.tags, frameStock)
                        val frameNumber = FilmBorderGeometry.frameNumberFor(record.sourceUri)
                        VoraExportFramePrefs.applyFrame(
                            photo = graded,
                            spec = effectiveFrame,
                            frameNumber = frameNumber,
                            caption = frameCaption,
                            defaultEdgeLabel = stripEdgeLabel,
                        )
                    }
                    if (finalBitmap !== graded) {
                        bitmap = finalBitmap
                        runCatching { if (!graded.isRecycled) graded.recycle() }
                    }
                    if (descriptor.metadata.hdrGainMap != null) {
                        runCatching {
                            attachRenderedGainmap(res, finalBitmap, descriptor, border = borderLayout, scene = sceneTap)
                        }.onFailure { Diag.w("LightboxBatchExport gainmap failed; exporting SDR base: $it") }
                    }
                    withContext(io) {
                        saveToGallery(
                            ctx = app,
                            bmp = finalBitmap,
                            descriptor = descriptor,
                            jpegQuality = options.jpegQuality,
                            sourceExif = srcExif,
                            displayName = displayName,
                        )
                    }
                }
                OutputEncoder.NATIVE_TIFF_UINT16,
                OutputEncoder.NATIVE_TIFF_FLOAT32,
                OutputEncoder.NATIVE_PNG16,
                -> {
                    res.acquireDataLease().use { lease ->
                        if (isNegative && negConfig != null) {
                            RicohNegativeGrade.applyInPlace(
                                lease.data, res.width, res.height, res.colorSpace, cctf, negConfig,
                            )
                        } else {
                            ColorGrade.applyInPlace(
                                lease.data, res.width, res.height, res.colorSpace,
                                cctf, state.saturation, state.vibrance, state.gamutCompress, state.skinTone,
                            )
                            RicohNegativePipeline.applyStandaloneVignetteIfNeeded(
                                lease.data, res.width, res.height, cctf, state.vignette,
                            )
                        }
                        if (adjustments.isNotEmpty()) {
                            MaskCompositor.applyInPlace(
                                lease.data, res.width, res.height, res.colorSpace, cctf, adjustments,
                            )
                        }
                    }
                    withContext(io) {
                        if (descriptor.encoder == OutputEncoder.NATIVE_PNG16) {
                            saveSimResultAsPng16(app, res, descriptor, displayName = displayName)
                        } else {
                            saveSimResultAsTiff(app, res, descriptor, displayName = displayName)
                        }
                    }
                }
            }
            SimResult.reportOutcome(res.renderId, AppRenderOutcome.CONSUMED)
        } catch (failure: Throwable) {
            SimResult.reportOutcome(
                res.renderId,
                if (failure is CancellationException) AppRenderOutcome.CANCELLED else AppRenderOutcome.FAILED,
            )
            throw failure
        } finally {
            bitmap?.let { runCatching { if (!it.isRecycled) it.recycle() } }
            res.close()
        }
    }
}

// ---------------------------------------------------------------------------
// 3. Permanent batch deletion (original negative + Sidecar + all local caches)
// ---------------------------------------------------------------------------

internal object LightboxBatchDeleter {
    /**
     * Permanently deletes the selected [ids] on [Dispatchers.IO]: removes film-roll entries,
     * app-owned original negatives (RAW/JPEG), Sidecar JSONs, rendered previews, and all
     * cached thumbnails (disk + memory). Returns the number of deleted entries.
     */
    suspend fun deletePermanently(
        context: Context,
        ids: Collection<String>,
    ): Int = withContext(Dispatchers.IO) {
        if (ids.isEmpty()) return@withContext 0
        CaptureFilmRoll.deletePermanentlyByIds(context.applicationContext, ids).size
    }
}
