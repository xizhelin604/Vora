/*
 * Spektrafilm for Android — asynchronous camera film-developing pipeline. GPLv3.
 * Film modeling powered by spektrafilm.
 *
 * Processes captured RAW DNG (or fallback JPEG) frames on the process-owned coroutine scope so
 * leaving the camera never interrupts an in-flight develop job:
 *   1. Full-resolution decode (LibRaw for DNG -> linear ProPhoto; platform for JPEG)
 *   2. Per-photo Auto-WB + Auto-AE highlight-guard normalization ([AutoNormalizer])
 *   3. Persist non-destructive sidecar recipe ([Recipes.saveJson])
 *   4. Apply Bradford WB in-place & run Vulkan-accelerated [SpektraEngine.simulate]
 *   5. Apply Oklab skin-tone & output grade ([simResultToBitmapGraded]), save full-res cache +
 *      512px lightbox thumbnail, and optionally publish EXIF-tagged JPEG to system gallery.
 */
package com.spectrafilm.app.camera

import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import com.spectrafilm.app.CameraBaseRender
import com.spectrafilm.app.AutoNormalizer
import com.spectrafilm.app.ColorGrade
import com.spectrafilm.app.CreativeWhiteBalance
import com.spectrafilm.app.DevelopGpuSession
import com.spectrafilm.app.Diag
import com.spectrafilm.app.EXPORT_MAX_EDGE_PX
import com.spectrafilm.app.EngineHolder
import com.spectrafilm.app.ExifInjectingJpegOutputStream
import com.spectrafilm.app.ExportRuntimeState
import com.spectrafilm.app.ExportSourceDegradedException
import com.spectrafilm.app.ExportWorkRuntime
import com.spectrafilm.app.FastSpatialFilmFx
import com.spectrafilm.app.FilmStockBalance
import com.spectrafilm.app.HALF_DECODE_EDGE_THRESHOLD
import com.spectrafilm.app.GrainAspectOrientation
import com.spectrafilm.app.GrainAspectRatio
import com.spectrafilm.app.GrainDefaultLook
import com.spectrafilm.app.GrainFilmLibrary
import com.spectrafilm.app.GrainFilmSelection
import com.spectrafilm.app.GrainLutCache
import com.spectrafilm.app.GrainScaleNormalizer
import com.spectrafilm.app.GrainThumbConfigHash
import com.spectrafilm.app.LensCalibrationOffset
import com.spectrafilm.app.MonoFastPipeline
import com.spectrafilm.app.MonoFastTimingBreakdown
import com.spectrafilm.app.NegativeRenderRoute
import com.spectrafilm.app.OutputExifColorSpace
import com.spectrafilm.app.ParamsState
import com.spectrafilm.app.Presets
import com.spectrafilm.app.RawDigitalZoomCrop
import com.spectrafilm.app.Recipes
import com.spectrafilm.app.RicohNegativeGrade
import com.spectrafilm.app.RicohNegativePipeline
import com.spectrafilm.app.SourceCameraMetadata
import com.spectrafilm.app.SourceDecodeRequest
import com.spectrafilm.app.SourceKind
import com.spectrafilm.app.SourceRotation
import com.spectrafilm.app.StorageManager
import com.spectrafilm.app.appContainer
import com.spectrafilm.app.buildExifApp1Segment
import com.spectrafilm.app.decodeSourceRequest
import com.spectrafilm.app.isSourceAuthorizationFailure
import com.spectrafilm.app.lightbox.LightboxThumbCache
import com.spectrafilm.app.readSourceCameraMetadata
import com.spectrafilm.app.readSourceExif
import com.spectrafilm.app.releaseGpuAfterFullResRender
import com.spectrafilm.app.renderOriginalLinearBitmap
import com.spectrafilm.app.retryOnceAfterMemoryReclaim
import com.spectrafilm.app.scaleBitmapToLongEdge
import com.spectrafilm.app.simResultToBitmapGraded
import com.spectrafilm.app.writeExifToPath
import com.spectrafilm.engine.ColorSpace
import com.spectrafilm.engine.LinearImage
import com.spectrafilm.engine.RenderKind
import com.spectrafilm.engine.SpektraEngine
import com.spectrafilm.libraw.DecodeStatus
import com.spectrafilm.libraw.RawDecodeException
import com.spectrafilm.libraw.WhiteBalance
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

internal data class DevelopQueueUiState(
    val pendingCount: Int = 0,
    val activeStage: String? = null,
    val lastCompletedId: String? = null,
    val lastCompletedMs: Long? = null,
    val lastError: String? = null,
)

internal object CameraDevelopQueue {
    private const val RENDERS_DIR = StorageManager.RENDERS_DIR
    private const val THUMBS_DIR = StorageManager.THUMBS_DIR
    private const val THUMB_LONG_EDGE = StorageManager.THUMB_LONG_EDGE_PX

    private data class DevelopJob(
        val app: Context,
        val id: String,
        val contentUri: Uri,
        val displayName: String,
        val isRaw: Boolean,
        val publishToGallery: Boolean,
        val filmSelection: GrainFilmSelection = GrainFilmLibrary.defaultSelection(),
        val aspectRatio: GrainAspectRatio = GrainAspectRatio.R4_3,
        val aspectOrientation: GrainAspectOrientation = GrainAspectOrientation.AUTO,
        val retryExisting: Boolean = false,
        val customRecipeJson: String? = null,
        val rotationDegrees: Int = 0,
        val lensCalibration: LensCalibrationOffset = LensCalibrationOffset.ZERO,
        val sourceCameraMetadata: SourceCameraMetadata = SourceCameraMetadata.EMPTY,
        val digitalZoomRatio: Float = 1.0f,
        val rawSensorFullWidth: Int = 0,
        val rawSensorFullHeight: Int = 0,
        val isExternalImport: Boolean = false,
    )

    private val started = AtomicBoolean(false)
    private val gpuWarmed = AtomicBoolean(false)
    private val queue = Channel<DevelopJob>(Channel.UNLIMITED)
    private val staleThumbMutex = Mutex()
    private val inFlightThumbRefreshes = ConcurrentHashMap.newKeySet<String>()
    private val activeRecordIds = ConcurrentHashMap.newKeySet<String>()

    fun isRecordActive(recordId: String): Boolean =
        recordId in activeRecordIds || recordId in inFlightThumbRefreshes

    private val _uiState = MutableStateFlow(DevelopQueueUiState())
    val uiState: StateFlow<DevelopQueueUiState> = _uiState.asStateFlow()

    /**
     * Pre-warm SpektraEngine (Vulkan context, SPIR-V pipelines, GPU self-checks, tc_lut),
     * the 33^3 camera viewfinder LUT, and the 33^3 ColorGrade skin-tone LUT as soon as the
     * camera opens so the very first shutter press hits 100% hot pipelines.
     */
    fun warmUp(context: Context) {
        val app = context.applicationContext
        CaptureFilmRoll.ensureLoaded(app)
        ensureWorkerStarted(app)
        val container = app.appContainer
        container.processScope.launch(container.dispatchers.io) {
            val engine = runCatching { EngineHolder.get(app) }
                .onFailure { Diag.w("CameraDevelopQueue warmup engine failed: ${it.message}") }
                .getOrNull()
            GrainLutCache.prewarmQuickPresets(app)
            runCatching {
                ColorGrade.prewarmLut(
                    cs = ColorSpace.SRGB,
                    cctfEncoded = true,
                    skinTone = GrainDefaultLook.BASE_SKIN_TONE,
                )
                RicohNegativeGrade.prewarmPointwiseLut()
                // Pre-generate seamless 256x256 organic grain tiles off-thread.
                FastSpatialFilmFx.GRAIN_TILES
            }
            if (engine != null && gpuWarmed.compareAndSet(false, true)) {
                runCatching {
                    DevelopGpuSession.withGpuThread {
                        MonoFastPipeline.prewarmDefaultMonoLuts(engine)
                        val w = 64
                        val h = 64
                        val buf = ByteBuffer.allocateDirect(w * h * 3 * 4).order(ByteOrder.nativeOrder())
                        val fb = buf.asFloatBuffer()
                        for (i in 0 until w * h * 3) fb.put(0.184f)
                        buf.rewind()
                        val tiny = LinearImage(buf, w, h, "ProPhoto RGB")
                        val warmParams = GrainDefaultLook.createParamsState()
                            .toParams(useSpectralLutFallback = true)
                        engine.simulate(tiny, warmParams, RenderKind.EXACT_RENDER).close()
                        Diag.i("CameraDevelopQueue GPU pipelines & self-checks pre-warmed on session thread")
                    }
                }.onFailure {
                    Diag.w("CameraDevelopQueue GPU pre-warm failed: ${it.message}")
                }
            }
        }
    }

    /** Enqueue a newly captured frame for immediate background film developing. */
    fun enqueue(
        context: Context,
        frame: CapturedFrame,
        publishToGallery: Boolean,
        filmSelection: GrainFilmSelection = GrainFilmLibrary.defaultSelection(),
        aspectRatio: GrainAspectRatio = GrainAspectRatio.R4_3,
        lensCalibration: LensCalibrationOffset = LensCalibrationOffset.ZERO,
    ) {
        val app = context.applicationContext
        CaptureFilmRoll.ensureLoaded(app)
        ensureWorkerStarted(app)

        val ext = frame.displayName.substringAfterLast('.', missingDelimiterValue = "")
            .uppercase(Locale.ROOT)
            .ifEmpty { if (frame.isRaw) "DNG" else "JPG" }
        val initialRecord = CapturedPhotoRecord(
            id = frame.id,
            sourceUri = frame.contentUri.toString(),
            sourceName = frame.displayName,
            isRaw = frame.isRaw,
            lensLabel = frame.lensLabel,
            equivFocalMm = frame.equivFocalMm,
            capturedAtMs = frame.capturedAtMs,
            status = DevelopStatus.DEVELOPING,
            stageText = "排队等待显影",
            captureMs = frame.captureMs,
            dngWriteMs = frame.dngWriteMs,
            iso = frame.iso,
            exposureNs = frame.exposureNs,
            origin = PhotoOrigin.CAMERA,
            sourceExtension = ext,
            progress = 0.05f,
            filmDisplayName = filmSelection.displayName,
            aspectRatio = aspectRatio.id,
        )
        CaptureFilmRoll.upsert(app, initialRecord)
        val resolvedOrientation = GrainAspectOrientation.forCapture(
            aspectRatio = aspectRatio,
            exifOrientation = frame.exifOrientation,
            rawWidth = frame.captureWidth.takeIf { it > 0 } ?: 4,
            rawHeight = frame.captureHeight.takeIf { it > 0 } ?: 3,
        )
        submitJob(
            DevelopJob(
                app = app,
                id = frame.id,
                contentUri = frame.contentUri,
                displayName = frame.displayName,
                isRaw = frame.isRaw,
                publishToGallery = publishToGallery,
                filmSelection = filmSelection,
                aspectRatio = aspectRatio,
                aspectOrientation = resolvedOrientation,
                lensCalibration = lensCalibration.clamped(),
                sourceCameraMetadata = frame.opticalMetadata,
                digitalZoomRatio = if (frame.isRaw) RawDigitalZoomCrop.sanitizeZoomRatio(frame.digitalZoomRatio) else 1.0f,
                rawSensorFullWidth = if (frame.isRaw) frame.rawSensorFullWidth else 0,
                rawSensorFullHeight = if (frame.isRaw) frame.rawSensorFullHeight else 0,
                isExternalImport = false,
            ),
        )
    }

    /**
     * Enqueue an externally imported photo (JPEG / DNG / ARW / CR3 / NEF / RAF / etc.)
     * into the same background film-developing & sidecar pipeline.
     */
    fun enqueueImported(
        context: Context,
        id: String,
        contentUri: Uri,
        displayName: String,
        isRaw: Boolean,
        sourceExtension: String,
        importedAtMs: Long,
    ) {
        val app = context.applicationContext
        CaptureFilmRoll.ensureLoaded(app)
        ensureWorkerStarted(app)

        val initialRecord = CapturedPhotoRecord(
            id = id,
            sourceUri = contentUri.toString(),
            sourceName = displayName,
            isRaw = isRaw,
            lensLabel = "",
            equivFocalMm = 0,
            capturedAtMs = importedAtMs,
            status = DevelopStatus.DEVELOPING,
            stageText = "排队等待显影",
            origin = PhotoOrigin.IMPORTED,
            sourceExtension = sourceExtension,
            progress = 0.05f,
        )
        CaptureFilmRoll.upsert(app, initialRecord)
        submitJob(
            DevelopJob(
                app = app,
                id = id,
                contentUri = contentUri,
                displayName = displayName,
                isRaw = isRaw,
                publishToGallery = false,
                isExternalImport = true,
            ),
        )
    }

    /** Re-enqueue a failed or existing record for fresh Auto-WB/AE + Vulkan film developing. */
    fun retry(context: Context, record: CapturedPhotoRecord) {
        val app = context.applicationContext
        CaptureFilmRoll.ensureLoaded(app)
        ensureWorkerStarted(app)

        CaptureFilmRoll.updateById(app, record.id) { rec ->
            rec.copy(
                status = DevelopStatus.DEVELOPING,
                stageText = "重新排队显影...",
                progress = 0.05f,
                errorMessage = null,
            )
        }
        submitJob(
            DevelopJob(
                app = app,
                id = record.id,
                contentUri = Uri.parse(record.sourceUri),
                displayName = record.sourceName,
                isRaw = record.isRaw,
                publishToGallery = false,
                isExternalImport = record.origin == PhotoOrigin.IMPORTED,
                retryExisting = true,
            ),
        )
    }

    /**
     * Re-develop an existing film roll record non-destructively using the editor's current
     * Sidecar recipe (never overwriting the user's manual edits with auto-normalization).
     * Updates the full-resolution JPEG render, 512px Lightbox thumbnail, and film roll revision.
     */
    fun redevelopWithRecipe(
        context: Context,
        record: CapturedPhotoRecord,
        paramsJson: String,
        filmDisplayName: String,
        rotationDegrees: Int = 0,
    ) {
        val app = context.applicationContext
        CaptureFilmRoll.ensureLoaded(app)
        ensureWorkerStarted(app)

        LightboxThumbCache.evict(record.thumbFilePath)
        CaptureFilmRoll.updateById(app, record.id) { rec ->
            rec.copy(
                status = DevelopStatus.DEVELOPING,
                stageText = "按新配方重冲中...",
                progress = 0.08f,
                filmDisplayName = filmDisplayName,
                errorMessage = null,
            )
        }
        submitJob(
            DevelopJob(
                app = app,
                id = record.id,
                contentUri = Uri.parse(record.sourceUri),
                displayName = record.sourceName,
                isRaw = record.isRaw,
                publishToGallery = false,
                isExternalImport = record.origin == PhotoOrigin.IMPORTED,
                customRecipeJson = paramsJson,
                rotationDegrees = rotationDegrees,
            ),
        )
    }

    /**
     * Fast Lightbox thumbnail refresh from the editor's latest settled preview bitmap so
     * returning to the Lightbox after opening or tweaking a photo immediately reflects the
     * exact active render configuration (both in-memory cache and hashed disk file).
     */
    fun syncQuickThumbnail(
        context: Context,
        sourceUri: Uri?,
        previewBitmap: Bitmap?,
        filmDisplayName: String,
        renderConfigHash: String = "",
        aspectRatio: String = GrainAspectRatio.DEFAULT_ID,
    ) {
        val uriStr = sourceUri?.toString() ?: return
        val bmp = previewBitmap?.takeIf { !it.isRecycled } ?: return
        val app = context.applicationContext
        val sanitizedAspect = GrainAspectRatio.sanitize(aspectRatio)
        CaptureFilmRoll.ensureLoaded(app)
        val record = CaptureFilmRoll.findBySourceUri(app, uriStr) ?: return
        if (record.status == DevelopStatus.DEVELOPING) return
        if (renderConfigHash.isNotBlank() &&
            record.renderConfigHash == renderConfigHash &&
            record.filmDisplayName == filmDisplayName &&
            record.aspectRatio == sanitizedAspect &&
            record.thumbFilePath != null &&
            File(record.thumbFilePath).isFile
        ) {
            return
        }
        val thumbCopy = runCatching { copyBitmapForThumb(bmp) }.getOrNull() ?: return
        val thumbFile = thumbFileFor(app, record.id, renderConfigHash)
        val oldThumbPath = record.thumbFilePath
        val nextRevision = record.revision + 1L

        // Publish into LightboxThumbCache & CaptureFilmRoll synchronously so an immediate Back
        // transition to Lightbox displays the refreshed bitmap on frame 0 without stale flash.
        LightboxThumbCache.evict(oldThumbPath)
        LightboxThumbCache.evict(thumbFile.absolutePath)
        LightboxThumbCache.put(
            LightboxThumbCache.cacheKey(thumbFile.absolutePath, renderConfigHash, nextRevision),
            thumbCopy,
        )
        CaptureFilmRoll.updateById(app, record.id) { rec ->
            if (rec.status == DevelopStatus.DEVELOPING) rec
            else rec.copy(
                thumbFilePath = thumbFile.absolutePath,
                filmDisplayName = filmDisplayName,
                renderConfigHash = renderConfigHash,
                aspectRatio = sanitizedAspect,
                revision = nextRevision,
            )
        }

        val container = app.appContainer
        container.processScope.launch(container.dispatchers.io) {
            runCatching {
                StorageManager.writePreviewAtomically(thumbFile, thumbCopy)
                deleteObsoleteThumbs(app, record.id, thumbFile)
                StorageManager.enforcePreviewCacheBudgetThrottled(app)
            }.onFailure { t ->
                Diag.w("CameraDevelopQueue syncQuickThumbnail persist failed: ${t.message}")
            }
        }
    }

    /**
     * Sequentially refreshes 512px Lightbox preview thumbnails for the given [recordIds] on the
     * low-concurrency background queue ([staleThumbMutex], 1 frame at a time) after batch
     * Sidecar edits without blocking UI or risking parallel decode OOM.
     */
    fun refreshThumbnailsForIds(context: Context, recordIds: Collection<String>) {
        if (recordIds.isEmpty()) return
        val app = context.applicationContext
        CaptureFilmRoll.ensureLoaded(app)
        val orderedIds = recordIds.distinct()
        val container = app.appContainer
        container.processScope.launch(container.dispatchers.io) {
            staleThumbMutex.withLock {
                for (id in orderedIds) {
                    val rec = CaptureFilmRoll.records.value.firstOrNull { it.id == id } ?: continue
                    if (rec.status != DevelopStatus.READY) continue
                    val uri = runCatching { Uri.parse(rec.sourceUri) }.getOrNull() ?: continue
                    val recipeKey = Recipes.keyFor(uri) ?: continue
                    val doc = Recipes.peek(app, recipeKey) ?: continue
                    val effectiveState = runCatching {
                        ParamsState().also { s ->
                            Presets.decode(doc.params, s)
                            GrainDefaultLook.upgradeLegacyAiry400V1IfNeeded(s)
                            GrainDefaultLook.upgradeV1PrintCompensationIfNeeded(s)
                            s.gpuEngine = true
                            s.gpuExport = true
                        }
                    }.getOrNull() ?: continue
                    val effectiveHash = runCatching {
                        GrainThumbConfigHash.compute(effectiveState, doc.manualRotationDeg)
                    }.getOrNull() ?: continue
                    val currentThumbExists = rec.thumbFilePath?.let { File(it).isFile } == true
                    if (rec.renderConfigHash == effectiveHash && currentThumbExists) continue

                    val flightKey = "${rec.id}|$effectiveHash"
                    if (!inFlightThumbRefreshes.add(flightKey)) continue
                    try {
                        rerenderSingleThumbnail(
                            app = app,
                            record = rec,
                            effectiveState = effectiveState,
                            rotationDegrees = doc.manualRotationDeg,
                            configHash = effectiveHash,
                        )
                    } catch (t: Throwable) {
                        Diag.w("CameraDevelopQueue batch thumbnail refresh failed (${rec.id}): ${t.message}")
                    } finally {
                        inFlightThumbRefreshes.remove(flightKey)
                    }
                }
            }
        }
    }

    /**
     * Reconciles Lightbox thumbnails against each photo's current effective render configuration
     * hash (preset baseline + `baselineVersion` + Sidecar recipe + rotation). When a preset
     * baseline is updated (e.g. "Clear" v1 refresh), stale dark thumbnails are invalidated
     * and re-rendered at 512px in the background while legacy v0 photos remain untouched.
     */
    fun reconcileStaleThumbnails(context: Context) {
        val app = context.applicationContext
        CaptureFilmRoll.ensureLoaded(app)
        val container = app.appContainer
        container.processScope.launch(container.dispatchers.io) {
            staleThumbMutex.withLock {
                val snapshot = CaptureFilmRoll.records.value.filter { it.status == DevelopStatus.READY }
                for (rec in snapshot) {
                    val uri = runCatching { Uri.parse(rec.sourceUri) }.getOrNull() ?: continue
                    val recipeKey = Recipes.keyFor(uri)
                    val doc = recipeKey?.let { Recipes.peek(app, it) }
                    val currentThumbExists = rec.thumbFilePath?.let { File(it).isFile } == true
                    if (doc == null && currentThumbExists) continue
                    val effectiveState = runCatching {
                        if (doc != null) {
                            ParamsState().also { s ->
                                Presets.decode(doc.params, s)
                                s.gpuEngine = true
                                s.gpuExport = true
                            }
                        } else {
                            GrainDefaultLook.createParamsState().apply {
                                aspectRatio = rec.aspectRatio
                                gpuEngine = true
                                gpuExport = true
                            }
                        }
                    }.getOrNull() ?: continue
                    val rotationDeg = doc?.manualRotationDeg ?: 0
                    val effectiveHash = runCatching {
                        GrainThumbConfigHash.compute(effectiveState, rotationDeg)
                    }.getOrNull() ?: continue
                    if (rec.renderConfigHash == effectiveHash && currentThumbExists) continue

                    // Preserve legacy v0 photos untouched; stamp their current hash for future tracking.
                    if (rec.renderConfigHash.isEmpty() && effectiveState.baselineVersion == 0 && currentThumbExists) {
                        CaptureFilmRoll.updateById(app, rec.id) { cur ->
                            if (cur.status == DevelopStatus.READY && cur.renderConfigHash.isEmpty()) {
                                cur.copy(renderConfigHash = effectiveHash)
                            } else cur
                        }
                        continue
                    }

                    val flightKey = "${rec.id}|$effectiveHash"
                    if (!inFlightThumbRefreshes.add(flightKey)) continue
                    try {
                        rerenderSingleThumbnail(
                            app = app,
                            record = rec,
                            effectiveState = effectiveState,
                            rotationDegrees = rotationDeg,
                            configHash = effectiveHash,
                        )
                    } catch (t: Throwable) {
                        Diag.w("CameraDevelopQueue stale thumbnail refresh failed (${rec.id}): ${t.message}")
                    } finally {
                        inFlightThumbRefreshes.remove(flightKey)
                    }
                }
            }
        }
    }

    private suspend fun rerenderSingleThumbnail(
        app: Context,
        record: CapturedPhotoRecord,
        effectiveState: ParamsState,
        rotationDegrees: Int,
        configHash: String,
    ) {
        val dispatchers = app.appContainer.dispatchers
        val decodeRequest = SourceDecodeRequest(
            context = app,
            uri = Uri.parse(record.sourceUri),
            kind = if (record.isRaw) SourceKind.RAW else SourceKind.PHOTO,
            authorizationRequired = false,
            rawWhiteBalance = effectiveState.rawWhiteBalance,
            rawTemperature = effectiveState.rawTemperature,
            rawTint = effectiveState.rawTint,
            rotation = SourceRotation.fromDegrees(rotationDegrees),
            creativeTemp = 0f,
            creativeTint = 0f,
            balanceToFilmStock = false,
            filmProfile = effectiveState.filmProfile,
            rawHotPixels = effectiveState.rawHotPixels,
            rawChromaNoise = effectiveState.rawChromaNoise,
            straightenDegrees = effectiveState.straightenDegrees,
            digitalZoomRatio = RawDigitalZoomCrop.sanitizeZoomRatio(effectiveState.digitalZoomRatio),
            rawSensorFullWidth = effectiveState.rawSensorFullWidth,
            rawSensorFullHeight = effectiveState.rawSensorFullHeight,
            cameraBase = effectiveState.baselineVersion == CameraBaseRender.VERSION,
            capture = effectiveState.sourceCameraMetadata.cameraBase,
        )
        val decoded = decodeSourceRequest(decodeRequest, THUMB_LONG_EDGE, dispatchers.io)
        decoded.image.use { linearImage ->
            val negRoute = RicohNegativePipeline.routeFor(effectiveState, isRaw = record.isRaw)
            val (preWbTemp, preWbTint) = RicohNegativePipeline.preEngineCreativeWb(effectiveState, record.isRaw)
            val pixelCount = linearImage.width * linearImage.height
            linearImage.acquireDataLease().use { lease ->
                if (!CreativeWhiteBalance.isNeutral(preWbTemp, preWbTint)) {
                    CreativeWhiteBalance.applyInPlace(
                        lease.data,
                        pixelCount,
                        CreativeWhiteBalance.matrix(preWbTemp, preWbTint),
                    )
                }
                if (negRoute == NegativeRenderRoute.STANDARD_FILM &&
                    effectiveState.balanceToFilmStock &&
                    FilmStockBalance.isMeaningful(app, effectiveState.filmProfile)
                ) {
                    CreativeWhiteBalance.applyInPlace(
                        lease.data,
                        pixelCount,
                        FilmStockBalance.matrix(app, effectiveState.filmProfile),
                    )
                }
            }
            val baseParams = effectiveState.toParams(
                previewMaxSizeOverride = THUMB_LONG_EDGE,
                skipGrainHalation = true,
                useSpectralLutFallback = true,
            )
            val graded = when {
                GrainFilmLibrary.isOriginalLook(effectiveState) -> {
                    val thumbOriginalParams = GrainAspectRatio.applyToSpektraParams(
                        params = baseParams,
                        imgW = linearImage.width,
                        imgH = linearImage.height,
                        aspectRatioId = effectiveState.aspectRatio,
                        aspectOrientationId = effectiveState.aspectOrientation,
                    )
                    renderOriginalLinearBitmap(
                        src = linearImage,
                        params = thumbOriginalParams,
                        exposureEv = effectiveState.exposureCompensationEv,
                        saturation = effectiveState.saturation,
                        vibrance = effectiveState.vibrance,
                        gamutCompress = effectiveState.gamutCompress,
                        localAdjustments = effectiveState.localAdjustments,
                        skinTone = effectiveState.skinTone,
                    )
                }
                negRoute == NegativeRenderRoute.NEGATIVE_JPG_DIGITAL_ONLY -> {
                    // JPG Negative: strictly skip neutral film develop -> Digital Grade Stage directly.
                    val thumbParams = GrainAspectRatio.applyToSpektraParams(
                        params = baseParams,
                        imgW = linearImage.width,
                        imgH = linearImage.height,
                        aspectRatioId = effectiveState.aspectRatio,
                        aspectOrientationId = effectiveState.aspectOrientation,
                    )
                    RicohNegativePipeline.renderJpgDirectToBitmap(
                        src = linearImage,
                        params = thumbParams,
                        config = RicohNegativePipeline.buildGradeConfig(effectiveState),
                        localAdjustments = effectiveState.localAdjustments,
                        skipSpatialGrain = true,
                    )
                }
                negRoute == NegativeRenderRoute.NEGATIVE_RAW_NEUTRAL_THEN_DIGITAL -> {
                    // RAW Negative: neutral Portra 400 + Endura develop -> Digital Grade Stage.
                    val engine = EngineHolder.get(app)
                    val neutralBase = RicohNegativePipeline.neutralDevelopParams(effectiveState, baseParams)
                    val spektraParams = if (effectiveState.autoExposure) {
                        val meteredEv = runCatching { engine.meterExposureEv(linearImage, neutralBase).toFloat() }
                            .getOrDefault(0f)
                        neutralBase.copy(
                            camera = neutralBase.camera.copy(
                                autoExposure = false,
                                exposureCompensationEv = meteredEv + neutralBase.camera.exposureCompensationEv,
                            ),
                        )
                    } else {
                        neutralBase
                    }
                    val thumbSimParams = GrainAspectRatio.applyToSpektraParams(
                        params = spektraParams,
                        imgW = linearImage.width,
                        imgH = linearImage.height,
                        aspectRatioId = effectiveState.aspectRatio,
                        aspectOrientationId = effectiveState.aspectOrientation,
                    )
                    val simResult = engine.simulate(linearImage, thumbSimParams, RenderKind.EXACT_RENDER)
                    simResult.use { res ->
                        RicohNegativePipeline.gradeSimResultToBitmap(
                            res = res,
                            cctfEncoded = effectiveState.savingCctfEncoding,
                            config = RicohNegativePipeline.buildGradeConfig(effectiveState),
                            localAdjustments = effectiveState.localAdjustments,
                            skipSpatialGrain = true,
                        )
                    }
                }
                MonoFastPipeline.canUseFastPath(effectiveState) -> {
                    val engine = EngineHolder.get(app)
                    val meteredEv = if (effectiveState.autoExposure && !baseParams.enlarger.printExposureCompensation) {
                        runCatching { engine.meterExposureEv(linearImage, baseParams).toFloat() }
                            .getOrDefault(0f)
                    } else 0f
                    val thumbMonoParams = GrainAspectRatio.applyToSpektraParams(
                        params = baseParams,
                        imgW = linearImage.width,
                        imgH = linearImage.height,
                        aspectRatioId = effectiveState.aspectRatio,
                        aspectOrientationId = effectiveState.aspectOrientation,
                    )
                    MonoFastPipeline.renderToBitmap(
                        engine = engine,
                        src = linearImage,
                        state = effectiveState,
                        effectiveParams = thumbMonoParams,
                        isRaw = record.isRaw,
                        totalExposureEv = meteredEv + baseParams.camera.exposureCompensationEv,
                        localAdjustments = effectiveState.localAdjustments,
                        skipSpatialGrain = true,
                    )
                }
                else -> {
                    val engine = EngineHolder.get(app)
                    val spektraParams = if (effectiveState.autoExposure && !baseParams.enlarger.printExposureCompensation) {
                        val meteredEv = runCatching { engine.meterExposureEv(linearImage, baseParams).toFloat() }
                            .getOrDefault(0f)
                        baseParams.copy(
                            camera = baseParams.camera.copy(
                                autoExposure = false,
                                exposureCompensationEv = meteredEv + baseParams.camera.exposureCompensationEv,
                            ),
                        )
                    } else {
                        baseParams
                    }
                    val thumbSimParams = GrainAspectRatio.applyToSpektraParams(
                        params = spektraParams,
                        imgW = linearImage.width,
                        imgH = linearImage.height,
                        aspectRatioId = effectiveState.aspectRatio,
                        aspectOrientationId = effectiveState.aspectOrientation,
                    )
                    val simResult = engine.simulate(linearImage, thumbSimParams, RenderKind.EXACT_RENDER)
                    simResult.use { res ->
                        simResultToBitmapGraded(
                            res = res,
                            cctfEncoded = effectiveState.savingCctfEncoding,
                            saturation = effectiveState.saturation,
                            vibrance = effectiveState.vibrance,
                            gamutCompress = effectiveState.gamutCompress,
                            localAdjustments = effectiveState.localAdjustments,
                            skinTone = effectiveState.skinTone,
                            vignette = effectiveState.vignette,
                        )
                    }
                }
            }
            val thumbCopy = try {
                copyBitmapForThumb(graded)
            } finally {
                if (!graded.isRecycled) graded.recycle()
            } ?: return

            val latest = CaptureFilmRoll.records.value.firstOrNull { it.id == record.id } ?: return
            val latestThumbExists = latest.thumbFilePath?.let { File(it).isFile } == true
            if (latest.status != DevelopStatus.READY || (latest.renderConfigHash == configHash && latestThumbExists)) {
                return
            }

            val thumbFile = thumbFileFor(app, record.id, configHash)
            StorageManager.writePreviewAtomically(thumbFile, thumbCopy)

            val label = GrainFilmLibrary.displayNameForState(
                app,
                effectiveState,
                app.appContainer.customPresets.presets.value,
            )
            val nextRevision = latest.revision + 1L
            LightboxThumbCache.evict(latest.thumbFilePath)
            LightboxThumbCache.evict(thumbFile.absolutePath)
            LightboxThumbCache.put(
                LightboxThumbCache.cacheKey(thumbFile.absolutePath, configHash, nextRevision),
                thumbCopy,
            )
            var recordStillPresent = false
            CaptureFilmRoll.updateById(app, record.id) { cur ->
                recordStillPresent = true
                val curThumbExists = cur.thumbFilePath?.let { File(it).isFile } == true
                if (cur.status != DevelopStatus.READY || (cur.renderConfigHash == configHash && curThumbExists)) cur
                else cur.copy(
                    thumbFilePath = thumbFile.absolutePath,
                    filmDisplayName = label,
                    renderConfigHash = configHash,
                    aspectRatio = GrainAspectRatio.sanitize(effectiveState.aspectRatio),
                    revision = nextRevision,
                )
            }
            if (!recordStillPresent) {
                runCatching { thumbFile.delete() }
                LightboxThumbCache.evict(thumbFile.absolutePath)
                return
            }
            deleteObsoleteThumbs(app, record.id, thumbFile)
            StorageManager.enforcePreviewCacheBudgetThrottled(app)
            Diag.i("CameraDevelopQueue refreshed stale thumbnail id=${record.id} hash=$configHash")
        }
    }

    private fun thumbFileFor(app: Context, recordId: String, configHash: String): File {
        val dir = File(app.filesDir, THUMBS_DIR).apply { mkdirs() }
        val ext = StorageManager.PREVIEW_FILE_EXT
        val suffix = if (configHash.isNotBlank()) "_${configHash}_thumb.$ext" else "_thumb.$ext"
        return File(dir, "$recordId$suffix")
    }

    private fun deleteObsoleteThumbs(app: Context, recordId: String, keepFile: File) {
        val dir = File(app.filesDir, THUMBS_DIR)
        val prefix = "${recordId}_"
        dir.listFiles()?.forEach { f ->
            if (f.isFile &&
                f.name.startsWith(prefix) &&
                (f.name.endsWith("_thumb.jpg") || f.name.endsWith("_thumb.webp")) &&
                f.absolutePath != keepFile.absolutePath
            ) {
                runCatching { f.delete() }
            }
        }
    }

    private fun copyBitmapForThumb(bmp: Bitmap): Bitmap? {
        val scaled = scaleBitmapToLongEdge(bmp, THUMB_LONG_EDGE)
        return if (scaled !== bmp) scaled else bmp.copy(Bitmap.Config.ARGB_8888, false)
    }

    fun clearLastError() {
        _uiState.update { it.copy(lastError = null) }
    }

    private fun submitJob(job: DevelopJob) {
        _uiState.update { cur ->
            cur.copy(
                pendingCount = cur.pendingCount + 1,
                activeStage = cur.activeStage ?: "准备显影...",
                lastError = null,
            )
        }
        queue.trySend(job)
    }

    private fun ensureWorkerStarted(app: Context) {
        if (!started.compareAndSet(false, true)) return
        val container = app.appContainer
        container.processScope.launch(container.dispatchers.default) {
            for (job in queue) {
                activeRecordIds.add(job.id)
                try {
                    runCatching { processOne(job) }
                        .onFailure { err ->
                            Diag.e("CameraDevelopQueue job ${job.id} (${job.displayName}) failed", err)
                            val msg = friendlyDevelopError(err, job.displayName, job.isRaw)
                            CaptureFilmRoll.updateById(job.app, job.id) { rec ->
                                rec.copy(
                                    status = DevelopStatus.FAILED,
                                    stageText = "",
                                    progress = 0f,
                                    errorMessage = msg,
                                )
                            }
                            _uiState.update { it.copy(lastError = msg) }
                        }
                } finally {
                    activeRecordIds.remove(job.id)
                    _uiState.update { cur ->
                        val remaining = (cur.pendingCount - 1).coerceAtLeast(0)
                        cur.copy(
                            pendingCount = remaining,
                            activeStage = if (remaining == 0) null else cur.activeStage,
                        )
                    }
                }
            }
        }
    }

    internal fun friendlyDevelopError(err: Throwable, displayName: String, isRaw: Boolean): String {
        if (err is OutOfMemoryError) {
            return "图片分辨率过大导致内存不足（$displayName）"
        }
        if (err.isSourceAuthorizationFailure()) {
            return "无法读取原文件或权限已失效（$displayName）"
        }
        val rawErr = generateSequence(err) { it.cause }.filterIsInstance<RawDecodeException>().firstOrNull()
        if (rawErr != null) {
            return when (rawErr.status) {
                DecodeStatus.NO_MEMORY -> "RAW 底片尺寸过大，内存不足（$displayName）"
                DecodeStatus.FILE_UNSUPPORTED,
                DecodeStatus.FORMAT,
                DecodeStatus.UNPACK,
                -> "不支持的 RAW 格式或文件已损坏（$displayName）"
                else -> "RAW 底片解码失败，文件可能已损坏（$displayName）"
            }
        }
        val rawMsg = err.message.orEmpty().lowercase(Locale.ROOT)
        return when {
            "decode" in rawMsg || "bitmap" in rawMsg || "unsupported" in rawMsg || "corrupt" in rawMsg ->
                if (isRaw) "不支持的文件格式或 RAW 底片已损坏（$displayName）"
                else "不支持的图片格式或文件已损坏（$displayName）"
            else -> "显影失败（$displayName）：${err.message ?: err.javaClass.simpleName}"
        }
    }

    private suspend fun processOne(job: DevelopJob) {
        val app = job.app
        val dispatchers = app.appContainer.dispatchers
        val totalStartNs = System.nanoTime()

        fun updateStage(label: String, progress: Float) {
            _uiState.update { it.copy(activeStage = label) }
            CaptureFilmRoll.updateById(app, job.id) { it.copy(stageText = label, progress = progress) }
        }

        if (CaptureFilmRoll.records.value.none { it.id == job.id }) {
            Diag.i("CameraDevelopQueue skipping removed record id=${job.id}")
            return
        }

        // Coordinate with ExportWorkRuntime so full-resolution camera develop and full-resolution
        // export never run concurrently and blow past the shared native memory budget.
        if (ExportWorkRuntime.state.value is ExportRuntimeState.Running) {
            updateStage("等待导出完成...", 0.10f)
            ExportWorkRuntime.state.first { it !is ExportRuntimeState.Running }
        }

        // Step 1: Full-resolution decode into linear ProPhoto (LibRaw for RAW/DNG, platform for JPEG).
        updateStage(if (job.isRaw) "解码 RAW 底片..." else "解码照片底片...", 0.20f)
        val tDecode0 = System.nanoTime()
        val retryRecipe = if (job.retryExisting && job.isRaw) withContext(dispatchers.io) {
            Recipes.peek(app, Recipes.keyFor(job.contentUri))
        } else null
        val customState: ParamsState? = (job.customRecipeJson ?: retryRecipe?.params?.toString())?.let { rawJson ->
            ParamsState().also { s ->
                Presets.decode(Presets.parseImportJson(rawJson), s)
                s.gpuEngine = true
                s.gpuExport = true
            }
        }
        // Extract authentic camera metadata for external RAW imports (Make/Model/Lens/Exposure)
        // or retain exact resolved multi-lens optical metadata from in-app captures.
        val resolvedSourceMeta: SourceCameraMetadata = when {
            customState != null && !customState.sourceCameraMetadata.isEmpty -> customState.sourceCameraMetadata
            job.isExternalImport -> withContext(dispatchers.io) {
                readSourceCameraMetadata(app, job.contentUri, isRawHint = job.isRaw)
            }
            else -> job.sourceCameraMetadata
        }
        val effectiveDigitalZoom = RawDigitalZoomCrop.sanitizeZoomRatio(
            customState?.digitalZoomRatio ?: if (job.isRaw) job.digitalZoomRatio else 1.0f,
        )
        val effectiveRawFullW = customState?.rawSensorFullWidth ?: job.rawSensorFullWidth
        val effectiveRawFullH = customState?.rawSensorFullHeight ?: job.rawSensorFullHeight
        val decodeRequest = SourceDecodeRequest(
            context = app,
            uri = job.contentUri,
            kind = if (job.isRaw) SourceKind.RAW else SourceKind.PHOTO,
            authorizationRequired = false,
            rawWhiteBalance = customState?.rawWhiteBalance ?: WhiteBalance.AS_SHOT,
            rawTemperature = customState?.rawTemperature ?: 5500f,
            rawTint = customState?.rawTint ?: 1f,
            rotation = SourceRotation.fromDegrees(retryRecipe?.manualRotationDeg ?: job.rotationDegrees),
            creativeTemp = 0f,
            creativeTint = 0f,
            balanceToFilmStock = false,
            filmProfile = customState?.filmProfile ?: job.filmSelection.filmId,
            rawHotPixels = customState?.rawHotPixels ?: false,
            rawChromaNoise = customState?.rawChromaNoise ?: 0f,
            straightenDegrees = customState?.straightenDegrees ?: 0f,
            digitalZoomRatio = effectiveDigitalZoom,
            rawSensorFullWidth = effectiveRawFullW,
            rawSensorFullHeight = effectiveRawFullH,
            // Only native captures have a calibrated camera base. Imported RAWs use the external path.
            cameraBase = job.isRaw && !job.isExternalImport &&
                (customState == null || customState.baselineVersion == CameraBaseRender.VERSION),
            capture = resolvedSourceMeta.cameraBase,
        )
        val decoded = try {
            decodeSourceRequest(decodeRequest, EXPORT_MAX_EDGE_PX, dispatchers.io)
        } catch (degraded: ExportSourceDegradedException) {
            // Special DNGs (e.g. JPEG-XL DNG) or ultra-high-MP RAWs on tight RAM can still
            // develop cleanly at 4096px via LibRaw half-size or platform fallback.
            Diag.w("CameraDevelopQueue full-res decode degraded (${degraded.message}); retrying at ${HALF_DECODE_EDGE_THRESHOLD}px")
            decodeSourceRequest(decodeRequest, HALF_DECODE_EDGE_THRESHOLD, dispatchers.io)
        }
        val decodeMs = (System.nanoTime() - tDecode0) / 1_000_000L

        var linearImageRef: LinearImage? = decoded.image
        try {
            val linearImage = requireNotNull(linearImageRef)
            val tNorm0 = System.nanoTime()
            val finalState: ParamsState
            val autoWbTempStat: Float
            val autoWbTintStat: Float
            val meteredEvStat: Float
            val activeLookLabel: String
            val spektraParams: com.spectrafilm.engine.SpektraParams
            val isOriginalCapture = (customState == null && job.filmSelection.isOriginal) ||
                (customState != null && GrainFilmLibrary.isOriginalLook(customState))

            if (customState != null) {
                // Non-destructive re-develop from the editor's Sidecar recipe: honor every dial,
                // WB, film, paper, highlight, grain, and skin-tone tweak verbatim.
                val customNegRoute = RicohNegativePipeline.routeFor(customState, isRaw = job.isRaw)
                updateStage(if (isOriginalCapture) "生成纯净原图..." else "应用暗房配方...", 0.45f)
                finalState = customState
                val (preWbTemp, preWbTint) = RicohNegativePipeline.preEngineCreativeWb(customState, job.isRaw)
                val pixelCount = linearImage.width * linearImage.height
                linearImage.acquireDataLease().use { lease ->
                    if (!CreativeWhiteBalance.isNeutral(preWbTemp, preWbTint)) {
                        CreativeWhiteBalance.applyInPlace(
                            lease.data,
                            pixelCount,
                            CreativeWhiteBalance.matrix(preWbTemp, preWbTint),
                        )
                    }
                    if (!isOriginalCapture && customNegRoute == NegativeRenderRoute.STANDARD_FILM &&
                        customState.balanceToFilmStock &&
                        FilmStockBalance.isMeaningful(app, customState.filmProfile)
                    ) {
                        CreativeWhiteBalance.applyInPlace(
                            lease.data,
                            pixelCount,
                            FilmStockBalance.matrix(app, customState.filmProfile),
                        )
                    }
                }
                autoWbTempStat = customState.creativeWbTemp
                autoWbTintStat = customState.creativeWbTint
                val rawBaseParams = customState.toParams(useSpectralLutFallback = true)
                val baseParams = if (customNegRoute == NegativeRenderRoute.NEGATIVE_RAW_NEUTRAL_THEN_DIGITAL) {
                    RicohNegativePipeline.neutralDevelopParams(customState, rawBaseParams)
                } else {
                    rawBaseParams
                }
                meteredEvStat = if (!isOriginalCapture &&
                    customNegRoute != NegativeRenderRoute.NEGATIVE_JPG_DIGITAL_ONLY &&
                    customState.autoExposure
                ) {
                    val engine = EngineHolder.get(app)
                    runCatching { engine.meterExposureEv(linearImage, baseParams).toFloat() }.getOrDefault(0f)
                } else 0f
                spektraParams = if (!isOriginalCapture &&
                    customNegRoute != NegativeRenderRoute.NEGATIVE_JPG_DIGITAL_ONLY &&
                    customState.autoExposure &&
                    !baseParams.enlarger.printExposureCompensation
                ) {
                    baseParams.copy(
                        camera = baseParams.camera.copy(
                            autoExposure = false,
                            exposureCompensationEv = meteredEvStat + baseParams.camera.exposureCompensationEv,
                        ),
                    )
                } else {
                    baseParams
                }
                activeLookLabel = GrainFilmLibrary.displayNameForState(
                    app,
                    customState,
                    app.appContainer.customPresets.presets.value,
                )
            } else if (job.filmSelection.isOriginal) {
                // Camera "原图" capture: explicitly persist Original Sidecar (no Clear preset,
                // grain 0%, no Auto-WB/Auto-AE look override) and bypass spectral simulation.
                updateStage("写入原图 Sidecar...", 0.45f)
                finalState = GrainFilmLibrary.createOriginalParamsState(
                    aspectRatioId = job.aspectRatio.id,
                    aspectOrientationId = job.aspectOrientation.id,
                    sourceCameraMetadata = resolvedSourceMeta,
                    digitalZoomRatio = if (job.isRaw) effectiveDigitalZoom else 1.0f,
                    rawSensorFullWidth = if (job.isRaw) effectiveRawFullW else 0,
                    rawSensorFullHeight = if (job.isRaw) effectiveRawFullH else 0,
                )
                if (decoded.cameraBaseApplied) finalState.baselineVersion = CameraBaseRender.VERSION
                autoWbTempStat = 0f
                autoWbTintStat = 0f
                meteredEvStat = 0f
                activeLookLabel = GrainFilmLibrary.ORIGINAL_DISPLAY_NAME

                val recipeKey = Recipes.keyFor(job.contentUri)
                if (recipeKey != null) {
                    val paramsJson = Presets.toJsonString(finalState)
                    withContext(dispatchers.io) {
                        app.appContainer.recipes.saveJson(
                            key = recipeKey,
                            paramsJson = paramsJson,
                            sourceName = job.displayName,
                            rotationDegrees = 0,
                        )
                    }
                }
                spektraParams = finalState.toParams(useSpectralLutFallback = true)
            } else if (job.filmSelection.isRicohNegative && (!job.isRaw || decoded.cameraBaseApplied)) {
                // ISP or camera base already developed the frame, so strictly skip
                // AutoNormalizer film metering & neutral film develop (prevent double-develop washout).
                updateStage("写入 Negative Sidecar...", 0.45f)
                val cleanCalib = job.lensCalibration.clamped()
                if (!CreativeWhiteBalance.isNeutral(cleanCalib.tempOffset, cleanCalib.tintOffset)) {
                    val pixelCount = linearImage.width * linearImage.height
                    linearImage.acquireDataLease().use { lease ->
                        CreativeWhiteBalance.applyInPlace(
                            lease.data,
                            pixelCount,
                            CreativeWhiteBalance.matrix(cleanCalib.tempOffset, cleanCalib.tintOffset),
                        )
                    }
                }
                finalState = GrainFilmLibrary.createParamsState(job.filmSelection).apply {
                    aspectRatio = job.aspectRatio.id
                    aspectOrientation = job.aspectOrientation.id
                    if (decoded.cameraBaseApplied) {
                        baselineVersion = CameraBaseRender.VERSION
                        autoExposure = false
                        digitalZoomRatio = effectiveDigitalZoom
                        rawSensorFullWidth = effectiveRawFullW
                        rawSensorFullHeight = effectiveRawFullH
                    }
                    lensCalibExposureEv = cleanCalib.exposureOffsetEv
                    lensCalibWbTemp = cleanCalib.tempOffset
                    lensCalibWbTint = cleanCalib.tintOffset
                    if (!resolvedSourceMeta.isEmpty) {
                        sourceCameraMetadata = resolvedSourceMeta
                    }
                }
                autoWbTempStat = 0f
                autoWbTintStat = 0f
                meteredEvStat = 0f
                activeLookLabel = job.filmSelection.displayName

                val recipeKey = Recipes.keyFor(job.contentUri)
                if (recipeKey != null) {
                    val paramsJson = Presets.toJsonString(finalState)
                    withContext(dispatchers.io) {
                        app.appContainer.recipes.saveJson(
                            key = recipeKey,
                            paramsJson = paramsJson,
                            sourceName = job.displayName,
                            rotationDegrees = 0,
                        )
                    }
                }
                spektraParams = finalState.toParams(useSpectralLutFallback = true)
            } else {
                val engine = EngineHolder.get(app)
                // Step 2: Per-photo Auto-WB (skipped on B&W) -> single Auto-AE metering -> save sidecar.
                updateStage("自动白平衡与测光归一化...", 0.45f)
                val cleanCalib = job.lensCalibration.clamped()
                val trustAsShotWb = (!job.isRaw && !job.isExternalImport) || (job.isRaw &&
                    decodeRequest.rawWhiteBalance == WhiteBalance.AS_SHOT &&
                    decoded.hasValidAsShotNeutral)
                val wbPrepassRaw = AutoNormalizer.computeAutoWb(
                    linearImage = linearImage,
                    baseWbTemp = job.filmSelection.baseWbTemp,
                    baseWbTint = job.filmSelection.baseWbTint,
                    isMonochrome = job.filmSelection.isMonochrome,
                    trustAsShotWb = trustAsShotWb,
                )
                val wbPrepass = if (job.filmSelection.isMonochrome || cleanCalib.isNeutral) {
                    wbPrepassRaw
                } else {
                    wbPrepassRaw.copy(
                        totalWbTemp = (wbPrepassRaw.totalWbTemp + cleanCalib.tempOffset).coerceIn(-100f, 100f),
                        totalWbTint = (wbPrepassRaw.totalWbTint + cleanCalib.tintOffset).coerceIn(-100f, 100f),
                    )
                }

                // For Negative RAW, apply ONLY neutral scene/lens WB before neutral develop; the
                // +6% warm Negative look WB runs in Stage 1 of RicohNegativeGrade.
                val preEngineTemp = if (job.filmSelection.isRicohNegative) {
                    (wbPrepass.autoWbTemp + cleanCalib.tempOffset).coerceIn(-100f, 100f)
                } else {
                    wbPrepass.totalWbTemp
                }
                val preEngineTint = if (job.filmSelection.isRicohNegative) {
                    (wbPrepass.autoWbTint + cleanCalib.tintOffset).coerceIn(-100f, 100f)
                } else {
                    wbPrepass.totalWbTint
                }

                // Apply Bradford creative WB in-place FIRST so single-pass AE metering sees the
                // exact post-WB luminance and engine.simulate() does not need to re-meter!
                if (!CreativeWhiteBalance.isNeutral(preEngineTemp, preEngineTint)) {
                    val pixelCount = linearImage.width * linearImage.height
                    linearImage.acquireDataLease().use { lease ->
                        CreativeWhiteBalance.applyInPlace(
                            lease.data,
                            pixelCount,
                            CreativeWhiteBalance.matrix(preEngineTemp, preEngineTint),
                        )
                    }
                }

                val normalized = AutoNormalizer.buildNormalizedGrainLookFromPostWb(
                    engine = engine,
                    postWbLinearImage = linearImage,
                    wb = wbPrepass,
                    startedNs = tNorm0,
                    selection = job.filmSelection,
                    lensCalibration = cleanCalib,
                    isRaw = job.isRaw && !decoded.cameraBaseApplied,
                )
                finalState = normalized.params
                if (decoded.cameraBaseApplied) finalState.baselineVersion = CameraBaseRender.VERSION
                finalState.aspectRatio = job.aspectRatio.id
                finalState.aspectOrientation = job.aspectOrientation.id
                if (job.isRaw && RawDigitalZoomCrop.isActive(effectiveDigitalZoom)) {
                    finalState.digitalZoomRatio = effectiveDigitalZoom
                    finalState.rawSensorFullWidth = effectiveRawFullW
                    finalState.rawSensorFullHeight = effectiveRawFullH
                }
                if (!resolvedSourceMeta.isEmpty) {
                    finalState.sourceCameraMetadata = resolvedSourceMeta
                }
                autoWbTempStat = normalized.stats.autoWbTemp
                autoWbTintStat = normalized.stats.autoWbTint
                meteredEvStat = normalized.stats.meteredEv
                activeLookLabel = job.filmSelection.displayName

                // Freeze the decode domain and metering decision before saving the recipe.
                val recipeKey = Recipes.keyFor(job.contentUri)
                if (recipeKey != null) {
                    val paramsJson = Presets.toJsonString(finalState)
                    withContext(dispatchers.io) {
                        app.appContainer.recipes.saveJson(
                            key = recipeKey,
                            paramsJson = paramsJson,
                            sourceName = job.displayName,
                            rotationDegrees = 0,
                        )
                    }
                }

                val rawBaseParams = finalState.toParams(useSpectralLutFallback = true)
                val baseParams = if (job.filmSelection.isRicohNegative) {
                    RicohNegativePipeline.neutralDevelopParams(finalState, rawBaseParams)
                } else {
                    rawBaseParams
                }
                spektraParams = if (finalState.autoExposure && !baseParams.enlarger.printExposureCompensation) {
                    baseParams.copy(
                        camera = baseParams.camera.copy(
                            autoExposure = false,
                            exposureCompensationEv = meteredEvStat + baseParams.camera.exposureCompensationEv,
                        ),
                    )
                } else {
                    baseParams
                }
            }
            val normMs = (System.nanoTime() - tNorm0) / 1_000_000L

            // Step 3: Full-resolution Vulkan-accelerated spectral film simulation (or direct
            // unfiltered Original / JPG Negative / Mono 33^3 LUT fast-path bypass).
            val negRoute = RicohNegativePipeline.routeFor(finalState, isRaw = job.isRaw)
            val useMonoFastLut = !isOriginalCapture &&
                negRoute == NegativeRenderRoute.STANDARD_FILM &&
                MonoFastPipeline.canUseFastPath(finalState)
            val skipNeutralDevelop = isOriginalCapture ||
                negRoute == NegativeRenderRoute.NEGATIVE_JPG_DIGITAL_ONLY ||
                useMonoFastLut
            updateStage(
                when {
                    isOriginalCapture -> "生成纯净原图..."
                    negRoute == NegativeRenderRoute.NEGATIVE_JPG_DIGITAL_ONLY -> "Negative 3D LUT 调色中..."
                    useMonoFastLut -> "Mono 3D LUT 银盐显影中..."
                    else -> "$activeLookLabel 光谱显影中..."
                },
                0.72f,
            )
            val tSim0 = System.nanoTime()
            val effectiveSimParams = GrainScaleNormalizer.applyToSpektraParams(
                params = GrainAspectRatio.applyToSpektraParams(
                    params = spektraParams,
                    imgW = linearImage.width,
                    imgH = linearImage.height,
                    aspectRatioId = finalState.aspectRatio,
                    aspectOrientationId = finalState.aspectOrientation,
                ),
                imageWidth = linearImage.width,
                imageHeight = linearImage.height,
            )
            var simResult: com.spectrafilm.engine.SimResult? = null
            var monoFastTiming: MonoFastTimingBreakdown? = null
            val engineTimingRaw: String
            val engineTimingSummary: String
            val simMs: Long
            var renderedBitmap: Bitmap? = null
            var cachedThumbBitmap: Bitmap? = null
            var galleryPublishTemp: File? = null
            var galleryPublishExifInjected = false
            val renderFile: File
            val thumbFile: File
            val outWidth: Int
            val outHeight: Int
            var gradeAndPackMs = 0L
            var codecMs = 0L
            val configHash = runCatching { GrainThumbConfigHash.compute(finalState, decodeRequest.rotation.degrees) }
                .getOrDefault("")
            val tEnc0: Long
            try {
                if (!skipNeutralDevelop) {
                    val simPair = DevelopGpuSession.withGpuThread {
                        val res = retryOnceAfterMemoryReclaim("camera develop") {
                            EngineHolder.get(app).simulate(linearImage, effectiveSimParams, RenderKind.EXACT_RENDER)
                        }
                        res to SpektraEngine.lastStageTimings()
                    }
                    simResult = simPair.first
                    engineTimingRaw = simPair.second
                } else {
                    engineTimingRaw = when {
                        isOriginalCapture -> "original=direct"
                        negRoute == NegativeRenderRoute.NEGATIVE_JPG_DIGITAL_ONLY -> "negative_direct=lut33_fused"
                        useMonoFastLut -> "mono=lut33_fused"
                        else -> ""
                    }
                }
                engineTimingSummary = when {
                    isOriginalCapture -> "原图直出"
                    negRoute == NegativeRenderRoute.NEGATIVE_JPG_DIGITAL_ONLY -> "Negative 33³ LUT 融合调色"
                    useMonoFastLut -> "Mono 33³ LUT 银盐融合"
                    else -> summarizeEngineTimings(engineTimingRaw)
                }
                simMs = (System.nanoTime() - tSim0) / 1_000_000L

                // Step 4: Post-develop grade (Digital Grade Stage for Negative, 33^3 LUT fused silver
                // for Mono, or Oklab skin-tone for color stocks) + bitmap pack + parallel WebP/JPEG.
                updateStage(if (isOriginalCapture) "封装原图与缩略图..." else "精修调色与封装成片...", 0.90f)
                tEnc0 = System.nanoTime()
                val tGrade0 = System.nanoTime()
                val bmp = when {
                    isOriginalCapture -> renderOriginalLinearBitmap(
                        src = linearImage,
                        params = effectiveSimParams,
                        exposureEv = finalState.exposureCompensationEv,
                        saturation = finalState.saturation,
                        vibrance = finalState.vibrance,
                        gamutCompress = finalState.gamutCompress,
                        localAdjustments = finalState.localAdjustments,
                        skinTone = finalState.skinTone,
                    )
                    negRoute == NegativeRenderRoute.NEGATIVE_JPG_DIGITAL_ONLY ->
                        RicohNegativePipeline.renderJpgDirectToBitmap(
                            src = linearImage,
                            params = effectiveSimParams,
                            config = RicohNegativePipeline.buildGradeConfig(finalState),
                            localAdjustments = finalState.localAdjustments,
                        )
                    negRoute == NegativeRenderRoute.NEGATIVE_RAW_NEUTRAL_THEN_DIGITAL && simResult != null -> {
                        val activeRes = simResult
                        simResult = null
                        // Free full-res linear source before grading so source + simResult + bitmap do not peak together.
                        linearImageRef?.close()
                        linearImageRef = null
                        activeRes.use { res ->
                            RicohNegativePipeline.gradeSimResultToBitmap(
                                res = res,
                                cctfEncoded = finalState.savingCctfEncoding,
                                config = RicohNegativePipeline.buildGradeConfig(finalState),
                                localAdjustments = finalState.localAdjustments,
                            )
                        }
                    }
                    useMonoFastLut ->
                        MonoFastPipeline.renderToBitmap(
                            engine = EngineHolder.get(app),
                            src = linearImage,
                            state = finalState,
                            effectiveParams = effectiveSimParams,
                            isRaw = job.isRaw,
                            totalExposureEv = effectiveSimParams.camera.exposureCompensationEv,
                            localAdjustments = finalState.localAdjustments,
                            onTiming = { monoFastTiming = it },
                        )
                    else -> {
                        val activeRes = requireNotNull(simResult)
                        simResult = null
                        linearImageRef?.close()
                        linearImageRef = null
                        activeRes.use { res ->
                            simResultToBitmapGraded(
                                res = res,
                                cctfEncoded = finalState.savingCctfEncoding,
                                saturation = finalState.saturation,
                                vibrance = finalState.vibrance,
                                gamutCompress = finalState.gamutCompress,
                                localAdjustments = finalState.localAdjustments,
                                skinTone = finalState.skinTone,
                                vignette = finalState.vignette,
                            )
                        }
                    }
                }
                // Release decoded full-res linear buffer before Step 4 WebP/JPEG encoding.
                linearImageRef?.close()
                linearImageRef = null
                gradeAndPackMs = (System.nanoTime() - tGrade0) / 1_000_000L
                renderedBitmap = bmp
                outWidth = bmp.width
                outHeight = bmp.height

                val tCodec0 = System.nanoTime()
                if (CaptureFilmRoll.records.value.none { it.id == job.id }) {
                    Diag.i("CameraDevelopQueue record ${job.id} deleted during develop; aborting encode")
                    return
                }
                val rendersDir = File(app.filesDir, RENDERS_DIR).apply { mkdirs() }
                renderFile = File(rendersDir, "${job.id}.${StorageManager.PREVIEW_FILE_EXT}")
                thumbFile = thumbFileFor(app, job.id, configHash)

                // Save bounded 1600px lossy WebP (q82) preview cache + 512px WebP (q82) thumbnail
                // (derived from the single 1600px downscale rather than scanning full-res pixels
                // twice) in parallel with single-pass EXIF-injected JPEG staging when auto-publish
                // to gallery is enabled.
                try {
                    coroutineScope {
                        val publishStageJob = if (job.publishToGallery) {
                            async(dispatchers.io) {
                                val stage = File.createTempFile(
                                    "spectrafilm-publish-",
                                    ".jpg.tmp",
                                    app.cacheDir,
                                )
                                try {
                                    val exifApp1 = runCatching {
                                        val sourceExif = readSourceExif(
                                            ctx = app,
                                            sourceUri = job.contentUri,
                                            keepGps = false,
                                            sidecarMetadata = resolvedSourceMeta.takeUnless { it.isEmpty },
                                            overrideOpticalTags = !job.isExternalImport && !resolvedSourceMeta.isEmpty,
                                        )
                                        buildExifApp1Segment(
                                            cacheDir = app.cacheDir,
                                            source = sourceExif,
                                            outW = outWidth,
                                            outH = outHeight,
                                            outputColorSpace = OutputExifColorSpace.SRGB,
                                        )
                                    }.getOrNull()
                                    FileOutputStream(stage).use { fos ->
                                        val bos = BufferedOutputStream(fos, 64 * 1024)
                                        val compressOut: OutputStream = if (exifApp1 != null) {
                                            ExifInjectingJpegOutputStream(bos, exifApp1)
                                        } else {
                                            bos
                                        }
                                        check(bmp.compress(Bitmap.CompressFormat.JPEG, 92, compressOut)) {
                                            "相册导出 JPEG 压缩失败"
                                        }
                                        compressOut.flush()
                                    }
                                    galleryPublishExifInjected = exifApp1 != null
                                    galleryPublishTemp = stage
                                } catch (t: Throwable) {
                                    runCatching { stage.delete() }
                                    throw t
                                }
                            }
                        } else null
                        val previewAndThumbJob = async(dispatchers.io) {
                            val previewBmp = scaleBitmapToLongEdge(bmp, StorageManager.RENDER_PREVIEW_LONG_EDGE_PX)
                            try {
                                coroutineScope {
                                    val mainJob = async(dispatchers.io) {
                                        StorageManager.writePreviewAtomically(renderFile, previewBmp)
                                        // Remove legacy full-res .jpg cache for this id if migrating to .webp.
                                        runCatching { File(rendersDir, "${job.id}.jpg").takeIf { it.isFile }?.delete() }
                                    }
                                    val thumbJob = async(dispatchers.io) {
                                        val thumb = copyBitmapForThumb(previewBmp)
                                        if (thumb != null) {
                                            cachedThumbBitmap = thumb
                                            StorageManager.writePreviewAtomically(thumbFile, thumb)
                                            deleteObsoleteThumbs(app, job.id, thumbFile)
                                        }
                                    }
                                    mainJob.await()
                                    thumbJob.await()
                                }
                            } finally {
                                if (previewBmp !== bmp && !previewBmp.isRecycled) {
                                    previewBmp.recycle()
                                }
                            }
                        }
                        previewAndThumbJob.await()
                        publishStageJob?.await()
                    }
                } catch (t: Throwable) {
                    galleryPublishTemp?.let { runCatching { it.delete() } }
                    galleryPublishTemp = null
                    throw t
                }
                codecMs = (System.nanoTime() - tCodec0) / 1_000_000L
            } finally {
                simResult?.close()
                renderedBitmap?.let { if (!it.isRecycled) it.recycle() }
            }
            val encodeMs = (System.nanoTime() - tEnc0) / 1_000_000L
            val totalMs = (System.nanoTime() - totalStartNs) / 1_000_000L
            val monoDetail = monoFastTiming?.let {
                " monoLut=${it.lutBakeMs}ms(hit=${it.lutCacheHit}) monoFused=${it.fusedRenderMs}ms"
            } ?: ""

            Diag.i(
                "CameraDevelopQueue READY id=${job.id} look=$activeLookLabel raw=${job.isRaw} " +
                    "hash=$configHash total=${totalMs}ms (decode=${decodeMs}ms norm=${normMs}ms sim=${simMs}ms " +
                    "enc=${encodeMs}ms[gradePack=${gradeAndPackMs}ms codec=${codecMs}ms$monoDetail]) " +
                    "autoWb=($autoWbTempStat, $autoWbTintStat) ev=$meteredEvStat " +
                    "engine=[$engineTimingRaw]",
            )

            val prevRecord = CaptureFilmRoll.records.value.firstOrNull { it.id == job.id }
            if (prevRecord == null) {
                Diag.i("CameraDevelopQueue record ${job.id} deleted before finalize; cleaning up outputs")
                runCatching { renderFile.delete() }
                runCatching { thumbFile.delete() }
                galleryPublishTemp?.let { runCatching { it.delete() } }
                galleryPublishTemp = null
                return
            }
            val nextRevision = prevRecord.revision + 1L
            LightboxThumbCache.evict(prevRecord?.thumbFilePath)
            LightboxThumbCache.evict(thumbFile.absolutePath)
            cachedThumbBitmap?.let { thumbBmp ->
                LightboxThumbCache.put(
                    LightboxThumbCache.cacheKey(thumbFile.absolutePath, configHash, nextRevision),
                    thumbBmp,
                )
            }
            CaptureFilmRoll.updateById(app, job.id) { rec ->
                rec.copy(
                    status = DevelopStatus.READY,
                    stageText = "",
                    progress = 1f,
                    renderedFilePath = renderFile.absolutePath,
                    thumbFilePath = thumbFile.absolutePath,
                    galleryUri = if (customState != null) rec.galleryUri else null,
                    decodeMs = decodeMs,
                    normMs = normMs,
                    simMs = simMs,
                    encodeMs = encodeMs,
                    totalDevelopMs = totalMs,
                    autoWbTemp = autoWbTempStat,
                    autoWbTint = autoWbTintStat,
                    meteredEv = meteredEvStat,
                    engineTimingSummary = engineTimingSummary,
                    filmDisplayName = activeLookLabel,
                    revision = nextRevision,
                    renderConfigHash = configHash,
                    aspectRatio = GrainAspectRatio.sanitize(finalState.aspectRatio),
                    cameraModel = resolvedSourceMeta.let { meta ->
                        com.spectrafilm.app.PhotoInfoFormat.camera(meta.make, meta.model)
                    } ?: rec.cameraModel,
                    lensModel = resolvedSourceMeta.let { meta ->
                        com.spectrafilm.app.PhotoInfoFormat.lens(meta.lensMake, meta.lensModel)
                    } ?: rec.lensModel,
                    equivFocalMm = resolvedSourceMeta.equivFocalLength35mm
                        ?: resolvedSourceMeta.focalLengthMm?.toInt()?.takeIf { it > 0 }
                        ?: rec.equivFocalMm,
                    iso = resolvedSourceMeta.iso ?: rec.iso,
                    exposureNs = resolvedSourceMeta.exposureTimeSec?.let { (it * 1_000_000_000.0).toLong() }
                        ?: rec.exposureNs,
                    errorMessage = null,
                )
            }
            _uiState.update {
                it.copy(
                    lastCompletedId = job.id,
                    lastCompletedMs = totalMs,
                    lastError = null,
                )
            }

            // Publish EXIF-tagged full-res JPEG to MediaStore (deleting its temp stage immediately)
            // and enforce the global 300 MiB preview cache LRU budget off the critical path.
            val publishStage = galleryPublishTemp
            val exifAlreadyInjected = galleryPublishExifInjected
            app.appContainer.processScope.launch(dispatchers.io) {
                if (job.publishToGallery && publishStage != null) {
                    try {
                        if (!exifAlreadyInjected) {
                            runCatching {
                                val sourceExif = readSourceExif(
                                    ctx = app,
                                    sourceUri = job.contentUri,
                                    keepGps = false,
                                    sidecarMetadata = resolvedSourceMeta.takeUnless { it.isEmpty },
                                    overrideOpticalTags = !job.isExternalImport && !resolvedSourceMeta.isEmpty,
                                )
                                writeExifToPath(
                                    publishStage.absolutePath,
                                    sourceExif,
                                    outWidth,
                                    outHeight,
                                    OutputExifColorSpace.SRGB,
                                )
                            }.onFailure {
                                Diag.w("CameraDevelopQueue EXIF write failed: ${it.message}")
                            }
                        }
                        val published = runCatching {
                            publishJpegFileToGallery(app, publishStage, "${job.id}.jpg")
                        }.onFailure {
                            Diag.w("CameraDevelopQueue gallery publish failed: ${it.message}")
                        }.getOrNull()
                        if (published != null) {
                            CaptureFilmRoll.updateById(app, job.id) { it.copy(galleryUri = published) }
                        }
                    } finally {
                        runCatching { publishStage.delete() }
                    }
                }
                StorageManager.enforcePreviewCacheBudgetThrottled(app)
            }
        } finally {
            linearImageRef?.close()
            DevelopGpuSession.trimBuffersAfterRender("camera develop")
        }
    }

    private fun summarizeEngineTimings(raw: String): String {
        if (raw.isBlank()) return ""
        val tokens = raw.trim().split(Regex("\\s+"))
        val stageKeys = listOf(
            "preprocess" to "测光",
            "filming_expose" to "曝光",
            "halation" to "红晕",
            "exposure_log10" to "对数",
            "develop" to "显影",
            "dir_couplers" to "耦合",
            "grain" to "颗粒",
            "print_expose" to "印相",
            "print_develop" to "印相显影",
            "scan" to "扫描",
        )
        val map = LinkedHashMap<String, String>()
        for (tok in tokens) {
            val eq = tok.indexOf('=')
            if (eq > 0) map[tok.substring(0, eq)] = tok.substring(eq + 1)
        }
        val parts = ArrayList<String>(12)
        for ((k, label) in stageKeys) {
            val v = map[k]?.toDoubleOrNull() ?: continue
            if (v >= 5.0) parts.add("$label${v.toInt()}ms")
        }
        val gpuFlags = ArrayList<String>(4)
        map["gpu_resident"]?.let { v ->
            val st = v.substringBefore('/')
            val why = v.substringAfter('/', "").substringBefore('/')
            val note = if (why.isNotEmpty() && why != "none" && why != "-") "($why)" else ""
            gpuFlags.add("res:$st$note")
        }
        map["gpu_halation"]?.let { v ->
            val st = v.substringBefore('/')
            val why = v.substringAfter('/', "").substringBefore('/')
            val note = if (why.isNotEmpty() && why != "none" && why != "-") "($why)" else ""
            gpuFlags.add("hal:$st$note")
        }
        map["gpu_grain"]?.let { v ->
            val st = v.substringBefore('/')
            val why = v.substringAfter('/', "").substringBefore('/')
            val note = if (why.isNotEmpty() && why != "none" && why != "-") "($why)" else ""
            gpuFlags.add("grn:$st$note")
        }
        map["gpu_scan"]?.let { gpuFlags.add("scan:gpu") }
        val head = parts.joinToString("·")
        val tail = if (gpuFlags.isNotEmpty()) " | GPU[" + gpuFlags.joinToString(",") + "]" else ""
        return (head + tail).trim()
    }

    private fun publishJpegFileToGallery(app: Context, jpegFile: File, displayName: String): String? {
        if (!jpegFile.isFile) return null
        val values = android.content.ContentValues().apply {
            put(android.provider.MediaStore.Images.Media.DISPLAY_NAME, displayName)
            put(android.provider.MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q) {
                put(android.provider.MediaStore.Images.Media.RELATIVE_PATH, "Pictures/Vora")
                put(android.provider.MediaStore.Images.Media.IS_PENDING, 1)
            }
        }
        val resolver = app.contentResolver
        val uri = resolver.insert(android.provider.MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
            ?: return null
        return try {
            resolver.openOutputStream(uri)?.use { out ->
                jpegFile.inputStream().use { input -> input.copyTo(out) }
            } ?: error("openOutputStream returned null")
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q) {
                val done = android.content.ContentValues().apply {
                    put(android.provider.MediaStore.Images.Media.IS_PENDING, 0)
                }
                resolver.update(uri, done, null, null)
            }
            uri.toString()
        } catch (t: Throwable) {
            runCatching { resolver.delete(uri, null, null) }
            throw t
        }
    }
}
