/*
 * Spektrafilm for Android — Grain darkroom camera screen. GPLv3.
 * Film modeling powered by spektrafilm.
 *
 * Full-screen darkroom viewfinder with:
 * - Dynamic multi-lens camera switching (physical sub-cameras or logical-zoom fallback)
 * - Live OpenGL ES 3.0 33^3 3D LUT preview baked from SpektraEngine (Grain / Portra 400)
 * - Transparent RAW / JPG fallback badge per lens
 * - Tap-to-focus & AE metering reticle, EV compensation slider, grid & flash controls
 * - Non-blocking shutter that enqueues full-res RAW DNG -> Auto-WB/AE -> Vulkan film develop
 * - Quick film review sheet showing developed photo, stage timing breakdown & darkroom edit CTA
 */
package com.spectrafilm.app.camera

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.net.Uri
import android.os.Build
import android.os.SystemClock
import android.view.KeyEvent
import android.view.OrientationEventListener
import android.view.Surface
import android.view.WindowManager
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.displayCutoutPadding
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.scale
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.spectrafilm.app.AppSettings
import com.spectrafilm.app.CameraCaptureFormat
import com.spectrafilm.app.CameraFilmQuickStrip
import com.spectrafilm.app.CubeLut
import com.spectrafilm.app.DeviceOrientationHysteresis
import com.spectrafilm.app.Diag
import com.spectrafilm.app.DropdownGroup
import com.spectrafilm.app.EngineHolder
import com.spectrafilm.app.GrainAmberUnderline
import com.spectrafilm.app.GrainAspectRatio
import com.spectrafilm.app.GrainCameraAspectStore
import com.spectrafilm.app.GrainCameraFilmStore
import com.spectrafilm.app.GrainDefaultLook
import com.spectrafilm.app.GrainFilmLibrary
import com.spectrafilm.app.GrainFilmSelection
import com.spectrafilm.app.GrainGlassButton
import com.spectrafilm.app.GrainGlassConfig
import com.spectrafilm.app.GrainGlassSurface
import com.spectrafilm.app.GrainHaptics
import com.spectrafilm.app.GrainLayoutTestTags
import com.spectrafilm.app.ImmersiveSystemBars
import com.spectrafilm.app.CustomPreset
import com.spectrafilm.app.CustomPresetLutCache
import com.spectrafilm.app.CustomPresetRenameResult
import com.spectrafilm.app.CustomPresetRules
import com.spectrafilm.app.CustomPresetSaveResult
import com.spectrafilm.app.GrainLutCache
import com.spectrafilm.app.ManageCustomPresetDialog
import com.spectrafilm.app.VoraHaptics
import com.spectrafilm.app.appContainer
import com.spectrafilm.app.GrainStockLibrarySheet
import com.spectrafilm.app.LensCalibrationProfileSet
import com.spectrafilm.app.ProvideGrainHudDensity
import com.spectrafilm.app.R
import com.spectrafilm.app.SilverPrint
import com.spectrafilm.app.SpectraIcons
import com.spectrafilm.app.SpektraBrand
import com.spectrafilm.app.StockCatalog
import com.spectrafilm.app.toGroups
import dev.chrisbanes.haze.HazeState
import dev.chrisbanes.haze.hazeSource
import dev.chrisbanes.haze.rememberHazeState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale
import kotlin.math.abs
import kotlin.math.min
import kotlin.math.roundToInt

@Composable
internal fun CameraScreen(
    isActiveDestination: Boolean = true,
    preferredCaptureFormat: CameraCaptureFormat? = null,
    volumeKeyShutterEnabled: Boolean? = null,
    onSetCaptureFormat: ((CameraCaptureFormat) -> Unit)? = null,
    setVolumeShutterHandler: (((KeyEvent) -> Boolean)?) -> Unit = {},
    onBack: () -> Unit,
    onOpenLightbox: () -> Unit = onBack,
    onOpenInEditor: (Uri, String) -> Unit,
) {
    com.spectrafilm.app.lightbox.DarkSystemBars()
    val context = LocalContext.current
    val appContext = context.applicationContext
    val scope = rememberCoroutineScope()
    val haptics = LocalHapticFeedback.current

    var hasPermission by remember {
        mutableStateOf(
            ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) ==
                PackageManager.PERMISSION_GRANTED,
        )
    }
    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted -> hasPermission = granted }

    LaunchedEffect(Unit) {
        CameraDevelopQueue.warmUp(appContext)
        if (!hasPermission) {
            permissionLauncher.launch(Manifest.permission.CAMERA)
        }
    }

    val permissionLifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(permissionLifecycleOwner, context) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                hasPermission = ContextCompat.checkSelfPermission(
                    context,
                    Manifest.permission.CAMERA,
                ) == PackageManager.PERMISSION_GRANTED
            }
        }
        permissionLifecycleOwner.lifecycle.addObserver(observer)
        onDispose { permissionLifecycleOwner.lifecycle.removeObserver(observer) }
    }

    if (!hasPermission) {
        CameraPermissionGate(
            onBack = onBack,
            onRequestPermission = { permissionLauncher.launch(Manifest.permission.CAMERA) },
        )
        return
    }

    val catalog = remember(appContext) { CameraCapabilityProber.probe(appContext) }
    if (catalog.rearLenses.isEmpty() && catalog.frontLens == null) {
        CameraUnavailableView(onBack = onBack)
        return
    }

    val appSettings = remember(appContext) { AppSettings.from(appContext) }
    var localCaptureFormatPref by remember(appSettings) { mutableStateOf(appSettings.cameraCaptureFormat) }
    val captureFormatPref = preferredCaptureFormat ?: localCaptureFormatPref
    var localVolumeShutterPref by remember(appSettings) { mutableStateOf(appSettings.volumeKeyShutter) }
    val volumeShutterActive = volumeKeyShutterEnabled ?: localVolumeShutterPref

    fun updateCaptureFormatPreference(next: CameraCaptureFormat) {
        localCaptureFormatPref = next
        if (onSetCaptureFormat != null) {
            onSetCaptureFormat(next)
        } else {
            appSettings.cameraCaptureFormat = next
        }
    }

    var useFront by remember { mutableStateOf(catalog.rearLenses.isEmpty()) }
    var rearLensIndex by remember { mutableIntStateOf(catalog.defaultRearIndex) }

    val rearLensesForFormat = remember(catalog.rearLenses, captureFormatPref) {
        catalog.rearLenses.map { it.withCaptureFormatPreference(captureFormatPref) }
    }
    val frontLensForFormat = remember(catalog.frontLens, captureFormatPref) {
        catalog.frontLens?.withCaptureFormatPreference(captureFormatPref)
    }
    val rawActiveLens: CameraLensInfo = if (useFront && catalog.frontLens != null) {
        catalog.frontLens
    } else {
        catalog.rearLenses.getOrElse(rearLensIndex) {
            catalog.rearLenses.firstOrNull() ?: catalog.frontLens!!
        }
    }
    val activeLens: CameraLensInfo = if (useFront && frontLensForFormat != null) {
        frontLensForFormat
    } else {
        rearLensesForFormat.getOrElse(rearLensIndex) {
            rearLensesForFormat.firstOrNull() ?: frontLensForFormat!!
        }
    }
    var effectiveLens by remember(activeLens.lensKey, activeLens.captureFormat) { mutableStateOf(activeLens) }
    val isAutoDowngradedToJpeg = rawActiveLens.isAutoDowngradedToJpeg(captureFormatPref)

    // Continuous multi-cam zoom plan adapting automatically across Architecture A / B / C.
    val zoomPlan = remember(rearLensesForFormat) {
        val descriptors = rearLensesForFormat.mapIndexed { idx, lens ->
            ZoomLensDescriptor.fromLensInfo(idx, lens)
        }
        CameraZoomEngine.buildPlan(descriptors, sdkInt = Build.VERSION.SDK_INT).also { plan ->
            Diag.i(
                "VoraZoomPlan arch=${plan.architecture} lenses=${plan.lenses.size} " +
                    "range=${plan.minEquiv35mm.roundToInt()}..${plan.maxEquiv35mm.roundToInt()}mm " +
                    "hysteresis=±${(plan.hysteresisFraction * 100).roundToInt()}% " +
                    "debounce=${plan.crossLensDebounceMs}ms",
            )
        }
    }
    var currentEquiv35mm by remember {
        mutableFloatStateOf(
            catalog.rearLenses.getOrNull(catalog.defaultRearIndex)?.equiv35mmMm
                ?: activeLens.equiv35mmMm,
        )
    }
    var activeHardwareZoomRatio by remember {
        mutableFloatStateOf(
            if (activeLens.openStrategy == LensOpenStrategy.LOGICAL_ZOOM) {
                activeLens.logicalZoomRatio
            } else {
                1f
            },
        )
    }
    var zoomBarExpanded by remember { mutableStateOf(false) }
    var zoomBarInteracting by remember { mutableStateOf(false) }
    var zoomInteractionSeq by remember { mutableIntStateOf(0) }
    val crossLensDebouncer = remember { CrossLensSwitchDebouncer(CameraZoomEngine.DEFAULT_CROSS_LENS_DEBOUNCE_MS) }
    var pendingCrossLensJob by remember { mutableStateOf<Job?>(null) }

    // Subtle non-blocking toast when switching to a lens lacking RAW_SENSOR while RAW is preferred.
    var rawDowngradeHintVisible by remember { mutableStateOf(false) }
    var rawDowngradeHintSeq by remember { mutableIntStateOf(0) }
    LaunchedEffect(rawActiveLens.lensKey, captureFormatPref) {
        if (rawActiveLens.isAutoDowngradedToJpeg(captureFormatPref)) {
            rawDowngradeHintSeq += 1
            rawDowngradeHintVisible = true
        } else {
            rawDowngradeHintVisible = false
        }
    }
    LaunchedEffect(rawDowngradeHintVisible, rawDowngradeHintSeq) {
        if (rawDowngradeHintVisible) {
            delay(2200L)
            rawDowngradeHintVisible = false
        }
    }

    // Auto-collapse zoom bar ~1.5s after user releases finger.
    LaunchedEffect(zoomBarExpanded, zoomBarInteracting, zoomInteractionSeq) {
        if (zoomBarExpanded && !zoomBarInteracting) {
            delay(1500L)
            zoomBarExpanded = false
        }
    }

    val customPresetRepo = remember(appContext) { appContext.appContainer.customPresets }
    val customPresets by customPresetRepo.presets.collectAsStateWithLifecycle()
    var managingCustomPreset by remember { mutableStateOf<CustomPreset?>(null) }
    var presetActionNotice by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(presetActionNotice) {
        if (presetActionNotice != null) {
            delay(2000L)
            presetActionNotice = null
        }
    }

    // --- Live Recipe Editor (实景预览框调色) state & debounced 33^3 LUT coordinator ---
    var liveRecipeOpen by remember { mutableStateOf(false) }
    var liveRecipeDraft by remember { mutableStateOf<LiveRecipeDraft?>(null) }
    var liveRecipeInitialDraft by remember { mutableStateOf<LiveRecipeDraft?>(null) }
    var liveRecipeMode by remember { mutableStateOf(LiveRecipeEditorMode.MOOD_PAD) }
    var liveRecipeSelectedParam by remember { mutableStateOf(LiveRecipeParam.TEMP) }
    var liveRecipeSaveDialogOpen by remember { mutableStateOf(false) }
    var liveRecipeDiscardDialogOpen by remember { mutableStateOf(false) }
    var liveRecipePeekingBase by remember { mutableStateOf(false) }
    var liveRecipePanelInteracting by remember { mutableStateOf(false) }
    var liveBaseLut by remember { mutableStateOf<CubeLut?>(null) }

    val liveBakeCoordinator = remember(scope, appContext) {
        LiveRecipeBakeCoordinator(
            scope = scope,
            debounceMs = LiveRecipeBakeCoordinator.DEFAULT_DEBOUNCE_MS,
            baker = { d ->
                CustomPresetLutCache.bakeViewfinderLutForLook(
                    context = appContext,
                    baseFilmId = d.baseFilmId,
                    look = d.toLookParams(includeWbOffset = true, includeExposureOffset = false),
                )
            },
        )
    }
    val liveBakeState by liveBakeCoordinator.state.collectAsStateWithLifecycle()

    fun closeLiveRecipeEditor() {
        liveBakeCoordinator.cancelAndReset()
        liveRecipeOpen = false
        liveRecipeDraft = null
        liveRecipeInitialDraft = null
        liveRecipeSaveDialogOpen = false
        liveRecipeDiscardDialogOpen = false
        liveRecipePeekingBase = false
        liveRecipePanelInteracting = false
        liveBaseLut = null
    }

    fun requestCancelLiveRecipeEditor() {
        val cur = liveRecipeDraft
        val init = liveRecipeInitialDraft
        if (cur != null && init != null && cur.hasChangesRelativeTo(init)) {
            liveRecipeDiscardDialogOpen = true
        } else {
            closeLiveRecipeEditor()
        }
    }

    // Load the active base film's 33^3 LUT whenever the editor is open or base film switches.
    val activeLiveBaseId = liveRecipeDraft?.baseFilmId
    LaunchedEffect(liveRecipeOpen, activeLiveBaseId) {
        if (!liveRecipeOpen || activeLiveBaseId == null) return@LaunchedEffect
        val baseSel = GrainFilmLibrary.findQuickPresetById(activeLiveBaseId)
            ?: GrainFilmLibrary.defaultSelection()
        liveBaseLut = GrainLutCache.peekCachedLut(baseSel)
            ?: GrainLutCache.getOrBakeLut(appContext, baseSel)
    }

    BackHandler(enabled = liveRecipeOpen) {
        requestCancelLiveRecipeEditor()
    }

    var selectedLook by remember(appContext) {
        mutableStateOf(GrainCameraFilmStore.load(appContext, customPresets))
    }
    LaunchedEffect(customPresets) {
        val reconciled = resolveCameraSelectionAfterPresetChange(selectedLook, customPresets)
        if (reconciled != selectedLook) {
            selectedLook = reconciled
        }
    }
    var selectedAspectRatio by remember(appContext) {
        mutableStateOf(GrainCameraAspectStore.load(appContext))
    }
    LaunchedEffect(appContext, selectedAspectRatio) {
        GrainCameraAspectStore.save(appContext, selectedAspectRatio)
    }
    var lastColourPrint by remember { mutableStateOf<String?>(GrainDefaultLook.PRINT_PROFILE_ID) }
    var filmStripOpen by remember { mutableStateOf(false) }
    var stockLibrarySheetOpen by remember { mutableStateOf(false) }
    var filmGroups by remember { mutableStateOf<List<DropdownGroup>>(emptyList()) }
    var printGroups by remember { mutableStateOf<List<DropdownGroup>>(emptyList()) }

    // Keep the currently uploaded LUT paired with its matching look uniforms so swapping to a
    // new stock never flashes wrong WB/gain or black frames while the new 33^3 LUT is baking.
    var lut by remember { mutableStateOf<CubeLut?>(GrainLutCache.peekCachedLut(selectedLook)) }
    var appliedLook by remember { mutableStateOf(selectedLook) }
    var bakingLookKey by remember { mutableStateOf<String?>(if (lut == null) selectedLook.lutCacheKey else null) }
    var lutEnabled by remember { mutableStateOf(true) }
    var peekingOriginal by remember { mutableStateOf(false) }
    var showGrid by remember { mutableStateOf(true) }
    var flashMode by remember { mutableStateOf(CameraFlashMode.OFF) }
    var autoSaveGallery by remember { mutableStateOf(true) }
    var evSliderOpen by remember { mutableStateOf(false) }
    var evOffset by remember { mutableFloatStateOf(0f) }

    fun openLiveRecipeEditor(initial: LiveRecipeDraft) {
        filmStripOpen = false
        evSliderOpen = false
        zoomBarExpanded = false
        stockLibrarySheetOpen = false
        managingCustomPreset = null
        liveRecipeDraft = initial
        liveRecipeInitialDraft = initial
        liveRecipeMode = LiveRecipeEditorMode.MOOD_PAD
        liveRecipeSelectedParam = LiveRecipeParam.TEMP
        liveRecipePeekingBase = false
        liveRecipePanelInteracting = false
        liveRecipeSaveDialogOpen = false
        liveRecipeDiscardDialogOpen = false
        liveBaseLut = GrainLutCache.peekCachedLut(initial.baseSelection)
        liveRecipeOpen = true
        if (initial.hasAnyPointwiseDelta()) {
            liveBakeCoordinator.notifyEdit(initial, immediateBake = true)
        } else {
            liveBakeCoordinator.cancelAndReset()
        }
    }

    var previewSurface by remember { mutableStateOf<Surface?>(null) }
    var cameraError by remember { mutableStateOf<String?>(null) }
    var capturing by remember { mutableStateOf(false) }
    var shutterFlash by remember { mutableStateOf(false) }
    var focusPoint by remember { mutableStateOf<Offset?>(null) }
    var reviewRecord by remember { mutableStateOf<CapturedPhotoRecord?>(null) }

    // Read current UI display rotation (updates on both config changes and 180° flips).
    fun readDisplayRotation(): Int = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
        runCatching { context.display?.rotation }.getOrNull() ?: Surface.ROTATION_0
    } else {
        @Suppress("DEPRECATION")
        runCatching {
            (context.getSystemService(Context.WINDOW_SERVICE) as? WindowManager)?.defaultDisplay?.rotation
        }.getOrNull() ?: Surface.ROTATION_0
    }
    val configuration = LocalConfiguration.current
    var displayRotation by remember { mutableIntStateOf(readDisplayRotation()) }
    LaunchedEffect(configuration.orientation) {
        displayRotation = readDisplayRotation()
    }
    val initialCaptureDeg = remember(displayRotation) {
        when (displayRotation) {
            Surface.ROTATION_90 -> 270
            Surface.ROTATION_180 -> 180
            Surface.ROTATION_270 -> 90
            else -> 0
        }
    }

    // Track hysteresis-stabilized physical device rotation (0/90/180/270) so both the live
    // aspect viewfinder mask and captured DNG/JPEG EXIF orientation stay 1:1 synchronized.
    // Prefer direct gravity/accelerometer vector math (+X right, +Y up, +Z out) to avoid
    // OEM OrientationEventListener axis quirks, falling back to OrientationEventListener if absent.
    var snappedDeviceOrientationDeg by remember {
        mutableIntStateOf(DeviceOrientationHysteresis.normalizeCardinal(initialCaptureDeg))
    }
    LaunchedEffect(initialCaptureDeg) {
        snappedDeviceOrientationDeg = DeviceOrientationHysteresis.normalizeCardinal(initialCaptureDeg)
    }
    DisposableEffect(context) {
        fun applyRawOrientation(rawDeg: Int, source: String) {
            if (rawDeg != OrientationEventListener.ORIENTATION_UNKNOWN) {
                val nextSnapped = DeviceOrientationHysteresis.snapWithHysteresis(
                    rawDegrees = rawDeg,
                    currentSnappedDeg = snappedDeviceOrientationDeg,
                )
                if (nextSnapped != snappedDeviceOrientationDeg) {
                    snappedDeviceOrientationDeg = nextSnapped
                    Diag.i(
                        "CameraOrientation src=$source rawDeg=$rawDeg -> snapped=$nextSnapped " +
                            "isLandscape=${DeviceOrientationHysteresis.isLandscapeOrientation(nextSnapped)} " +
                            "displayRot=$displayRotation",
                    )
                }
                val latestDisplay = readDisplayRotation()
                if (latestDisplay != displayRotation) {
                    displayRotation = latestDisplay
                }
            }
        }

        val sensorManager = context.getSystemService(Context.SENSOR_SERVICE) as? SensorManager
        val gravitySensor = sensorManager?.getDefaultSensor(Sensor.TYPE_GRAVITY)
            ?: sensorManager?.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)

        if (sensorManager != null && gravitySensor != null) {
            val sensorListener = object : SensorEventListener {
                override fun onSensorChanged(event: SensorEvent) {
                    val v = event.values
                    if (v.size >= 3) {
                        val rawDeg = DeviceOrientationHysteresis.orientationDegreesFromGravity(v[0], v[1], v[2])
                        applyRawOrientation(rawDeg, if (gravitySensor.type == Sensor.TYPE_GRAVITY) "gravity" else "accel")
                    }
                }

                override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
            }
            sensorManager.registerListener(sensorListener, gravitySensor, SensorManager.SENSOR_DELAY_UI)
            onDispose { sensorManager.unregisterListener(sensorListener) }
        } else {
            val listener = object : OrientationEventListener(context) {
                override fun onOrientationChanged(orientation: Int) {
                    applyRawOrientation(orientation, "oel")
                }
            }
            if (listener.canDetectOrientation()) listener.enable()
            onDispose { listener.disable() }
        }
    }

    // Load catalog groups once off-main so the "更多" drawer lists all 25 films & 9 print papers.
    LaunchedEffect(appContext) {
        val (films, prints) = withContext(Dispatchers.IO) {
            val profiles = runCatching { EngineHolder.get(appContext).listProfiles() }
                .getOrDefault(emptyList())
            StockCatalog.optionsFor(appContext, profiles, forFilm = true).toGroups() to
                StockCatalog.optionsFor(appContext, profiles, forFilm = false).toGroups()
        }
        filmGroups = films
        printGroups = prints
    }

    // On-demand 33^3 LUT bake & memory/disk cache hot-swap whenever selectedLook changes.
    LaunchedEffect(appContext, selectedLook.lutCacheKey) {
        GrainCameraFilmStore.save(appContext, selectedLook)
        val cached = GrainLutCache.peekCachedLut(selectedLook)
        if (cached != null) {
            lut = cached
            appliedLook = selectedLook
            bakingLookKey = null
            return@LaunchedEffect
        }
        bakingLookKey = selectedLook.lutCacheKey
        val baked = GrainLutCache.getOrBakeLut(appContext, selectedLook)
        if (baked != null) {
            lut = baked
            appliedLook = selectedLook
        }
        bakingLookKey = null
    }

    val controller = remember(appContext) { GrainCameraController(appContext) }
    DisposableEffect(controller) {
        onDispose { controller.release() }
    }

    var lensCalibrations by remember(appSettings) { mutableStateOf(appSettings.lensCalibrationProfiles) }
    val lifecycleOwner = LocalLifecycleOwner.current
    var isLifecycleResumed by remember(lifecycleOwner) {
        mutableStateOf(lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED))
    }
    var retryTrigger by remember { mutableIntStateOf(0) }

    DisposableEffect(lifecycleOwner, appSettings, controller) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_RESUME -> {
                    lensCalibrations = appSettings.lensCalibrationProfiles
                    localCaptureFormatPref = appSettings.cameraCaptureFormat
                    localVolumeShutterPref = appSettings.volumeKeyShutter
                    isLifecycleResumed = true
                }
                Lifecycle.Event.ON_PAUSE,
                Lifecycle.Event.ON_STOP,
                -> {
                    isLifecycleResumed = false
                    liveBakeCoordinator.cancelAndReset()
                    liveRecipePeekingBase = false
                    liveRecipePanelInteracting = false
                    // Immediately dispatch synchronous camera release on backgrounding so
                    // system camera or other apps never hit ERROR_MAX_CAMERAS_IN_USE.
                    controller.setForegroundActive(false)
                }
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    val isCameraForeground = isLifecycleResumed && isActiveDestination
    DisposableEffect(controller, isCameraForeground) {
        controller.setForegroundActive(isCameraForeground)
        onDispose {
            if (!isCameraForeground) {
                controller.setForegroundActive(false)
            }
        }
    }

    val cameraLifecycle by controller.lifecycleState.collectAsStateWithLifecycle()
    val controllerEffectiveLens by controller.activeEffectiveLens.collectAsStateWithLifecycle()
    LaunchedEffect(controllerEffectiveLens) {
        controllerEffectiveLens?.let { opened ->
            effectiveLens = opened
        }
    }

    val activeLensCalibration = remember(effectiveLens.lensKey, lensCalibrations) {
        lensCalibrations.resolve(
            isFront = effectiveLens.isFront,
            cameraId = effectiveLens.cameraId,
            equivFocalMm = effectiveLens.equiv35mmInt,
        )
    }

    // Re-open the Camera2 session when sessionKey, viewfinder surface, foreground state, or manual
    // retry changes (strictly serialized close -> await onClosed -> open, with auto backoff retry).
    LaunchedEffect(activeLens.sessionKey, previewSurface, isCameraForeground, retryTrigger) {
        val surface = previewSurface
        if (!isCameraForeground || surface == null) {
            controller.closeCamera()
            return@LaunchedEffect
        }
        controller.setForegroundActive(true)
        cameraError = null
        val targetZoom = if (useFront) 1f else activeHardwareZoomRatio
        val targetEquiv = if (useFront) activeLens.equiv35mmMm else currentEquiv35mm
        val res = controller.openLens(
            lens = activeLens,
            surface = surface,
            evExposureOffset = evOffset,
            flashMode = flashMode,
            hardwareZoomRatio = targetZoom,
            targetEquiv35mm = targetEquiv,
        )
        res.onSuccess { opened ->
            effectiveLens = opened
            cameraError = null
        }.onFailure { err ->
            if (err !is CancellationException) {
                cameraError = err.message ?: err.javaClass.simpleName
            }
        }
    }

    // Apply continuous focal scrubbing across all three multi-cam architectures.
    fun commitPhysicalLensSwitch(targetIdx: Int, targetEquivMm: Float) {
        pendingCrossLensJob?.cancel()
        pendingCrossLensJob = null
        crossLensDebouncer.clear()
        val mapped = CameraZoomEngine.mapTargetFocal(
            plan = zoomPlan,
            targetEquiv35mm = targetEquivMm,
            currentLensIndex = targetIdx,
            applyHysteresis = false,
            sdkInt = Build.VERSION.SDK_INT,
        )
        // While the user is actively dragging, never overwrite the UI focal track with a hardware clamp.
        if (!zoomBarInteracting) {
            currentEquiv35mm = mapped.resolvedEquiv35mm
        }
        activeHardwareZoomRatio = mapped.hardwareZoomRatio
        if (rearLensIndex != mapped.targetLensIndex) {
            rearLensIndex = mapped.targetLensIndex
            evOffset = 0f
        } else {
            scope.launch {
                controller.setHardwareZoom(mapped.hardwareZoomRatio, mapped.resolvedEquiv35mm)
            }
        }
    }

    fun applyContinuousFocal(targetEquivMm: Float, applyHysteresis: Boolean) {
        if (useFront || !zoomPlan.supportsContinuousZoom) return
        val clampedTarget = targetEquivMm.coerceIn(zoomPlan.minEquiv35mm, zoomPlan.maxEquiv35mm)
        val mapped = CameraZoomEngine.mapTargetFocal(
            plan = zoomPlan,
            targetEquiv35mm = clampedTarget,
            currentLensIndex = rearLensIndex,
            applyHysteresis = applyHysteresis,
            sdkInt = Build.VERSION.SDK_INT,
        )
        // Always reflect the user's continuous snapped focal length on the ruler UI; never let a
        // physical lens's 1.0x floor bounce the ruler back to native focal while stepping downward.
        currentEquiv35mm = clampedTarget
        zoomInteractionSeq += 1

        if (!mapped.requiresCameraSwitch) {
            pendingCrossLensJob?.cancel()
            pendingCrossLensJob = null
            crossLensDebouncer.clear()
            activeHardwareZoomRatio = mapped.hardwareZoomRatio
            // In Architecture A (logical single-stream), updating rearLensIndex keeps the exact
            // same sessionKey so Camera2 stays open and transitions smoothly via CONTROL_ZOOM_RATIO.
            if (zoomPlan.architecture == MultiCamZoomArchitecture.LOGICAL_SINGLE_STREAM &&
                rearLensIndex != mapped.targetLensIndex
            ) {
                rearLensIndex = mapped.targetLensIndex
            }
            scope.launch {
                controller.setHardwareZoom(mapped.hardwareZoomRatio, mapped.resolvedEquiv35mm)
            }
            return
        }

        // Architecture B cross-physical-lens transition: hold current lens with clamped in-lens
        // zoom while debouncing 180ms so rapid back-and-forth scrubbing never triggers error=2.
        val curLens = rearLensesForFormat.getOrNull(rearLensIndex)
        if (curLens != null) {
            val curHwMax = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                maxOf(curLens.zoomRatioRange.second, curLens.maxDigitalZoom)
            } else {
                curLens.maxDigitalZoom
            }
            val bridgeRatio = (clampedTarget / curLens.equiv35mmMm.coerceAtLeast(1f))
                .coerceIn(1f, min(curHwMax, CameraZoomEngine.MAX_BRIDGE_DIGITAL_ZOOM))
            activeHardwareZoomRatio = bridgeRatio
            scope.launch {
                controller.setHardwareZoom(bridgeRatio, clampedTarget)
            }
        }

        val desiredIdx = mapped.targetLensIndex
        val nowMs = SystemClock.uptimeMillis()
        val immediateIdx = crossLensDebouncer.update(rearLensIndex, desiredIdx, nowMs)
        if (immediateIdx != null) {
            commitPhysicalLensSwitch(immediateIdx, clampedTarget)
        } else {
            pendingCrossLensJob?.cancel()
            pendingCrossLensJob = scope.launch {
                delay(zoomPlan.crossLensDebounceMs)
                val readyIdx = crossLensDebouncer.update(
                    rearLensIndex,
                    desiredIdx,
                    SystemClock.uptimeMillis(),
                )
                if (readyIdx != null) {
                    commitPhysicalLensSwitch(readyIdx, currentEquiv35mm)
                }
            }
        }
    }

    fun flushPendingCrossLensSwitch() {
        val flushedIdx = crossLensDebouncer.flushOnRelease(rearLensIndex)
        if (flushedIdx != null) {
            commitPhysicalLensSwitch(flushedIdx, currentEquiv35mm)
        }
    }

    fun snapToOpticalLens(index: Int) {
        if (useFront) return
        pendingCrossLensJob?.cancel()
        pendingCrossLensJob = null
        crossLensDebouncer.clear()
        val snapped = CameraZoomEngine.snapToLens(
            plan = zoomPlan,
            lensIndex = index,
            currentLensIndex = rearLensIndex,
            sdkInt = Build.VERSION.SDK_INT,
        )
        currentEquiv35mm = snapped.resolvedEquiv35mm
        activeHardwareZoomRatio = snapped.hardwareZoomRatio
        if (rearLensIndex != snapped.targetLensIndex) {
            rearLensIndex = snapped.targetLensIndex
            evOffset = 0f
        }
        scope.launch {
            controller.setHardwareZoom(snapped.hardwareZoomRatio, snapped.resolvedEquiv35mm)
        }
    }

    val evSliderRange = remember(effectiveLens.lensKey) {
        CameraRequestPolicy.computeEvSliderRange(
            minStep = effectiveLens.aeCompensationRange.lower,
            maxStep = effectiveLens.aeCompensationRange.upper,
            stepSize = effectiveLens.aeCompensationStep,
        )
    }
    LaunchedEffect(evSliderRange) {
        if (evSliderRange == null) {
            evSliderOpen = false
            evOffset = 0f
        } else {
            val clamped = evOffset.coerceIn(evSliderRange.start, evSliderRange.endInclusive)
            if (clamped != evOffset) evOffset = clamped
        }
    }

    LaunchedEffect(evOffset) {
        controller.setExposureEv(evOffset)
    }

    LaunchedEffect(flashMode) {
        controller.setFlashMode(flashMode)
    }

    // Auto-clear focus reticle after 1.4s.
    LaunchedEffect(focusPoint) {
        if (focusPoint != null) {
            delay(1400L)
            focusPoint = null
        }
    }

    val queueState by CameraDevelopQueue.uiState.collectAsStateWithLifecycle()
    val rollRecords by CaptureFilmRoll.records.collectAsStateWithLifecycle()
    val latestRecord = rollRecords.firstOrNull()

    // Show completion timing toast briefly when a frame finishes developing.
    var completedBannerMs by remember { mutableStateOf<Long?>(null) }
    LaunchedEffect(queueState.lastCompletedId) {
        val ms = queueState.lastCompletedMs
        if (queueState.lastCompletedId != null && ms != null) {
            completedBannerMs = ms
            delay(3500L)
            completedBannerMs = null
        }
    }

    fun fireShutter() {
        if (capturing || !cameraLifecycle.isReadyForRequests) return
        capturing = true
        GrainHaptics.shutterClick(context)
        scope.launch {
            try {
                shutterFlash = true
                launch {
                    delay(90L)
                    shutterFlash = false
                }
                val captureOrientationDeg = snappedDeviceOrientationDeg
                val result = controller.capturePhoto(captureOrientationDeg)
                val captureSelection = if (lutEnabled) selectedLook else GrainFilmLibrary.originalSelection()
                result.onSuccess { frame ->
                    cameraError = null
                    CameraDevelopQueue.enqueue(
                        context = appContext,
                        frame = frame,
                        publishToGallery = autoSaveGallery,
                        filmSelection = captureSelection,
                        aspectRatio = selectedAspectRatio,
                        lensCalibration = activeLensCalibration,
                    )
                }.onFailure { err ->
                    if (err !is CancellationException) {
                        cameraError = err.message ?: err.javaClass.simpleName
                    }
                }
            } finally {
                shutterFlash = false
                capturing = false
            }
        }
    }

    // Bind hardware volume up/down shutter interception strictly while the camera viewfinder is
    // foreground-active and unobstructed (auto-clears on leaving camera or opening sheets).
    val latestCameraForeground by rememberUpdatedState(isCameraForeground)
    val latestVolumeShutterEnabled by rememberUpdatedState(volumeShutterActive)
    val latestHasBlockingOverlay by rememberUpdatedState(
        stockLibrarySheetOpen || filmStripOpen || reviewRecord != null || liveRecipeOpen,
    )
    val latestFireShutter by rememberUpdatedState(::fireShutter)
    DisposableEffect(setVolumeShutterHandler) {
        val handler: (KeyEvent) -> Boolean = { event ->
            when (
                CameraVolumeShutterPolicy.evaluate(
                    enabled = latestVolumeShutterEnabled,
                    isCameraForegroundActive = latestCameraForeground,
                    hasBlockingOverlay = latestHasBlockingOverlay,
                    keyCode = event.keyCode,
                    action = event.action,
                    repeatCount = event.repeatCount,
                )
            ) {
                VolumeKeyShutterAction.TRIGGER_SHUTTER -> {
                    latestFireShutter()
                    true
                }
                VolumeKeyShutterAction.CONSUME_ONLY -> true
                VolumeKeyShutterAction.PASS_THROUGH -> false
            }
        }
        setVolumeShutterHandler(handler)
        onDispose { setVolumeShutterHandler(null) }
    }

    val hazeState = rememberHazeState()
    // Draw-phase-only frame pulse (~30Hz throttled) so Haze 2 continuously refreshes its backdrop
    // layer from the live GLES 3.0 TextureView without triggering Compose recompositions.
    var viewfinderPulse by remember { mutableLongStateOf(0L) }
    var lastPulseMs = remember { 0L }

    val canSwitchCamera = catalog.frontLens != null && catalog.rearLenses.isNotEmpty()
    fun performSwitchCamera() {
        if (!canSwitchCamera) return
        pendingCrossLensJob?.cancel()
        pendingCrossLensJob = null
        crossLensDebouncer.clear()
        zoomBarExpanded = false
        zoomBarInteracting = false
        useFront = !useFront
        evOffset = 0f
        if (useFront) {
            activeHardwareZoomRatio = 1f
            currentEquiv35mm = catalog.frontLens?.equiv35mmMm ?: currentEquiv35mm
        } else {
            val lens = rearLensesForFormat.getOrNull(rearLensIndex)
            activeHardwareZoomRatio = if (lens != null && lens.openStrategy == LensOpenStrategy.LOGICAL_ZOOM) {
                lens.logicalZoomRatio
            } else {
                1f
            }
            currentEquiv35mm = lens?.equiv35mmMm ?: currentEquiv35mm
        }
        GrainHaptics.detentTick(context)
    }

    fun toggleCaptureFormatAction() {
        GrainHaptics.detentTick(context)
        val nextPref = if (captureFormatPref.isRawPreferred) {
            CameraCaptureFormat.JPEG
        } else {
            CameraCaptureFormat.RAW
        }
        updateCaptureFormatPreference(nextPref)
        if (nextPref.isRawPreferred && rawActiveLens.isAutoDowngradedToJpeg(nextPref)) {
            rawDowngradeHintSeq += 1
            rawDowngradeHintVisible = true
        }
    }

    fun cycleAspectRatioAction() {
        selectedAspectRatio = selectedAspectRatio.next()
        GrainHaptics.detentTick(context)
    }

    fun cycleFlashAction() {
        flashMode = when (flashMode) {
            CameraFlashMode.OFF -> CameraFlashMode.AUTO
            CameraFlashMode.AUTO -> CameraFlashMode.ON
            CameraFlashMode.ON -> CameraFlashMode.OFF
        }
    }

    BoxWithConstraints(
        modifier = Modifier
            .fillMaxSize()
            .background(SpektraBrand.cameraBackground),
    ) {
        val isLandscapeLayout = CameraLandscapeLayoutPolicy.isLandscape(maxWidth.value, maxHeight.value)
        ImmersiveSystemBars(enabled = isCameraForeground && isLandscapeLayout)
        val isLandscapeDisplay = displayRotation == Surface.ROTATION_90 || displayRotation == Surface.ROTATION_270
        val effectiveLandscapeViewport = isLandscapeLayout || isLandscapeDisplay
        val viewfinderAspect = if (effectiveLandscapeViewport) 4f / 3f else 3f / 4f
        val shutterDeckHeight = if (liveRecipeOpen) 0.dp else if (isLandscapeDisplay) 88.dp else 104.dp

        val latestCurrentFocal by rememberUpdatedState(currentEquiv35mm)
        val latestUseFront by rememberUpdatedState(useFront)
        val latestZoomPlan by rememberUpdatedState(zoomPlan)
        val latestApplyContinuousFocal by rememberUpdatedState(::applyContinuousFocal)
        val latestFlushCrossLens by rememberUpdatedState(::flushPendingCrossLensSwitch)
        val latestLiveRecipeOpen by rememberUpdatedState(liveRecipeOpen)
        val latestPanelInteracting by rememberUpdatedState(liveRecipePanelInteracting)
        val latestFilmStripOpen by rememberUpdatedState(filmStripOpen)
        val currentView = LocalView.current

        @Composable
        fun ViewfinderViewportContent(
            cornerRadius: androidx.compose.ui.unit.Dp,
            displayLandscapeFlag: Boolean,
            modifier: Modifier = Modifier,
        ) {
            Box(
                modifier = modifier
                    .clip(RoundedCornerShape(cornerRadius))
                    .background(SpektraBrand.canvasNearBlack)
                    .pointerInput(effectiveLens.lensKey, displayRotation) {
                        awaitEachGesture {
                            val firstDown = awaitFirstDown(requireUnconsumed = false)
                            val downPos = firstDown.position
                            val touchSlop = viewConfiguration.touchSlop

                            // Live Recipe Editor mode: press-and-hold preview area for A/B base comparison.
                            if (latestLiveRecipeOpen) {
                                if (latestPanelInteracting) return@awaitEachGesture
                                liveRecipePeekingBase = true
                                LiveRecipeHaptics.tick(context, currentView)
                                try {
                                    while (true) {
                                        val event = awaitPointerEvent()
                                        val pressed = event.changes.filter { it.pressed }
                                        if (pressed.isEmpty() || latestPanelInteracting) break
                                        val dist = (pressed[0].position - downPos).getDistance()
                                        if (dist > touchSlop * 2.0f) break
                                    }
                                } finally {
                                    liveRecipePeekingBase = false
                                }
                                return@awaitEachGesture
                            }

                            var multiTouchSeen = false
                            var movedBeyondSlop = false
                            while (true) {
                                val event = awaitPointerEvent()
                                val pressedChanges = event.changes.filter { it.pressed }
                                if (pressedChanges.size >= 2) {
                                    if (!multiTouchSeen) {
                                        multiTouchSeen = true
                                        if (!latestUseFront && latestZoomPlan.supportsContinuousZoom) {
                                            zoomBarExpanded = true
                                            zoomBarInteracting = true
                                            evSliderOpen = false
                                            filmStripOpen = false
                                        }
                                    }
                                    if (!latestUseFront && latestZoomPlan.supportsContinuousZoom) {
                                        val zoomDelta = event.calculateZoom()
                                        if (zoomDelta.isFinite() && abs(zoomDelta - 1f) > 0.004f) {
                                            val prevFocal = latestCurrentFocal
                                            val nextFocal = (prevFocal * zoomDelta)
                                                .coerceIn(latestZoomPlan.minEquiv35mm, latestZoomPlan.maxEquiv35mm)
                                            if (CameraZoomEngine.findCrossedLandmark(
                                                    latestZoomPlan,
                                                    prevFocal,
                                                    nextFocal,
                                                ) != null
                                            ) {
                                                GrainHaptics.zoomTick(context)
                                            }
                                            latestApplyContinuousFocal(nextFocal, true)
                                            pressedChanges.forEach { it.consume() }
                                        }
                                    }
                                } else if (pressedChanges.size == 1 && !multiTouchSeen) {
                                    val dist = (pressedChanges[0].position - downPos).getDistance()
                                    if (dist > touchSlop) movedBeyondSlop = true
                                }
                                if (pressedChanges.isEmpty()) {
                                    if (multiTouchSeen) {
                                        zoomBarInteracting = false
                                        zoomInteractionSeq += 1
                                        latestFlushCrossLens()
                                    } else if (!movedBeyondSlop) {
                                        if (latestFilmStripOpen) {
                                            filmStripOpen = false
                                        } else {
                                            val nx = (downPos.x / size.width.coerceAtLeast(1)).coerceIn(0f, 1f)
                                            val ny = (downPos.y / size.height.coerceAtLeast(1)).coerceIn(0f, 1f)
                                            focusPoint = Offset(nx, ny)
                                            scope.launch {
                                                controller.triggerTapFocus(
                                                    nx = nx,
                                                    ny = ny,
                                                    displayDegrees = PreviewTransformMath.surfaceRotationToDegrees(displayRotation),
                                                )
                                            }
                                        }
                                    }
                                    break
                                }
                            }
                        }
                    },
            ) {
                val activeDraft = if (liveRecipeOpen) liveRecipeDraft else null
                val usingBakedLiveLut = activeDraft != null &&
                    !liveRecipePeekingBase &&
                    liveBakeState.bakedLut != null &&
                    liveBakeState.bakedBaseFilmId == activeDraft.baseFilmId &&
                    shouldZeroLiveUniforms(
                        activeLutGeneration = liveBakeState.bakedGeneration,
                        activeUniformGeneration = liveBakeState.latestUniformGeneration,
                    )

                val effectiveViewfinderLut = when {
                    activeDraft == null -> lut
                    liveRecipePeekingBase -> liveBaseLut ?: lut
                    usingBakedLiveLut -> liveBakeState.bakedLut
                    else -> liveBaseLut ?: lut
                }
                val effectiveLutGen = when {
                    activeDraft == null -> 0L
                    liveRecipePeekingBase -> 0L
                    usingBakedLiveLut -> liveBakeState.bakedGeneration
                    else -> 0L
                }
                val effectiveUniformGen = when {
                    activeDraft == null -> 0L
                    liveRecipePeekingBase -> 0L
                    else -> liveBakeState.latestUniformGeneration.coerceAtLeast(1L)
                }
                val effectiveLiveUniforms = when {
                    activeDraft == null -> LiveRecipeUniforms.NEUTRAL
                    liveRecipePeekingBase -> LiveRecipeUniforms.NEUTRAL
                    else -> activeDraft.toShaderUniforms(peekingBase = false)
                }

                val previewWbTemp = if (activeDraft != null) {
                    val baseSel = activeDraft.baseSelection
                    when {
                        baseSel.isMonochrome -> 0f
                        baseSel.isRicohNegative -> activeLensCalibration.tempOffset.coerceIn(-100f, 100f)
                        usingBakedLiveLut -> (baseSel.baseWbTemp + activeDraft.temp + activeLensCalibration.tempOffset).coerceIn(-100f, 100f)
                        else -> (baseSel.baseWbTemp + activeLensCalibration.tempOffset).coerceIn(-100f, 100f)
                    }
                } else {
                    when {
                        appliedLook.isMonochrome -> 0f
                        appliedLook.isRicohNegative -> activeLensCalibration.tempOffset.coerceIn(-100f, 100f)
                        else -> (appliedLook.baseWbTemp + activeLensCalibration.tempOffset).coerceIn(-100f, 100f)
                    }
                }
                val previewWbTint = if (activeDraft != null) {
                    val baseSel = activeDraft.baseSelection
                    when {
                        baseSel.isMonochrome -> 0f
                        baseSel.isRicohNegative -> activeLensCalibration.tintOffset.coerceIn(-100f, 100f)
                        else -> (baseSel.baseWbTint + activeLensCalibration.tintOffset).coerceIn(-100f, 100f)
                    }
                } else {
                    when {
                        appliedLook.isMonochrome -> 0f
                        appliedLook.isRicohNegative -> activeLensCalibration.tintOffset.coerceIn(-100f, 100f)
                        else -> (appliedLook.baseWbTint + activeLensCalibration.tintOffset).coerceIn(-100f, 100f)
                    }
                }
                val previewCompensationEv = activeLensCalibration.exposureOffsetEv
                CameraLutViewfinder(
                    lut = effectiveViewfinderLut,
                    lutEnabled = if (activeDraft != null) true else (lutEnabled && !peekingOriginal),
                    previewSize = effectiveLens.previewSize,
                    sensorOrientation = effectiveLens.sensorOrientation,
                    isFrontCamera = effectiveLens.isFront,
                    displayRotation = displayRotation,
                    wbTemp = previewWbTemp,
                    wbTint = previewWbTint,
                    exposureEv = previewCompensationEv,
                    vignette = appliedLook.baseVignette,
                    lutGeneration = effectiveLutGen,
                    liveUniforms = effectiveLiveUniforms,
                    liveUniformGeneration = effectiveUniformGen,
                    modifier = Modifier.fillMaxSize(),
                    onPreviewSurfaceReady = { s -> previewSurface = s },
                    onPreviewSurfaceDestroyed = { destroyed ->
                        if (previewSurface === destroyed) previewSurface = null
                    },
                    onBeforeSurfaceDestroyed = { controller.closeCameraImmediately() },
                    onFrameRendered = {
                        val now = android.os.SystemClock.uptimeMillis()
                        if (now - lastPulseMs >= 33L) {
                            lastPulseMs = now
                            viewfinderPulse = now
                        }
                    },
                )

                if (!liveRecipeOpen) {
                    val isDeviceLandscape = DeviceOrientationHysteresis.isLandscapeOrientation(
                        snappedDeviceOrientationDeg,
                    )
                    AspectRatioViewfinderMask(
                        aspectRatio = selectedAspectRatio,
                        isDeviceLandscape = isDeviceLandscape,
                        isDisplayLandscape = displayLandscapeFlag,
                        showGrid = showGrid,
                        modifier = Modifier.fillMaxSize(),
                    )

                    focusPoint?.let { pt ->
                        FocusReticleOverlay(normalized = pt, modifier = Modifier.fillMaxSize())
                    }
                }

                // Tactile shutter blink overlay.
                val blinkAlpha by animateFloatAsState(
                    targetValue = if (shutterFlash) 0.72f else 0f,
                    label = "shutterBlink",
                )
                if (blinkAlpha > 0.01f) {
                    Box(
                        Modifier
                            .fillMaxSize()
                            .background(SpektraBrand.scrim.copy(alpha = blinkAlpha)),
                    )
                }
            }
        }

        @Composable
        fun StatusChipsColumn(modifier: Modifier = Modifier) {
            Column(
                modifier = modifier,
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                AnimatedVisibility(
                    visible = rawDowngradeHintVisible,
                    enter = fadeIn(),
                    exit = fadeOut(),
                ) {
                    CameraStatusChip(
                        hazeState = hazeState,
                        text = stringResource(R.string.camera_format_raw_unsupported_hint),
                        busy = false,
                        success = false,
                    )
                }
                if (bakingLookKey != null) {
                    CameraStatusChip(
                        hazeState = hazeState,
                        text = stringResource(R.string.grain_camera_lut_switching, selectedLook.shortLabel),
                        busy = true,
                        success = false,
                    )
                } else if (presetActionNotice != null) {
                    CameraStatusChip(
                        hazeState = hazeState,
                        text = presetActionNotice!!,
                        busy = false,
                        success = true,
                    )
                }
                AnimatedVisibility(
                    visible = queueState.pendingCount > 0 || completedBannerMs != null,
                    enter = fadeIn(),
                    exit = fadeOut(),
                ) {
                    val stage = queueState.activeStage
                    if (queueState.pendingCount > 0 && stage != null) {
                        val text = if (queueState.pendingCount > 1) {
                            stringResource(R.string.camera_develop_queue_count, stage, queueState.pendingCount)
                        } else {
                            stage
                        }
                        CameraStatusChip(hazeState = hazeState, text = text, busy = true, success = false)
                    } else if (completedBannerMs != null) {
                        CameraStatusChip(
                            hazeState = hazeState,
                            text = stringResource(R.string.camera_develop_done, completedBannerMs!! / 1000.0),
                            busy = false,
                            success = true,
                        )
                    }
                }
                if (cameraLifecycle.isRecovering) {
                    CameraStatusChip(
                        hazeState = hazeState,
                        text = stringResource(
                            R.string.camera_reconnecting,
                            cameraLifecycle.retryAttempt.coerceAtLeast(1),
                            cameraLifecycle.maxRetries.coerceAtLeast(1),
                        ),
                        busy = true,
                        success = false,
                    )
                } else {
                    val hardwareErrorActive = cameraLifecycle.isError || cameraError != null
                    if (hardwareErrorActive) {
                        val friendlyHeadline = when (cameraLifecycle.lastErrorCode) {
                            CameraRetryPolicy.ERROR_CAMERA_IN_USE,
                            CameraRetryPolicy.ERROR_MAX_CAMERAS_IN_USE,
                            -> stringResource(R.string.camera_error_busy)
                            CameraRetryPolicy.ERROR_CAMERA_DEVICE ->
                                stringResource(R.string.camera_error_hardware)
                            else -> cameraError ?: cameraLifecycle.lastErrorMessage
                                ?: stringResource(R.string.camera_error_hardware)
                        }
                        val tapRetryLabel = stringResource(R.string.camera_tap_to_retry)
                        Surface(
                            onClick = {
                                cameraError = null
                                retryTrigger += 1
                            },
                            shape = CircleShape,
                            color = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.94f),
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 14.dp, vertical = 7.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                Text(
                                    text = "$friendlyHeadline · $tapRetryLabel",
                                    color = MaterialTheme.colorScheme.onErrorContainer,
                                    fontSize = 11.sp,
                                    fontWeight = FontWeight.Medium,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                    } else if (queueState.lastError != null) {
                        Surface(
                            shape = CircleShape,
                            color = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.92f),
                        ) {
                            Text(
                                text = queueState.lastError!!,
                                color = MaterialTheme.colorScheme.onErrorContainer,
                                fontSize = 11.sp,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.padding(horizontal = 14.dp, vertical = 6.dp),
                            )
                        }
                    }
                }
            }
        }

        // Preserve one TextureView + EGL context + Camera2 preview surface across portrait /
        // landscape rotations and landscape Live Recipe panel toggles without destroying/recreating.
        val sharedViewfinderViewport = remember {
            androidx.compose.runtime.movableContentOf<androidx.compose.ui.unit.Dp, Boolean> { cornerRadius, displayLandscapeFlag ->
                ViewfinderViewportContent(
                    cornerRadius = cornerRadius,
                    displayLandscapeFlag = displayLandscapeFlag,
                    modifier = Modifier.fillMaxSize(),
                )
            }
        }

        if (isLandscapeLayout) {
            // --- LANDSCAPE 3-COLUMN DARKROOM LAYOUT (maxWidth > maxHeight) ---
            BoxWithConstraints(
                modifier = Modifier
                    .fillMaxSize()
                    .displayCutoutPadding()
                    .navigationBarsPadding(),
            ) {
                val safeW = maxWidth.value
                val safeH = maxHeight.value
                val activeEditorDraft = liveRecipeDraft
                if (liveRecipeOpen && activeEditorDraft != null) {
                    val liveSpec = remember(safeW, safeH) {
                        CameraLandscapeLayoutPolicy.computeLiveRecipe(safeW, safeH)
                    }
                    Row(
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(liveSpec.outerPaddingDp.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(liveSpec.railGapDp.dp),
                    ) {
                        // Left: Unobstructed height-first live viewfinder with A/B hold comparison
                        Box(
                            modifier = Modifier
                                .weight(1f)
                                .fillMaxHeight()
                                .testTag(GrainLayoutTestTags.CAMERA_VIEWFINDER_SLOT),
                            contentAlignment = Alignment.Center,
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(
                                        width = liveSpec.viewfinderWidthDp.dp,
                                        height = liveSpec.viewfinderHeightDp.dp,
                                    )
                                    .hazeSource(hazeState)
                                    .drawBehind {
                                        @Suppress("UNUSED_EXPRESSION")
                                        viewfinderPulse
                                    },
                            ) {
                                sharedViewfinderViewport(20.dp, true)
                            }
                            androidx.compose.animation.AnimatedVisibility(
                                visible = liveRecipePeekingBase,
                                enter = fadeIn(tween(110)),
                                exit = fadeOut(tween(110)),
                                modifier = Modifier
                                    .align(Alignment.TopCenter)
                                    .padding(top = 10.dp),
                            ) {
                                Box(
                                    modifier = Modifier
                                        .clip(CircleShape)
                                        .background(SpektraBrand.smokedGlassTop)
                                        .border(0.6.dp, SpektraBrand.smokedGlassBorderTop, CircleShape)
                                        .padding(horizontal = 12.dp, vertical = 5.dp),
                                ) {
                                    Text(
                                        text = "原基底 · ${activeEditorDraft.baseSelection.displayName}",
                                        color = SpektraBrand.cameraAccentAmber,
                                        fontSize = 11.5.sp,
                                        fontWeight = FontWeight.SemiBold,
                                        maxLines = 1,
                                        softWrap = false,
                                    )
                                }
                            }
                        }

                        // Mid-right: Compact Smoked Liquid Glass Live Recipe Drawer (氛围盘 / 微调)
                        LiveRecipeEditorPanel(
                            draft = activeEditorDraft,
                            mode = liveRecipeMode,
                            selectedParam = liveRecipeSelectedParam,
                            isBakingLut = liveBakeState.isBaking,
                            onModeChange = { liveRecipeMode = it },
                            onSelectParam = { liveRecipeSelectedParam = it },
                            onDraftChange = { nextDraft ->
                                liveRecipeDraft = nextDraft
                                if (nextDraft.hasAnyPointwiseDelta()) {
                                    liveBakeCoordinator.notifyEdit(nextDraft)
                                } else {
                                    liveBakeCoordinator.cancelAndReset()
                                }
                            },
                            onSwitchBaseFilm = { newBaseId ->
                                val nextDraft = activeEditorDraft.switchBaseFilm(newBaseId)
                                liveRecipeDraft = nextDraft
                                if (nextDraft.hasAnyPointwiseDelta()) {
                                    liveBakeCoordinator.notifyEdit(nextDraft, immediateBake = false)
                                } else {
                                    liveBakeCoordinator.cancelAndReset()
                                }
                            },
                            onReset = {
                                val resetDraft = activeEditorDraft.resetToBase()
                                liveRecipeDraft = resetDraft
                                liveBakeCoordinator.cancelAndReset()
                            },
                            onCancel = ::requestCancelLiveRecipeEditor,
                            onRequestSave = { liveRecipeSaveDialogOpen = true },
                            onPanelInteractingChange = { interacting ->
                                liveRecipePanelInteracting = interacting
                                if (interacting) liveRecipePeekingBase = false
                            },
                            isLandscape = true,
                            compactLandscape = liveSpec.compactPanel,
                            modifier = Modifier
                                .width(liveSpec.panelWidthDp.dp)
                                .fillMaxHeight(),
                        )

                        // Far-right: Dedicated reachable shutter rail
                        CameraLandscapeLiveRecipeShutterRail(
                            spec = liveSpec,
                            hazeState = hazeState,
                            capturing = capturing,
                            onFireShutter = ::fireShutter,
                        )
                    }
                } else {
                    val spec = remember(safeW, safeH) {
                        CameraLandscapeLayoutPolicy.compute(safeW, safeH)
                    }
                    val zoomBarVisible = !useFront && zoomBarExpanded && zoomPlan.supportsContinuousZoom
                    val zoomTransition by animateFloatAsState(
                        targetValue = if (zoomBarVisible) 1f else 0f,
                        animationSpec = tween(
                            durationMillis = if (zoomBarVisible) 180 else 220,
                            easing = FastOutSlowInEasing,
                        ),
                        label = "cameraLandscapeZoomMorph",
                    )

                    Row(
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(
                                horizontal = spec.outerHorizontalPaddingDp.dp,
                                vertical = spec.outerVerticalPaddingDp.dp,
                            ),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(spec.railGapDp.dp),
                    ) {
                        // Column 1 (Left Rail): Back | RAW/Aspect | Tool Group
                        CameraLandscapeLeftRail(
                            spec = spec,
                            lens = effectiveLens,
                            aspectRatio = selectedAspectRatio,
                            lutEnabled = lutEnabled,
                            showGrid = showGrid,
                            flashMode = flashMode,
                            autoSaveGallery = autoSaveGallery,
                            isAutoDowngradedToJpeg = isAutoDowngradedToJpeg,
                            onBack = onBack,
                            onToggleCaptureFormat = ::toggleCaptureFormatAction,
                            onCycleAspectRatio = ::cycleAspectRatioAction,
                            onToggleLut = { lutEnabled = !lutEnabled },
                            onToggleGrid = { showGrid = !showGrid },
                            onCycleFlash = ::cycleFlashAction,
                            onToggleGallerySave = { autoSaveGallery = !autoSaveGallery },
                        )

                        // Column 2 (Center Viewfinder, height-first)
                        Box(
                            modifier = Modifier
                                .weight(1f)
                                .fillMaxHeight()
                                .testTag(GrainLayoutTestTags.CAMERA_VIEWFINDER_SLOT),
                            contentAlignment = Alignment.Center,
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(
                                        width = spec.viewfinderWidthDp.dp,
                                        height = spec.viewfinderHeightDp.dp,
                                    ),
                            ) {
                                // Haze source strictly scoped to the live viewfinder frame
                                Box(
                                    modifier = Modifier
                                        .fillMaxSize()
                                        .hazeSource(hazeState)
                                        .drawBehind {
                                            @Suppress("UNUSED_EXPRESSION")
                                            viewfinderPulse
                                        },
                                ) {
                                    sharedViewfinderViewport(22.dp, true)
                                }

                                // Top floating status chip
                                StatusChipsColumn(
                                    modifier = Modifier
                                        .align(Alignment.TopCenter)
                                        .padding(top = 10.dp),
                                )

                                // Bottom floating overlays inside viewfinder:
                                // Film strip (collapsed by default) + EV slider + Minimalist film pill / Zoom ruler
                                ProvideGrainHudDensity {
                                    Column(
                                        modifier = Modifier
                                            .align(Alignment.BottomCenter)
                                            .fillMaxWidth()
                                            .padding(bottom = 10.dp),
                                        horizontalAlignment = Alignment.CenterHorizontally,
                                        verticalArrangement = Arrangement.spacedBy(6.dp),
                                    ) {
                                        AnimatedVisibility(
                                            visible = filmStripOpen && !zoomBarVisible,
                                            enter = fadeIn(),
                                            exit = fadeOut(),
                                        ) {
                                            CameraFilmQuickStrip(
                                                activeSelection = selectedLook,
                                                bakingSelectionKey = bakingLookKey,
                                                hazeState = hazeState,
                                                customPresets = customPresets,
                                                onSelectQuick = { quick ->
                                                    if (!SilverPrint.isSilverPaper(quick.printId)) {
                                                        lastColourPrint = quick.printId
                                                    }
                                                    selectedLook = quick
                                                    lutEnabled = true
                                                    filmStripOpen = false
                                                },
                                                onSelectCustomPreset = { custom ->
                                                    val selection = CustomPresetRules.toFilmSelection(custom)
                                                    if (!SilverPrint.isSilverPaper(selection.printId)) {
                                                        lastColourPrint = selection.printId
                                                    }
                                                    selectedLook = selection
                                                    lutEnabled = true
                                                    filmStripOpen = false
                                                },
                                                onLongPressCustomPreset = { custom ->
                                                    managingCustomPreset = custom
                                                },
                                                onTweakActivePreset = {
                                                    val activeCustom = selectedLook.customPreset
                                                    val initial = if (activeCustom != null) {
                                                        LiveRecipeDraft.fromCustomPreset(activeCustom)
                                                    } else {
                                                        LiveRecipeDraft.fromBuiltIn(selectedLook)
                                                    }
                                                    openLiveRecipeEditor(initial)
                                                },
                                                onCreateNewPreset = {
                                                    openLiveRecipeEditor(LiveRecipeDraft.fromBuiltIn(selectedLook))
                                                },
                                                onOpenFullLibrary = {
                                                    filmStripOpen = false
                                                    stockLibrarySheetOpen = true
                                                },
                                            )
                                        }

                                        AnimatedVisibility(
                                            visible = evSliderOpen && evSliderRange != null && !zoomBarVisible,
                                            enter = fadeIn(),
                                            exit = fadeOut(),
                                        ) {
                                            val range = evSliderRange ?: (-2.0f..2.0f)
                                            CameraLandscapeEvSlider(
                                                hazeState = hazeState,
                                                evOffset = evOffset,
                                                evRange = range,
                                                onEvChange = { evOffset = it },
                                                onResetEv = { evOffset = 0f },
                                            )
                                        }

                                        Box(
                                            modifier = Modifier.fillMaxWidth(),
                                            contentAlignment = Alignment.BottomCenter,
                                        ) {
                                            val collapsedAlpha = (1f - zoomTransition * 1.4f).coerceIn(0f, 1f)
                                            CameraLandscapeFilmPill(
                                                hazeState = hazeState,
                                                selectedLook = selectedLook,
                                                lutEnabled = lutEnabled,
                                                peekingOriginal = peekingOriginal,
                                                filmStripOpen = filmStripOpen,
                                                onClick = {
                                                    if (zoomBarVisible) return@CameraLandscapeFilmPill
                                                    GrainHaptics.detentTick(context)
                                                    val nextOpen = !filmStripOpen
                                                    filmStripOpen = nextOpen
                                                    if (nextOpen) {
                                                        evSliderOpen = false
                                                        zoomBarExpanded = false
                                                    }
                                                },
                                                modifier = Modifier.graphicsLayer { alpha = collapsedAlpha },
                                            )

                                            if (zoomTransition > 0.01f) {
                                                val expandedAlpha = ((zoomTransition - 0.12f) / 0.88f).coerceIn(0f, 1f)
                                                val expandedScaleX = 0.92f + 0.08f * zoomTransition
                                                CameraLiquidGlassZoomBar(
                                                    hazeState = hazeState,
                                                    plan = zoomPlan,
                                                    currentEquiv35mm = currentEquiv35mm,
                                                    onFocalScrub = { nextFocal ->
                                                        applyContinuousFocal(nextFocal, applyHysteresis = true)
                                                    },
                                                    onSelectLandmark = { lm ->
                                                        zoomInteractionSeq += 1
                                                        if (lm.isPhysicalOptical && lm.physicalLensIndex >= 0) {
                                                            snapToOpticalLens(lm.physicalLensIndex)
                                                        } else {
                                                            applyContinuousFocal(lm.equiv35mmMm, applyHysteresis = false)
                                                        }
                                                    },
                                                    onInteractionStateChange = { active ->
                                                        zoomBarInteracting = active
                                                        zoomInteractionSeq += 1
                                                    },
                                                    onScrubFinished = {
                                                        flushPendingCrossLensSwitch()
                                                    },
                                                    modifier = Modifier
                                                        .fillMaxWidth()
                                                        .graphicsLayer {
                                                            alpha = expandedAlpha
                                                            scaleX = expandedScaleX
                                                        },
                                                )
                                            }
                                        }
                                    }
                                }
                            }
                        }

                        // Column 3 (Right Rail): Inner Aux (EV / Focal / 原图) + Outer Primary (Switch / Shutter / Gallery)
                        CameraLandscapeRightRail(
                            spec = spec,
                            hazeState = hazeState,
                            rearLenses = rearLensesForFormat,
                            rearLensIndex = rearLensIndex,
                            useFront = useFront,
                            canSwitchCamera = canSwitchCamera,
                            effectiveLens = effectiveLens,
                            currentEquiv35mm = currentEquiv35mm,
                            zoomPlan = zoomPlan,
                            evSupported = evSliderRange != null,
                            evSliderOpen = evSliderOpen,
                            evOffset = evOffset,
                            lutEnabled = lutEnabled,
                            peekingOriginal = peekingOriginal,
                            capturing = capturing,
                            latestRecord = latestRecord,
                            totalRollCount = rollRecords.size,
                            onToggleEvSlider = {
                                if (zoomBarVisible) return@CameraLandscapeRightRail
                                if (evSliderRange != null) {
                                    val nextOpen = !evSliderOpen
                                    evSliderOpen = nextOpen
                                    if (nextOpen) {
                                        filmStripOpen = false
                                        zoomBarExpanded = false
                                    }
                                }
                            },
                            onSelectRearLens = { idx ->
                                if (zoomBarVisible) return@CameraLandscapeRightRail
                                snapToOpticalLens(idx)
                                GrainHaptics.detentTick(context)
                            },
                            onStartZoomBarDrag = {
                                if (!useFront && zoomPlan.supportsContinuousZoom) {
                                    zoomBarExpanded = true
                                    zoomBarInteracting = true
                                    evSliderOpen = false
                                    filmStripOpen = false
                                    zoomInteractionSeq += 1
                                }
                            },
                            onZoomBarDragFocal = { nextFocal ->
                                applyContinuousFocal(nextFocal, applyHysteresis = true)
                            },
                            onEndZoomBarDrag = {
                                zoomBarInteracting = false
                                zoomInteractionSeq += 1
                                flushPendingCrossLensSwitch()
                            },
                            onPeekingChange = { peeking ->
                                if (!zoomBarVisible) peekingOriginal = peeking
                            },
                            onToggleLut = {
                                if (!zoomBarVisible) lutEnabled = !lutEnabled
                            },
                            onSwitchCamera = ::performSwitchCamera,
                            onFireShutter = ::fireShutter,
                            onOpenGalleryOrReview = {
                                if (latestRecord != null) {
                                    reviewRecord = latestRecord
                                } else {
                                    onOpenLightbox()
                                }
                            },
                        )
                    }
                }
            }
        } else {
            // --- PORTRAIT LAYOUT (maxHeight >= maxWidth): 100% preserved zero-regression path ---
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .then(
                        if (liveRecipeOpen) {
                            Modifier
                        } else {
                            Modifier
                                .statusBarsPadding()
                                .displayCutoutPadding()
                                .navigationBarsPadding()
                        },
                    ),
            ) {
                // Adaptive viewfinder viewport (weight(1f)) ensures 16:9 short, 20:9 standard, and
                // 21:9 tall screens never push the bottom mechanical shutter deck out of bounds.
                BoxWithConstraints(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f)
                        .testTag(GrainLayoutTestTags.CAMERA_VIEWFINDER_SLOT),
                ) {
                    val frameWidth = if (liveRecipeOpen) maxWidth else minOf(maxWidth, maxHeight * viewfinderAspect)
                    val frameHeight = if (liveRecipeOpen) maxHeight else frameWidth / viewfinderAspect
                    val frameTopOffset = if (liveRecipeOpen) {
                        0.dp
                    } else if (isLandscapeDisplay) {
                        ((maxHeight - frameHeight) / 2f).coerceAtLeast(0.dp)
                    } else {
                        ((maxHeight - frameHeight) * 0.16f).coerceIn(0.dp, 20.dp)
                    }

                    // --- Layer 1: Haze source (darkroom backdrop + true-aspect 3:4 / 4:3 GLES 3.0 TextureView) ---
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .hazeSource(hazeState)
                            .drawBehind {
                                @Suppress("UNUSED_EXPRESSION")
                                viewfinderPulse
                            },
                    ) {
                        Box(
                            modifier = Modifier
                                .align(Alignment.TopCenter)
                                .padding(top = frameTopOffset)
                                .size(width = frameWidth, height = frameHeight),
                        ) {
                            sharedViewfinderViewport(
                                if (liveRecipeOpen) 0.dp else 24.dp,
                                isLandscapeDisplay,
                            )
                        }
                    }

                    // --- Layer 2: Floating Liquid Glass HUD controls over the true-aspect viewfinder ---
                    if (!liveRecipeOpen) {
                    Box(
                        modifier = Modifier
                            .align(Alignment.TopCenter)
                            .padding(top = frameTopOffset)
                            .size(width = frameWidth, height = frameHeight),
                    ) {
                        ProvideGrainHudDensity {
                            Box(modifier = Modifier.fillMaxSize()) {
                            // Top floating Liquid Glass bar (Back circle + RAW/aspect capsule + Icon group capsule)
                            CameraTopBar(
                                hazeState = hazeState,
                                lens = effectiveLens,
                                aspectRatio = selectedAspectRatio,
                                lutEnabled = lutEnabled,
                                showGrid = showGrid,
                                flashMode = flashMode,
                                autoSaveGallery = autoSaveGallery,
                                isAutoDowngradedToJpeg = isAutoDowngradedToJpeg,
                                onBack = onBack,
                                onToggleCaptureFormat = ::toggleCaptureFormatAction,
                                onCycleAspectRatio = ::cycleAspectRatioAction,
                                onToggleLut = { lutEnabled = !lutEnabled },
                                onToggleGrid = { showGrid = !showGrid },
                                onCycleFlash = ::cycleFlashAction,
                                onToggleGallerySave = { autoSaveGallery = !autoSaveGallery },
                                modifier = Modifier
                                    .align(Alignment.TopCenter)
                                    .fillMaxWidth()
                                    .padding(top = 12.dp),
                            )

                            // Floating live develop / LUT / RAW-fallback status pill below top glass controls
                            StatusChipsColumn(
                                modifier = Modifier
                                    .align(Alignment.TopCenter)
                                    .padding(top = 62.dp),
                            )

                            // Floating bottom viewfinder controls directly over live camera feed
                            val zoomBarVisible = !useFront && zoomBarExpanded && zoomPlan.supportsContinuousZoom
                            val zoomTransition by animateFloatAsState(
                                targetValue = if (zoomBarVisible) 1f else 0f,
                                animationSpec = tween(
                                    durationMillis = if (zoomBarVisible) 180 else 220,
                                    easing = FastOutSlowInEasing,
                                ),
                                label = "cameraZoomInPlaceMorph",
                            )
                            Column(
                                modifier = Modifier
                                    .align(Alignment.BottomCenter)
                                    .fillMaxWidth()
                                    .padding(bottom = 10.dp),
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                // Floating Liquid Glass quick film switcher strip (opened by tapping "active preset · LUT")
                                AnimatedVisibility(
                                    visible = filmStripOpen && !zoomBarVisible,
                                    enter = fadeIn(),
                                    exit = fadeOut(),
                                ) {
                                    CameraFilmQuickStrip(
                                        activeSelection = selectedLook,
                                        bakingSelectionKey = bakingLookKey,
                                        hazeState = hazeState,
                                        customPresets = customPresets,
                                        onSelectQuick = { quick ->
                                            if (!SilverPrint.isSilverPaper(quick.printId)) {
                                                lastColourPrint = quick.printId
                                            }
                                            selectedLook = quick
                                            lutEnabled = true
                                        },
                                        onSelectCustomPreset = { custom ->
                                            val selection = CustomPresetRules.toFilmSelection(custom)
                                            if (!SilverPrint.isSilverPaper(selection.printId)) {
                                                lastColourPrint = selection.printId
                                            }
                                            selectedLook = selection
                                            lutEnabled = true
                                        },
                                        onLongPressCustomPreset = { custom ->
                                            managingCustomPreset = custom
                                        },
                                        onTweakActivePreset = {
                                            val activeCustom = selectedLook.customPreset
                                            val initial = if (activeCustom != null) {
                                                LiveRecipeDraft.fromCustomPreset(activeCustom)
                                            } else {
                                                LiveRecipeDraft.fromBuiltIn(selectedLook)
                                            }
                                            openLiveRecipeEditor(initial)
                                        },
                                        onCreateNewPreset = {
                                            openLiveRecipeEditor(LiveRecipeDraft.fromBuiltIn(selectedLook))
                                        },
                                        onOpenFullLibrary = { stockLibrarySheetOpen = true },
                                    )
                                }

                                // Floating Liquid Glass EV slider capsule (bounded by active lens AE range)
                                AnimatedVisibility(
                                    visible = evSliderOpen && evSliderRange != null && !zoomBarVisible,
                                    enter = fadeIn(),
                                    exit = fadeOut(),
                                ) {
                                    val range = evSliderRange ?: (-2.0f..2.0f)
                                    GrainGlassSurface(
                                        hazeState = hazeState,
                                        shape = CircleShape,
                                        backdropColor = SpektraBrand.cameraBackground,
                                        clear = true,
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .padding(horizontal = 12.dp),
                                    ) {
                                        Row(
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .padding(horizontal = 16.dp, vertical = 2.dp),
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                                        ) {
                                            Text(
                                                text = String.format(Locale.US, "%+.1f EV", evOffset),
                                                color = SpektraBrand.cameraAccentAmber,
                                                fontSize = 12.sp,
                                                fontWeight = FontWeight.SemiBold,
                                                maxLines = 1,
                                                softWrap = false,
                                                modifier = Modifier
                                                    .clickable { evOffset = 0f }
                                                    .width(56.dp),
                                            )
                                            Slider(
                                                value = evOffset.coerceIn(range.start, range.endInclusive),
                                                onValueChange = { evOffset = it.coerceIn(range.start, range.endInclusive) },
                                                valueRange = range,
                                                steps = 15,
                                                modifier = Modifier.weight(1f),
                                                colors = SliderDefaults.colors(
                                                    thumbColor = SpektraBrand.cameraAccentAmber,
                                                    activeTrackColor = SpektraBrand.cameraAccentAmber,
                                                    inactiveTrackColor = SpektraBrand.onCanvas.copy(alpha = 0.24f),
                                                ),
                                            )
                                        }
                                    }
                                }

                                // In-place bottom HUD deck: cross-fades & morphs in the exact same
                                // footprint between [● Clear · LUT + (EV | Focal Capsule | 原图)] and
                                // [minimal focal readout + compact single-row zoom ruler], preventing
                                // multi-layer stacking or duplicate focal pills.
                                Box(
                                    modifier = Modifier.fillMaxWidth(),
                                    contentAlignment = Alignment.BottomCenter,
                                ) {
                                    val collapsedAlpha = (1f - zoomTransition * 1.4f).coerceIn(0f, 1f)
                                    val collapsedScale = 1f - 0.04f * zoomTransition
                                    Column(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .graphicsLayer {
                                                alpha = collapsedAlpha
                                                scaleX = collapsedScale
                                                scaleY = collapsedScale
                                            },
                                        horizontalAlignment = Alignment.CenterHorizontally,
                                        verticalArrangement = Arrangement.spacedBy(6.dp),
                                    ) {
                                        // Film look quick-toggle badge ("active preset · LUT") centered snugly above the focal capsule
                                        GrainGlassButton(
                                            hazeState = hazeState,
                                            onClick = {
                                                if (zoomBarVisible) return@GrainGlassButton
                                                GrainHaptics.detentTick(context)
                                                val nextOpen = !filmStripOpen
                                                filmStripOpen = nextOpen
                                                if (nextOpen) {
                                                    evSliderOpen = false
                                                    zoomBarExpanded = false
                                                }
                                            },
                                            shape = CircleShape,
                                            backdropColor = SpektraBrand.cameraBackground,
                                            clear = true,
                                            accentRim = filmStripOpen,
                                            contentPadding = PaddingValues(horizontal = 11.dp, vertical = 5.dp),
                                        ) {
                                            Row(
                                                verticalAlignment = Alignment.CenterVertically,
                                                horizontalArrangement = Arrangement.spacedBy(5.dp),
                                            ) {
                                                Box(
                                                    modifier = Modifier
                                                        .size(6.dp)
                                                        .clip(CircleShape)
                                                        .background(Color(selectedLook.accentColorArgb)),
                                                )
                                                Text(
                                                    text = if (lutEnabled && !peekingOriginal) {
                                                        "${selectedLook.shortLabel} · LUT"
                                                    } else {
                                                        stringResource(R.string.camera_peek_original)
                                                    },
                                                    color = if (filmStripOpen) {
                                                        SpektraBrand.cameraAccentAmber
                                                    } else {
                                                        SpektraBrand.onCanvas.copy(alpha = 0.94f)
                                                    },
                                                    fontSize = 11.sp,
                                                    fontWeight = FontWeight.Medium,
                                                    maxLines = 1,
                                                    softWrap = false,
                                                )
                                                Text(
                                                    text = if (filmStripOpen) "▾" else "▴",
                                                    color = if (filmStripOpen) {
                                                        SpektraBrand.cameraAccentAmber
                                                    } else {
                                                        SpektraBrand.onCanvas.copy(alpha = 0.65f)
                                                    },
                                                    fontSize = 9.5.sp,
                                                    maxLines = 1,
                                                    softWrap = false,
                                                )
                                            }
                                        }

                                        // Equal-height (42.dp) dynamic 3-control Liquid Glass bar:
                                        CameraBottomControlBar(
                                            hazeState = hazeState,
                                            frameWidthDp = frameWidth.value,
                                            rearLenses = rearLensesForFormat,
                                            rearLensIndex = rearLensIndex,
                                            useFront = useFront,
                                            effectiveLens = effectiveLens,
                                            currentEquiv35mm = currentEquiv35mm,
                                            zoomPlan = zoomPlan,
                                            evSupported = evSliderRange != null,
                                            evSliderOpen = evSliderOpen,
                                            evOffset = evOffset,
                                            lutEnabled = lutEnabled,
                                            peekingOriginal = peekingOriginal,
                                            onToggleEvSlider = {
                                                if (zoomBarVisible) return@CameraBottomControlBar
                                                if (evSliderRange != null) {
                                                    val nextOpen = !evSliderOpen
                                                    evSliderOpen = nextOpen
                                                    if (nextOpen) {
                                                        filmStripOpen = false
                                                        zoomBarExpanded = false
                                                    }
                                                }
                                            },
                                            onSelectRearLens = { idx ->
                                                if (zoomBarVisible) return@CameraBottomControlBar
                                                snapToOpticalLens(idx)
                                                GrainHaptics.detentTick(context)
                                            },
                                            onStartZoomBarDrag = {
                                                if (!useFront && zoomPlan.supportsContinuousZoom) {
                                                    zoomBarExpanded = true
                                                    zoomBarInteracting = true
                                                    evSliderOpen = false
                                                    filmStripOpen = false
                                                    zoomInteractionSeq += 1
                                                }
                                            },
                                            onZoomBarDragFocal = { nextFocal ->
                                                applyContinuousFocal(nextFocal, applyHysteresis = true)
                                            },
                                            onEndZoomBarDrag = {
                                                zoomBarInteracting = false
                                                zoomInteractionSeq += 1
                                                flushPendingCrossLensSwitch()
                                            },
                                            onPeekingChange = { peeking ->
                                                if (!zoomBarVisible) peekingOriginal = peeking
                                            },
                                            onToggleLut = {
                                                if (!zoomBarVisible) lutEnabled = !lutEnabled
                                            },
                                        )
                                    }

                                    // In-place Liquid Glass continuous zoom ruler (replaces the exact
                                    // same bottom bar slot during swipe/pinch; auto-collapses after ~1.5s)
                                    if (zoomTransition > 0.01f) {
                                        val expandedAlpha = ((zoomTransition - 0.12f) / 0.88f).coerceIn(0f, 1f)
                                        val expandedScaleX = 0.92f + 0.08f * zoomTransition
                                        CameraLiquidGlassZoomBar(
                                            hazeState = hazeState,
                                            plan = zoomPlan,
                                            currentEquiv35mm = currentEquiv35mm,
                                            onFocalScrub = { nextFocal ->
                                                applyContinuousFocal(nextFocal, applyHysteresis = true)
                                            },
                                            onSelectLandmark = { lm ->
                                                zoomInteractionSeq += 1
                                                if (lm.isPhysicalOptical && lm.physicalLensIndex >= 0) {
                                                    snapToOpticalLens(lm.physicalLensIndex)
                                                } else {
                                                    applyContinuousFocal(lm.equiv35mmMm, applyHysteresis = false)
                                                }
                                            },
                                            onInteractionStateChange = { active ->
                                                zoomBarInteracting = active
                                                zoomInteractionSeq += 1
                                            },
                                            onScrubFinished = {
                                                flushPendingCrossLensSwitch()
                                            },
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .graphicsLayer {
                                                    alpha = expandedAlpha
                                                    scaleX = expandedScaleX
                                                },
                                        )
                                    }
                                }
                            }
                        }
                    }
                    }
                    }
                }

                // --- Layer 3: Bottom mechanical shutter deck in the lower darkroom area ---
                if (!liveRecipeOpen) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(shutterDeckHeight)
                        .testTag(GrainLayoutTestTags.CAMERA_SHUTTER_DECK),
                    contentAlignment = Alignment.Center,
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 30.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        // Left: Latest film frame thumbnail / developing indicator
                        ProvideGrainHudDensity {
                            LatestCaptureThumbButton(
                                record = latestRecord,
                                totalCount = rollRecords.size,
                                onClick = {
                                    if (latestRecord != null) {
                                        reviewRecord = latestRecord
                                    } else {
                                        onOpenLightbox()
                                    }
                                },
                            )
                        }

                        // Center: Liquid Glass outer ring + warm-white tactile inner core shutter button
                        FilmShutterButton(
                            hazeState = hazeState,
                            capturing = capturing,
                            onClick = ::fireShutter,
                            modifier = Modifier.testTag(GrainLayoutTestTags.CAMERA_SHUTTER_BUTTON),
                        )

                        // Right: Switch front/rear camera Liquid Glass circle button (unified clear darkroom glass)
                        GrainGlassButton(
                            hazeState = hazeState,
                            onClick = ::performSwitchCamera,
                            enabled = canSwitchCamera,
                            shape = CircleShape,
                            backdropColor = SpektraBrand.cameraBackground,
                            clear = true,
                            modifier = Modifier.size(48.dp),
                        ) {
                            Icon(
                                SpectraIcons.SwitchCamera,
                                contentDescription = stringResource(R.string.camera_switch_facing),
                                tint = SpektraBrand.onCanvas.copy(alpha = 0.92f),
                                modifier = Modifier.size(21.dp),
                            )
                        }
                    }
                }
                }
            }
        }

        // --- Live Recipe Editor Floating Smoked-Glass Overlay (Portrait only; Landscape handled in 3-col Row) ---
        val activeEditorDraft = liveRecipeDraft
        if (!isLandscapeLayout && liveRecipeOpen && activeEditorDraft != null) {
            // Subtle top A/B base preview badge while user holds the upper viewfinder area.
            AnimatedVisibility(
                visible = liveRecipePeekingBase,
                enter = fadeIn(tween(110)),
                exit = fadeOut(tween(110)),
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .statusBarsPadding()
                    .padding(top = 14.dp),
            ) {
                Box(
                    modifier = Modifier
                        .clip(CircleShape)
                        .background(SpektraBrand.smokedGlassTop)
                        .border(0.6.dp, SpektraBrand.smokedGlassBorderTop, CircleShape)
                        .padding(horizontal = 12.dp, vertical = 5.dp),
                ) {
                    Text(
                        text = "原基底 · ${activeEditorDraft.baseSelection.displayName}",
                        color = SpektraBrand.cameraAccentAmber,
                        fontSize = 11.5.sp,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        softWrap = false,
                    )
                }
            }

            LiveRecipeEditorPanel(
                draft = activeEditorDraft,
                mode = liveRecipeMode,
                selectedParam = liveRecipeSelectedParam,
                isBakingLut = liveBakeState.isBaking,
                onModeChange = { liveRecipeMode = it },
                onSelectParam = { liveRecipeSelectedParam = it },
                onDraftChange = { nextDraft ->
                    liveRecipeDraft = nextDraft
                    if (nextDraft.hasAnyPointwiseDelta()) {
                        liveBakeCoordinator.notifyEdit(nextDraft)
                    } else {
                        liveBakeCoordinator.cancelAndReset()
                    }
                },
                onSwitchBaseFilm = { newBaseId ->
                    val nextDraft = activeEditorDraft.switchBaseFilm(newBaseId)
                    liveRecipeDraft = nextDraft
                    if (nextDraft.hasAnyPointwiseDelta()) {
                        liveBakeCoordinator.notifyEdit(nextDraft, immediateBake = false)
                    } else {
                        liveBakeCoordinator.cancelAndReset()
                    }
                },
                onReset = {
                    val resetDraft = activeEditorDraft.resetToBase()
                    liveRecipeDraft = resetDraft
                    liveBakeCoordinator.cancelAndReset()
                },
                onCancel = ::requestCancelLiveRecipeEditor,
                onRequestSave = { liveRecipeSaveDialogOpen = true },
                onPanelInteractingChange = { interacting ->
                    liveRecipePanelInteracting = interacting
                    if (interacting) liveRecipePeekingBase = false
                },
                modifier = Modifier.align(Alignment.BottomCenter),
            )
        }

        if (liveRecipeSaveDialogOpen && activeEditorDraft != null) {
            val currentView = LocalView.current
            LiveRecipeSaveDialog(
                draft = activeEditorDraft,
                existingPresets = customPresets,
                onConfirmSave = { trimmedName, accentArgb, includeWb, includeEv, overwriteId, allowNameOverwrite ->
                    val lookParams = activeEditorDraft.toLookParams(
                        includeWbOffset = includeWb,
                        includeExposureOffset = includeEv,
                        cameraEvOffset = evOffset,
                    )
                    val draftSnapshot = activeEditorDraft
                    scope.launch {
                        val saveOutcome = customPresetRepo.saveOrOverwriteIo(
                            rawName = trimmedName,
                            baseFilmId = draftSnapshot.baseFilmId,
                            look = lookParams,
                            allowOverwrite = allowNameOverwrite,
                            customAccentColorArgb = accentArgb,
                            overwritePresetId = overwriteId,
                        )
                        saveOutcome.onFailure { err ->
                            presetActionNotice = "保存预设失败：${err.message ?: "存储异常"}"
                        }.onSuccess { saveRes ->
                            if (saveRes is CustomPresetSaveResult.Saved) {
                                val savedPreset = saveRes.preset
                                val canReuseCoordinatorLut = includeWb && !includeEv
                                VoraHaptics.performAdjustActivated(appContext, currentView)
                                val bakedLut = if (canReuseCoordinatorLut) {
                                    liveBakeCoordinator.getOrBakeForSave(draftSnapshot)
                                } else {
                                    CustomPresetLutCache.bakeViewfinderLutForLook(
                                        context = appContext,
                                        baseFilmId = savedPreset.baseFilmId,
                                        look = savedPreset.look,
                                    )
                                }
                                if (bakedLut != null) {
                                    CustomPresetLutCache.seedBakedLut(appContext, savedPreset, bakedLut)
                                    lut = bakedLut
                                }
                                val nextSel = CustomPresetRules.toFilmSelection(savedPreset)
                                selectedLook = nextSel
                                appliedLook = nextSel
                                lutEnabled = true
                                presetActionNotice = if (saveRes.overwritten) {
                                    "已更新预设「${savedPreset.name}」"
                                } else {
                                    "已保存预设「${savedPreset.name}」"
                                }
                                closeLiveRecipeEditor()
                            }
                        }
                    }
                },
                onDismiss = { liveRecipeSaveDialogOpen = false },
            )
        }

        if (liveRecipeDiscardDialogOpen) {
            LiveRecipeDiscardDialog(
                onConfirmDiscard = { closeLiveRecipeEditor() },
                onDismiss = { liveRecipeDiscardDialogOpen = false },
            )
        }

        // Full 25-film / 9-paper darkroom stock sheet opened from "更多" in the camera film strip.
        if (stockLibrarySheetOpen) {
            val availablePrintIds = remember(printGroups) {
                printGroups.flatMap { g -> g.options.map { it.id } }
            }
            GrainStockLibrarySheet(
                filmGroups = filmGroups,
                printGroups = printGroups,
                activeFilmId = selectedLook.filmId,
                activePrintId = selectedLook.printId,
                scanFilm = selectedLook.scanFilm,
                activePresetId = selectedLook.presetId,
                onSelectPreset = { preset ->
                    if (!SilverPrint.isSilverPaper(preset.printId)) {
                        lastColourPrint = preset.printId
                    }
                    selectedLook = preset
                    lutEnabled = true
                },
                onSelectFilm = { newFilmId ->
                    val oldFilm = selectedLook.filmId
                    val oldPrint = selectedLook.printId
                    val resolvedPrint = SilverPrint.printAfterFilmChange(
                        oldFilm = oldFilm,
                        newFilm = newFilmId,
                        print = oldPrint,
                        lastColourPrint = lastColourPrint,
                        available = availablePrintIds.ifEmpty { listOf(oldPrint, SilverPrint.MULTIGRADE) },
                    )
                    lastColourPrint = SilverPrint.colourPrintToRemember(
                        newFilm = newFilmId,
                        oldPrint = oldPrint,
                        newPrint = resolvedPrint,
                        remembered = lastColourPrint,
                    )
                    val isSlide = StockCatalog.isReversalFilm(appContext, newFilmId)
                    val label = GrainFilmLibrary.shortDisplayName(appContext, newFilmId, resolvedPrint, isSlide)
                    selectedLook = GrainFilmLibrary.buildSelection(
                        filmId = newFilmId,
                        printId = resolvedPrint,
                        scanFilm = isSlide,
                        displayName = label,
                        availablePrints = availablePrintIds.ifEmpty { listOf(resolvedPrint) },
                        previousFilmId = oldFilm,
                        lastColourPrint = lastColourPrint,
                    )
                    lutEnabled = true
                },
                onSelectPrint = { newPrintId ->
                    if (!SilverPrint.isMismatched(selectedLook.filmId, newPrintId)) {
                        lastColourPrint = null
                        val label = GrainFilmLibrary.shortDisplayName(appContext, selectedLook.filmId, newPrintId, false)
                        selectedLook = GrainFilmLibrary.buildSelection(
                            filmId = selectedLook.filmId,
                            printId = newPrintId,
                            scanFilm = false,
                            displayName = label,
                            availablePrints = availablePrintIds.ifEmpty { listOf(newPrintId) },
                            previousFilmId = selectedLook.filmId,
                            lastColourPrint = null,
                        )
                        lutEnabled = true
                    }
                },
                onToggleScanFilm = { slide ->
                    val label = GrainFilmLibrary.shortDisplayName(
                        appContext,
                        selectedLook.filmId,
                        selectedLook.printId,
                        slide,
                    )
                    selectedLook = GrainFilmLibrary.buildSelection(
                        filmId = selectedLook.filmId,
                        printId = selectedLook.printId,
                        scanFilm = slide,
                        displayName = label,
                        availablePrints = availablePrintIds.ifEmpty { listOf(selectedLook.printId) },
                        previousFilmId = selectedLook.filmId,
                        lastColourPrint = lastColourPrint,
                    )
                    lutEnabled = true
                },
                onDismiss = { stockLibrarySheetOpen = false },
            )
        }

        managingCustomPreset?.let { target ->
            val currentView = LocalView.current
            ManageCustomPresetDialog(
                preset = target,
                existingPresets = customPresets,
                onEditRecipe = { presetToEdit ->
                    managingCustomPreset = null
                    openLiveRecipeEditor(LiveRecipeDraft.fromCustomPreset(presetToEdit))
                },
                onRename = { id, newName ->
                    scope.launch {
                        customPresetRepo.renameIo(id, newName)
                            .onFailure { err ->
                                presetActionNotice = "重命名预设失败：${err.message ?: "存储异常"}"
                            }
                            .onSuccess { res ->
                                if (res is CustomPresetRenameResult.Renamed) {
                                    VoraHaptics.performAdjustActivated(appContext, currentView)
                                    presetActionNotice = "已重命名为「${res.preset.name}」"
                                    managingCustomPreset = null
                                }
                            }
                    }
                },
                onDelete = { toDelete ->
                    scope.launch {
                        customPresetRepo.deleteIo(toDelete.id)
                            .onFailure { err ->
                                presetActionNotice = "删除预设失败：${err.message ?: "存储异常"}"
                            }
                            .onSuccess {
                                if (selectedLook.customPresetId == toDelete.id) {
                                    selectedLook = resolveCameraSelectionAfterPresetChange(
                                        selectedLook,
                                        customPresetRepo.presets.value,
                                    )
                                }
                                VoraHaptics.performAdjustActivated(appContext, currentView)
                                presetActionNotice = "已删除预设「${toDelete.name}」"
                                managingCustomPreset = null
                            }
                    }
                },
                onDismiss = { managingCustomPreset = null },
            )
        }

        // Quick review overlay for inspecting the developed photo, timings & returning to Lightbox or Editor.
        reviewRecord?.let { rec ->
            // Observe live updates while the record transitions DEVELOPING -> READY.
            val liveRec = rollRecords.firstOrNull { it.id == rec.id } ?: rec
            CapturedReviewOverlay(
                record = liveRec,
                onDismiss = { reviewRecord = null },
                onOpenLightbox = {
                    reviewRecord = null
                    onOpenLightbox()
                },
                onOpenInEditor = {
                    reviewRecord = null
                    onOpenInEditor(Uri.parse(liveRec.sourceUri), liveRec.sourceName)
                },
            )
        }
    }
}

@Composable
internal fun CameraBottomControlBar(
    hazeState: HazeState,
    frameWidthDp: Float,
    rearLenses: List<CameraLensInfo>,
    rearLensIndex: Int,
    useFront: Boolean,
    effectiveLens: CameraLensInfo,
    evSupported: Boolean,
    evSliderOpen: Boolean,
    evOffset: Float,
    lutEnabled: Boolean,
    peekingOriginal: Boolean,
    onToggleEvSlider: () -> Unit,
    onSelectRearLens: (Int) -> Unit,
    onPeekingChange: (Boolean) -> Unit,
    onToggleLut: () -> Unit,
    modifier: Modifier = Modifier,
    currentEquiv35mm: Float = effectiveLens.equiv35mmMm,
    zoomPlan: ZoomPlan? = null,
    onStartZoomBarDrag: () -> Unit = {},
    onZoomBarDragFocal: (Float) -> Unit = {},
    onEndZoomBarDrag: () -> Unit = {},
) {
    val context = LocalContext.current
    val latestCurrentFocal by rememberUpdatedState(currentEquiv35mm)
    val latestZoomPlan by rememberUpdatedState(zoomPlan)
    val latestFrameWidthDp by rememberUpdatedState(frameWidthDp)
    val latestStartDrag by rememberUpdatedState(onStartZoomBarDrag)
    val latestDragFocal by rememberUpdatedState(onZoomBarDragFocal)
    val latestEndDrag by rememberUpdatedState(onEndZoomBarDrag)
    val isNonNativeFocal = rearLenses.getOrNull(rearLensIndex)?.let { active ->
        abs(currentEquiv35mm - active.equiv35mmMm) / active.equiv35mmMm.coerceAtLeast(1f) >= 0.04f
    } ?: false
    val liveFocalLabel = "${currentEquiv35mm.roundToInt().coerceAtLeast(1)}mm"

    ProvideGrainHudDensity {
        val controlRowHeight = 42.dp
        val sideButtonMinWidth = 50.dp
        val focalLayout = remember(rearLenses.size, frameWidthDp) {
            FocalBarLayoutPolicy.compute(rearLenses.size, frameWidthDp)
        }
        Box(
            modifier = modifier
                .fillMaxWidth()
                .height(controlRowHeight)
                .padding(horizontal = if (frameWidthDp < 360f) 8.dp else 12.dp),
        ) {
            // Left: EV Liquid Glass capsule anchored at CenterStart
            val evActive = evSupported && (evSliderOpen || kotlin.math.abs(evOffset) > 0.05f)
            val evHasOffset = evSupported && kotlin.math.abs(evOffset) > 0.05f
            GrainGlassButton(
                hazeState = hazeState,
                onClick = onToggleEvSlider,
                enabled = evSupported,
                shape = CircleShape,
                backdropColor = SpektraBrand.cameraBackground,
                clear = true,
                accentRim = evActive,
                contentPadding = PaddingValues(horizontal = if (evHasOffset) 10.dp else 12.dp),
                modifier = Modifier
                    .align(Alignment.CenterStart)
                    .height(controlRowHeight)
                    .widthIn(min = sideButtonMinWidth)
                    .testTag(GrainLayoutTestTags.CAMERA_EV_PILL),
            ) {
                Text(
                    text = if (evHasOffset) {
                        String.format(Locale.US, "%+.1f", evOffset)
                    } else {
                        stringResource(R.string.camera_ev_label)
                    },
                    color = if (evActive) {
                        SpektraBrand.cameraAccentAmber
                    } else {
                        SpektraBrand.onCanvas.copy(alpha = if (evSupported) 0.90f else 0.42f)
                    },
                    style = TextStyle(
                        fontSize = 12.sp,
                        fontWeight = if (evActive) FontWeight.Bold else FontWeight.Medium,
                        fontFeatureSettings = "tnum",
                    ),
                    maxLines = 1,
                    softWrap = false,
                )
            }

            // Center: Dynamically adapted single-line equivalent focal length Liquid Glass capsule,
            // pinned strictly to Alignment.Center with symmetric side clearance.
            // Horizontal drag across the capsule smoothly expands the continuous zoom ruler.
            Box(
                modifier = Modifier
                    .align(Alignment.Center)
                    .padding(horizontal = 60.dp),
                contentAlignment = Alignment.Center,
            ) {
                if (!useFront && rearLenses.isNotEmpty()) {
                    val capsuleDragModifier = Modifier.pointerInput(Unit) {
                        var startedDrag = false
                        var accumPx = 0f
                        var rawProgress = 0f
                        var lastSnappedLandmark: ZoomLandmark? = null
                        detectHorizontalDragGestures(
                            onDragStart = {
                                startedDrag = false
                                accumPx = 0f
                                val activePlan = latestZoomPlan
                                if (activePlan != null && activePlan.supportsContinuousZoom) {
                                    val spanPx = ZoomRulerCoordinateSystem.scaleSpanPx(
                                        viewportWidthPx = (latestFrameWidthDp - 24f).coerceAtLeast(240f) * density,
                                        density = density,
                                    )
                                    rawProgress = activePlan.focalToProgress(latestCurrentFocal)
                                    lastSnappedLandmark = ZoomRulerDetentMapper.evaluate(
                                        plan = activePlan,
                                        rawProgress = rawProgress,
                                        scaleSpanPx = spanPx,
                                        density = density,
                                    ).snappedLandmark
                                }
                            },
                            onDragEnd = {
                                if (startedDrag) {
                                    val activePlan = latestZoomPlan
                                    if (activePlan != null && activePlan.supportsContinuousZoom) {
                                        val spanPx = ZoomRulerCoordinateSystem.scaleSpanPx(
                                            viewportWidthPx = (latestFrameWidthDp - 24f).coerceAtLeast(240f) * density,
                                            density = density,
                                        )
                                        val finalDetent = ZoomRulerDetentMapper.evaluate(
                                            plan = activePlan,
                                            rawProgress = rawProgress,
                                            scaleSpanPx = spanPx,
                                            density = density,
                                        )
                                        latestDragFocal(finalDetent.snappedFocalMm)
                                    }
                                    latestEndDrag()
                                }
                                startedDrag = false
                            },
                            onDragCancel = {
                                if (startedDrag) latestEndDrag()
                                startedDrag = false
                            },
                            onHorizontalDrag = { change, dragAmount ->
                                val activePlan = latestZoomPlan
                                if (activePlan == null || !activePlan.supportsContinuousZoom) return@detectHorizontalDragGestures
                                accumPx += dragAmount
                                if (!startedDrag && abs(accumPx) >= 8.dp.toPx()) {
                                    startedDrag = true
                                    val spanPx = ZoomRulerCoordinateSystem.scaleSpanPx(
                                        viewportWidthPx = (latestFrameWidthDp - 24f).coerceAtLeast(240f) * density,
                                        density = density,
                                    )
                                    // Preserve the initial drag displacement seamlessly into rawProgress
                                    // so a single light swipe from a collapsed optical pill never feels sticky.
                                    rawProgress = (
                                        activePlan.focalToProgress(latestCurrentFocal) -
                                            (accumPx - dragAmount) / spanPx.coerceAtLeast(120f)
                                        ).coerceIn(0f, 1f)
                                    lastSnappedLandmark = ZoomRulerDetentMapper.evaluate(
                                        plan = activePlan,
                                        rawProgress = activePlan.focalToProgress(latestCurrentFocal),
                                        scaleSpanPx = spanPx,
                                        density = density,
                                    ).snappedLandmark
                                    latestStartDrag()
                                }
                                if (startedDrag) {
                                    change.consume()
                                    val spanPx = ZoomRulerCoordinateSystem.scaleSpanPx(
                                        viewportWidthPx = (latestFrameWidthDp - 24f).coerceAtLeast(240f) * density,
                                        density = density,
                                    )
                                    rawProgress = (rawProgress - dragAmount / spanPx.coerceAtLeast(120f)).coerceIn(0f, 1f)
                                    val detent = ZoomRulerDetentMapper.evaluate(
                                        plan = activePlan,
                                        rawProgress = rawProgress,
                                        scaleSpanPx = spanPx,
                                        density = density,
                                    )
                                    val nextLm = detent.snappedLandmark
                                    if (nextLm != null && nextLm != lastSnappedLandmark) {
                                        GrainHaptics.zoomTick(context)
                                    }
                                    lastSnappedLandmark = nextLm
                                    latestDragFocal(detent.snappedFocalMm)
                                }
                            },
                        )
                    }
                    GrainGlassSurface(
                        hazeState = hazeState,
                        shape = CircleShape,
                        backdropColor = SpektraBrand.cameraBackground,
                        clear = true,
                        accentRim = isNonNativeFocal,
                        modifier = Modifier
                            .height(controlRowHeight)
                            .then(capsuleDragModifier)
                            .testTag(GrainLayoutTestTags.CAMERA_FOCAL_CAPSULE),
                    ) {
                        val focalRowModifier = Modifier
                            .fillMaxHeight()
                            .let { base ->
                                if (focalLayout.scrollable) {
                                    base.horizontalScroll(rememberScrollState())
                                } else {
                                    base
                                }
                            }
                            .padding(horizontal = focalLayout.horizontalPaddingDp.dp)
                        Row(
                            modifier = focalRowModifier,
                            horizontalArrangement = Arrangement.spacedBy(focalLayout.itemSpacingDp.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            rearLenses.forEachIndexed { idx, lens ->
                                val selected = idx == rearLensIndex
                                val pillLabel = if (selected && isNonNativeFocal) {
                                    liveFocalLabel
                                } else {
                                    lens.focalLabel
                                }
                                Box(
                                    modifier = Modifier
                                        .width(focalLayout.itemWidthDp.dp)
                                        .fillMaxHeight()
                                        .clip(CircleShape)
                                        .clickable {
                                            if (focalLayout.mode == FocalBarMode.SINGLE_LENS_DIGITAL && !isNonNativeFocal) {
                                                latestStartDrag()
                                                latestEndDrag()
                                                GrainHaptics.detentTick(context)
                                            } else {
                                                onSelectRearLens(idx)
                                            }
                                        },
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Text(
                                        text = pillLabel,
                                        color = if (selected) {
                                            SpektraBrand.cameraAccentAmber
                                        } else {
                                            SpektraBrand.onCanvas.copy(alpha = 0.78f)
                                        },
                                        style = TextStyle(
                                            fontSize = focalLayout.fontSizeSp.sp,
                                            fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
                                            fontFeatureSettings = "tnum",
                                        ),
                                        maxLines = 1,
                                        softWrap = false,
                                    )
                                }
                            }
                        }
                    }
                } else if (useFront) {
                    GrainGlassSurface(
                        hazeState = hazeState,
                        shape = CircleShape,
                        backdropColor = SpektraBrand.cameraBackground,
                        clear = true,
                        modifier = Modifier
                            .height(controlRowHeight)
                            .testTag(GrainLayoutTestTags.CAMERA_FOCAL_CAPSULE),
                    ) {
                        Box(
                            modifier = Modifier
                                .fillMaxHeight()
                                .padding(horizontal = 14.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                text = if (effectiveLens.aperture > 0.1f) {
                                    "${effectiveLens.focalLabel} · f/${String.format(Locale.US, "%.1f", effectiveLens.aperture)}"
                                } else {
                                    effectiveLens.focalLabel
                                },
                                color = SpektraBrand.onCanvas.copy(alpha = 0.88f),
                                fontSize = 12.sp,
                                maxLines = 1,
                                softWrap = false,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
            }

            // Right: Hold-to-peek original ("原图") Liquid Glass capsule anchored at CenterEnd
            val peekInteraction = remember { MutableInteractionSource() }
            val peekPressed by peekInteraction.collectIsPressedAsState()
            LaunchedEffect(peekPressed) { onPeekingChange(peekPressed) }
            val peekActive = peekingOriginal || !lutEnabled
            GrainGlassButton(
                hazeState = hazeState,
                onClick = onToggleLut,
                interactionSource = peekInteraction,
                shape = CircleShape,
                backdropColor = SpektraBrand.cameraBackground,
                clear = true,
                accentRim = peekActive,
                contentPadding = PaddingValues(horizontal = 12.dp),
                modifier = Modifier
                    .align(Alignment.CenterEnd)
                    .height(controlRowHeight)
                    .widthIn(min = sideButtonMinWidth)
                    .testTag(GrainLayoutTestTags.CAMERA_PEEK_PILL),
            ) {
                Text(
                    text = stringResource(R.string.camera_peek_original),
                    color = if (peekActive) {
                        SpektraBrand.cameraAccentAmber
                    } else {
                        SpektraBrand.onCanvas.copy(alpha = 0.90f)
                    },
                    fontSize = 12.sp,
                    fontWeight = if (peekActive) FontWeight.Bold else FontWeight.Medium,
                    maxLines = 1,
                    softWrap = false,
                )
            }
        }
    }
}

@Composable
internal fun CameraTopBar(
    hazeState: HazeState,
    lens: CameraLensInfo,
    aspectRatio: GrainAspectRatio,
    lutEnabled: Boolean,
    showGrid: Boolean,
    flashMode: CameraFlashMode,
    autoSaveGallery: Boolean,
    onBack: () -> Unit,
    onCycleAspectRatio: () -> Unit,
    onToggleLut: () -> Unit,
    onToggleGrid: () -> Unit,
    onCycleFlash: () -> Unit,
    onToggleGallerySave: () -> Unit,
    modifier: Modifier = Modifier,
    isAutoDowngradedToJpeg: Boolean = false,
    onToggleCaptureFormat: () -> Unit = {},
) {
    ProvideGrainHudDensity {
        BoxWithConstraints(
            modifier = modifier
                .fillMaxWidth()
                .testTag(GrainLayoutTestTags.CAMERA_TOP_BAR),
        ) {
            val compact = maxWidth < 360.dp
            val topBarHeight = 40.dp
            val outerPad = if (compact) 8.dp else 12.dp
            val gap = if (compact) 6.dp else 8.dp

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = outerPad),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(gap),
            ) {
                // Back circle Liquid Glass button
                GrainGlassButton(
                    hazeState = hazeState,
                    onClick = onBack,
                    shape = CircleShape,
                    backdropColor = SpektraBrand.cameraBackground,
                    clear = true,
                    modifier = Modifier.size(topBarHeight),
                ) {
                    Icon(
                        SpectraIcons.Back,
                        contentDescription = stringResource(R.string.editor_nav_back),
                        tint = SpektraBrand.onCanvas,
                        modifier = Modifier.size(18.dp),
                    )
                }

                // Compact unified format (RAW/JPG) + non-destructive aspect ratio split pill
                // (Zero extra top-bar capsules: left half toggles RAW/JPG, right half cycles aspect)
                val aspectActive = !aspectRatio.isDefault
                GrainGlassSurface(
                    hazeState = hazeState,
                    shape = CircleShape,
                    backdropColor = SpektraBrand.cameraBackground,
                    clear = true,
                    accentRim = aspectActive,
                    modifier = Modifier.height(topBarHeight),
                ) {
                    Row(
                        modifier = Modifier.fillMaxHeight(),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Box(
                            modifier = Modifier
                                .fillMaxHeight()
                                .clip(RoundedCornerShape(topStart = 20.dp, bottomStart = 20.dp))
                                .clickable(
                                    onClickLabel = stringResource(R.string.camera_format_toggle_desc),
                                    onClick = onToggleCaptureFormat,
                                )
                                .padding(
                                    start = if (compact) 9.dp else 10.dp,
                                    end = if (compact) 5.dp else 7.dp,
                                )
                                .testTag(GrainLayoutTestTags.CAMERA_FORMAT_BADGE),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                text = if (lens.isRaw) {
                                    stringResource(R.string.camera_badge_raw)
                                } else {
                                    stringResource(R.string.camera_badge_jpg)
                                },
                                color = when {
                                    lens.isRaw -> SpektraBrand.cameraAccentAmber
                                    isAutoDowngradedToJpeg -> SpektraBrand.onCanvas.copy(alpha = 0.72f)
                                    else -> SpektraBrand.onCanvas.copy(alpha = 0.88f)
                                },
                                fontSize = 11.sp,
                                fontWeight = FontWeight.SemiBold,
                                maxLines = 1,
                                softWrap = false,
                            )
                        }
                        Box(
                            modifier = Modifier
                                .width(0.75.dp)
                                .height(11.dp)
                                .background(SpektraBrand.onCanvas.copy(alpha = 0.24f)),
                        )
                        Box(
                            modifier = Modifier
                                .fillMaxHeight()
                                .clip(RoundedCornerShape(topEnd = 20.dp, bottomEnd = 20.dp))
                                .clickable(
                                    onClickLabel = stringResource(R.string.camera_aspect_toggle_desc),
                                    onClick = onCycleAspectRatio,
                                )
                                .padding(
                                    start = if (compact) 5.dp else 7.dp,
                                    end = if (compact) 9.dp else 10.dp,
                                ),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                text = aspectRatio.label,
                                color = if (aspectActive) {
                                    SpektraBrand.cameraAccentAmber
                                } else {
                                    SpektraBrand.onCanvas.copy(alpha = 0.90f)
                                },
                                style = TextStyle(
                                    fontSize = 11.sp,
                                    fontWeight = if (aspectActive) FontWeight.Bold else FontWeight.SemiBold,
                                    fontFeatureSettings = "tnum",
                                ),
                                maxLines = 1,
                                softWrap = false,
                            )
                        }
                    }
                }

                Spacer(Modifier.weight(1f))

                // Top functional icon group unified into a single Liquid Glass capsule
                GrainGlassSurface(
                    hazeState = hazeState,
                    shape = CircleShape,
                    backdropColor = SpektraBrand.cameraBackground,
                    clear = true,
                    modifier = Modifier.height(topBarHeight),
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxHeight()
                            .padding(horizontal = 3.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(1.dp),
                    ) {
                        CameraGlassTopIcon(
                            icon = SpectraIcons.StageLook,
                            contentDescription = stringResource(R.string.camera_toggle_lut),
                            tint = if (lutEnabled) SpektraBrand.cameraAccentAmber else SpektraBrand.onCanvas.copy(alpha = 0.62f),
                            selected = lutEnabled,
                            compact = compact,
                            onClick = onToggleLut,
                        )
                        CameraGlassTopIcon(
                            icon = SpectraIcons.GridOn,
                            contentDescription = stringResource(R.string.camera_toggle_grid),
                            tint = if (showGrid) SpektraBrand.cameraAccentAmber else SpektraBrand.onCanvas.copy(alpha = 0.62f),
                            selected = showGrid,
                            compact = compact,
                            onClick = onToggleGrid,
                        )
                        if (lens.flashAvailable) {
                            val (icon, desc, tint) = when (flashMode) {
                                CameraFlashMode.OFF -> Triple(
                                    SpectraIcons.FlashOff,
                                    stringResource(R.string.camera_flash_off),
                                    SpektraBrand.onCanvas.copy(alpha = 0.62f),
                                )
                                CameraFlashMode.AUTO -> Triple(
                                    SpectraIcons.FlashAuto,
                                    stringResource(R.string.camera_flash_auto),
                                    SpektraBrand.onCanvas.copy(alpha = 0.92f),
                                )
                                CameraFlashMode.ON -> Triple(
                                    SpectraIcons.Preflash,
                                    stringResource(R.string.camera_flash_on),
                                    SpektraBrand.cameraAccentAmber,
                                )
                            }
                            CameraGlassTopIcon(
                                icon = icon,
                                contentDescription = desc,
                                tint = tint,
                                selected = flashMode == CameraFlashMode.ON,
                                compact = compact,
                                onClick = onCycleFlash,
                            )
                        }
                        CameraGlassTopIcon(
                            icon = SpectraIcons.Export,
                            contentDescription = stringResource(R.string.camera_toggle_gallery_save),
                            tint = if (autoSaveGallery) SpektraBrand.cameraAccentAmber else SpektraBrand.onCanvas.copy(alpha = 0.62f),
                            selected = autoSaveGallery,
                            compact = compact,
                            onClick = onToggleGallerySave,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun CameraGlassTopIcon(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    contentDescription: String,
    tint: Color,
    selected: Boolean,
    compact: Boolean = false,
    onClick: () -> Unit,
) {
    Column(
        modifier = Modifier
            .clip(CircleShape)
            .clickable(onClick = onClick)
            .padding(horizontal = if (compact) 4.5.dp else 5.5.dp, vertical = 5.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        Icon(
            imageVector = icon,
            contentDescription = contentDescription,
            tint = tint,
            modifier = Modifier.size(18.dp),
        )
        GrainAmberUnderline(selected = selected, selectedWidth = 10.dp)
    }
}

@Composable
private fun CameraStatusChip(
    hazeState: HazeState,
    text: String,
    busy: Boolean,
    success: Boolean,
) {
    GrainGlassSurface(
        hazeState = hazeState,
        shape = CircleShape,
        backdropColor = SpektraBrand.cameraBackground,
        clear = true,
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 7.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (busy) {
                CircularProgressIndicator(
                    modifier = Modifier.size(13.dp),
                    strokeWidth = 1.8.dp,
                    color = SpektraBrand.cameraAccentAmber,
                )
            } else if (success) {
                Icon(
                    SpectraIcons.Check,
                    contentDescription = null,
                    tint = SpektraBrand.cameraAccentAmber,
                    modifier = Modifier.size(14.dp),
                )
            }
            Text(
                text = text,
                color = SpektraBrand.onCanvas,
                fontSize = 12.sp,
                fontWeight = FontWeight.Medium,
            )
        }
    }
}

@Composable
internal fun FilmShutterButton(
    hazeState: HazeState,
    capturing: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    outerSize: androidx.compose.ui.unit.Dp = 74.dp,
) {
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()

    val active = pressed || capturing
    val ringSize = (outerSize - 4.dp).coerceAtLeast(52.dp)
    val coreSize = (outerSize * (54f / 74f)).coerceAtLeast(40.dp)
    val coreScale by animateFloatAsState(
        targetValue = when {
            pressed -> 0.85f
            capturing -> 0.90f
            else -> 1f
        },
        animationSpec = spring(
            dampingRatio = 0.52f,
            stiffness = Spring.StiffnessMedium,
        ),
        label = "shutterCoreScale",
    )
    val amberGlowAlpha by animateFloatAsState(
        targetValue = if (active) 0.42f else 0f,
        label = "shutterAmberGlow",
    )
    val ringTopColor by animateColorAsState(
        targetValue = if (active) {
            SpektraBrand.cameraAccentAmber.copy(alpha = 0.82f)
        } else {
            SpektraBrand.cameraShutterRingWarm.copy(alpha = 0.44f)
        },
        label = "shutterRingTop",
    )
    val ringBottomColor by animateColorAsState(
        targetValue = if (active) {
            SpektraBrand.cameraAccentAmber.copy(alpha = 0.34f)
        } else {
            SpektraBrand.cameraShutterRingWarm.copy(alpha = 0.14f)
        },
        label = "shutterRingBottom",
    )

    Box(
        modifier = modifier
            .size(outerSize)
            .drawBehind {
                if (amberGlowAlpha > 0.01f) {
                    drawCircle(
                        brush = Brush.radialGradient(
                            colors = listOf(
                                SpektraBrand.cameraAccentAmber.copy(alpha = amberGlowAlpha * 0.48f),
                                SpektraBrand.cameraAccentAmber.copy(alpha = amberGlowAlpha * 0.16f),
                                Color.Transparent,
                            ),
                            radius = size.minDimension * 0.56f,
                        ),
                        radius = size.minDimension * 0.56f,
                    )
                }
            },
        contentAlignment = Alignment.Center,
    ) {
        // Translucent Liquid Glass outer ring with specular edge highlight & press amber glow
        GrainGlassSurface(
            hazeState = hazeState,
            shape = CircleShape,
            backdropColor = SpektraBrand.cameraBackground,
            clear = true,
            accentRim = active,
            modifier = Modifier
                .size(ringSize)
                .border(
                    width = 1.dp,
                    brush = Brush.verticalGradient(listOf(ringTopColor, ringBottomColor)),
                    shape = CircleShape,
                )
                .clickable(
                    interactionSource = interaction,
                    indication = null,
                    onClick = onClick,
                ),
            contentAlignment = Alignment.Center,
        ) {
            // Subtle warm-white sculptural inner core with restrained top sheen & spring bounce
            Box(
                modifier = Modifier
                    .size(coreSize)
                    .scale(coreScale)
                    .clip(CircleShape)
                    .background(
                        Brush.verticalGradient(
                            colors = listOf(
                                SpektraBrand.cameraShutterCoreTop,
                                SpektraBrand.cameraShutterCoreMid,
                                SpektraBrand.cameraShutterCoreBottom,
                            ),
                        ),
                    )
                    .border(
                        width = 0.75.dp,
                        brush = Brush.verticalGradient(
                            colors = listOf(
                                SpektraBrand.onCanvas.copy(alpha = 0.78f),
                                SpektraBrand.onCanvas.copy(alpha = 0.10f),
                            ),
                        ),
                        shape = CircleShape,
                    ),
            )
        }
    }
}

@Composable
internal fun LatestCaptureThumbButton(
    record: CapturedPhotoRecord?,
    totalCount: Int,
    onClick: () -> Unit,
    buttonSize: androidx.compose.ui.unit.Dp = 48.dp,
) {
    var thumbBitmap by remember { mutableStateOf<Bitmap?>(null) }
    val thumbPath = record?.thumbFilePath
    LaunchedEffect(thumbPath) {
        thumbBitmap = if (thumbPath != null) {
            withContext(Dispatchers.IO) {
                runCatching { BitmapFactory.decodeFile(thumbPath) }.getOrNull()
            }
        } else {
            null
        }
    }

    Box(
        modifier = Modifier
            .size(buttonSize)
            .clip(RoundedCornerShape(16.dp))
            .background(SpektraBrand.cameraSurface)
            .border(
                width = 1.dp,
                color = if (record?.status == DevelopStatus.DEVELOPING) {
                    SpektraBrand.cameraAccentAmber
                } else {
                    SpektraBrand.onCanvas.copy(alpha = 0.28f)
                },
                shape = RoundedCornerShape(18.dp),
            )
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        val bmp = thumbBitmap
        if (bmp != null) {
            Image(
                bitmap = bmp.asImageBitmap(),
                contentDescription = stringResource(R.string.camera_review_title),
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize(),
            )
        } else {
            Icon(
                SpectraIcons.SourceImage,
                contentDescription = null,
                tint = SpektraBrand.onCanvas.copy(alpha = 0.4f),
                modifier = Modifier.size(22.dp),
            )
        }
        if (record?.status == DevelopStatus.DEVELOPING) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(SpektraBrand.scrim.copy(alpha = 0.55f)),
                contentAlignment = Alignment.Center,
            ) {
                CircularProgressIndicator(
                    modifier = Modifier.size(20.dp),
                    strokeWidth = 2.dp,
                    color = SpektraBrand.cameraAccentAmber,
                )
            }
        }
        if (totalCount > 0) {
            Surface(
                shape = RoundedCornerShape(6.dp),
                color = SpektraBrand.cameraPillScrim,
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .padding(3.dp),
            ) {
                Text(
                    text = totalCount.toString(),
                    color = SpektraBrand.onCanvas,
                    fontSize = 9.sp,
                    modifier = Modifier.padding(horizontal = 4.dp, vertical = 1.dp),
                )
            }
        }
    }
}

@Composable
private fun AspectRatioViewfinderMask(
    aspectRatio: GrainAspectRatio,
    isDeviceLandscape: Boolean,
    isDisplayLandscape: Boolean,
    showGrid: Boolean,
    modifier: Modifier = Modifier,
) {
    val springSpec = spring<Float>(
        dampingRatio = 0.86f,
        stiffness = Spring.StiffnessMediumLow,
    )
    BoxWithConstraints(modifier = modifier) {
        val targetRect = remember(aspectRatio, maxWidth, maxHeight, isDeviceLandscape, isDisplayLandscape) {
            aspectRatio.viewfinderFrameRect(
                containerW = maxWidth.value,
                containerH = maxHeight.value,
                isDeviceLandscape = isDeviceLandscape,
                isDisplayLandscape = isDisplayLandscape,
            )
        }
        val animLeft by animateFloatAsState(targetRect.left, springSpec, label = "arLeft")
        val animTop by animateFloatAsState(targetRect.top, springSpec, label = "arTop")
        val animRight by animateFloatAsState(targetRect.right, springSpec, label = "arRight")
        val animBottom by animateFloatAsState(targetRect.bottom, springSpec, label = "arBottom")
        val maskAlpha by animateFloatAsState(
            targetValue = if (aspectRatio.isDefault) 0f else 0.68f,
            animationSpec = springSpec,
            label = "arMaskAlpha",
        )
        val lineAlpha by animateFloatAsState(
            targetValue = if (aspectRatio.isDefault) 0f else 0.78f,
            animationSpec = springSpec,
            label = "arLineAlpha",
        )

        Canvas(modifier = Modifier.fillMaxSize()) {
            val w = size.width
            val h = size.height
            val l = (animLeft * w).coerceIn(0f, w)
            val t = (animTop * h).coerceIn(0f, h)
            val r = (animRight * w).coerceIn(l, w)
            val b = (animBottom * h).coerceIn(t, h)
            val cw = (r - l).coerceAtLeast(1f)
            val ch = (b - t).coerceAtLeast(1f)

            // Semi-transparent darkroom matte blades (~68% opacity) outside the selected aspect gate.
            if (maskAlpha > 0.005f) {
                val scrim = SpektraBrand.scrim.copy(alpha = maskAlpha)
                if (t > 0.5f) drawRect(scrim, Offset.Zero, Size(w, t))
                if (b < h - 0.5f) drawRect(scrim, Offset(0f, b), Size(w, h - b))
                if (l > 0.5f) drawRect(scrim, Offset(0f, t), Size(l, ch))
                if (r < w - 0.5f) drawRect(scrim, Offset(r, t), Size(w - r, ch))
            }

            // Rule-of-thirds composition grid strictly clipped and aligned inside the active frame gate.
            if (showGrid && cw > 4f && ch > 4f) {
                clipRect(left = l, top = t, right = r, bottom = b) {
                    val gridColor = SpektraBrand.cameraGridLine
                    val gridStroke = 0.85.dp.toPx()
                    drawLine(gridColor, Offset(l + cw / 3f, t), Offset(l + cw / 3f, b), gridStroke)
                    drawLine(gridColor, Offset(l + cw * 2f / 3f, t), Offset(l + cw * 2f / 3f, b), gridStroke)
                    drawLine(gridColor, Offset(l, t + ch / 3f), Offset(r, t + ch / 3f), gridStroke)
                    drawLine(gridColor, Offset(l, t + ch * 2f / 3f), Offset(r, t + ch * 2f / 3f), gridStroke)
                }
            }

            // Ultra-fine optical frameline & delicate amber corner registration ticks.
            if (lineAlpha > 0.01f) {
                val frameColor = SpektraBrand.onCanvas.copy(alpha = lineAlpha)
                val frameStroke = 0.85.dp.toPx()
                drawRect(
                    color = frameColor,
                    topLeft = Offset(l, t),
                    size = Size(cw, ch),
                    style = Stroke(width = frameStroke),
                )
                val tickLen = 10.dp.toPx().coerceAtMost(minOf(cw, ch) * 0.2f)
                val tickColor = SpektraBrand.cameraAccentAmber.copy(alpha = lineAlpha * 0.95f)
                val tickStroke = 1.25.dp.toPx()
                // Top-left
                drawLine(tickColor, Offset(l, t), Offset(l + tickLen, t), tickStroke)
                drawLine(tickColor, Offset(l, t), Offset(l, t + tickLen), tickStroke)
                // Top-right
                drawLine(tickColor, Offset(r, t), Offset(r - tickLen, t), tickStroke)
                drawLine(tickColor, Offset(r, t), Offset(r, t + tickLen), tickStroke)
                // Bottom-left
                drawLine(tickColor, Offset(l, b), Offset(l + tickLen, b), tickStroke)
                drawLine(tickColor, Offset(l, b), Offset(l, b - tickLen), tickStroke)
                // Bottom-right
                drawLine(tickColor, Offset(r, b), Offset(r - tickLen, b), tickStroke)
                drawLine(tickColor, Offset(r, b), Offset(r, b - tickLen), tickStroke)
            }
        }
    }
}

@Composable
private fun FocusReticleOverlay(normalized: Offset, modifier: Modifier = Modifier) {
    Canvas(modifier = modifier) {
        val cx = normalized.x * size.width
        val cy = normalized.y * size.height
        val box = 62.dp.toPx()
        val half = box / 2f
        val color = SpektraBrand.cameraFocusReticle
        drawRect(
            color = color,
            topLeft = Offset(cx - half, cy - half),
            size = Size(box, box),
            style = Stroke(width = 1.5.dp.toPx()),
        )
        val tick = 7.dp.toPx()
        drawLine(color, Offset(cx, cy - half), Offset(cx, cy - half + tick), 1.5.dp.toPx())
        drawLine(color, Offset(cx, cy + half), Offset(cx, cy + half - tick), 1.5.dp.toPx())
        drawLine(color, Offset(cx - half, cy), Offset(cx - half + tick, cy), 1.5.dp.toPx())
        drawLine(color, Offset(cx + half, cy), Offset(cx + half - tick, cy), 1.5.dp.toPx())
    }
}

@Composable
private fun CapturedReviewOverlay(
    record: CapturedPhotoRecord,
    onDismiss: () -> Unit,
    onOpenLightbox: () -> Unit,
    onOpenInEditor: () -> Unit,
) {
    var previewBitmap by remember { mutableStateOf<Bitmap?>(null) }
    val path = record.renderedFilePath ?: record.thumbFilePath
    LaunchedEffect(path) {
        previewBitmap = if (path != null && File(path).isFile) {
            withContext(Dispatchers.IO) {
                com.spectrafilm.app.StorageManager.touchForLru(File(path))
                com.spectrafilm.app.decodeFileBounded(
                    path,
                    maxEdge = com.spectrafilm.app.StorageManager.RENDER_PREVIEW_LONG_EDGE_PX,
                )
            }
        } else {
            null
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(SpektraBrand.darkroomScrim)
            .statusBarsPadding()
            .displayCutoutPadding()
            .navigationBarsPadding()
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onClick = {},
            ),
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Column {
                    Text(
                        text = stringResource(R.string.camera_review_title),
                        style = MaterialTheme.typography.titleMedium,
                        color = SpektraBrand.onDarkroom,
                    )
                    Text(
                        text = if (record.origin == PhotoOrigin.IMPORTED) {
                            "${com.spectrafilm.app.lightbox.LightboxGrouping.detailFormatLabel(record)} · 外部导入"
                        } else {
                            "${if (record.isRaw) "RAW DNG" else "JPG"} · ${record.lensLabel}" +
                                (if (record.equivFocalMm > 0) " (${record.equivFocalMm}mm)" else "") +
                                (record.iso?.let { " · ISO $it" } ?: "")
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = SpektraBrand.cameraAccentAmber,
                    )
                }
                IconButton(onClick = onDismiss) {
                    Icon(
                        SpectraIcons.Cancel,
                        contentDescription = stringResource(R.string.camera_review_close),
                        tint = SpektraBrand.onDarkroom,
                    )
                }
            }

            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f)
                    .clip(RoundedCornerShape(14.dp))
                    .background(SpektraBrand.canvasNearBlack),
                contentAlignment = Alignment.Center,
            ) {
                val bmp = previewBitmap
                if (bmp != null) {
                    Image(
                        bitmap = bmp.asImageBitmap(),
                        contentDescription = record.sourceName,
                        contentScale = ContentScale.Fit,
                        modifier = Modifier.fillMaxSize(),
                    )
                } else if (record.status == DevelopStatus.DEVELOPING) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        CircularProgressIndicator(color = SpektraBrand.cameraAccentAmber)
                        Spacer(Modifier.height(10.dp))
                        Text(
                            text = record.stageText.ifEmpty { stringResource(R.string.camera_review_developing) },
                            color = SpektraBrand.onDarkroom,
                            fontSize = 13.sp,
                        )
                    }
                } else {
                    Text(
                        text = record.errorMessage ?: "无法预览",
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            }

            // Detailed pipeline performance & normalization diagnostics card
            Surface(
                shape = RoundedCornerShape(12.dp),
                color = SpektraBrand.cameraSurface,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(
                    modifier = Modifier.padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    if (record.status == DevelopStatus.READY) {
                        Text(
                            text = String.format(
                                Locale.US,
                                "显影总耗时: %.2fs（解码 %dms · 归一化 %dms · 光谱渲染 %dms · 封装 %dms）",
                                record.totalDevelopMs / 1000.0,
                                record.decodeMs,
                                record.normMs,
                                record.simMs,
                                record.encodeMs,
                            ),
                            color = SpektraBrand.cameraReadyGreen,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Medium,
                        )
                        Text(
                            text = String.format(
                                Locale.US,
                                "抓拍: %dms + 写文件 %dms | 自动归一化: WB(%+.0f, %+.0f) 测光 %+.2f EV",
                                record.captureMs,
                                record.dngWriteMs,
                                record.autoWbTemp,
                                record.autoWbTint,
                                record.meteredEv,
                            ),
                            color = SpektraBrand.onDarkroom.copy(alpha = 0.78f),
                            fontSize = 11.sp,
                        )
                        if (record.engineTimingSummary.isNotBlank()) {
                            Text(
                                text = "引擎明细: ${record.engineTimingSummary}",
                                color = SpektraBrand.onDarkroom.copy(alpha = 0.60f),
                                fontSize = 10.sp,
                                lineHeight = 14.sp,
                            )
                        }
                    } else if (record.status == DevelopStatus.DEVELOPING) {
                        Text(
                            text = "后台显影进行中：${record.stageText}",
                            color = SpektraBrand.cameraAccentAmber,
                            fontSize = 12.sp,
                        )
                    } else {
                        Text(
                            text = "显影失败：${record.errorMessage ?: "未知错误"}",
                            color = MaterialTheme.colorScheme.error,
                            fontSize = 12.sp,
                        )
                    }
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Surface(
                    onClick = onOpenLightbox,
                    shape = RoundedCornerShape(20.dp),
                    color = SpektraBrand.cameraSurface,
                    modifier = Modifier
                        .weight(1.1f)
                        .border(0.75.dp, SpektraBrand.onCanvas.copy(alpha = 0.2f), RoundedCornerShape(20.dp)),
                ) {
                    Box(
                        modifier = Modifier.padding(vertical = 11.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = stringResource(R.string.camera_review_open_lightbox),
                            color = SpektraBrand.onDarkroom,
                            fontSize = 13.sp,
                            fontWeight = FontWeight.Medium,
                        )
                    }
                }
                Button(
                    onClick = onOpenInEditor,
                    modifier = Modifier.weight(1.4f),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = SpektraBrand.cameraAccentAmber,
                        contentColor = SpektraBrand.onCanvasSelected,
                    ),
                ) {
                    Text(
                        stringResource(R.string.camera_review_open_editor),
                        fontWeight = FontWeight.SemiBold,
                    )
                }
            }
        }
    }
}

@Composable
private fun CameraPermissionGate(
    onBack: () -> Unit,
    onRequestPermission: () -> Unit,
) {
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(SpektraBrand.cameraBackground)
            .statusBarsPadding()
            .displayCutoutPadding()
            .navigationBarsPadding()
            .padding(24.dp),
    ) {
        IconButton(
            onClick = onBack,
            modifier = Modifier.align(Alignment.TopStart),
        ) {
            Icon(
                SpectraIcons.Back,
                contentDescription = stringResource(R.string.editor_nav_back),
                tint = SpektraBrand.onCanvas,
            )
        }
        Column(
            modifier = Modifier.align(Alignment.Center),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Icon(
                SpectraIcons.Camera,
                contentDescription = null,
                tint = SpektraBrand.cameraAccentAmber,
                modifier = Modifier.size(48.dp),
            )
            Text(
                text = stringResource(R.string.camera_permission_title),
                style = MaterialTheme.typography.titleLarge,
                color = SpektraBrand.onCanvas,
            )
            Text(
                text = stringResource(R.string.camera_permission_body),
                style = MaterialTheme.typography.bodyMedium,
                color = SpektraBrand.onCanvas.copy(alpha = 0.72f),
            )
            Button(
                onClick = onRequestPermission,
                colors = ButtonDefaults.buttonColors(
                    containerColor = SpektraBrand.cameraAccentAmber,
                    contentColor = SpektraBrand.onCanvasSelected,
                ),
            ) {
                Text(stringResource(R.string.camera_permission_grant), fontWeight = FontWeight.SemiBold)
            }
        }
    }
}

@Composable
private fun CameraUnavailableView(onBack: () -> Unit) {
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(SpektraBrand.cameraBackground)
            .statusBarsPadding()
            .displayCutoutPadding()
            .navigationBarsPadding()
            .padding(24.dp),
        contentAlignment = Alignment.Center,
    ) {
        Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(stringResource(R.string.camera_no_camera), color = SpektraBrand.onCanvas)
            Button(onClick = onBack) {
                Text(stringResource(R.string.editor_nav_back))
            }
        }
    }
}

/**
 * Pure state-reconciliation helper invoked whenever [CustomPresetRepository.presets] emits:
 *   - If the active selection is a built-in stock, returns it unchanged.
 *   - If the active custom preset still exists, returns an updated [GrainFilmSelection] reflecting
 *     any rename or overwritten look parameters.
 *   - If the active custom preset was deleted, immediately falls back to its built-in [baseFilmId]
 *     (or default Clear) so the camera never holds a dangling selection.
 */
internal fun resolveCameraSelectionAfterPresetChange(
    current: GrainFilmSelection,
    latestCustomPresets: List<CustomPreset>,
): GrainFilmSelection {
    val activeCustomId = current.customPresetId
    if (activeCustomId.isNullOrBlank()) return current
    val updated = latestCustomPresets.firstOrNull { it.id == activeCustomId }
    if (updated != null) {
        return CustomPresetRules.toFilmSelection(updated)
    }
    return GrainFilmLibrary.findQuickPresetById(current.presetId)
        ?: GrainFilmLibrary.defaultSelection()
}
