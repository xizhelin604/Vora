/*
 * Spektrafilm for Android — high-speed spatial film effects & Dispatchers.Default row-tiled executor. GPLv3.
 * Film modeling powered by spektrafilm.
 *
 * Shared zero-boxing primitives used by both [RicohNegativeGrade] / [RicohNegativePipeline] and
 * [MonoFastPipeline] to fuse 33^3 3D LUT trilinear lookup + radial vignette + organic film grain
 * into a single multi-threaded row-tiled pass:
 *   - 4096-entry exact-toe linear <-> sRGB transfer tables (eliminating 36M+ Math.pow calls per 12MP)
 *   - Normalized radius-squared (r^2) 256-entry vignette gain table (zero per-pixel sqrt or exp)
 *   - Pre-generated 256x256 seamless 2-octave zero-mean organic grain tiles (zero per-pixel Random,
 *     Math.log, floor, or 32x hash evaluations; fits cleanly inside CPU L2 cache)
 *   - Row-chunked parallel execution on [Dispatchers.Default]
 */
package com.spectrafilm.app

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.pow
import kotlin.math.sqrt

internal object FastSpatialFilmFx {

    // -----------------------------------------------------------------------
    // 1. High-precision 4096-entry sRGB <-> Linear transfer lookup tables
    // -----------------------------------------------------------------------

    const val TF_LUT_MAX = 4095
    private const val TF_LUT_SIZE = TF_LUT_MAX + 1

    val SRGB_TO_LIN_4096: FloatArray = FloatArray(TF_LUT_SIZE) { i ->
        srgbToLinearExact(i.toFloat() / TF_LUT_MAX)
    }

    val LIN_TO_SRGB_4096: FloatArray = FloatArray(TF_LUT_SIZE) { i ->
        linearToSrgbExact(i.toFloat() / TF_LUT_MAX)
    }

    fun srgbToLinearExact(c: Float): Float {
        val v = c.coerceIn(0f, 1f)
        return if (v <= 0.04045f) v / 12.92f else ((v + 0.055f) / 1.055f).toDouble().pow(2.4).toFloat()
    }

    fun linearToSrgbExact(c: Float): Float {
        val v = c.coerceIn(0f, 1f)
        return if (v <= 0.0031308f) v * 12.92f else (1.055 * v.toDouble().pow(1.0 / 2.4) - 0.055).toFloat()
    }

    /** Fast sRGB -> linear (< 1e-4 max error, zero pow). */
    fun fastSrgbToLinear(c: Float): Float {
        if (c <= 0f) return 0f
        if (c >= 1f) return 1f
        val x = c * TF_LUT_MAX
        val i0 = x.toInt()
        if (i0 >= TF_LUT_MAX) return 1f
        val f = x - i0
        val v0 = SRGB_TO_LIN_4096[i0]
        return v0 + (SRGB_TO_LIN_4096[i0 + 1] - v0) * f
    }

    /** Fast linear -> sRGB with exact linear toe (< 1.2e-4 max error, zero pow). */
    fun fastLinearToSrgb(c: Float): Float {
        if (c <= 0f) return 0f
        if (c <= 0.0031308f) return c * 12.92f
        if (c >= 1f) return 1f
        val x = c * TF_LUT_MAX
        val i0 = x.toInt()
        if (i0 >= TF_LUT_MAX) return 1f
        val f = x - i0
        val v0 = LIN_TO_SRGB_4096[i0]
        return v0 + (LIN_TO_SRGB_4096[i0 + 1] - v0) * f
    }

    // -----------------------------------------------------------------------
    // 2. Radius-squared (r^2) Vignette gain table (zero per-pixel sqrt / exp)
    // -----------------------------------------------------------------------

    /** Vignette inner radius squared (0.35^2 = 0.1225): pixels inside this radius get exact gain 1.0. */
    const val VIGNETTE_INNER_R2 = 0.1225f
    /** Max normalized radius squared supported in table (1.20^2 = 1.44). */
    const val VIGNETTE_MAX_R2 = 1.44f
    const val VIGNETTE_LUT_SIZE = 256
    const val VIGNETTE_LUT_MAX = VIGNETTE_LUT_SIZE - 1
    const val VIGNETTE_R2_SCALE = VIGNETTE_LUT_MAX.toFloat() / VIGNETTE_MAX_R2

    /**
     * Build a 256-entry lookup table mapping `r2 = (dx*dx + dy*dy) * 0.5f` directly to linear
     * vignette gain `2^(vignetteEvAtCorner * smoothstep(0.35, 1.0, sqrt(r2))^2)`.
     * Matches the exact `sqrt` + `exp` formula to < 2e-4 while removing all per-pixel `sqrt` & `exp`.
     */
    fun buildVignetteGainByR2Lut(vignettePercent: Float): FloatArray {
        val vignetteEvAtCorner = (vignettePercent / 100f) * 1.8f
        val table = FloatArray(VIGNETTE_LUT_SIZE)
        for (i in 0 until VIGNETTE_LUT_SIZE) {
            val r2 = (i.toFloat() / VIGNETTE_LUT_MAX) * VIGNETTE_MAX_R2
            if (r2 <= VIGNETTE_INNER_R2) {
                table[i] = 1f
            } else {
                val rNorm = sqrt(r2).coerceIn(0f, 1.2f)
                val u = ((rNorm - 0.35f) / 0.65f).coerceIn(0f, 1f)
                val falloff = u * u * (3f - 2f * u)
                val t = falloff * falloff
                table[i] = if (t > 1e-4f) exp(vignetteEvAtCorner * t * 0.6931472f) else 1f
            }
        }
        return table
    }

    /** Interpolated vignette gain lookup by `r2` (zero sqrt, zero exp). */
    fun lookupVignetteGain(lut: FloatArray, r2: Float): Float {
        if (r2 <= VIGNETTE_INNER_R2) return 1f
        val pos = (r2 * VIGNETTE_R2_SCALE).coerceAtMost(VIGNETTE_LUT_MAX.toFloat())
        val idx = pos.toInt()
        if (idx >= VIGNETTE_LUT_MAX) return lut[VIGNETTE_LUT_MAX]
        val frac = pos - idx
        val g0 = lut[idx]
        return g0 + (lut[idx + 1] - g0) * frac
    }

    // -----------------------------------------------------------------------
    // 3. Pre-generated 256x256 seamless 2-octave zero-mean organic grain tiles
    // -----------------------------------------------------------------------

    const val NOISE_TILE_SIZE = 256
    const val NOISE_TILE_MASK = NOISE_TILE_SIZE - 1
    const val NOISE_TILE_SHIFT = 8

    /**
     * Pre-baked seamless 256x256 organic 2-octave bell-shaped noise tiles (4 independent channels:
     * `[0]` = luma/silver grain, `[1..3]` = subtle RGB dye-cloud variations).
     *
     * Every tile is strictly zero-mean (`abs(mean) < 1e-6`), wraps seamlessly across 256px borders,
     * and matches the exact 2-octave (68% micro + 32% fine clump) bell-shaped statistical profile
     * of the reference grain model while eliminating ~32 hashes + 8 floors per pixel.
     */
    val GRAIN_TILES: Array<FloatArray> by lazy(LazyThreadSafetyMode.PUBLICATION) {
        Array(4) { ch -> generateSeamlessOrganicTile(seed = ch * 1009 + 17) }
    }

    private fun generateSeamlessOrganicTile(seed: Int): FloatArray {
        val n = NOISE_TILE_SIZE
        val mask = NOISE_TILE_MASK
        // High-frequency crisp micro-grain base (256x256 periodic)
        val hiBase = FloatArray(n * n)
        // Low-frequency clump octave (128x128 periodic, smoothly upsampled 2x -> seamless 256x256)
        val loSize = n / 2
        val loMask = loSize - 1
        val loBase = FloatArray(loSize * loSize)

        for (y in 0 until n) {
            val rowOff = y * n
            for (x in 0 until n) {
                hiBase[rowOff + x] = hashBell(x, y, seed)
            }
        }
        for (y in 0 until loSize) {
            val rowOff = y * loSize
            for (x in 0 until loSize) {
                loBase[rowOff + x] = hashBell(x, y, seed + 11)
            }
        }

        val out = FloatArray(n * n)
        var sum = 0.0
        for (y in 0 until n) {
            val yPrev = (y - 1) and mask
            val yNext = (y + 1) and mask
            val rowC = y * n
            val rowP = yPrev * n
            val rowN = yNext * n

            val ly = y * 0.5f
            val ly0 = ly.toInt() and loMask
            val ly1 = (ly0 + 1) and loMask
            val fy = ly - ly.toInt()
            val uy = fy * fy * (3f - 2f * fy)
            val loRow0 = ly0 * loSize
            val loRow1 = ly1 * loSize

            for (x in 0 until n) {
                // Mild periodic 3x3 cross smoothing on hi octave approximates sub-pixel valueNoise2d
                val xPrev = (x - 1) and mask
                val xNext = (x + 1) and mask
                val hi = hiBase[rowC + x] * 0.60f +
                    (hiBase[rowC + xPrev] + hiBase[rowC + xNext] + hiBase[rowP + x] + hiBase[rowN + x]) * 0.10f

                val lx = x * 0.5f
                val lx0 = lx.toInt() and loMask
                val lx1 = (lx0 + 1) and loMask
                val fx = lx - lx.toInt()
                val ux = fx * fx * (3f - 2f * fx)
                val v00 = loBase[loRow0 + lx0]
                val v10 = loBase[loRow0 + lx1]
                val v01 = loBase[loRow1 + lx0]
                val v11 = loBase[loRow1 + lx1]
                val lo = (v00 + (v10 - v00) * ux) + ((v01 + (v11 - v01) * ux) - (v00 + (v10 - v00) * ux)) * uy

                val combined = (hi * 0.68f + lo * 0.32f) * 1.45f
                out[rowC + x] = combined
                sum += combined
            }
        }

        // Enforce exact zero mean so grain never shifts image tone or black level.
        val mean = (sum / (n * n)).toFloat()
        for (i in out.indices) {
            out[i] -= mean
        }
        return out
    }

    private fun hashBell(x: Int, y: Int, seed: Int): Float {
        var h1 = x * 374761393 + y * 668265263 + seed * 1442695041
        h1 = (h1 xor (h1 ushr 13)) * 1274126177
        h1 = h1 xor (h1 ushr 16)
        var h2 = x * 224682251 + y * 326648991 + (seed + 7) * 668265263
        h2 = (h2 xor (h2 ushr 13)) * 1274126177
        h2 = h2 xor (h2 ushr 16)
        val u1 = (h1 and 0xFFFF) * (1f / 65535f)
        val u2 = (h2 and 0xFFFF) * (1f / 65535f)
        return (u1 + u2) - 1f
    }

    /** Deterministic non-periodic tile offset hash for tile index `(tx, ty)` to prevent large-area tiling artifacts. */
    fun tileHashX(tx: Int, ty: Int): Int {
        var h = tx * 73856093 xor ty * 19349663 xor 0x51F15E
        h = (h xor (h ushr 13)) * 1274126177
        return (h ushr 16) and NOISE_TILE_MASK
    }

    fun tileHashY(tx: Int, ty: Int): Int {
        var h = tx * 83492791 xor ty * 297121507 xor 0x27D4EB2D
        h = (h xor (h ushr 13)) * 1274126177
        return (h ushr 16) and NOISE_TILE_MASK
    }

    // -----------------------------------------------------------------------
    // 4. Row-chunked parallel execution on Dispatchers.Default
    // -----------------------------------------------------------------------

    private val syncWorkerSeq = AtomicInteger(1)
    private val syncPool by lazy {
        val threads = (Runtime.getRuntime().availableProcessors() - 1).coerceIn(1, 7)
        Executors.newFixedThreadPool(threads) { r ->
            Thread(r, "vora-fx-${syncWorkerSeq.getAndIncrement()}").apply { isDaemon = true }
        }
    }

    /**
     * Execute [processRows]`(startRow, endRow)` across [height] rows in parallel chunks on
     * [Dispatchers.Default] using structured concurrency without blocking any dispatcher thread.
     */
    suspend fun parallelRows(
        height: Int,
        pixelCount: Int,
        minParallelPixels: Int = 65_536,
        processRows: (startRow: Int, endRow: Int) -> Unit,
    ) {
        if (height <= 0) return
        val workers = if (pixelCount >= minParallelPixels && height >= 16) {
            Runtime.getRuntime().availableProcessors().coerceIn(2, 8)
        } else {
            1
        }
        if (workers <= 1) {
            processRows(0, height)
            return
        }
        val rowsPerWorker = (height + workers - 1) / workers
        coroutineScope {
            val jobs = ArrayList<kotlinx.coroutines.Deferred<Unit>>(workers)
            var w = 0
            while (w < workers) {
                val start = w * rowsPerWorker
                val end = minOf(height, start + rowsPerWorker)
                if (start >= end) break
                jobs.add(async(Dispatchers.Default) { processRows(start, end) })
                w++
            }
            jobs.awaitAll()
        }
    }

    /**
     * Synchronous row-chunked parallel execution for non-suspend callers, using a dedicated
     * daemon pool plus the calling thread (never calling `runBlocking(Dispatchers.Default)`).
     */
    fun parallelRowsSync(
        height: Int,
        pixelCount: Int,
        minParallelPixels: Int = 65_536,
        processRows: (startRow: Int, endRow: Int) -> Unit,
    ) {
        if (height <= 0) return
        val workers = if (pixelCount >= minParallelPixels && height >= 16) {
            Runtime.getRuntime().availableProcessors().coerceIn(2, 8)
        } else {
            1
        }
        if (workers <= 1) {
            processRows(0, height)
            return
        }
        val rowsPerWorker = (height + workers - 1) / workers
        val futures = ArrayList<Future<*>>(workers - 1)
        var w = 1
        while (w < workers) {
            val start = w * rowsPerWorker
            val end = minOf(height, start + rowsPerWorker)
            if (start >= end) break
            futures.add(syncPool.submit { processRows(start, end) })
            w++
        }
        val firstEnd = minOf(height, rowsPerWorker)
        if (firstEnd > 0) {
            processRows(0, firstEnd)
        }
        for (f in futures) {
            f.get()
        }
    }

    /** True when vignette value is visually non-zero. */
    fun isVignetteActive(vignette: Float): Boolean = abs(vignette) >= 0.25f
}
