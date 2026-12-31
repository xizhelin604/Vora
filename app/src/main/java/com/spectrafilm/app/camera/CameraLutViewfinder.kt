/*
 * Spektrafilm for Android — OpenGL ES 3.0 live 3D LUT camera viewfinder. GPLv3.
 * Film modeling powered by spektrafilm.
 *
 * Uses a TextureView + dedicated EGL14/GLES 3.0 render thread (avoiding GLSurfaceView surface
 * resize flicker in Compose). Camera2 writes preview frames to a GL_TEXTURE_EXTERNAL_OES
 * SurfaceTexture; the vertex shader computes display-accurate orientation + center-crop UV
 * scaling from [SurfaceTexture.getTransformMatrix], [sensorOrientation], [isFrontCamera] and
 * [displayRotation], and the fragment shader converts sRGB preview -> linear ProPhoto (D50) ->
 * Grain base WB -> sRGB shaper -> trilinear 33^3 3D LUT lookup at 60 fps.
 */
package com.spectrafilm.app.camera

import android.graphics.SurfaceTexture
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES30
import android.os.Handler
import android.os.HandlerThread
import android.util.Size
import android.view.Surface
import android.view.TextureView
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.viewinterop.AndroidView
import com.spectrafilm.app.CreativeWhiteBalance
import com.spectrafilm.app.CubeLut
import com.spectrafilm.app.Diag
import com.spectrafilm.app.GrainDefaultLook
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import kotlin.math.abs
import kotlin.math.pow

/**
 * Pure, JVM-testable preview transform math for Camera2 SurfaceTexture + OpenGL ES rendering.
 *
 * Camera2 (`Camera3OutputStream` -> `GLConsumer`) normally embeds the sensor-to-natural-orientation
 * rotation (and front-camera horizontal mirror under `MIRROR_MODE_AUTO`) directly into
 * `SurfaceTexture.getTransformMatrix(stMatrix)`. On such streams, applying `sensorOrientation`
 * again in the shader causes a 90° double rotation (and un-mirrors the front camera).
 *
 * Inspecting the 2x2 linear Jacobian of `stMatrix` at runtime detects both:
 *   1. Whether `stMatrix` already contains the 90°/270° sensor quarter-turn (`|m00|<0.5 && |m10|>0.5`)
 *   2. Whether `stMatrix` already includes a horizontal mirror (`det(2x2) > 0`, since pure
 *      OpenGL Y-flip + any rotation always has `det < 0`).
 *
 * This works reliably across standard AOSP Camera2 devices AND
 * legacy/quirk HALs that leave `stMatrix` as an unrotated vertical flip.
 */
internal data class PreviewTransformSolution(
    /** Additional clockwise rotation (0, 90, 180, 270) applied to screen UVs before `stMatrix`. */
    val extraCwDegrees: Int,
    /** Additional horizontal mirror applied to screen UVs before rotation. */
    val extraMirrorX: Boolean,
    /** Effective oriented width of the preview image on screen (after buffer W/H swap). */
    val orientedWidth: Int,
    /** Effective oriented height of the preview image on screen (after buffer W/H swap). */
    val orientedHeight: Int,
    /** Center-crop UV scale (<= 1.0) preserving exact aspect ratio without stretching. */
    val cropScaleX: Float,
    val cropScaleY: Float,
)

internal object PreviewTransformMath {

    fun surfaceRotationToDegrees(surfaceRotation: Int): Int = when (surfaceRotation) {
        Surface.ROTATION_90 -> 90
        Surface.ROTATION_180 -> 180
        Surface.ROTATION_270 -> 270
        else -> 0
    }

    fun compute(
        stMatrix: FloatArray,
        sensorOrientation: Int,
        isFrontCamera: Boolean,
        displayDegrees: Int,
        bufferWidth: Int,
        bufferHeight: Int,
        viewWidth: Int,
        viewHeight: Int,
    ): PreviewTransformSolution {
        val normSensor = ((sensorOrientation % 360) + 360) % 360
        val normDisplay = ((displayDegrees % 360) + 360) % 360

        // Column-major 2x2 linear block of SurfaceTexture.getTransformMatrix().
        val m00 = stMatrix[0]
        val m10 = stMatrix[1]
        val m01 = stMatrix[4]
        val m11 = stMatrix[5]

        val stHasQuarterTurn = abs(m00) < 0.5f && abs(m10) > 0.5f && abs(m01) > 0.5f && abs(m11) < 0.5f
        val stDet = m00 * m11 - m10 * m01
        // SurfaceTexture always starts with Y-flip (det < 0). Adding FLIP_H flips det > 0.
        val stAlreadyMirrored = stDet > 0f

        val sensorNeedsQuarterTurn = normSensor == 90 || normSensor == 270
        val stBakedSensorOrientation = when {
            sensorNeedsQuarterTurn -> stHasQuarterTurn
            normSensor == 180 -> (!stAlreadyMirrored && m00 < -0.5f && m11 > 0.5f) ||
                (stAlreadyMirrored && m00 > 0.5f && m11 > 0.5f)
            else -> true
        }

        // Extra clockwise rotation applied to screen UVs before multiplying by stMatrix:
        // - When stMatrix already oriented the buffer to natural display ROTATION_0, we only
        //   compensate for the current UI displayRotation: (360 - displayDeg) % 360.
        // - When stMatrix did NOT bake sensor orientation (pure Y-flip), we compute the full
        //   sensor-to-display rotation using standard Camera2 formulas.
        val extraCwDegrees = if (stBakedSensorOrientation) {
            (360 - normDisplay) % 360
        } else if (isFrontCamera) {
            (normSensor + normDisplay) % 360
        } else {
            (normSensor - normDisplay + 360) % 360
        }

        // Front camera preview should be mirrored once (selfie mirror); rear camera never mirrored.
        val extraMirrorX = if (isFrontCamera) !stAlreadyMirrored else stAlreadyMirrored

        // Track width/height swaps across BOTH stMatrix and extraCwDegrees so aspect ratio is exact.
        val extraSwapsAxes = extraCwDegrees == 90 || extraCwDegrees == 270
        val totalSwapsAxes = stHasQuarterTurn xor extraSwapsAxes
        val orientedWidth = if (totalSwapsAxes) bufferHeight else bufferWidth
        val orientedHeight = if (totalSwapsAxes) bufferWidth else bufferHeight

        // Center-crop UV scaling in upright viewport space so the image never stretches or squashes.
        var cropScaleX = 1f
        var cropScaleY = 1f
        if (orientedWidth > 0 && orientedHeight > 0 && viewWidth > 0 && viewHeight > 0) {
            val contentAspect = orientedWidth.toFloat() / orientedHeight.toFloat()
            val viewAspect = viewWidth.toFloat() / viewHeight.toFloat()
            if (contentAspect > viewAspect) {
                cropScaleX = (viewAspect / contentAspect).coerceIn(0.01f, 1f)
            } else if (contentAspect < viewAspect) {
                cropScaleY = (contentAspect / viewAspect).coerceIn(0.01f, 1f)
            }
        }

        return PreviewTransformSolution(
            extraCwDegrees = extraCwDegrees,
            extraMirrorX = extraMirrorX,
            orientedWidth = orientedWidth,
            orientedHeight = orientedHeight,
            cropScaleX = cropScaleX,
            cropScaleY = cropScaleY,
        )
    }
}

@Composable
internal fun CameraLutViewfinder(
    lut: CubeLut?,
    lutEnabled: Boolean,
    previewSize: Size,
    sensorOrientation: Int,
    isFrontCamera: Boolean,
    displayRotation: Int,
    wbTemp: Float = GrainDefaultLook.BASE_WB_TEMP,
    wbTint: Float = GrainDefaultLook.BASE_WB_TINT,
    exposureEv: Float = 0f,
    vignette: Float = 0f,
    lutGeneration: Long = 0L,
    liveUniforms: LiveRecipeUniforms = LiveRecipeUniforms.NEUTRAL,
    liveUniformGeneration: Long = 0L,
    modifier: Modifier = Modifier,
    onPreviewSurfaceReady: (Surface) -> Unit,
    onPreviewSurfaceDestroyed: (Surface) -> Unit,
    onBeforeSurfaceDestroyed: (() -> Unit)? = null,
    onFrameRendered: (() -> Unit)? = null,
) {
    val onReadyRef = rememberUpdatedState(onPreviewSurfaceReady)
    val onDestroyedRef = rememberUpdatedState(onPreviewSurfaceDestroyed)
    val onBeforeDestroyedRef = rememberUpdatedState(onBeforeSurfaceDestroyed)
    val onFrameRenderedRef = rememberUpdatedState(onFrameRendered)

    val renderer = remember {
        CameraLutGlRenderer(
            onCameraSurfaceCreated = { surface -> onReadyRef.value(surface) },
            onCameraSurfaceDestroyed = { surface -> onDestroyedRef.value(surface) },
            onBeforeOutputSurfaceDestroyed = { onBeforeDestroyedRef.value?.invoke() },
            onTextureFrameUpdated = { onFrameRenderedRef.value?.invoke() },
        )
    }

    DisposableEffect(renderer) {
        onDispose { renderer.release() }
    }

    AndroidView(
        modifier = modifier,
        factory = { ctx ->
            TextureView(ctx).apply {
                isOpaque = true
                surfaceTextureListener = renderer.surfaceTextureListener
            }
        },
        update = { _ ->
            renderer.updateParams(
                lut = lut,
                lutEnabled = lutEnabled,
                previewSize = previewSize,
                sensorOrientation = sensorOrientation,
                isFrontCamera = isFrontCamera,
                displayDegrees = PreviewTransformMath.surfaceRotationToDegrees(displayRotation),
                wbTemp = wbTemp,
                wbTint = wbTint,
                exposureEv = exposureEv,
                vignette = vignette,
                lutGeneration = lutGeneration,
                liveUniforms = liveUniforms,
                liveUniformGeneration = liveUniformGeneration,
            )
        },
    )
}

/**
 * Owns one dedicated GLES 3.0 thread + EGL context rendering a Camera2 SurfaceTexture
 * through a 33^3 sRGB-shaped 3D LUT onto a Compose-hosted TextureView.
 */
private class CameraLutGlRenderer(
    private val onCameraSurfaceCreated: (Surface) -> Unit,
    private val onCameraSurfaceDestroyed: (Surface) -> Unit,
    private val onBeforeOutputSurfaceDestroyed: () -> Unit,
    private val onTextureFrameUpdated: () -> Unit,
) {
    private val glThread = HandlerThread("VoraViewfinderGL").apply { start() }
    private val glHandler = Handler(glThread.looper)
    private val mainHandler = Handler(android.os.Looper.getMainLooper())

    private var eglDisplay: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var eglContext: EGLContext = EGL14.EGL_NO_CONTEXT
    private var eglSurface: EGLSurface = EGL14.EGL_NO_SURFACE
    private var boundOutputTexture: SurfaceTexture? = null
    @Volatile private var activeOutputTexture: SurfaceTexture? = null

    private var program = 0
    private var oesTexId = 0
    private var lutTexId = 0
    private var haveLut = false
    private var uploadedLutSize = 0
    private var uploadedLutRef: CubeLut? = null
    private var uploadedLutGeneration: Long = -1L

    // Cached uniform locations (resolved once on program link; zero per-frame lookups).
    private var uCameraTexLoc = -1
    private var uLutLoc = -1
    private var uStMatrixLoc = -1
    private var uExtraCwDegLoc = -1
    private var uExtraMirrorXLoc = -1
    private var uCropScaleLoc = -1
    @Volatile private var vignette = 0f
    private var uVignetteLoc = -1
    private var uLutActiveLoc = -1
    private var uPreviewGainLoc = -1
    private var uWbRow0Loc = -1
    private var uWbRow1Loc = -1
    private var uWbRow2Loc = -1
    private var uLiveGradeActiveLoc = -1
    private var uLiveTempLoc = -1
    private var uLiveContrastLoc = -1
    private var uLiveHighlightsLoc = -1
    private var uLiveShadowsLoc = -1
    private var uLiveSaturationLoc = -1
    private var uLiveMonoLoc = -1

    private var cameraSurfaceTexture: SurfaceTexture? = null
    private var cameraSurface: Surface? = null
    private val stMatrix = FloatArray(16).apply {
        // Safe default vertical flip until first SurfaceTexture frame arrives.
        this[0] = 1f; this[5] = -1f; this[10] = 1f; this[13] = 1f; this[15] = 1f
    }
    private var lastLoggedSignature: String? = null

    @Volatile private var pendingLut: CubeLut? = null
    @Volatile private var pendingLutGeneration: Long = 0L
    @Volatile private var liveUniforms: LiveRecipeUniforms = LiveRecipeUniforms.NEUTRAL
    @Volatile private var liveUniformGeneration: Long = 0L
    @Volatile private var lutEnabled: Boolean = true
    @Volatile private var previewSize: Size = Size(1440, 1080)
    @Volatile private var sensorOrientation: Int = 90
    @Volatile private var isFrontCamera: Boolean = false
    @Volatile private var displayDegrees: Int = 0
    @Volatile private var viewWidth: Int = 0
    @Volatile private var viewHeight: Int = 0
    @Volatile private var released: Boolean = false

    // Active film look creative WB 3x3 matrix & exposure gain (updated atomically with LUT).
    @Volatile private var activeWbMatrix: FloatArray = CreativeWhiteBalance.matrix(
        GrainDefaultLook.BASE_WB_TEMP,
        GrainDefaultLook.BASE_WB_TINT,
    )
    @Volatile private var previewExposureGain: Float = 1.0f
    private var lastWbTemp: Float = GrainDefaultLook.BASE_WB_TEMP
    private var lastWbTint: Float = GrainDefaultLook.BASE_WB_TINT
    private var lastExposureEv: Float = 0f

    val surfaceTextureListener = object : TextureView.SurfaceTextureListener {
        override fun onSurfaceTextureAvailable(surface: SurfaceTexture, width: Int, height: Int) {
            viewWidth = width
            viewHeight = height
            activeOutputTexture = surface
            glHandler.post { initGl(surface, width, height) }
        }

        override fun onSurfaceTextureSizeChanged(surface: SurfaceTexture, width: Int, height: Int) {
            viewWidth = width
            viewHeight = height
            glHandler.post {
                if (eglDisplay != EGL14.EGL_NO_DISPLAY && boundOutputTexture === surface) {
                    GLES30.glViewport(0, 0, width, height)
                    drawFrame()
                }
            }
        }

        override fun onSurfaceTextureDestroyed(surface: SurfaceTexture): Boolean {
            if (activeOutputTexture === surface) {
                activeOutputTexture = null
            }
            // Stop Camera2 repeating stream on the main thread before tearing down GL surfaces.
            runCatching { onBeforeOutputSurfaceDestroyed() }
            // Return false so TextureView does not synchronously release `surface` while the GL
            // thread may still be initializing or swapping buffers; tearDownGl releases it safely.
            glHandler.post { tearDownGl(releaseOutputTexture = surface) }
            return false
        }

        override fun onSurfaceTextureUpdated(surface: SurfaceTexture) {
            onTextureFrameUpdated()
        }
    }

    fun updateParams(
        lut: CubeLut?,
        lutEnabled: Boolean,
        previewSize: Size,
        sensorOrientation: Int,
        isFrontCamera: Boolean,
        displayDegrees: Int,
        wbTemp: Float,
        wbTint: Float,
        exposureEv: Float,
        vignette: Float,
        lutGeneration: Long = 0L,
        liveUniforms: LiveRecipeUniforms = LiveRecipeUniforms.NEUTRAL,
        liveUniformGeneration: Long = 0L,
    ) {
        val sizeChanged = this.previewSize != previewSize
        if (lut != null) {
            this.pendingLut = lut
            this.pendingLutGeneration = lutGeneration
        }
        this.liveUniforms = liveUniforms
        this.liveUniformGeneration = liveUniformGeneration
        this.vignette = vignette
        this.lutEnabled = lutEnabled
        this.previewSize = previewSize
        this.sensorOrientation = sensorOrientation
        this.isFrontCamera = isFrontCamera
        this.displayDegrees = displayDegrees
        if (wbTemp != lastWbTemp || wbTint != lastWbTint) {
            lastWbTemp = wbTemp
            lastWbTint = wbTint
            activeWbMatrix = CreativeWhiteBalance.matrix(wbTemp, wbTint)
        }
        if (exposureEv != lastExposureEv) {
            lastExposureEv = exposureEv
            previewExposureGain = 2.0.pow(exposureEv.toDouble()).toFloat()
        }
        if (released) return
        glHandler.post {
            if (sizeChanged) {
                cameraSurfaceTexture?.setDefaultBufferSize(previewSize.width, previewSize.height)
            }
            if (eglDisplay != EGL14.EGL_NO_DISPLAY) {
                val target = pendingLut
                val targetGen = pendingLutGeneration
                if (target != null && (target !== uploadedLutRef || targetGen != uploadedLutGeneration)) {
                    uploadLut(target, targetGen)
                }
                drawFrame()
            }
        }
    }

    fun release() {
        if (released) return
        released = true
        activeOutputTexture = null
        runCatching { onBeforeOutputSurfaceDestroyed() }
        glHandler.post {
            tearDownGl(releaseOutputTexture = boundOutputTexture)
            glThread.quitSafely()
        }
    }

    private fun initGl(outputTexture: SurfaceTexture, width: Int, height: Int) {
        if (released || activeOutputTexture !== outputTexture) {
            runCatching { outputTexture.release() }
            return
        }
        tearDownGl(releaseOutputTexture = boundOutputTexture?.takeIf { it !== outputTexture })

        var display: EGLDisplay = EGL14.EGL_NO_DISPLAY
        var context: EGLContext = EGL14.EGL_NO_CONTEXT
        var surface: EGLSurface = EGL14.EGL_NO_SURFACE
        try {
            display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
            val version = IntArray(2)
            if (!EGL14.eglInitialize(display, version, 0, version, 1)) {
                Diag.w("CameraLutViewfinder: eglInitialize failed")
                display = EGL14.EGL_NO_DISPLAY
                return
            }
            val configAttribs = intArrayOf(
                EGL14.EGL_RENDERABLE_TYPE, 0x0040, // EGL_OPENGL_ES3_BIT_KHR
                EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT,
                EGL14.EGL_RED_SIZE, 8,
                EGL14.EGL_GREEN_SIZE, 8,
                EGL14.EGL_BLUE_SIZE, 8,
                EGL14.EGL_ALPHA_SIZE, 8,
                EGL14.EGL_NONE,
            )
            val configs = arrayOfNulls<EGLConfig>(1)
            val numConfigs = IntArray(1)
            if (!EGL14.eglChooseConfig(display, configAttribs, 0, configs, 0, 1, numConfigs, 0) || numConfigs[0] <= 0) {
                Diag.w("CameraLutViewfinder: eglChooseConfig failed")
                EGL14.eglTerminate(display)
                display = EGL14.EGL_NO_DISPLAY
                return
            }
            val config = configs[0]!!
            val ctxAttribs = intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 3, EGL14.EGL_NONE)
            context = EGL14.eglCreateContext(display, config, EGL14.EGL_NO_CONTEXT, ctxAttribs, 0)
            surface = EGL14.eglCreateWindowSurface(display, config, outputTexture, intArrayOf(EGL14.EGL_NONE), 0)
            if (context == EGL14.EGL_NO_CONTEXT || surface == EGL14.EGL_NO_SURFACE) {
                Diag.w("CameraLutViewfinder: eglCreateContext/Surface failed")
                if (surface != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(display, surface)
                if (context != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(display, context)
                EGL14.eglTerminate(display)
                return
            }
            if (!EGL14.eglMakeCurrent(display, surface, surface, context)) {
                Diag.w("CameraLutViewfinder: eglMakeCurrent failed")
                EGL14.eglDestroySurface(display, surface)
                EGL14.eglDestroyContext(display, context)
                EGL14.eglTerminate(display)
                return
            }
        } catch (t: Throwable) {
            Diag.w("CameraLutViewfinder: initGl failed: ${t.javaClass.simpleName}: ${t.message}")
            if (display != EGL14.EGL_NO_DISPLAY) {
                if (surface != EGL14.EGL_NO_SURFACE) runCatching { EGL14.eglDestroySurface(display, surface) }
                if (context != EGL14.EGL_NO_CONTEXT) runCatching { EGL14.eglDestroyContext(display, context) }
                runCatching { EGL14.eglTerminate(display) }
            }
            if (activeOutputTexture !== outputTexture) {
                runCatching { outputTexture.release() }
            }
            return
        }

        eglDisplay = display
        eglContext = context
        eglSurface = surface
        boundOutputTexture = outputTexture

        GLES30.glViewport(0, 0, width, height)
        program = buildProgram(VERT_SHADER, FRAG_SHADER)
        if (program == 0) {
            Diag.w("CameraLutViewfinder: GLSL program link failed")
            tearDownGl()
            return
        }
        uCameraTexLoc = GLES30.glGetUniformLocation(program, "uCameraTex")
        uLutLoc = GLES30.glGetUniformLocation(program, "uLut")
        uStMatrixLoc = GLES30.glGetUniformLocation(program, "uStMatrix")
        uExtraCwDegLoc = GLES30.glGetUniformLocation(program, "uExtraCwDeg")
        uExtraMirrorXLoc = GLES30.glGetUniformLocation(program, "uExtraMirrorX")
        uCropScaleLoc = GLES30.glGetUniformLocation(program, "uCropScale")
        uVignetteLoc = GLES30.glGetUniformLocation(program, "uVignette")
        uLutActiveLoc = GLES30.glGetUniformLocation(program, "uLutActive")
        uPreviewGainLoc = GLES30.glGetUniformLocation(program, "uPreviewGain")
        uWbRow0Loc = GLES30.glGetUniformLocation(program, "uWbRow0")
        uWbRow1Loc = GLES30.glGetUniformLocation(program, "uWbRow1")
        uWbRow2Loc = GLES30.glGetUniformLocation(program, "uWbRow2")
        uLiveGradeActiveLoc = GLES30.glGetUniformLocation(program, "uLiveGradeActive")
        uLiveTempLoc = GLES30.glGetUniformLocation(program, "uLiveTemp")
        uLiveContrastLoc = GLES30.glGetUniformLocation(program, "uLiveContrast")
        uLiveHighlightsLoc = GLES30.glGetUniformLocation(program, "uLiveHighlights")
        uLiveShadowsLoc = GLES30.glGetUniformLocation(program, "uLiveShadows")
        uLiveSaturationLoc = GLES30.glGetUniformLocation(program, "uLiveSaturation")
        uLiveMonoLoc = GLES30.glGetUniformLocation(program, "uLiveMono")

        val tex = IntArray(2)
        GLES30.glGenTextures(2, tex, 0)
        oesTexId = tex[0]
        lutTexId = tex[1]

        GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTexId)
        GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)

        pendingLut?.let { uploadLut(it, pendingLutGeneration) }

        val camTex = SurfaceTexture(oesTexId).apply {
            setDefaultBufferSize(previewSize.width, previewSize.height)
            setOnFrameAvailableListener({ st ->
                if (!released && eglDisplay != EGL14.EGL_NO_DISPLAY) {
                    runCatching {
                        st.updateTexImage()
                        st.getTransformMatrix(stMatrix)
                        drawFrame()
                    }
                }
            }, glHandler)
        }
        val camSurf = Surface(camTex)
        cameraSurfaceTexture = camTex
        cameraSurface = camSurf
        mainHandler.post { onCameraSurfaceCreated(camSurf) }
    }

    private fun uploadLut(lut: CubeLut, generation: Long) {
        val n = lut.size
        val fb: FloatBuffer = ByteBuffer.allocateDirect(lut.rgb.size * 4)
            .order(ByteOrder.nativeOrder()).asFloatBuffer()
        fb.put(lut.rgb)
        fb.position(0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_3D, lutTexId)
        GLES30.glPixelStorei(GLES30.GL_UNPACK_ALIGNMENT, 1)
        if (haveLut && uploadedLutSize == n) {
            // In-place 3D texture hot swap: zero reallocation, zero black frame or flicker.
            GLES30.glTexSubImage3D(
                GLES30.GL_TEXTURE_3D, 0, 0, 0, 0, n, n, n,
                GLES30.GL_RGB, GLES30.GL_FLOAT, fb,
            )
        } else {
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_WRAP_R, GLES30.GL_CLAMP_TO_EDGE)
            GLES30.glTexImage3D(
                GLES30.GL_TEXTURE_3D, 0, GLES30.GL_RGB16F, n, n, n, 0,
                GLES30.GL_RGB, GLES30.GL_FLOAT, fb,
            )
            uploadedLutSize = n
        }
        haveLut = true
        uploadedLutRef = lut
        uploadedLutGeneration = generation
    }

    private fun drawFrame() {
        if (program == 0 || eglDisplay == EGL14.EGL_NO_DISPLAY) return
        val latestLut = pendingLut
        val latestLutGen = pendingLutGeneration
        if (latestLut != null && (latestLut !== uploadedLutRef || latestLutGen != uploadedLutGeneration)) {
            uploadLut(latestLut, latestLutGen)
        }

        val vw = viewWidth.coerceAtLeast(1)
        val vh = viewHeight.coerceAtLeast(1)
        val buf = previewSize
        val xform = PreviewTransformMath.compute(
            stMatrix = stMatrix,
            sensorOrientation = sensorOrientation,
            isFrontCamera = isFrontCamera,
            displayDegrees = displayDegrees,
            bufferWidth = buf.width,
            bufferHeight = buf.height,
            viewWidth = vw,
            viewHeight = vh,
        )

        val sig = "$sensorOrientation/$isFrontCamera/$displayDegrees/${buf.width}x${buf.height}/" +
            "${vw}x$vh/${stMatrix[0].toInt()},${stMatrix[1].toInt()},${stMatrix[4].toInt()},${stMatrix[5].toInt()}"
        if (sig != lastLoggedSignature) {
            lastLoggedSignature = sig
            Diag.i(
                "ViewfinderXform sensor=$sensorOrientation front=$isFrontCamera disp=$displayDegrees " +
                    "st2x2=[${stMatrix[0]},${stMatrix[1]};${stMatrix[4]},${stMatrix[5]}] " +
                    "-> extraCw=${xform.extraCwDegrees} extraMirror=${xform.extraMirrorX} " +
                    "oriented=${xform.orientedWidth}x${xform.orientedHeight} view=${vw}x$vh " +
                    "crop=(${xform.cropScaleX},${xform.cropScaleY})",
            )
        }

        GLES30.glViewport(0, 0, vw, vh)
        GLES30.glClearColor(0.04f, 0.04f, 0.05f, 1f)
        GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT)

        GLES30.glUseProgram(program)

        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTexId)
        GLES30.glUniform1i(uCameraTexLoc, 0)

        GLES30.glActiveTexture(GLES30.GL_TEXTURE1)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_3D, lutTexId)
        GLES30.glUniform1i(uLutLoc, 1)

        GLES30.glUniformMatrix4fv(uStMatrixLoc, 1, false, stMatrix, 0)
        GLES30.glUniform1i(uExtraCwDegLoc, xform.extraCwDegrees)
        GLES30.glUniform1i(uExtraMirrorXLoc, if (xform.extraMirrorX) 1 else 0)
        GLES30.glUniform2f(uCropScaleLoc, xform.cropScaleX, xform.cropScaleY)
        GLES30.glUniform1f(uVignetteLoc, vignette)
        GLES30.glUniform1f(uLutActiveLoc, if (lutEnabled && haveLut) 1f else 0f)
        GLES30.glUniform1f(uPreviewGainLoc, previewExposureGain)

        // Upload active film creative WB rows directly (no column/row transpose ambiguity).
        val wb = activeWbMatrix
        GLES30.glUniform3f(uWbRow0Loc, wb[0], wb[1], wb[2])
        GLES30.glUniform3f(uWbRow1Loc, wb[3], wb[4], wb[5])
        GLES30.glUniform3f(uWbRow2Loc, wb[6], wb[7], wb[8])

        // Generation-gated atomic handoff: zero temporary live uniforms in the exact frame
        // where the GL thread's uploaded 33^3 LUT generation catches up (>= uniformGeneration).
        val u = liveUniforms
        val zeroLive = shouldZeroLiveUniforms(
            activeLutGeneration = uploadedLutGeneration,
            activeUniformGeneration = liveUniformGeneration,
        )
        if (u.active && !zeroLive) {
            GLES30.glUniform1f(uLiveGradeActiveLoc, 1f)
            GLES30.glUniform1f(uLiveTempLoc, u.temp)
            GLES30.glUniform1f(uLiveContrastLoc, u.contrast)
            GLES30.glUniform1f(uLiveHighlightsLoc, u.highlights)
            GLES30.glUniform1f(uLiveShadowsLoc, u.shadows)
            GLES30.glUniform1f(uLiveSaturationLoc, u.saturation)
            GLES30.glUniform1f(uLiveMonoLoc, if (u.isMono) 1f else 0f)
        } else {
            GLES30.glUniform1f(uLiveGradeActiveLoc, 0f)
            GLES30.glUniform1f(uLiveTempLoc, 0f)
            GLES30.glUniform1f(uLiveContrastLoc, 0f)
            GLES30.glUniform1f(uLiveHighlightsLoc, 0f)
            GLES30.glUniform1f(uLiveShadowsLoc, 0f)
            GLES30.glUniform1f(uLiveSaturationLoc, 0f)
            GLES30.glUniform1f(uLiveMonoLoc, 0f)
        }

        GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)
        EGL14.eglSwapBuffers(eglDisplay, eglSurface)
    }

    private fun tearDownGl(releaseOutputTexture: SurfaceTexture? = null) {
        val destroyedSurf = cameraSurface
        cameraSurface = null
        val destroyedTex = cameraSurfaceTexture
        cameraSurfaceTexture = null
        if (destroyedSurf != null) {
            mainHandler.post { onCameraSurfaceDestroyed(destroyedSurf) }
        }
        runCatching { destroyedSurf?.release() }
        runCatching { destroyedTex?.release() }

        if (eglDisplay != EGL14.EGL_NO_DISPLAY) {
            if (program != 0) {
                GLES30.glDeleteProgram(program)
                program = 0
            }
            if (oesTexId != 0 || lutTexId != 0) {
                GLES30.glDeleteTextures(2, intArrayOf(oesTexId, lutTexId), 0)
                oesTexId = 0
                lutTexId = 0
            }
            haveLut = false
            uploadedLutSize = 0
            uploadedLutRef = null
            uploadedLutGeneration = -1L
            EGL14.eglMakeCurrent(eglDisplay, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
            if (eglSurface != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(eglDisplay, eglSurface)
            if (eglContext != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(eglDisplay, eglContext)
            EGL14.eglTerminate(eglDisplay)
        }
        eglDisplay = EGL14.EGL_NO_DISPLAY
        eglContext = EGL14.EGL_NO_CONTEXT
        eglSurface = EGL14.EGL_NO_SURFACE
        val bound = boundOutputTexture
        if (releaseOutputTexture != null) {
            if (bound === releaseOutputTexture) boundOutputTexture = null
            runCatching { releaseOutputTexture.release() }
        }
    }

    private fun buildProgram(vsrc: String, fsrc: String): Int {
        val vs = compile(GLES30.GL_VERTEX_SHADER, vsrc)
        val fs = compile(GLES30.GL_FRAGMENT_SHADER, fsrc)
        val p = GLES30.glCreateProgram()
        GLES30.glAttachShader(p, vs)
        GLES30.glAttachShader(p, fs)
        GLES30.glLinkProgram(p)
        val ok = IntArray(1)
        GLES30.glGetProgramiv(p, GLES30.GL_LINK_STATUS, ok, 0)
        GLES30.glDeleteShader(vs)
        GLES30.glDeleteShader(fs)
        if (ok[0] == 0) {
            Diag.w("CameraLutViewfinder link log: ${GLES30.glGetProgramInfoLog(p)}")
            GLES30.glDeleteProgram(p)
            return 0
        }
        return p
    }

    private fun compile(type: Int, src: String): Int {
        val s = GLES30.glCreateShader(type)
        GLES30.glShaderSource(s, src)
        GLES30.glCompileShader(s)
        val ok = IntArray(1)
        GLES30.glGetShaderiv(s, GLES30.GL_COMPILE_STATUS, ok, 0)
        if (ok[0] == 0) {
            Diag.w("CameraLutViewfinder shader log: ${GLES30.glGetShaderInfoLog(s)}")
        }
        return s
    }

    companion object {
        private const val VERT_SHADER = """#version 300 es
            uniform mat4 uStMatrix;
            uniform int uExtraCwDeg;
            uniform int uExtraMirrorX;
            uniform vec2 uCropScale;
            out vec2 vTexCoord;
            out vec2 vFrame;
            void main() {
                float sx = float(gl_VertexID & 1);
                float sy = float((gl_VertexID >> 1) & 1);
                vFrame = vec2(sx, sy);
                gl_Position = vec4(sx * 2.0 - 1.0, sy * 2.0 - 1.0, 0.0, 1.0);

                // 1. Center-crop in upright viewport space so aspect ratio is always exact.
                vec2 c = (vec2(sx, sy) - 0.5) * uCropScale + 0.5;
                // 2. Optional horizontal mirror (only if stMatrix did not already mirror front cam).
                float mx = (uExtraMirrorX != 0) ? (1.0 - c.x) : c.x;
                float my = c.y;
                // 3. Apply residual clockwise image rotation before stMatrix.
                vec2 uv;
                if (uExtraCwDeg == 90) {
                    uv = vec2(1.0 - my, mx);
                } else if (uExtraCwDeg == 180) {
                    uv = vec2(1.0 - mx, 1.0 - my);
                } else if (uExtraCwDeg == 270) {
                    uv = vec2(my, 1.0 - mx);
                } else {
                    uv = vec2(mx, my);
                }
                vTexCoord = (uStMatrix * vec4(uv, 0.0, 1.0)).xy;
            }
        """

        private const val FRAG_SHADER = """#version 300 es
            #extension GL_OES_EGL_image_external_essl3 : require
            precision highp float;
            precision highp sampler3D;

            in vec2 vTexCoord;
            in vec2 vFrame;
            uniform float uVignette;
            uniform samplerExternalOES uCameraTex;
            uniform sampler3D uLut;
            uniform float uLutActive;
            uniform float uPreviewGain;
            uniform vec3 uWbRow0;
            uniform vec3 uWbRow1;
            uniform vec3 uWbRow2;
            uniform float uLiveGradeActive;
            uniform float uLiveTemp;
            uniform float uLiveContrast;
            uniform float uLiveHighlights;
            uniform float uLiveShadows;
            uniform float uLiveSaturation;
            uniform float uLiveMono;
            out vec4 fragColor;

            vec3 srgbToLinear(vec3 c) {
                vec3 lo = c / 12.92;
                vec3 hi = pow(max((c + 0.055) / 1.055, 0.0), vec3(2.4));
                return mix(lo, hi, step(vec3(0.04045), c));
            }

            vec3 shaperEncode(vec3 c) {
                return mix(c * 12.92,
                           1.055 * pow(max(c, 0.0), vec3(1.0 / 2.4)) - 0.055,
                           step(vec3(0.0031308), c));
            }

            // Exact ContrastCurve S-curve pivoted at 0.46 (matches ContrastCurve.kt bit-for-bit).
            vec3 applyContrastCurve(vec3 c, float contrastNorm) {
                if (abs(contrastNorm) < 0.004) return c;
                float g = pow(2.0, contrastNorm);
                const float p = 0.46;
                vec3 lo = p * pow(max(c / p, vec3(0.0)), vec3(g));
                vec3 hi = 1.0 - (1.0 - p) * pow(max((1.0 - c) / (1.0 - p), vec3(0.0)), vec3(g));
                return clamp(mix(lo, hi, step(vec3(p), c)), 0.0, 1.0);
            }

            // Lightweight 60fps pointwise live-recipe preview grade layered over the base 33^3 LUT.
            vec3 applyLiveRecipeGrade(vec3 srgb) {
                vec3 col = clamp(srgb, 0.0, 1.0);

                // 1. White balance warm/cool shift in linear sRGB (bypassed for Mono).
                if (uLiveMono < 0.5 && abs(uLiveTemp) > 0.004) {
                    vec3 lin = srgbToLinear(col);
                    float t = uLiveTemp;
                    vec3 wbGain = vec3(
                        1.0 + t * 0.24,
                        1.0 + t * 0.03,
                        1.0 - t * 0.26
                    );
                    lin = max(lin * max(wbGain, vec3(0.45)), vec3(0.0));
                    col = shaperEncode(clamp(lin, 0.0, 1.0));
                }

                // 2. Hue-neutral pivoted S-curve Contrast.
                col = applyContrastCurve(col, uLiveContrast);

                // 3. Non-overlapping Shadows (lower-midtone bell) & Highlights (upper shoulder).
                float y = dot(vec3(0.2126, 0.7152, 0.0722), col);
                float deltaY = 0.0;
                if (abs(uLiveShadows) > 0.004) {
                    float shW = smoothstep(0.02, 0.22, y) * smoothstep(0.62, 0.30, y);
                    deltaY += uLiveShadows * 0.14 * shW;
                }
                if (abs(uLiveHighlights) > 0.004) {
                    float hlW = smoothstep(0.48, 0.80, y) * (1.0 - 0.30 * smoothstep(0.92, 1.0, y));
                    deltaY += uLiveHighlights * 0.11 * hlW;
                }
                if (abs(deltaY) > 0.0002 && y > 0.001) {
                    float targetY = clamp(y + deltaY, 0.0, 1.0);
                    float ratio = targetY / y;
                    col = clamp(mix(col + vec3(deltaY), col * ratio, 0.72), 0.0, 1.0);
                }

                // 4. Luminance-preserving saturation shift (bypassed for Mono).
                if (uLiveMono < 0.5 && abs(uLiveSaturation) > 0.004) {
                    vec3 lin = srgbToLinear(col);
                    float luma = dot(vec3(0.2126, 0.7152, 0.0722), lin);
                    float satScale = clamp(1.0 + uLiveSaturation, 0.0, 2.0);
                    lin = max(mix(vec3(luma), lin, satScale), vec3(0.0));
                    col = shaperEncode(clamp(lin, 0.0, 1.0));
                }

                return clamp(col, 0.0, 1.0);
            }

            void main() {
                vec3 camSrgb = texture(uCameraTex, vTexCoord).rgb;
                if (uLutActive < 0.5) {
                    fragColor = vec4(camSrgb, 1.0);
                    return;
                }
                // Camera2 preview is display sRGB -> linear sRGB -> linear ProPhoto (D50).
                vec3 linSrgb = srgbToLinear(clamp(camSrgb, 0.0, 1.0));
                vec3 proPhoto = vec3(
                    dot(vec3(0.529317, 0.330092, 0.140588), linSrgb),
                    dot(vec3(0.098368, 0.873465, 0.028169), linSrgb),
                    dot(vec3(0.016879, 0.117663, 0.865457), linSrgb)
                );
                // Apply Grain base creative WB + optional highlight-protection / lens-calibration lift.
                vec3 wb = vec3(
                    dot(uWbRow0, proPhoto),
                    dot(uWbRow1, proPhoto),
                    dot(uWbRow2, proPhoto)
                ) * uPreviewGain;
                // Gentle C1 highlight shoulder when compensating protective RAW underexposure so
                // viewfinder highlights stay smooth instead of hard-clipping at 1.0.
                if (uPreviewGain > 1.001) {
                    float y = dot(vec3(0.2880402, 0.7118741, 0.0000857), max(wb, vec3(0.0)));
                    if (y > 0.72) {
                        float d = y - 0.72;
                        float room = 0.28;
                        float yComp = 0.72 + (d * room) / sqrt(room * room + d * d);
                        float sc = yComp / y;
                        float ck = 0.35 + 0.65 * sc;
                        wb = sc * (vec3(y) + ck * (wb - vec3(y)));
                    }
                }
                vec3 shaped = shaperEncode(clamp(wb, 0.0, 1.0));
                // 3D LUT axes are uploaded as (width=B, height=G, depth=R) to match bakeCubeLut.
                // GL samples texel centers at (i + 0.5) / n. Match CPU trilinear x * (n - 1).
                float n = float(textureSize(uLut, 0).x);
                vec3 coord = (shaped.bgr * (n - 1.0) + 0.5) / n;
                vec3 film = texture(uLut, coord).rgb;
                if (uLiveGradeActive > 0.5) {
                    film = applyLiveRecipeGrade(film);
                }
                if (uVignette < 0.0) {
                    // FastSpatialFilmFx uses the diagonal-normalized radius and linear RGB gain.
                    float t = smoothstep(0.35, 1.0, length(vFrame - 0.5) * 1.41421356);
                    film = shaperEncode(srgbToLinear(film) * exp2(0.018 * uVignette * t * t));
                }
                fragColor = vec4(clamp(film, 0.0, 1.0), 1.0);
            }
        """
    }
}
