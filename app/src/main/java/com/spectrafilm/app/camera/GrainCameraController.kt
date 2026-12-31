/*
 * Spektrafilm for Android — universal Camera2 multi-lens RAW/DNG & JPEG capture controller. GPLv3.
 * Film modeling powered by spektrafilm.
 *
 * Drives Camera2 sessions on a dedicated HandlerThread with:
 *  - Process-wide serialized close -> await onClosed (<= 1500ms) -> open lifecycle management
 *    via [CameraLifecycleCoordinator] (preventing ERROR_MAX_CAMERAS_IN_USE / error=2 races).
 *  - Automatic backoff retry (300ms -> 600ms -> 1000ms, up to 3 attempts) on transient hardware
 *    errors (ERROR_MAX_CAMERAS_IN_USE / ERROR_CAMERA_IN_USE / ERROR_CAMERA_DEVICE).
 *  - Full-path state gating & defensive exception handling around every CameraDevice /
 *    CameraCaptureSession invocation so stale handles never crash the app.
 *  - Automatic multi-tier lens fallback:
 *      1. Direct physical sub-camera open ([LensOpenStrategy.DIRECT_PHYSICAL]) when openable.
 *      2. Logical parent open + OutputConfiguration.setPhysicalCameraId ([LensOpenStrategy.LOGICAL_PARENT_PHYSICAL]).
 *      3. Logical camera open + CONTROL_ZOOM_RATIO (API 30+) / SCALER_CROP_REGION (< API 30)
 *         ([LensOpenStrategy.LOGICAL_ZOOM]) when OEMs restrict physical sub-camera streams.
 *
 * Every CaptureRequest parameter (lens shading map, AF/AE/AWB modes, metering regions, EV,
 * ISO/exposure clamping, zoom) is dynamically gated against the active lens's CameraCharacteristics,
 * and DngCreator always receives the exact CameraCharacteristics of the capturing sensor.
 */
package com.spectrafilm.app.camera

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.ImageFormat
import android.graphics.Rect
import android.hardware.camera2.CameraAccessException
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureFailure
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.DngCreator
import android.hardware.camera2.TotalCaptureResult
import android.hardware.camera2.params.MeteringRectangle
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.media.Image
import android.media.ImageReader
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.view.Surface
import androidx.core.content.FileProvider
import androidx.exifinterface.media.ExifInterface
import com.spectrafilm.app.Diag
import com.spectrafilm.app.SharedSourceCopies
import com.spectrafilm.app.CameraBaseMetadata
import com.spectrafilm.app.SourceCameraMetadata
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.roundToInt

internal enum class CameraFlashMode { OFF, AUTO, ON }

internal data class CapturedFrame(
    val id: String,
    val file: File,
    val contentUri: Uri,
    val displayName: String,
    val isRaw: Boolean,
    val lensLabel: String,
    val equivFocalMm: Int,
    val captureMs: Long,
    val dngWriteMs: Long,
    val iso: Int?,
    val exposureNs: Long?,
    val capturedAtMs: Long,
    val exifOrientation: Int = ExifInterface.ORIENTATION_NORMAL,
    val captureWidth: Int = 0,
    val captureHeight: Int = 0,
    /** Exact optical metadata resolved from the actual capturing physical sensor. */
    val opticalMetadata: SourceCameraMetadata = SourceCameraMetadata.EMPTY,
    /** Digital zoom ratio to apply as WYSIWYG center crop on uncropped RAW DNG (>1.01 when zoomed). */
    val digitalZoomRatio: Float = 1.0f,
    /** Expected full uncropped RAW sensor frame dimensions (used to guard against HAL pre-crop). */
    val rawSensorFullWidth: Int = 0,
    val rawSensorFullHeight: Int = 0,
)

internal class GrainCameraController(
    context: Context,
    private val coordinator: CameraLifecycleCoordinator = CameraLifecycleCoordinator.shared,
) {
    private val app: Context = context.applicationContext
    private val cameraManager = app.getSystemService(Context.CAMERA_SERVICE) as CameraManager
    private val ownerId: Long = OWNER_ID_SEQ.incrementAndGet()

    private val camThread = HandlerThread("VoraCamera2-$ownerId").apply { start() }
    private val camHandler = Handler(camThread.looper)
    private val controllerScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    // Fast non-blocking state guard protecting device/session field snapshots.
    private val stateLock = Any()
    // Serializes single-shot still capture so concurrent shutter taps cannot overlap.
    private val captureOpLock = Mutex()
    // Serializes dynamic repeating-request updates against each other.
    private val requestOpLock = Mutex()

    private val requestEpoch = AtomicLong(0L)
    private val sessionGeneration = AtomicLong(0L)
    private val released = AtomicBoolean(false)
    @Volatile private var foregroundActive: Boolean = true

    private var activeHandle: AndroidCameraHandle? = null
    private var inFlightHandle: AndroidCameraHandle? = null
    private var activeLens: CameraLensInfo? = null
    private var activeCharacteristics: CameraCharacteristics? = null
    private var activeOpenId: String? = null
    private var activePhysicalIdViaParent: String? = null
    private var cameraDevice: CameraDevice? = null
    private var captureSession: CameraCaptureSession? = null
    private var imageReader: ImageReader? = null
    private var previewSurface: Surface? = null

    // Remembered latest user intent for automatic runtime backoff recovery.
    @Volatile private var lastRequestedLens: CameraLensInfo? = null
    @Volatile private var lastPreviewSurface: Surface? = null
    @Volatile private var recoveryJob: Job? = null

    private var currentUserEvOffset: Float = 0f
    private var currentEvCompensationSteps: Int? = null
    private var currentFlashMode: CameraFlashMode = CameraFlashMode.OFF
    @Volatile private var currentHardwareZoomRatio: Float = 1f
    @Volatile private var currentTargetEquiv35mm: Float? = null

    private val _lifecycleState = MutableStateFlow(CameraLifecycleSnapshot())
    val lifecycleState: StateFlow<CameraLifecycleSnapshot> = _lifecycleState.asStateFlow()

    private val _activeEffectiveLens = MutableStateFlow<CameraLensInfo?>(null)
    val activeEffectiveLens: StateFlow<CameraLensInfo?> = _activeEffectiveLens.asStateFlow()

    // Remember strategies permanently rejected by this device's HAL (never polluted by transient error=1/2/4).
    private val failedDirectPhysicalIds = HashSet<String>()
    private val failedParentPhysicalIds = HashSet<String>()

    // Pending single-shot capture deferreds (synchronized on captureLock).
    private val captureLock = Any()
    private var pendingImage: CompletableDeferred<Image>? = null
    private var pendingResult: CompletableDeferred<TotalCaptureResult>? = null

    /**
     * Tracks foreground/active state of the hosting CameraScreen.
     * Passing `false` immediately stops recovery attempts and synchronously initiates
     * ordered Camera2 release so backgrounding or leaving to Lightbox/Editor never holds the sensor.
     */
    fun setForegroundActive(active: Boolean) {
        foregroundActive = active
        if (!active) {
            closeCameraImmediately()
        }
    }

    /**
     * Synchronous, main-thread-safe teardown for `ON_PAUSE` / `ON_STOP` / route exit.
     * Immediately issues `stopRepeating -> closeSession -> closeDevice` without blocking the UI
     * thread, and registers the handle in [coordinator] so any subsequent open still awaits `onClosed`.
     */
    fun closeCameraImmediately() {
        requestEpoch.incrementAndGet()
        cancelRecoveryJob()
        failPendingCapture(CancellationException("Camera closed"))
        clearLocalSessionRefs(nextState = if (released.get()) CameraLifecycleState.RELEASED else CameraLifecycleState.CLOSED)
        coordinator.closeImmediatelySync(ownerId)
    }

    /**
     * Opens [lens] with strict serialized teardown of any prior camera handle (including awaiting
     * `StateCallback.onClosed()` up to 1500ms), automatic backoff retry on transient `error=2/1/4`
     * (`300ms -> 600ms -> 1000ms`), and automatic graceful degradation across strategies:
     *   DIRECT_PHYSICAL -> LOGICAL_PARENT_PHYSICAL -> LOGICAL_ZOOM (using logicalFallbackLens).
     * Returns the actual effective [CameraLensInfo] that succeeded so UI badges/ranges stay exact.
     */
    suspend fun openLens(
        lens: CameraLensInfo,
        surface: Surface,
        evExposureOffset: Float,
        flashMode: CameraFlashMode,
        hardwareZoomRatio: Float = lens.logicalZoomRatio,
        targetEquiv35mm: Float? = null,
    ): Result<CameraLensInfo> {
        val myEpoch = requestEpoch.incrementAndGet()
        cancelRecoveryJob()

        synchronized(stateLock) {
            this.currentUserEvOffset = evExposureOffset
            this.currentFlashMode = flashMode
            this.currentHardwareZoomRatio = hardwareZoomRatio.takeIf { it.isFinite() && it > 0f } ?: 1f
            this.currentTargetEquiv35mm = targetEquiv35mm
        }
        lastRequestedLens = lens
        lastPreviewSurface = surface

        if (released.get() || !foregroundActive) {
            updateLifecycleState(
                CameraLifecycleSnapshot(
                    state = if (released.get()) CameraLifecycleState.RELEASED else CameraLifecycleState.CLOSED,
                ),
            )
            return Result.failure(CancellationException("相机不在前台活跃状态"))
        }
        if (!surface.isValid) {
            updateLifecycleState(CameraLifecycleSnapshot(state = CameraLifecycleState.CLOSED))
            return Result.failure(IllegalStateException("取景器尚未就绪"))
        }

        // Fast path: smooth logical zoom switch on the exact same open Camera2 session (no flicker).
        val canFastSwitchZoom = synchronized(stateLock) {
            val current = activeLens
            _lifecycleState.value.isReadyForRequests &&
                activeHandle != null &&
                cameraDevice != null &&
                captureSession != null &&
                previewSurface === surface &&
                surface.isValid &&
                current != null &&
                current.sessionKey == lens.sessionKey &&
                lens.openStrategy == LensOpenStrategy.LOGICAL_ZOOM
        }
        if (canFastSwitchZoom) {
            val fastApplied = requestOpLock.withLock {
                synchronized(stateLock) {
                    if (!_lifecycleState.value.isReadyForRequests ||
                        activeLens?.sessionKey != lens.sessionKey ||
                        previewSurface !== surface ||
                        !surface.isValid
                    ) {
                        false
                    } else {
                        activeLens = lens
                        currentFlashMode = flashMode
                        refreshAePlanLocked(lens)
                        true
                    }
                }.let { ready ->
                    if (!ready) false else applyRepeatingPreviewSafe()
                }
            }
            if (fastApplied) {
                _activeEffectiveLens.value = lens
                return Result.success(lens)
            }
        }

        return openLensSerialized(lens = lens, surface = surface, expectedEpoch = myEpoch)
    }

    private suspend fun openLensSerialized(
        lens: CameraLensInfo,
        surface: Surface,
        expectedEpoch: Long,
    ): Result<CameraLensInfo> {
        failPendingCapture(CancellationException("Camera switching lens"))
        clearLocalSessionRefs(nextState = CameraLifecycleState.CLOSING)

        val attempts = buildOpenAttempts(lens)
        var lastError: Throwable? = null

        for (attempt in attempts) {
            if (!isEpochActive(expectedEpoch, surface)) {
                updateLifecycleState(
                    CameraLifecycleSnapshot(
                        state = if (released.get()) CameraLifecycleState.RELEASED else CameraLifecycleState.CLOSED,
                    ),
                )
                return Result.failure(CancellationException("Camera open superseded or backgrounded"))
            }

            val openResult = coordinator.openWithBackoff(
                cameraId = attempt.effectiveOpenId,
                isForegroundActive = { isEpochActive(expectedEpoch, surface) },
                onStateChange = { snap ->
                    if (expectedEpoch == requestEpoch.get() && !released.get()) {
                        updateLifecycleState(snap)
                    }
                },
                openBlock = { registerHandle ->
                    openAndStartSessionWithHandle(
                        openId = attempt.effectiveOpenId,
                        physicalId = attempt.effectivePhysicalId,
                        lens = attempt,
                        surface = surface,
                        registerHandle = registerHandle,
                    )
                },
            )

            if (openResult.isSuccess) {
                _activeEffectiveLens.value = attempt
                if (attempt.openStrategy != lens.openStrategy || attempt.cameraId != lens.cameraId) {
                    Diag.i(
                        "VoraCamera fallback succeeded: requested=${lens.cameraId}(${lens.openStrategy}) " +
                            "-> effective=${attempt.cameraId}(${attempt.openStrategy},zoom=${attempt.logicalZoomRatio},${attempt.captureFormat})",
                    )
                }
                return Result.success(attempt)
            }

            val err = openResult.exceptionOrNull()
            if (err is CancellationException) {
                throw err
            }
            lastError = err
            // Never permanently blacklist a physical lens due to transient error=1/2/4 occupancy errors.
            if (!CameraRetryPolicy.isRetryableFailure(err)) {
                if (attempt.openStrategy == LensOpenStrategy.DIRECT_PHYSICAL && attempt.parentLogicalId != null) {
                    synchronized(failedDirectPhysicalIds) { failedDirectPhysicalIds.add(attempt.cameraId) }
                } else if (attempt.openStrategy == LensOpenStrategy.LOGICAL_PARENT_PHYSICAL) {
                    synchronized(failedParentPhysicalIds) { failedParentPhysicalIds.add(attempt.cameraId) }
                }
            }
            Diag.w(
                "VoraCamera open attempt exhausted: openId=${attempt.effectiveOpenId} " +
                    "physicalId=${attempt.effectivePhysicalId} strategy=${attempt.openStrategy} " +
                    "err=${err?.message}",
            )
            clearLocalSessionRefs(nextState = CameraLifecycleState.CLOSING)
            coordinator.closeExclusive(ownerId)
        }

        val finalError = lastError ?: IllegalStateException("无法打开相机镜头 ${lens.cameraId}")
        if (isEpochActive(expectedEpoch, surface)) {
            updateLifecycleState(
                CameraLifecycleSnapshot(
                    state = CameraLifecycleState.ERROR,
                    cameraId = lens.effectiveOpenId,
                    retryAttempt = CameraRetryPolicy.DEFAULT_RETRY_BACKOFF_MS.size,
                    maxRetries = CameraRetryPolicy.DEFAULT_RETRY_BACKOFF_MS.size,
                    lastErrorCode = CameraRetryPolicy.extractErrorCode(finalError),
                    lastErrorMessage = finalError.message ?: finalError.javaClass.simpleName,
                ),
            )
        }
        return Result.failure(finalError)
    }

    /**
     * Smoothly updates hardware zoom (CONTROL_ZOOM_RATIO on API 30+, SCALER_CROP_REGION on
     * API <= 29) on the already-open Camera2 session without tearing down or reopening the camera.
     * Works uniformly across Architecture A (logical single-stream), Architecture B (in-lens
     * digital zoom between physical transitions), and Architecture C (single-lens digital zoom).
     */
    suspend fun setHardwareZoom(zoomRatio: Float, targetEquiv35mm: Float? = null) = requestOpLock.withLock {
        val safeZoom = if (zoomRatio.isFinite() && zoomRatio > 0f) zoomRatio else 1f
        val shouldApply = synchronized(stateLock) {
            val prevZoom = currentHardwareZoomRatio
            currentHardwareZoomRatio = safeZoom
            currentTargetEquiv35mm = targetEquiv35mm
            if (!canIssueHardwareRequestLocked()) return@synchronized false
            kotlin.math.abs(prevZoom - safeZoom) >= 0.002f
        }
        if (shouldApply) {
            applyRepeatingPreviewSafe()
        }
    }

    /**
     * Smoothly updates logical zoom ratio when staying on an already-open logical camera session.
     */
    suspend fun updateLogicalZoom(lens: CameraLensInfo) = requestOpLock.withLock {
        val shouldApply = synchronized(stateLock) {
            if (!canIssueHardwareRequestLocked()) return@synchronized false
            val current = activeLens ?: return@synchronized false
            if (current.sessionKey != lens.sessionKey || lens.openStrategy != LensOpenStrategy.LOGICAL_ZOOM) {
                return@synchronized false
            }
            activeLens = lens
            currentHardwareZoomRatio = lens.logicalZoomRatio
            currentTargetEquiv35mm = lens.equiv35mmMm
            true
        }
        if (shouldApply) {
            _activeEffectiveLens.value = lens
            applyRepeatingPreviewSafe()
        }
    }

    private fun buildOpenAttempts(lens: CameraLensInfo): List<CameraLensInfo> {
        val attempts = mutableListOf<CameraLensInfo>()
        val directBlocked = synchronized(failedDirectPhysicalIds) { lens.cameraId in failedDirectPhysicalIds }
        val parentBlocked = synchronized(failedParentPhysicalIds) { lens.cameraId in failedParentPhysicalIds }
        if (lens.openStrategy == LensOpenStrategy.DIRECT_PHYSICAL) {
            if (lens.parentLogicalId == null || !directBlocked) {
                attempts.add(lens)
            }
            if (lens.parentLogicalId != null &&
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.P &&
                !parentBlocked
            ) {
                attempts.add(lens.copy(openStrategy = LensOpenStrategy.LOGICAL_PARENT_PHYSICAL))
            }
        } else if (lens.openStrategy == LensOpenStrategy.LOGICAL_PARENT_PHYSICAL) {
            if (!parentBlocked) {
                attempts.add(lens)
            }
        } else {
            attempts.add(lens)
        }
        if (lens.openStrategy != LensOpenStrategy.LOGICAL_ZOOM && lens.logicalFallbackLens != null) {
            attempts.add(lens.logicalFallbackLens)
        }
        return attempts.ifEmpty { listOf(lens) }
    }

    @SuppressLint("MissingPermission")
    private suspend fun openAndStartSessionWithHandle(
        openId: String,
        physicalId: String?,
        lens: CameraLensInfo,
        surface: Surface,
        registerHandle: (ManagedCameraHandle) -> Unit,
    ): AndroidCameraHandle {
        if (!surface.isValid) {
            throw IllegalStateException("取景器 Surface 已失效")
        }
        if (released.get() || !foregroundActive) {
            throw CancellationException("相机已退出前台")
        }

        val charsId = physicalId ?: openId
        val chars = try {
            cameraManager.getCameraCharacteristics(charsId)
        } catch (e: CameraAccessException) {
            throw mapCameraAccessException(openId, e)
        } catch (e: SecurityException) {
            throw IllegalStateException("缺少相机权限", e)
        }

        val gen = sessionGeneration.incrementAndGet()
        val handle = AndroidCameraHandle(
            ownerId = ownerId,
            cameraId = openId,
            sessionGeneration = gen,
        )
        synchronized(stateLock) {
            inFlightHandle = handle
        }
        registerHandle(handle)

        val format = if (lens.isRaw) ImageFormat.RAW_SENSOR else ImageFormat.JPEG
        val reader = ImageReader.newInstance(lens.captureSize.width, lens.captureSize.height, format, 3)
        reader.setOnImageAvailableListener({ r ->
            val img = runCatching { r.acquireNextImage() }.getOrNull() ?: return@setOnImageAvailableListener
            val target = synchronized(captureLock) { pendingImage }
            if (target == null || !target.complete(img)) {
                runCatching { img.close() }
            }
        }, camHandler)
        handle.imageReader = reader

        val openDeferred = CompletableDeferred<CameraDevice>()
        val sessionDeferred = CompletableDeferred<CameraCaptureSession>()
        handle.openSubmitted = true
        try {
            cameraManager.openCamera(
                openId,
                object : CameraDevice.StateCallback() {
                    override fun onOpened(camera: CameraDevice) {
                        if (handle.abandoned.get() || openDeferred.isCompleted || released.get()) {
                            handle.device = camera
                            handle.closeDeviceSafe()
                            return
                        }
                        handle.device = camera
                        if (!openDeferred.complete(camera)) {
                            handle.closeDeviceSafe()
                        }
                    }

                    override fun onClosed(camera: CameraDevice) {
                        Diag.i("VoraCamera onClosed camera=$openId gen=$gen")
                        handle.markOnClosed()
                    }

                    override fun onDisconnected(camera: CameraDevice) {
                        Diag.w("VoraCamera onDisconnected camera=$openId gen=$gen")
                        handle.device = camera
                        val wasSessionReady = synchronized(stateLock) {
                            handle.abandoned.set(true)
                            handle.sessionReady.get()
                        }
                        handle.closeDeviceSafe()
                        val err = CameraHardwareErrorException(openId, CameraRetryPolicy.ERROR_CAMERA_IN_USE)
                        when {
                            !openDeferred.isCompleted -> openDeferred.completeExceptionally(err)
                            !sessionDeferred.isCompleted -> sessionDeferred.completeExceptionally(err)
                            wasSessionReady -> onActiveDeviceRuntimeError(
                                failedHandle = handle,
                                errorCode = CameraRetryPolicy.ERROR_CAMERA_IN_USE,
                                reason = "Camera $openId disconnected",
                            )
                        }
                    }

                    override fun onError(camera: CameraDevice, error: Int) {
                        Diag.w("VoraCamera onError camera=$openId error=$error gen=$gen")
                        handle.device = camera
                        val wasSessionReady = synchronized(stateLock) {
                            handle.abandoned.set(true)
                            handle.sessionReady.get()
                        }
                        handle.closeDeviceSafe()
                        val err = CameraHardwareErrorException(openId, error)
                        when {
                            !openDeferred.isCompleted -> openDeferred.completeExceptionally(err)
                            !sessionDeferred.isCompleted -> sessionDeferred.completeExceptionally(err)
                            wasSessionReady -> onActiveDeviceRuntimeError(
                                failedHandle = handle,
                                errorCode = error,
                                reason = "Camera $openId error=$error",
                            )
                        }
                    }
                },
                camHandler,
            )
        } catch (e: CameraAccessException) {
            handle.openSubmitted = false
            handle.closeAuxSafe()
            handle.closedDeferred.complete(Unit)
            throw mapCameraAccessException(openId, e)
        } catch (e: SecurityException) {
            handle.openSubmitted = false
            handle.closeAuxSafe()
            handle.closedDeferred.complete(Unit)
            throw IllegalStateException("缺少相机权限", e)
        } catch (e: IllegalArgumentException) {
            handle.openSubmitted = false
            handle.closeAuxSafe()
            handle.closedDeferred.complete(Unit)
            throw IllegalStateException("无效的相机 ID $openId", e)
        } catch (e: IllegalStateException) {
            handle.openSubmitted = false
            handle.closeAuxSafe()
            handle.closedDeferred.complete(Unit)
            throw e
        }

        val device = withTimeoutOrNull(6000L) { openDeferred.await() }
            ?: throw CameraHardwareErrorException(openId, CameraRetryPolicy.ERROR_CAMERA_DEVICE)
        if (!surface.isValid || handle.abandoned.get() || released.get() || !foregroundActive) {
            throw CancellationException("Camera surface or foreground changed before session configure")
        }

        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                val previewCfg = OutputConfiguration(surface).apply {
                    if (physicalId != null) setPhysicalCameraId(physicalId)
                }
                val captureCfg = OutputConfiguration(reader.surface).apply {
                    if (physicalId != null) setPhysicalCameraId(physicalId)
                }
                val sessionCfg = SessionConfiguration(
                    SessionConfiguration.SESSION_REGULAR,
                    listOf(previewCfg, captureCfg),
                    { cmd -> camHandler.post(cmd) },
                    object : CameraCaptureSession.StateCallback() {
                        override fun onConfigured(session: CameraCaptureSession) {
                            if (handle.abandoned.get() || !sessionDeferred.complete(session)) {
                                runCatching { session.close() }
                            }
                        }

                        override fun onConfigureFailed(session: CameraCaptureSession) {
                            sessionDeferred.completeExceptionally(
                                IllegalStateException("Session configure failed for camera $openId (physical=$physicalId)"),
                            )
                        }
                    },
                )
                device.createCaptureSession(sessionCfg)
            } else {
                @Suppress("DEPRECATION")
                device.createCaptureSession(
                    listOf(surface, reader.surface),
                    object : CameraCaptureSession.StateCallback() {
                        override fun onConfigured(session: CameraCaptureSession) {
                            if (handle.abandoned.get() || !sessionDeferred.complete(session)) {
                                runCatching { session.close() }
                            }
                        }

                        override fun onConfigureFailed(session: CameraCaptureSession) {
                            sessionDeferred.completeExceptionally(
                                IllegalStateException("Session configure failed for camera $openId"),
                            )
                        }
                    },
                    camHandler,
                )
            }
        } catch (e: CameraAccessException) {
            throw mapCameraAccessException(openId, e)
        } catch (e: IllegalStateException) {
            throw CameraHardwareErrorException(openId, CameraRetryPolicy.ERROR_CAMERA_DEVICE, e)
        } catch (e: IllegalArgumentException) {
            throw IllegalStateException("相机会话 Surface 配置失败: ${e.message}", e)
        }

        val session = withTimeoutOrNull(6000L) { sessionDeferred.await() }
            ?: throw CameraHardwareErrorException(openId, CameraRetryPolicy.ERROR_CAMERA_DEVICE)
        handle.session = session

        synchronized(stateLock) {
            if (inFlightHandle === handle) inFlightHandle = null
            activeHandle = handle
            activeLens = lens
            activeCharacteristics = chars
            activeOpenId = openId
            activePhysicalIdViaParent = physicalId
            cameraDevice = device
            captureSession = session
            imageReader = reader
            previewSurface = surface
            refreshAePlanLocked(lens)
        }

        // Start repeating preview immediately (guarded).
        val previewStarted = applyRepeatingPreviewInternal(
            device = device,
            session = session,
            surface = surface,
            lens = lens,
            expectedGen = gen,
            focusRegion = null,
            triggerRecoveryOnError = false,
        )
        if (!previewStarted) {
            throw CameraHardwareErrorException(openId, CameraRetryPolicy.ERROR_CAMERA_DEVICE)
        }
        val markedReady = synchronized(stateLock) {
            if (handle.abandoned.get() || released.get() || !foregroundActive || activeHandle !== handle) {
                false
            } else {
                handle.sessionReady.set(true)
                true
            }
        }
        if (!markedReady) {
            throw CameraHardwareErrorException(openId, CameraRetryPolicy.ERROR_CAMERA_DEVICE)
        }

        return handle
    }

    /**
     * Handles unexpected runtime `CameraDevice.StateCallback.onError` / `onDisconnected` after a
     * camera session was already running. Safely tears down the broken handle and, if foreground
     * active and the error is retryable (error=1/2/4), runs automatic backoff reconnection
     * (`300ms -> 600ms -> 1000ms`, up to 3 attempts) before surfacing an error to the UI.
     */
    private fun onActiveDeviceRuntimeError(
        failedHandle: AndroidCameraHandle,
        errorCode: Int,
        reason: String,
    ) {
        val wasActive = synchronized(stateLock) {
            if (activeHandle !== failedHandle) {
                false
            } else {
                activeHandle = null
                cameraDevice = null
                captureSession = null
                imageReader = null
                activeOpenId = null
                activePhysicalIdViaParent = null
                sessionGeneration.incrementAndGet()
                true
            }
        }
        if (!wasActive) {
            // Stale callback from a previously replaced camera device; ignore completely.
            return
        }

        coordinator.trackPendingClose(failedHandle)
        failPendingCapture(CameraHardwareErrorException(failedHandle.cameraId, errorCode))

        if (released.get() || !foregroundActive) {
            updateLifecycleState(
                CameraLifecycleSnapshot(
                    state = if (released.get()) CameraLifecycleState.RELEASED else CameraLifecycleState.CLOSED,
                ),
            )
            controllerScope.launch { coordinator.closeExclusive(ownerId) }
            return
        }

        val lensToRecover = lastRequestedLens
        val surfaceToRecover = lastPreviewSurface
        val retryable = CameraRetryPolicy.isRetryableErrorCode(errorCode)

        if (!retryable || lensToRecover == null || surfaceToRecover == null || !surfaceToRecover.isValid) {
            updateLifecycleState(
                CameraLifecycleSnapshot(
                    state = CameraLifecycleState.ERROR,
                    cameraId = failedHandle.cameraId,
                    lastErrorCode = errorCode,
                    lastErrorMessage = reason,
                ),
            )
            controllerScope.launch { coordinator.closeExclusive(ownerId) }
            return
        }

        val myEpoch = requestEpoch.incrementAndGet()
        val maxRetries = CameraRetryPolicy.DEFAULT_RETRY_BACKOFF_MS.size
        updateLifecycleState(
            CameraLifecycleSnapshot(
                state = CameraLifecycleState.RECOVERING,
                cameraId = failedHandle.cameraId,
                retryAttempt = 1,
                maxRetries = maxRetries,
                lastErrorCode = errorCode,
                lastErrorMessage = reason,
            ),
        )

        cancelRecoveryJob()
        recoveryJob = controllerScope.launch {
            runRuntimeBackoffRecovery(
                lens = lensToRecover,
                surface = surfaceToRecover,
                initialErrorCode = errorCode,
                initialReason = reason,
                expectedEpoch = myEpoch,
            )
        }
    }

    private suspend fun runRuntimeBackoffRecovery(
        lens: CameraLensInfo,
        surface: Surface,
        initialErrorCode: Int,
        initialReason: String,
        expectedEpoch: Long,
    ) {
        // First strictly wait for the broken handle's onClosed (bounded by 1500ms).
        coordinator.closeExclusive(ownerId)

        val backoffs = CameraRetryPolicy.DEFAULT_RETRY_BACKOFF_MS
        val maxRetries = backoffs.size
        var lastErr: Throwable = CameraHardwareErrorException(lens.effectiveOpenId, initialErrorCode)

        for (retryIdx in backoffs.indices) {
            if (!isEpochActive(expectedEpoch, surface)) {
                updateLifecycleState(
                    CameraLifecycleSnapshot(
                        state = if (released.get()) CameraLifecycleState.RELEASED else CameraLifecycleState.CLOSED,
                    ),
                )
                return
            }

            val attemptNumber = retryIdx + 1
            val waitMs = backoffs[retryIdx]
            Diag.w(
                "VoraCamera runtime recovery attempt $attemptNumber/$maxRetries " +
                    "for camera=${lens.effectiveOpenId} after error=$initialErrorCode (wait=${waitMs}ms)",
            )
            updateLifecycleState(
                CameraLifecycleSnapshot(
                    state = CameraLifecycleState.RECOVERING,
                    cameraId = lens.effectiveOpenId,
                    retryAttempt = attemptNumber,
                    maxRetries = maxRetries,
                    lastErrorCode = CameraRetryPolicy.extractErrorCode(lastErr) ?: initialErrorCode,
                    lastErrorMessage = lastErr.message ?: initialReason,
                ),
            )
            delay(waitMs)

            if (!isEpochActive(expectedEpoch, surface)) {
                updateLifecycleState(
                    CameraLifecycleSnapshot(
                        state = if (released.get()) CameraLifecycleState.RELEASED else CameraLifecycleState.CLOSED,
                    ),
                )
                return
            }

            val attempts = buildOpenAttempts(lens)
            for (attempt in attempts) {
                if (!isEpochActive(expectedEpoch, surface)) return
                try {
                    coordinator.openExclusive { registerHandle ->
                        openAndStartSessionWithHandle(
                            openId = attempt.effectiveOpenId,
                            physicalId = attempt.effectivePhysicalId,
                            lens = attempt,
                            surface = surface,
                            registerHandle = registerHandle,
                        )
                    }
                    _activeEffectiveLens.value = attempt
                    updateLifecycleState(
                        CameraLifecycleSnapshot(
                            state = CameraLifecycleState.OPEN,
                            cameraId = attempt.effectiveOpenId,
                            retryAttempt = 0,
                            maxRetries = maxRetries,
                        ),
                    )
                    Diag.i("VoraCamera runtime recovery succeeded on attempt $attemptNumber/$maxRetries")
                    return
                } catch (ce: CancellationException) {
                    throw ce
                } catch (err: Throwable) {
                    lastErr = err
                    Diag.w("VoraCamera runtime recovery attempt $attemptNumber failed: ${err.message}")
                    clearLocalSessionRefs(nextState = CameraLifecycleState.RECOVERING)
                    coordinator.closeExclusive(ownerId)
                    // On retryable error, let the outer backoff schedule delay before next attempt.
                    if (CameraRetryPolicy.isRetryableFailure(err)) break
                }
            }
        }

        if (isEpochActive(expectedEpoch, surface)) {
            updateLifecycleState(
                CameraLifecycleSnapshot(
                    state = CameraLifecycleState.ERROR,
                    cameraId = lens.effectiveOpenId,
                    retryAttempt = maxRetries,
                    maxRetries = maxRetries,
                    lastErrorCode = CameraRetryPolicy.extractErrorCode(lastErr) ?: initialErrorCode,
                    lastErrorMessage = lastErr.message ?: initialReason,
                ),
            )
        }
    }

    private fun applyRepeatingPreviewSafe(focusRegion: MeteringRectangle? = null): Boolean {
        val snap = synchronized(stateLock) {
            if (!canIssueHardwareRequestLocked()) return false
            val dev = cameraDevice ?: return false
            val sess = captureSession ?: return false
            val surf = previewSurface?.takeIf { it.isValid } ?: return false
            val l = activeLens ?: return false
            PreviewCallSnapshot(dev, sess, surf, l, sessionGeneration.get())
        }
        return applyRepeatingPreviewInternal(
            device = snap.device,
            session = snap.session,
            surface = snap.surface,
            lens = snap.lens,
            expectedGen = snap.generation,
            focusRegion = focusRegion,
            triggerRecoveryOnError = true,
        )
    }

    private fun applyRepeatingPreviewInternal(
        device: CameraDevice,
        session: CameraCaptureSession,
        surface: Surface,
        lens: CameraLensInfo,
        expectedGen: Long,
        focusRegion: MeteringRectangle?,
        triggerRecoveryOnError: Boolean,
    ): Boolean {
        if (!surface.isValid || expectedGen != sessionGeneration.get()) return false
        return try {
            val evSteps = synchronized(stateLock) { currentEvCompensationSteps }
            val builder = device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                addTarget(surface)
                set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
                CameraRequestPolicy.selectContinuousAfMode(lens.availableAfModes)?.let {
                    set(CaptureRequest.CONTROL_AF_MODE, it)
                }
                CameraRequestPolicy.selectAwbAutoMode(lens.availableAwbModes)?.let {
                    set(CaptureRequest.CONTROL_AWB_MODE, it)
                }
                applyFlashAndAe(this, lens, isStillCapture = false)
                evSteps?.let { steps ->
                    set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, steps)
                }
                applyZoomControl(this, lens)
                if (focusRegion != null) {
                    if (lens.maxAfRegions > 0) {
                        set(CaptureRequest.CONTROL_AF_REGIONS, arrayOf(focusRegion))
                    }
                    if (lens.maxAeRegions > 0) {
                        set(CaptureRequest.CONTROL_AE_REGIONS, arrayOf(focusRegion))
                    }
                }
            }
            session.setRepeatingRequest(
                builder.build(),
                null,
                camHandler,
            )
            true
        } catch (e: CameraAccessException) {
            handleHardwareException("setRepeatingRequest", e, triggerRecoveryOnError)
            false
        } catch (e: IllegalStateException) {
            handleHardwareException("setRepeatingRequest", e, triggerRecoveryOnError)
            false
        } catch (e: SecurityException) {
            handleHardwareException("setRepeatingRequest", e, triggerRecovery = false)
            false
        } catch (e: IllegalArgumentException) {
            handleHardwareException("setRepeatingRequest", e, triggerRecovery = false)
            false
        }
    }

    private fun refreshAePlanLocked(lens: CameraLensInfo) {
        currentEvCompensationSteps = CameraRequestPolicy.clampEvCompensationSteps(
            evOffset = currentUserEvOffset,
            minStep = lens.aeCompensationRange.lower,
            maxStep = lens.aeCompensationRange.upper,
            stepSize = lens.aeCompensationStep,
        )
    }

    suspend fun setExposureEv(ev: Float) = requestOpLock.withLock {
        val shouldApply = synchronized(stateLock) {
            currentUserEvOffset = ev
            val lens = activeLens ?: return@synchronized false
            val prevSteps = currentEvCompensationSteps
            refreshAePlanLocked(lens)
            currentEvCompensationSteps != prevSteps && canIssueHardwareRequestLocked()
        }
        if (shouldApply) {
            applyRepeatingPreviewSafe()
        }
    }

    suspend fun setFlashMode(mode: CameraFlashMode) = requestOpLock.withLock {
        val shouldApply = synchronized(stateLock) {
            if (mode == currentFlashMode) return@synchronized false
            currentFlashMode = mode
            canIssueHardwareRequestLocked()
        }
        if (shouldApply) {
            applyRepeatingPreviewSafe()
        }
    }

    /**
     * Trigger tap-to-focus & spot AE metering at normalized viewfinder coordinates [nx], [ny]
     * in [0, 1] (top-left origin on screen), accounting for [displayDegrees] and active zoom.
     * Ignored safely when the camera is CLOSING / CLOSED / OPENING / RECOVERING.
     */
    suspend fun triggerTapFocus(nx: Float, ny: Float, displayDegrees: Int = 0) = requestOpLock.withLock {
        val snap = synchronized(stateLock) {
            if (!canIssueHardwareRequestLocked()) return@withLock
            val dev = cameraDevice ?: return@withLock
            val sess = captureSession ?: return@withLock
            val surf = previewSurface?.takeIf { it.isValid } ?: return@withLock
            val l = activeLens ?: return@withLock
            PreviewCallSnapshot(dev, sess, surf, l, sessionGeneration.get())
        }

        val rect = mapTouchToSensorRect(nx, ny, snap.lens, displayDegrees)
        val region = MeteringRectangle(rect, MeteringRectangle.METERING_WEIGHT_MAX - 100)

        // Update repeating request with AF/AE regions (capability-gated & crash-guarded).
        if (!applyRepeatingPreviewSafe(focusRegion = region)) return@withLock

        val tapAfMode = CameraRequestPolicy.selectTapFocusAfMode(snap.lens.availableAfModes)
        if (tapAfMode == null && snap.lens.maxAeRegions <= 0) return@withLock

        // Fire one-shot AF trigger only when AF is actually supported by this lens.
        try {
            if (snap.generation != sessionGeneration.get() || !snap.surface.isValid) return@withLock
            val evSteps = synchronized(stateLock) { currentEvCompensationSteps }
            val trigger = snap.device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                addTarget(snap.surface)
                if (tapAfMode != null) {
                    set(CaptureRequest.CONTROL_AF_MODE, tapAfMode)
                    set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_START)
                }
                if (snap.lens.maxAfRegions > 0) {
                    set(CaptureRequest.CONTROL_AF_REGIONS, arrayOf(region))
                }
                if (snap.lens.maxAeRegions > 0) {
                    set(CaptureRequest.CONTROL_AE_REGIONS, arrayOf(region))
                }
                evSteps?.let { steps ->
                    set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, steps)
                }
                applyFlashAndAe(this, snap.lens, isStillCapture = false)
                applyZoomControl(this, snap.lens)
            }
            snap.session.capture(trigger.build(), null, camHandler)
        } catch (e: CameraAccessException) {
            handleHardwareException("triggerTapFocus", e, triggerRecovery = true)
        } catch (e: IllegalStateException) {
            handleHardwareException("triggerTapFocus", e, triggerRecovery = true)
        } catch (e: SecurityException) {
            handleHardwareException("triggerTapFocus", e, triggerRecovery = false)
        } catch (e: IllegalArgumentException) {
            handleHardwareException("triggerTapFocus", e, triggerRecovery = false)
        }
    }

    /**
     * Capture one full-resolution RAW DNG (or high-quality JPEG on non-RAW lenses),
     * persist to app-private `filesDir/captured/`, and return a durable FileProvider URI.
     * Refuses hardware calls gracefully whenever the camera is not in [CameraLifecycleState.OPEN].
     */
    suspend fun capturePhoto(
        deviceOrientationDeg: Int,
        manualIso: Int? = null,
        manualExposureTimeNs: Long? = null,
    ): Result<CapturedFrame> = captureOpLock.withLock {
        val snap = synchronized(stateLock) {
            if (!canIssueHardwareRequestLocked()) {
                return@withLock Result.failure(IllegalStateException("相机正在准备中，请稍候再拍"))
            }
            val dev = cameraDevice ?: return@withLock Result.failure(IllegalStateException("相机尚未就绪"))
            val sess = captureSession ?: return@withLock Result.failure(IllegalStateException("相机会话未就绪"))
            val reader = imageReader ?: return@withLock Result.failure(IllegalStateException("图像接收器未就绪"))
            val lens = activeLens ?: return@withLock Result.failure(IllegalStateException("当前镜头未知"))
            val fallbackChars = activeCharacteristics
                ?: return@withLock Result.failure(IllegalStateException("缺少镜头硬件参数"))
            val handle = activeHandle
                ?: return@withLock Result.failure(IllegalStateException("相机句柄未就绪"))
            if (!handle.retainAux()) {
                return@withLock Result.failure(IllegalStateException("图像接收器已关闭，请重试"))
            }
            CaptureCallSnapshot(
                handle = handle,
                device = dev,
                session = sess,
                reader = reader,
                lens = lens,
                fallbackChars = fallbackChars,
                generation = sessionGeneration.get(),
                userEvOffset = currentUserEvOffset,
                openId = activeOpenId,
                boundPhysicalId = activePhysicalIdViaParent,
                hardwareZoomRatio = currentHardwareZoomRatio,
                targetEquiv35mm = currentTargetEquiv35mm,
            )
        }

        val imgDeferred = CompletableDeferred<Image>()
        val resDeferred = CompletableDeferred<TotalCaptureResult>()
        synchronized(captureLock) {
            pendingImage = imgDeferred
            pendingResult = resDeferred
        }

        var acquiredImage: Image? = null
        try {
            val captureStartNs = System.nanoTime()
            val lens = snap.lens
            val jpegOrientation = computeJpegOrientation(lens, deviceOrientationDeg)
            val isManualExposure = manualIso != null && manualExposureTimeNs != null &&
                (lens.availableAeModes.isEmpty() || CaptureRequest.CONTROL_AE_MODE_OFF in lens.availableAeModes)
            val captureAeSteps = if (isManualExposure) {
                null
            } else {
                CameraRequestPolicy.clampEvCompensationSteps(
                    evOffset = snap.userEvOffset,
                    minStep = lens.aeCompensationRange.lower,
                    maxStep = lens.aeCompensationRange.upper,
                    stepSize = lens.aeCompensationStep,
                )
            }

            val request = try {
                if (snap.generation != sessionGeneration.get() || !snap.reader.surface.isValid) {
                    throw IllegalStateException("相机会话已变更，请重试")
                }
                snap.device.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE).apply {
                    addTarget(snap.reader.surface)
                    set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
                    CameraRequestPolicy.selectContinuousAfMode(lens.availableAfModes)?.let {
                        set(CaptureRequest.CONTROL_AF_MODE, it)
                    }
                    CameraRequestPolicy.selectAwbAutoMode(lens.availableAwbModes)?.let {
                        set(CaptureRequest.CONTROL_AWB_MODE, it)
                    }
                    applyZoomControl(this, lens)

                    // Defensive manual ISO / shutter clamping when explicitly requested.
                    val clampedIso = manualIso?.let { CameraRequestPolicy.clampIso(it, lens.isoRange) }
                    val clampedExpNs = manualExposureTimeNs?.let {
                        CameraRequestPolicy.clampExposureTimeNs(it, lens.exposureTimeRangeNs)
                    }
                    if (clampedIso != null && clampedExpNs != null &&
                        (lens.availableAeModes.isEmpty() || CaptureRequest.CONTROL_AE_MODE_OFF in lens.availableAeModes)
                    ) {
                        set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF)
                        set(CaptureRequest.SENSOR_SENSITIVITY, clampedIso)
                        set(CaptureRequest.SENSOR_EXPOSURE_TIME, clampedExpNs)
                    } else {
                        captureAeSteps?.let { steps ->
                            set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, steps)
                        }
                        applyFlashAndAe(this, lens, isStillCapture = true)
                    }

                    if (lens.isRaw) {
                        if (CameraRequestPolicy.shouldEnableLensShadingMap(lens.isRaw, lens.supportsLensShadingMapOn)) {
                            set(
                                CaptureRequest.STATISTICS_LENS_SHADING_MAP_MODE,
                                CaptureRequest.STATISTICS_LENS_SHADING_MAP_MODE_ON,
                            )
                        }
                    } else {
                        set(CaptureRequest.JPEG_QUALITY, 100.toByte())
                        set(CaptureRequest.JPEG_ORIENTATION, jpegOrientation)
                    }
                }.build()
            } catch (e: CameraAccessException) {
                handleHardwareException("capturePhoto.createRequest", e, triggerRecovery = true)
                return@withLock Result.failure(IllegalStateException("拍照请求失败，正在恢复相机", e))
            } catch (e: IllegalStateException) {
                handleHardwareException("capturePhoto.createRequest", e, triggerRecovery = true)
                return@withLock Result.failure(IllegalStateException("相机会话已断开，正在恢复", e))
            } catch (e: SecurityException) {
                handleHardwareException("capturePhoto.createRequest", e, triggerRecovery = false)
                return@withLock Result.failure(IllegalStateException("缺少相机权限", e))
            } catch (e: IllegalArgumentException) {
                handleHardwareException("capturePhoto.createRequest", e, triggerRecovery = false)
                return@withLock Result.failure(IllegalStateException("拍照输出缓冲已失效，请重试", e))
            }

            try {
                snap.session.capture(
                    request,
                    object : CameraCaptureSession.CaptureCallback() {
                        override fun onCaptureCompleted(
                            s: CameraCaptureSession,
                            req: CaptureRequest,
                            result: TotalCaptureResult,
                        ) {
                            resDeferred.complete(result)
                        }

                        override fun onCaptureFailed(
                            s: CameraCaptureSession,
                            req: CaptureRequest,
                            failure: CaptureFailure,
                        ) {
                            resDeferred.completeExceptionally(
                                IllegalStateException("抓拍失败 reason=${failure.reason}"),
                            )
                        }
                    },
                    camHandler,
                )
            } catch (e: CameraAccessException) {
                handleHardwareException("capturePhoto.capture", e, triggerRecovery = true)
                return@withLock Result.failure(IllegalStateException("硬件抓拍异常，正在恢复相机", e))
            } catch (e: IllegalStateException) {
                handleHardwareException("capturePhoto.capture", e, triggerRecovery = true)
                return@withLock Result.failure(IllegalStateException("相机会话已关闭，请重试", e))
            } catch (e: SecurityException) {
                handleHardwareException("capturePhoto.capture", e, triggerRecovery = false)
                return@withLock Result.failure(IllegalStateException("缺少相机权限", e))
            } catch (e: IllegalArgumentException) {
                handleHardwareException("capturePhoto.capture", e, triggerRecovery = false)
                return@withLock Result.failure(IllegalStateException("拍照参数无效，请重试", e))
            }

            val image = withTimeoutOrNull(8000L) { imgDeferred.await() }
                ?: return@withLock Result.failure(IllegalStateException("拍照超时，请重试"))
            acquiredImage = image
            val result = withTimeoutOrNull(8000L) { resDeferred.await() }
                ?: return@withLock Result.failure(IllegalStateException("拍照超时，请重试"))

            val captureMs = (System.nanoTime() - captureStartNs) / 1_000_000L
            val nowMs = System.currentTimeMillis()
            val stamp = SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US).format(Date(nowMs))
            val ext = if (lens.isRaw) "dng" else "jpg"
            val id = "VORA_${stamp}_${lens.cameraId}"
            val fileName = "$id.$ext"
            val outDir = File(app.filesDir, CAPTURED_DIR).apply { mkdirs() }
            val outFile = File(outDir, fileName)

            val rawImageWidth = image.width
            val rawImageHeight = image.height
            val resolvedDng = resolveCapturingLensCharacteristics(
                lens = lens,
                fallbackChars = snap.fallbackChars,
                result = result,
                imageWidth = rawImageWidth,
                imageHeight = rawImageHeight,
                boundPhysicalId = snap.boundPhysicalId,
                openId = snap.openId,
            )
            val iso = resolvedDng.captureResult.get(CaptureResult.SENSOR_SENSITIVITY)
                ?: result.get(CaptureResult.SENSOR_SENSITIVITY)
            val expNs = resolvedDng.captureResult.get(CaptureResult.SENSOR_EXPOSURE_TIME)
                ?: result.get(CaptureResult.SENSOR_EXPOSURE_TIME)
            val physicalSensorSize = resolvedDng.characteristics.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE)
            val switchedPhysical = lens.openStrategy == LensOpenStrategy.LOGICAL_ZOOM &&
                resolvedDng.cameraId != (snap.openId ?: lens.effectiveOpenId)
            val resolvedOptical = CameraOpticalMetadataResolver.resolve(
                resultFocalLengthMm = resolvedDng.captureResult.get(CaptureResult.LENS_FOCAL_LENGTH)
                    ?: result.get(CaptureResult.LENS_FOCAL_LENGTH),
                characteristicsFocalLengthMm = resolvedDng.characteristics
                    .get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.firstOrNull(),
                resultAperture = resolvedDng.captureResult.get(CaptureResult.LENS_APERTURE)
                    ?: result.get(CaptureResult.LENS_APERTURE),
                characteristicsAperture = resolvedDng.characteristics
                    .get(CameraCharacteristics.LENS_INFO_AVAILABLE_APERTURES)?.firstOrNull(),
                sensorWidthMm = physicalSensorSize?.width,
                sensorHeightMm = physicalSensorSize?.height,
                openStrategy = lens.openStrategy,
                requestedLogicalZoomRatio = snap.hardwareZoomRatio,
                switchedToDistinctPhysicalSensor = switchedPhysical,
                fallbackLensFocalMm = lens.focalLengthMm,
                fallbackLensEquiv35mm = lens.equiv35mmInt,
                fallbackLensAperture = lens.aperture,
                requestedTargetEquiv35mm = snap.targetEquiv35mm,
            )
            val baseMetadata = if (lens.isRaw) {
                val sensor = resolvedDng.captureResult
                val curves = runCatching {
                    val curve = sensor.get(CaptureResult.TONEMAP_CURVE) ?: result.get(CaptureResult.TONEMAP_CURVE)
                    if (curve == null) emptyList() else List(3) { channel ->
                        val count = curve.getPointCount(channel)
                        require(count in 2..1024)
                        FloatArray(count * 2).also { curve.copyColorCurve(channel, it, 0) }.toList()
                    }
                }.getOrDefault(emptyList())
                val black = runCatching {
                    (sensor.get(CaptureResult.SENSOR_DYNAMIC_BLACK_LEVEL)
                        ?: result.get(CaptureResult.SENSOR_DYNAMIC_BLACK_LEVEL))?.toList()
                }.getOrNull().orEmpty().filter { it.isFinite() }
                val steps = sensor.get(CaptureResult.CONTROL_AE_EXPOSURE_COMPENSATION) ?: captureAeSteps ?: 0
                CameraBaseMetadata(curves, black, steps * lens.aeCompensationStep, isManualExposure)
            } else null
            val opticalMetadata = SourceCameraMetadata(
                cameraBase = baseMetadata,
                make = Build.MANUFACTURER?.takeIf { it.isNotBlank() },
                model = Build.MODEL?.takeIf { it.isNotBlank() },
                focalLengthMm = resolvedOptical.physicalFocalLengthMm.takeIf { it > 0.1f },
                equivFocalLength35mm = resolvedOptical.equivFocalLength35mm.takeIf { it > 0 },
                aperture = resolvedOptical.aperture.takeIf { it > 0.1f },
                exposureTimeSec = expNs?.takeIf { it > 0L }?.let { it / 1_000_000_000.0 },
                iso = iso?.takeIf { it > 0 },
                digitalZoomRatio = resolvedOptical.digitalZoomRatio.takeIf { it > 1.01f },
            )
            val dngSensorOrientation = resolvedDng.characteristics.get(CameraCharacteristics.SENSOR_ORIENTATION)
                ?: lens.sensorOrientation
            val dngJpegOrientation = computeOrientationForSensor(
                sensorOrientation = dngSensorOrientation,
                isFront = lens.isFront,
                deviceOrientationDeg = deviceOrientationDeg,
            )
            val exifOrientation = degreesToExifOrientation(dngJpegOrientation)

            val writeMs = withContext(Dispatchers.IO) {
                val tWrite0 = System.nanoTime()
                val tmpFile = File(outDir, "$fileName.tmp")
                try {
                    image.use { img ->
                        acquiredImage = null
                        if (lens.isRaw) {
                            fun writeDng(chars: CameraCharacteristics, res: CaptureResult) {
                                DngCreator(chars, res).use { dng ->
                                    dng.setOrientation(exifOrientation)
                                    FileOutputStream(tmpFile).use { fos ->
                                        dng.writeImage(fos, img)
                                        fos.flush()
                                    }
                                }
                            }
                            try {
                                writeDng(resolvedDng.characteristics, resolvedDng.captureResult)
                            } catch (e: IllegalArgumentException) {
                                if (resolvedDng.characteristics !== snap.fallbackChars || resolvedDng.captureResult !== result) {
                                    Diag.w(
                                        "VoraCamera DngCreator rejected resolved chars (${resolvedDng.cameraId}), " +
                                            "retrying with fallbackChars: ${e.message}",
                                    )
                                    runCatching { img.planes.forEach { it.buffer.rewind() } }
                                    writeDng(snap.fallbackChars, result)
                                } else {
                                    throw e
                                }
                            }
                        } else {
                            val buf = img.planes[0].buffer
                            val bytes = ByteArray(buf.remaining())
                            buf.get(bytes)
                            FileOutputStream(tmpFile).use { fos ->
                                fos.write(bytes)
                                fos.flush()
                            }
                            // Stamp exact resolved optical EXIF on fallback JPEGs.
                            runCatching {
                                val jpegExif = ExifInterface(tmpFile.absolutePath)
                                for ((tag, value) in opticalMetadata.toExifTags()) {
                                    if (tag == ExifInterface.TAG_FOCAL_LENGTH ||
                                        tag == ExifInterface.TAG_FOCAL_LENGTH_IN_35MM_FILM ||
                                        tag == ExifInterface.TAG_F_NUMBER ||
                                        tag == ExifInterface.TAG_DIGITAL_ZOOM_RATIO
                                    ) {
                                        jpegExif.setAttribute(tag, value)
                                    }
                                }
                                jpegExif.saveAttributes()
                            }
                        }
                    }
                    check(tmpFile.renameTo(outFile)) { "保存底片文件失败: $fileName" }
                } finally {
                    if (tmpFile.exists()) {
                        runCatching { tmpFile.delete() }
                    }
                }
                (System.nanoTime() - tWrite0) / 1_000_000L
            }

            val uri = FileProvider.getUriForFile(app, SharedSourceCopies.authority(app), outFile)
            val whiteLevel = resolvedDng.characteristics.get(CameraCharacteristics.SENSOR_INFO_WHITE_LEVEL)
            val cfa = resolvedDng.characteristics.get(CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT)
            Diag.i(
                "VoraCamera captured $fileName (${if (lens.isRaw) "RAW" else "JPG"}) " +
                    "lens=${lens.zoomLabel}/${lens.focalLabel} strategy=${lens.openStrategy} " +
                    "charsId=${resolvedDng.cameraId} focal=${resolvedOptical.physicalFocalLengthMm}mm " +
                    "eq35=${resolvedOptical.equivFocalLength35mm}mm f/${resolvedOptical.aperture} " +
                    "evSteps=$captureAeSteps wl=$whiteLevel cfa=$cfa orient=$dngSensorOrientation " +
                    "lsc=${lens.supportsLensShadingMapOn} capture=${captureMs}ms write=${writeMs}ms " +
                    "bytes=${outFile.length()} iso=$iso expNs=$expNs" +
                    (baseMetadata?.let { " curvePoints=${it.curves.map { c -> c.size / 2 }} black=${it.black} aeEv=${it.aeEv}" } ?: ""),
            )

            val effectiveExifOrientation = if (lens.isRaw) {
                exifOrientation
            } else {
                degreesToExifOrientation(jpegOrientation)
            }
            val rawCropZoomRatio = if (lens.isRaw && resolvedOptical.digitalZoomRatio > 1.01f) {
                resolvedOptical.digitalZoomRatio
            } else {
                1.0f
            }
            val rawFullW = if (lens.isRaw) lens.captureSize.width else 0
            val rawFullH = if (lens.isRaw) lens.captureSize.height else 0
            Result.success(
                CapturedFrame(
                    id = id,
                    file = outFile,
                    contentUri = uri,
                    displayName = fileName,
                    isRaw = lens.isRaw,
                    lensLabel = lens.zoomLabel,
                    equivFocalMm = resolvedOptical.equivFocalLength35mm.takeIf { it > 0 } ?: lens.equiv35mmInt,
                    captureMs = captureMs,
                    dngWriteMs = writeMs,
                    iso = iso,
                    exposureNs = expNs,
                    capturedAtMs = nowMs,
                    exifOrientation = effectiveExifOrientation,
                    captureWidth = rawImageWidth,
                    captureHeight = rawImageHeight,
                    opticalMetadata = opticalMetadata,
                    digitalZoomRatio = rawCropZoomRatio,
                    rawSensorFullWidth = rawFullW,
                    rawSensorFullHeight = rawFullH,
                ),
            )
        } catch (ce: CancellationException) {
            runCatching { acquiredImage?.close() }
            throw ce
        } catch (t: Throwable) {
            runCatching { acquiredImage?.close() }
            Diag.w("VoraCamera capturePhoto failed: ${t.message}")
            Result.failure(t)
        } finally {
            runCatching { acquiredImage?.close() }
            snap.handle.releaseAux()
            synchronized(captureLock) {
                if (pendingImage === imgDeferred) pendingImage = null
                if (pendingResult === resDeferred) pendingResult = null
            }
        }
    }

    suspend fun closeCamera() {
        requestEpoch.incrementAndGet()
        cancelRecoveryJob()
        failPendingCapture(CancellationException("Camera closed"))
        clearLocalSessionRefs(nextState = CameraLifecycleState.CLOSING)
        coordinator.closeExclusive(ownerId)
        updateLifecycleState(
            CameraLifecycleSnapshot(
                state = if (released.get()) CameraLifecycleState.RELEASED else CameraLifecycleState.CLOSED,
            ),
        )
    }

    fun release() {
        if (!released.compareAndSet(false, true)) return
        foregroundActive = false
        requestEpoch.incrementAndGet()
        cancelRecoveryJob()
        failPendingCapture(CancellationException("Camera released"))
        val handleBeforeClose = synchronized(stateLock) { activeHandle ?: inFlightHandle }
        clearLocalSessionRefs(nextState = CameraLifecycleState.RELEASED)
        coordinator.closeImmediatelySync(ownerId)
        controllerScope.cancel()

        // Keep camThread alive briefly until StateCallback.onClosed() fires (bounded by 2000ms)
        // so the global coordinator receives onClosed promptly without hitting the 1500ms timeout.
        val quitDone = AtomicBoolean(false)
        val quitThread = {
            if (quitDone.compareAndSet(false, true)) {
                runCatching { camThread.quitSafely() }
            }
        }
        if (handleBeforeClose == null || handleBeforeClose.closedDeferred.isCompleted) {
            camHandler.post(quitThread)
        } else {
            handleBeforeClose.closedDeferred.invokeOnCompletion {
                camHandler.post(quitThread)
            }
            camHandler.postDelayed(quitThread, 2000L)
        }
    }

    private fun handleHardwareException(op: String, err: Throwable, triggerRecovery: Boolean) {
        Diag.w("VoraCamera $op caught ${err.javaClass.simpleName}: ${err.message}")
        if (!triggerRecovery || released.get() || !foregroundActive) return
        val brokenHandle = synchronized(stateLock) { activeHandle } ?: return
        val code = when (err) {
            is CameraAccessException -> mapAccessReasonToErrorCode(err.reason)
            else -> CameraRetryPolicy.ERROR_CAMERA_DEVICE
        }
        onActiveDeviceRuntimeError(
            failedHandle = brokenHandle,
            errorCode = code,
            reason = "$op failed: ${err.message ?: err.javaClass.simpleName}",
        )
    }

    private fun mapCameraAccessException(openId: String, e: CameraAccessException): Throwable {
        val code = mapAccessReasonToErrorCode(e.reason)
        return CameraHardwareErrorException(openId, code, e)
    }

    private fun mapAccessReasonToErrorCode(reason: Int): Int = when (reason) {
        CameraAccessException.CAMERA_IN_USE -> CameraRetryPolicy.ERROR_CAMERA_IN_USE
        CameraAccessException.MAX_CAMERAS_IN_USE -> CameraRetryPolicy.ERROR_MAX_CAMERAS_IN_USE
        CameraAccessException.CAMERA_DISABLED -> CameraRetryPolicy.ERROR_CAMERA_DISABLED
        CameraAccessException.CAMERA_DISCONNECTED -> CameraRetryPolicy.ERROR_CAMERA_IN_USE
        else -> CameraRetryPolicy.ERROR_CAMERA_DEVICE
    }

    private fun canIssueHardwareRequestLocked(): Boolean =
        !released.get() &&
            foregroundActive &&
            _lifecycleState.value.isReadyForRequests &&
            activeHandle != null &&
            activeHandle?.abandoned?.get() != true &&
            cameraDevice != null &&
            captureSession != null &&
            previewSurface?.isValid == true

    private fun isEpochActive(expectedEpoch: Long, surface: Surface): Boolean =
        !released.get() &&
            foregroundActive &&
            expectedEpoch == requestEpoch.get() &&
            surface.isValid

    private fun clearLocalSessionRefs(nextState: CameraLifecycleState) {
        synchronized(stateLock) {
            activeHandle = null
            inFlightHandle = null
            captureSession = null
            cameraDevice = null
            imageReader = null
            previewSurface = null
            activeOpenId = null
            activePhysicalIdViaParent = null
            sessionGeneration.incrementAndGet()
        }
        updateLifecycleState(CameraLifecycleSnapshot(state = nextState))
    }

    private fun updateLifecycleState(snapshot: CameraLifecycleSnapshot) {
        if (released.get() && snapshot.state != CameraLifecycleState.RELEASED) return
        _lifecycleState.value = snapshot
    }

    private fun cancelRecoveryJob() {
        recoveryJob?.cancel()
        recoveryJob = null
    }

    private fun failPendingCapture(cause: Throwable) {
        val (imgDef, resDef) = synchronized(captureLock) {
            val pair = pendingImage to pendingResult
            pendingImage = null
            pendingResult = null
            pair
        }
        imgDef?.completeExceptionally(cause)
        resDef?.completeExceptionally(cause)
    }

    private data class PreviewCallSnapshot(
        val device: CameraDevice,
        val session: CameraCaptureSession,
        val surface: Surface,
        val lens: CameraLensInfo,
        val generation: Long,
    )

    private data class CaptureCallSnapshot(
        val handle: AndroidCameraHandle,
        val device: CameraDevice,
        val session: CameraCaptureSession,
        val reader: ImageReader,
        val lens: CameraLensInfo,
        val fallbackChars: CameraCharacteristics,
        val generation: Long,
        val userEvOffset: Float,
        val openId: String?,
        val boundPhysicalId: String?,
        val hardwareZoomRatio: Float = 1f,
        val targetEquiv35mm: Float? = null,
    )

    private class AndroidCameraHandle(
        override val ownerId: Long,
        override val cameraId: String,
        val sessionGeneration: Long,
    ) : ManagedCameraHandle {
        override val closedDeferred = CompletableDeferred<Unit>()
        @Volatile var device: CameraDevice? = null
        @Volatile var session: CameraCaptureSession? = null
        @Volatile var imageReader: ImageReader? = null
        @Volatile var openSubmitted: Boolean = false
        val abandoned = AtomicBoolean(false)
        val sessionReady = AtomicBoolean(false)

        private val stopRepeatingCalled = AtomicBoolean(false)
        private val sessionClosed = AtomicBoolean(false)
        private val deviceClosed = AtomicBoolean(false)
        private val auxLock = Any()
        private var inFlightImages = 0
        private var auxCloseRequested = false
        private var auxClosed = false

        fun retainAux(): Boolean = synchronized(auxLock) {
            if (auxCloseRequested || auxClosed || imageReader == null) return@synchronized false
            inFlightImages++
            true
        }

        fun releaseAux() {
            val toClose: ImageReader? = synchronized(auxLock) {
                if (inFlightImages > 0) inFlightImages--
                if (auxCloseRequested && inFlightImages == 0 && !auxClosed) {
                    auxClosed = true
                    imageReader.also { imageReader = null }
                } else {
                    null
                }
            }
            if (toClose != null) {
                runCatching { toClose.close() }
                    .onFailure { Diag.w("VoraCamera deferred imageReader.close ignored ($cameraId): ${it.message}") }
            }
        }

        override fun stopRepeatingSafe() {
            if (!stopRepeatingCalled.compareAndSet(false, true)) return
            val s = session ?: return
            try {
                s.stopRepeating()
            } catch (e: CameraAccessException) {
                Diag.w("VoraCamera stopRepeating ignored ($cameraId): ${e.message}")
            } catch (e: IllegalStateException) {
                Diag.w("VoraCamera stopRepeating ignored ($cameraId): ${e.message}")
            } catch (e: SecurityException) {
                Diag.w("VoraCamera stopRepeating ignored ($cameraId): ${e.message}")
            }
        }

        override fun closeSessionSafe() {
            if (!sessionClosed.compareAndSet(false, true)) return
            val s = session
            session = null
            if (s != null) {
                runCatching { s.close() }
                    .onFailure { Diag.w("VoraCamera session.close ignored ($cameraId): ${it.message}") }
            }
        }

        override fun closeDeviceSafe(): Boolean {
            abandoned.set(true)
            val dev = device
            if (dev != null) {
                if (deviceClosed.compareAndSet(false, true)) {
                    runCatching { dev.close() }.onFailure {
                        Diag.w("VoraCamera device.close ignored ($cameraId): ${it.message}")
                        closedDeferred.complete(Unit)
                    }
                }
                return true
            }
            // If openCamera was already submitted, keep waiting for onOpened/onError/onClosed
            // (bounded by 1500ms timeout in coordinator) so an in-flight open cannot overlap the next one.
            return openSubmitted
        }

        override fun closeAuxSafe() {
            val toClose: ImageReader? = synchronized(auxLock) {
                auxCloseRequested = true
                if (inFlightImages == 0 && !auxClosed) {
                    auxClosed = true
                    imageReader.also { imageReader = null }
                } else {
                    null
                }
            }
            if (toClose != null) {
                runCatching { toClose.close() }
                    .onFailure { Diag.w("VoraCamera imageReader.close ignored ($cameraId): ${it.message}") }
            }
        }

        fun markOnClosed() {
            device = null
            session = null
            closeAuxSafe()
            closedDeferred.complete(Unit)
        }
    }

    private data class ResolvedDngSource(
        val cameraId: String,
        val characteristics: CameraCharacteristics,
        val captureResult: CaptureResult,
    )

    /**
     * Resolves the exact [CameraCharacteristics] and [CaptureResult] belonging to the sensor that
     * actually produced the frame so DngCreator writes accurate WhiteLevel (10/12/14-bit), CFA,
     * BlackLevel, dual-illuminant matrices, and SENSOR_ORIENTATION across every Android device.
     */
    private fun resolveCapturingLensCharacteristics(
        lens: CameraLensInfo,
        fallbackChars: CameraCharacteristics,
        result: TotalCaptureResult,
        imageWidth: Int,
        imageHeight: Int,
        boundPhysicalId: String?,
        openId: String?,
    ): ResolvedDngSource {
        // 1. Physical sub-camera bound via parent logical camera.
        if (boundPhysicalId != null) {
            val physChars = runCatching { cameraManager.getCameraCharacteristics(boundPhysicalId) }.getOrNull()
            if (physChars != null && (!lens.isRaw || CameraCapabilityProber.hasRequiredDngCharacteristics(physChars))) {
                val physResult = physicalResultFor(result, boundPhysicalId) ?: result
                return ResolvedDngSource(boundPhysicalId, physChars, physResult)
            }
            return ResolvedDngSource(boundPhysicalId, fallbackChars, result)
        }

        // 2. Logical zoom session: inspect active physical sensor reported in CaptureResult (API 29+).
        if (lens.openStrategy == LensOpenStrategy.LOGICAL_ZOOM && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val activePhysId = runCatching {
                result.get(CaptureResult.LOGICAL_MULTI_CAMERA_ACTIVE_PHYSICAL_ID)
            }.getOrNull()
            if (!activePhysId.isNullOrBlank()) {
                val physChars = runCatching { cameraManager.getCameraCharacteristics(activePhysId) }.getOrNull()
                if (
                    physChars != null &&
                    (!lens.isRaw || (
                        isRawDimensionCompatible(physChars, imageWidth, imageHeight) &&
                            CameraCapabilityProber.hasRequiredDngCharacteristics(physChars)
                        ))
                ) {
                    val physResult = physicalResultFor(result, activePhysId) ?: result
                    return ResolvedDngSource(activePhysId, physChars, physResult)
                }
            }
        }

        // 3. Direct physical or standalone open: reload exact characteristics for the opened camera ID.
        val directId = openId ?: lens.cameraId
        val directChars = runCatching { cameraManager.getCameraCharacteristics(directId) }
            .getOrNull()
            ?.takeIf { !lens.isRaw || CameraCapabilityProber.hasRequiredDngCharacteristics(it) }
            ?: fallbackChars
        return ResolvedDngSource(directId, directChars, result)
    }

    private fun physicalResultFor(result: TotalCaptureResult, physicalId: String): CaptureResult? {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            result.physicalCameraTotalResults[physicalId]?.let { return it }
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            @Suppress("DEPRECATION")
            result.physicalCameraResults[physicalId]?.let { return it }
        }
        return null
    }

    private fun isRawDimensionCompatible(
        chars: CameraCharacteristics,
        imageWidth: Int,
        imageHeight: Int,
    ): Boolean {
        val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
        val rawSizes = map?.getOutputSizes(ImageFormat.RAW_SENSOR).orEmpty()
        if (rawSizes.any { it.width == imageWidth && it.height == imageHeight }) return true
        val preCorrection = chars.get(CameraCharacteristics.SENSOR_INFO_PRE_CORRECTION_ACTIVE_ARRAY_SIZE)
        if (preCorrection != null && preCorrection.width() == imageWidth && preCorrection.height() == imageHeight) {
            return true
        }
        val active = chars.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE)
        return active != null && active.width() == imageWidth && active.height() == imageHeight
    }

    private fun applyZoomControl(builder: CaptureRequest.Builder, lens: CameraLensInfo) {
        val activeRect = SensorRect(
            left = lens.activeArraySize.left,
            top = lens.activeArraySize.top,
            right = lens.activeArraySize.right,
            bottom = lens.activeArraySize.bottom,
        )
        val requestedZoom = currentHardwareZoomRatio.takeIf { it.isFinite() && it > 0f }
            ?: lens.logicalZoomRatio
        when (
            val zoom = CameraRequestPolicy.computeZoomControl(
                openStrategy = lens.openStrategy,
                requestedZoomRatio = requestedZoom,
                zoomRatioMin = lens.zoomRatioRange.first,
                zoomRatioMax = lens.zoomRatioRange.second,
                maxDigitalZoom = lens.maxDigitalZoom,
                activeArray = activeRect,
                sdkInt = Build.VERSION.SDK_INT,
            )
        ) {
            CameraZoomControl.None -> Unit
            is CameraZoomControl.ZoomRatio -> {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    builder.set(CaptureRequest.CONTROL_ZOOM_RATIO, zoom.ratio)
                }
            }
            is CameraZoomControl.CropRegion -> {
                builder.set(CaptureRequest.SCALER_CROP_REGION, zoom.rect.toAndroidRect())
            }
        }
    }

    private fun applyFlashAndAe(
        builder: CaptureRequest.Builder,
        lens: CameraLensInfo,
        isStillCapture: Boolean,
    ) {
        val mode = synchronized(stateLock) { currentFlashMode }
        val cfg = CameraRequestPolicy.selectFlashAndAe(
            flashAvailable = lens.flashAvailable,
            availableAeModes = lens.availableAeModes,
            flashMode = mode,
            isStillCapture = isStillCapture,
        )
        cfg.aeMode?.let { builder.set(CaptureRequest.CONTROL_AE_MODE, it) }
        cfg.flashMode?.let { builder.set(CaptureRequest.FLASH_MODE, it) }
    }

    private fun computeJpegOrientation(lens: CameraLensInfo, deviceOrientationDeg: Int): Int =
        computeOrientationForSensor(lens.sensorOrientation, lens.isFront, deviceOrientationDeg)

    private fun computeOrientationForSensor(
        sensorOrientation: Int,
        isFront: Boolean,
        deviceOrientationDeg: Int,
    ): Int {
        val snapped = ((deviceOrientationDeg + 45) / 90 * 90) % 360
        return if (isFront) {
            (sensorOrientation - snapped + 360) % 360
        } else {
            (sensorOrientation + snapped) % 360
        }
    }

    private fun degreesToExifOrientation(degrees: Int): Int = when (((degrees % 360) + 360) % 360) {
        90 -> ExifInterface.ORIENTATION_ROTATE_90
        180 -> ExifInterface.ORIENTATION_ROTATE_180
        270 -> ExifInterface.ORIENTATION_ROTATE_270
        else -> ExifInterface.ORIENTATION_NORMAL
    }

    private fun mapTouchToSensorRect(
        nx: Float,
        ny: Float,
        lens: CameraLensInfo,
        displayDegrees: Int = 0,
    ): Rect {
        if (lens.activeArraySize.width() < 4 || lens.activeArraySize.height() < 4) {
            return Rect(lens.activeArraySize)
        }
        val activeRect = SensorRect(
            lens.activeArraySize.left,
            lens.activeArraySize.top,
            lens.activeArraySize.right,
            lens.activeArraySize.bottom,
        )
        // When hardware zoom crops the active array, map touch inside the visible zoomed crop.
        val zoomCtrl = CameraRequestPolicy.computeZoomControl(
            openStrategy = lens.openStrategy,
            requestedZoomRatio = currentHardwareZoomRatio.takeIf { it.isFinite() && it > 0f }
                ?: lens.logicalZoomRatio,
            zoomRatioMin = lens.zoomRatioRange.first,
            zoomRatioMax = lens.zoomRatioRange.second,
            maxDigitalZoom = lens.maxDigitalZoom,
            activeArray = activeRect,
            sdkInt = Build.VERSION.SDK_INT,
        )
        val regionBounds = when (zoomCtrl) {
            is CameraZoomControl.CropRegion -> zoomCtrl.rect.toAndroidRect()
            is CameraZoomControl.ZoomRatio -> {
                if (zoomCtrl.ratio > 1.001f) {
                    val cropW = (activeRect.width / zoomCtrl.ratio).roundToInt().coerceIn(2, activeRect.width)
                    val cropH = (activeRect.height / zoomCtrl.ratio).roundToInt().coerceIn(2, activeRect.height)
                    val l = activeRect.left + (activeRect.width - cropW) / 2
                    val t = activeRect.top + (activeRect.height - cropH) / 2
                    Rect(l, t, l + cropW, t + cropH)
                } else {
                    lens.activeArraySize
                }
            }
            CameraZoomControl.None -> lens.activeArraySize
        }

        if (regionBounds.width() < 4 || regionBounds.height() < 4) {
            return Rect(regionBounds)
        }

        val cx = nx.coerceIn(0.05f, 0.95f)
        val cy = ny.coerceIn(0.05f, 0.95f)
        val mx = if (lens.isFront) 1f - cx else cx
        val effectiveDeg = if (lens.isFront) {
            (lens.sensorOrientation + displayDegrees) % 360
        } else {
            (lens.sensorOrientation - displayDegrees + 360) % 360
        }
        // Screen (top-left origin) -> sensor active array coordinates.
        val (sx, sy) = when (((effectiveDeg % 360) + 360) % 360) {
            90 -> cy to (1f - mx)
            180 -> (1f - mx) to (1f - cy)
            270 -> (1f - cy) to mx
            else -> mx to cy
        }
        val halfW = (regionBounds.width() * 0.08f).roundToInt().coerceAtLeast(32)
        val halfH = (regionBounds.height() * 0.08f).roundToInt().coerceAtLeast(32)
        val centerX = (regionBounds.left + sx * regionBounds.width()).roundToInt()
        val centerY = (regionBounds.top + sy * regionBounds.height()).roundToInt()
        return Rect(
            (centerX - halfW).coerceIn(regionBounds.left, regionBounds.right - 2),
            (centerY - halfH).coerceIn(regionBounds.top, regionBounds.bottom - 2),
            (centerX + halfW).coerceIn(regionBounds.left + 2, regionBounds.right),
            (centerY + halfH).coerceIn(regionBounds.top + 2, regionBounds.bottom),
        )
    }

    companion object {
        const val CAPTURED_DIR = "captured"
        private val OWNER_ID_SEQ = AtomicLong(0L)

        fun isCapturedCopy(context: Context, uri: String): Boolean =
            uri.startsWith("content://${SharedSourceCopies.authority(context)}/captured/")
    }
}
