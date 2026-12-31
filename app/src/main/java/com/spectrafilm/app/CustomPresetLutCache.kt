/*
 * Vora (Spektrafilm for Android) — Self-healing 33^3 3D LUT disk & memory cache for Custom Presets. GPLv3.
 * Film modeling powered by spektrafilm.
 *
 * Stores binary 33^3 3D LUTs under `filesDir/custom_preset_luts/` with a strict validation header
 * (magic + formatVersion + size + inputDomain + pointwiseHash + exact float32 payload length):
 *   - Strictly separates input domains (VIEWFINDER_SRGB / RAW_HDR / JPG_SDR) so LUTs are never mixed.
 *   - Keeps spatial effects (grain, vignette, halation) out of the 33^3 LUT so the render/develop
 *     pipeline applies them spatially as designed.
 *   - Runs all disk I/O and LUT baking off the UI/GL threads on Dispatchers.IO / Dispatchers.Default.
 *   - Self-heals transparently on missing file, truncated/corrupt bytes, or hash mismatch by re-baking
 *     and atomically rewriting the cache file; cleans stale `.lut` files on preset overwrite/delete.
 */
package com.spectrafilm.app

import android.content.Context
import com.spectrafilm.engine.ColorSpace
import com.spectrafilm.engine.SpektraEngine
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale

internal enum class CustomPresetLutDomain(val code: Int, val tag: String) {
    VIEWFINDER_SRGB(1, "vf_srgb"),
    RAW_HDR(2, "raw_hdr"),
    JPG_SDR(3, "jpg_sdr"),
}

internal object CustomPresetLutCache {
    const val CACHE_DIR = "custom_preset_luts"
    const val LUT_SIZE = 33
    const val FORMAT_VERSION = 2
    private const val MAGIC = 0x564C5554 // "VLUT"
    private const val EXPECTED_FLOAT_COUNT = LUT_SIZE * LUT_SIZE * LUT_SIZE * 3
    private const val EXPECTED_PAYLOAD_BYTES = EXPECTED_FLOAT_COUNT * 4
    private const val MAX_MEMORY_ENTRIES = 24

    private val mutex = Mutex()
    private val memoryLock = Any()
    private val memoryCache = object : LinkedHashMap<String, CubeLut>(24, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, CubeLut>?): Boolean =
            size > MAX_MEMORY_ENTRIES
    }

    fun cacheDir(context: Context): File = File(context.applicationContext.filesDir, CACHE_DIR)

    fun cacheKey(preset: CustomPreset, domain: CustomPresetLutDomain): String =
        "${sanitizeId(preset.id)}_${domain.tag}_v${FORMAT_VERSION}_${preset.pointwiseLutHash}"

    fun lutFile(cacheDir: File, preset: CustomPreset, domain: CustomPresetLutDomain): File =
        File(cacheDir, "${cacheKey(preset, domain)}.lut")

    /** Instant non-blocking memory lookup for zero-flicker camera preset switching. */
    fun peekMemoryLut(
        preset: CustomPreset,
        domain: CustomPresetLutDomain = CustomPresetLutDomain.VIEWFINDER_SRGB,
    ): CubeLut? = synchronized(memoryLock) {
        memoryCache[cacheKey(preset, domain)]
    }

    /**
     * Load a validated 33^3 LUT from memory/disk or transparently re-bake & atomically persist it.
     * Never throws to callers on corrupt disk cache; returns null only if the baker itself fails.
     */
    suspend fun getOrBakeViewfinderLut(
        context: Context,
        preset: CustomPreset,
    ): CubeLut? {
        val app = context.applicationContext
        return getOrBakeLut(
            cacheDir = cacheDir(app),
            preset = preset,
            domain = CustomPresetLutDomain.VIEWFINDER_SRGB,
            baker = { bakeViewfinderLut(app, preset) },
        )
    }

    /**
     * Core self-healing cache entry point (injectable [cacheDir] & [baker] for JVM unit tests).
     * Runs disk I/O on [Dispatchers.IO] and baking on [Dispatchers.Default].
     */
    internal suspend fun getOrBakeLut(
        cacheDir: File,
        preset: CustomPreset,
        domain: CustomPresetLutDomain,
        baker: suspend () -> CubeLut,
    ): CubeLut? {
        val key = cacheKey(preset, domain)
        synchronized(memoryLock) { memoryCache[key] }?.let { return it }

        return mutex.withLock {
            synchronized(memoryLock) { memoryCache[key] }?.let { return@withLock it }
            val file = lutFile(cacheDir, preset, domain)

            // 1. Try validated disk read on Dispatchers.IO.
            val diskLut = withContext(Dispatchers.IO) {
                readValidatedLut(file, domain, preset.pointwiseLutHash)
            }
            if (diskLut != null) {
                synchronized(memoryLock) { memoryCache[key] = diskLut }
                return@withLock diskLut
            }

            // If file exists but failed validation (corrupt bytes / truncated / hash mismatch),
            // delete it so self-healing writes a clean replacement.
            withContext(Dispatchers.IO) {
                if (file.exists()) runCatching { file.delete() }
            }

            // 2. Re-bake off UI/GL thread on Dispatchers.Default.
            val t0 = System.nanoTime()
            val baked = runCatching {
                withContext(Dispatchers.Default) { baker() }
            }.onFailure { err ->
                if (err is kotlinx.coroutines.CancellationException) throw err
                runCatching { Diag.w("CustomPresetLutCache bake failed ($key): ${err.message}") }
            }.getOrNull() ?: return@withLock null

            if (baked.size != LUT_SIZE || baked.rgb.size != EXPECTED_FLOAT_COUNT) {
                runCatching { Diag.w("CustomPresetLutCache baker returned invalid LUT dimensions (${baked.size})") }
                return@withLock null
            }

            // 3. Atomically persist new cache and prune stale hashes for this preset+domain.
            withContext(Dispatchers.IO) {
                writeValidatedLutAtomic(file, baked, domain, preset.pointwiseLutHash)
                pruneStaleForPresetDomain(cacheDir, preset.id, domain, keepFileName = file.name)
            }
            synchronized(memoryLock) { memoryCache[key] = baked }
            runCatching { Diag.i("CustomPresetLutCache baked $key in ${(System.nanoTime() - t0) / 1_000_000L}ms") }
            baked
        }
    }

    /**
     * Persist an already-baked 33^3 [lut] directly into memory & disk cache for [preset] via the
     * exact same atomic validation format, avoiding a redundant re-bake on Live Recipe Save.
     */
    suspend fun seedBakedLut(
        context: Context,
        preset: CustomPreset,
        lut: CubeLut,
        domain: CustomPresetLutDomain = CustomPresetLutDomain.VIEWFINDER_SRGB,
    ) {
        if (lut.size != LUT_SIZE || lut.rgb.size != EXPECTED_FLOAT_COUNT) return
        val app = context.applicationContext
        val dir = cacheDir(app)
        val key = cacheKey(preset, domain)
        val file = lutFile(dir, preset, domain)
        mutex.withLock {
            withContext(Dispatchers.IO) {
                writeValidatedLutAtomic(file, lut, domain, preset.pointwiseLutHash)
                pruneStaleForPresetDomain(dir, preset.id, domain, keepFileName = file.name)
            }
            synchronized(memoryLock) { memoryCache[key] = lut }
        }
    }

    /**
     * Bake a 33^3 viewfinder LUT for an unsaved live recipe draft using the exact same engine
     * path as saved custom presets (runs on [Dispatchers.Default]).
     */
    suspend fun bakeViewfinderLutForLook(
        context: Context,
        baseFilmId: String,
        look: CustomPresetLookParams,
    ): CubeLut? {
        val app = context.applicationContext
        val synthetic = CustomPreset(
            id = "live_draft",
            name = "LiveDraft",
            baseFilmId = CustomPresetRules.sanitizeBaseFilmId(baseFilmId),
            look = look,
        )
        return runCatching {
            withContext(Dispatchers.Default) {
                bakeViewfinderLut(app, synthetic)
            }
        }.onFailure { err ->
            if (err is kotlinx.coroutines.CancellationException) throw err
            runCatching { Diag.w("CustomPresetLutCache live bake failed: ${err.message}") }
        }.getOrNull()
    }

    /** Delete all disk and memory LUT entries belonging to [presetId]. */
    fun deleteForPreset(cacheDir: File, presetId: String) {
        val prefix = "${sanitizeId(presetId)}_"
        synchronized(memoryLock) {
            val it = memoryCache.keys.iterator()
            while (it.hasNext()) {
                if (it.next().startsWith(prefix)) it.remove()
            }
        }
        runCatching {
            if (!cacheDir.isDirectory) return
            cacheDir.listFiles()?.forEach { f ->
                if (f.isFile && f.name.startsWith(prefix) && f.name.endsWith(".lut")) {
                    runCatching { f.delete() }
                }
            }
        }
    }

    fun deleteForPreset(context: Context, presetId: String) {
        deleteForPreset(cacheDir(context), presetId)
    }

    fun clearMemoryCache() {
        synchronized(memoryLock) { memoryCache.clear() }
    }

    internal fun clearMemoryForTest() {
        clearMemoryCache()
    }

    private fun pruneStaleForPresetDomain(
        cacheDir: File,
        presetId: String,
        domain: CustomPresetLutDomain,
        keepFileName: String,
    ) {
        val prefix = "${sanitizeId(presetId)}_${domain.tag}_"
        runCatching {
            cacheDir.listFiles()?.forEach { f ->
                if (f.isFile && f.name.startsWith(prefix) && f.name.endsWith(".lut") && f.name != keepFileName) {
                    runCatching { f.delete() }
                }
            }
        }
    }

    private fun readValidatedLut(
        file: File,
        expectedDomain: CustomPresetLutDomain,
        expectedHash: String,
    ): CubeLut? {
        if (!file.isFile) return null
        return runCatching {
            val expectedHashBytes = expectedHash.toByteArray(Charsets.UTF_8)
            val expectedTotalBytes = 4 + 4 + 4 + 4 + 4 + expectedHashBytes.size + EXPECTED_PAYLOAD_BYTES
            if (file.length() != expectedTotalBytes.toLong()) return null

            FileInputStream(file).buffered().use { fis ->
                val dis = DataInputStream(fis)
                val magic = dis.readInt()
                val version = dis.readInt()
                val size = dis.readInt()
                val domainCode = dis.readInt()
                val hashLen = dis.readInt()
                if (magic != MAGIC || version != FORMAT_VERSION || size != LUT_SIZE ||
                    domainCode != expectedDomain.code || hashLen != expectedHashBytes.size
                ) {
                    return null
                }
                val hashBytes = ByteArray(hashLen)
                dis.readFully(hashBytes)
                if (!hashBytes.contentEquals(expectedHashBytes)) return null

                val payload = ByteArray(EXPECTED_PAYLOAD_BYTES)
                dis.readFully(payload)
                val floats = FloatArray(EXPECTED_FLOAT_COUNT)
                ByteBuffer.wrap(payload).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer().get(floats)
                // Spot-check for NaN/Inf corruption in the lattice.
                if (!floats[0].isFinite() || !floats[floats.lastIndex].isFinite() ||
                    !floats[floats.size / 2].isFinite()
                ) {
                    return null
                }
                CubeLut(size = LUT_SIZE, rgb = floats)
            }
        }.getOrNull()
    }

    private fun writeValidatedLutAtomic(
        file: File,
        lut: CubeLut,
        domain: CustomPresetLutDomain,
        hash: String,
    ) {
        runCatching {
            val parent = file.parentFile ?: return
            if (!parent.isDirectory) parent.mkdirs()
            val hashBytes = hash.toByteArray(Charsets.UTF_8)
            val header = ByteArrayOutputStream(32 + hashBytes.size).apply {
                DataOutputStream(this).use { dos ->
                    dos.writeInt(MAGIC)
                    dos.writeInt(FORMAT_VERSION)
                    dos.writeInt(LUT_SIZE)
                    dos.writeInt(domain.code)
                    dos.writeInt(hashBytes.size)
                    dos.write(hashBytes)
                }
            }.toByteArray()

            val payload = ByteArray(EXPECTED_PAYLOAD_BYTES)
            ByteBuffer.wrap(payload).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer().put(lut.rgb)

            val tmp = File(parent, "${file.name}.tmp")
            FileOutputStream(tmp).use { fos ->
                fos.write(header)
                fos.write(payload)
                fos.flush()
                runCatching { fos.fd.sync() }
            }
            if (!tmp.renameTo(file)) {
                if (file.exists()) file.delete()
                if (!tmp.renameTo(file)) {
                    FileOutputStream(file).use { fos ->
                        fos.write(header)
                        fos.write(payload)
                        fos.flush()
                        runCatching { fos.fd.sync() }
                    }
                    tmp.delete()
                }
            }
        }.onFailure { err ->
            runCatching { Diag.w("CustomPresetLutCache write failed (${file.name}): ${err.message}") }
        }
    }

    /**
     * Reuse the exact existing 33^3 LUT bakers:
     *   - Ricoh Negative base: [RicohNegativeGrade.bakeViewfinderCubeLut] (ISP sRGB domain)
     *   - Film/paper bases: [SpektraEngine.bakeCubeLut] (skipGrainHalation=true) + post-engine
     *     pointwise chroma/gamut/skin-tone pass folded into each lattice point.
     */
    private fun bakeViewfinderLut(app: Context, preset: CustomPreset): CubeLut {
        val look = preset.look
        if (GrainFilmLibrary.isNegativePresetId(preset.baseFilmId)) {
            return RicohNegativeGrade.bakeViewfinderCubeLut(
                config = RicohNegativeGradeConfig(
                    presetVersion = look.presetVersion.coerceAtLeast(RicohNegativeGrade.PRESET_VERSION),
                    exposureEv = look.exposureCompensationEv,
                    wbTemp = look.creativeWbTemp,
                    wbTint = look.creativeWbTint,
                    contrast = look.contrast,
                    highlights = look.highlights,
                    shadows = (RicohNegativeGrade.BASE_SHADOWS + look.shadows).coerceIn(-100f, 100f),
                    saturation = (RicohNegativeGrade.BASE_SATURATION + look.saturation).coerceIn(-100f, 100f),
                    vibrance = (RicohNegativeGrade.BASE_VIBRANCE + look.vibrance).coerceIn(-100f, 100f),
                    skinTone = look.skinTone,
                    vignette = 0f,
                    grainPercent = 0f,
                ),
                size = LUT_SIZE,
            )
        }
        val engine = EngineHolder.get(app)
        val state = CustomPresetRules.createParamsState(preset)
        val result = engine.bakeCubeLut(
            params = state.toParams(skipGrainHalation = true),
            size = LUT_SIZE,
            shaper = SpektraEngine.SHAPER_SRGB,
        )
        val parsed = CubeLut.parse(result.text) ?: error("failed to parse baked custom preset LUT")
        GrainLutCache.foldHighlightShoulder(parsed, look.highlights)
        foldPostGradeIntoLut(
            lut = parsed,
            saturation = look.saturation,
            vibrance = look.vibrance,
            gamutCompress = look.gamutCompress,
            skinTone = look.skinTone,
        )
        return parsed
    }

    /** Fold post-engine pointwise ColorGrade (gamut + saturation/vibrance + skinTone) into LUT. */
    private fun foldPostGradeIntoLut(
        lut: CubeLut,
        saturation: Float,
        vibrance: Float,
        gamutCompress: Float,
        skinTone: Float,
    ) {
        val chroma = ColorGrade.isActive(saturation, vibrance)
        val gamut = GamutCompress.isActive(gamutCompress)
        val skin = SkinToneGrade.isActive(skinTone)
        if (!chroma && !gamut && !skin) return

        val sat = saturation / 100f
        val vib = vibrance / 100f
        val rgb = FloatArray(3)
        val arr = lut.rgb
        var i = 0
        while (i < arr.size) {
            rgb[0] = OutputCctf.decode(ColorSpace.SRGB, arr[i], true)
            rgb[1] = OutputCctf.decode(ColorSpace.SRGB, arr[i + 1], true)
            rgb[2] = OutputCctf.decode(ColorSpace.SRGB, arr[i + 2], true)
            if (gamut) GamutCompress.apply(rgb, gamutCompress)
            if (chroma) Oklab.scaleChromaLinear(rgb, sat, vib)
            if (skin) SkinToneGrade.applyLinearRgb(rgb, skinTone)
            arr[i] = OutputCctf.encode(ColorSpace.SRGB, rgb[0], true)
            arr[i + 1] = OutputCctf.encode(ColorSpace.SRGB, rgb[1], true)
            arr[i + 2] = OutputCctf.encode(ColorSpace.SRGB, rgb[2], true)
            i += 3
        }
    }

    private fun sanitizeId(raw: String): String =
        raw.lowercase(Locale.ROOT).replace(Regex("[^a-z0-9_-]+"), "_").take(48)
}
