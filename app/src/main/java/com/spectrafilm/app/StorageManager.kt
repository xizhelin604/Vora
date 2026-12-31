/*
 * Spektrafilm for Android — app storage accounting, preview cache LRU & safe cleanup. GPLv3.
 * Film modeling powered by spektrafilm.
 *
 * Centralizes storage hygiene across camera captures, Lightbox thumbnails, editor decode
 * proxies, export caches, and speculative pre-renders:
 *   - Strictly separates ORIGINAL NEGATIVES + SIDECAR RECIPES (never deleted by cache
 *     cleanup or LRU eviction) from REBUILDABLE PREVIEW CACHES & TEMP FILES.
 *   - Enforces a global 300 MiB LRU cap across rebuildable preview caches (renders, thumbs,
 *     linear proxy cache, export cache, prerender payload) by evicting least-recently-used
 *     files first.
 *   - Sweeps abandoned `.tmp` / `.part` / `.partial-*` temporary files and orphan preview or
 *     thumbnail files that no longer belong to any tracked [CaptureFilmRoll] entry.
 *   - Provides one-tap preview cache clearing for Settings -> Storage Management.
 */
package com.spectrafilm.app

import android.content.Context
import android.graphics.Bitmap
import android.os.Build
import com.spectrafilm.app.camera.CaptureFilmRoll
import com.spectrafilm.app.camera.GrainCameraController
import com.spectrafilm.app.lightbox.ExternalPhotoImporter
import com.spectrafilm.app.lightbox.LightboxThumbCache
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong

/** Snapshot of app-private storage usage grouped by safety tier. */
internal data class StorageUsageBreakdown(
    /** Original camera DNG/JPG negatives, imported private copies, shared copies & Sidecars. */
    val originalsBytes: Long = 0L,
    /** Number of originals owned in app-private storage (captured + imported + shared). */
    val privateOriginalsCount: Int = 0,
    /** Number of active entries tracked in the Lightbox film roll (camera + SAF imports). */
    val trackedRollCount: Int = 0,
    /** Count and bytes of valid Sidecar recipe JSON files under `filesDir/recipes`. */
    val recipesCount: Int = 0,
    val recipesBytes: Long = 0L,
    /** Rebuildable preview renders (`filesDir/captured_renders`). */
    val previewRendersBytes: Long = 0L,
    val previewRendersCount: Int = 0,
    /** Rebuildable Lightbox thumbnails (`filesDir/captured_thumbs`). */
    val thumbnailsBytes: Long = 0L,
    val thumbnailsCount: Int = 0,
    /** Linear float32 decode proxy cache (`cacheDir/proxy-cache-v1`). */
    val proxyCacheBytes: Long = 0L,
    /** Encoded export result cache (`cacheDir/export-cache`). */
    val exportCacheBytes: Long = 0L,
    /** Speculative idle pre-render payload (`cacheDir/prerender`). */
    val prerenderCacheBytes: Long = 0L,
    /** Abandoned temp/staging files (`.tmp`, `.part`, `.partial-*`, misc cacheDir files). */
    val tempFilesBytes: Long = 0L,
    val tempFilesCount: Int = 0,
) {
    /** Total size of rebuildable preview caches and temporary files (safe to clear anytime). */
    val previewCacheBytes: Long
        get() = previewRendersBytes + thumbnailsBytes + proxyCacheBytes +
            exportCacheBytes + prerenderCacheBytes + tempFilesBytes

    /** Total of original negatives/Sidecars plus rebuildable preview caches. */
    val totalManagedBytes: Long
        get() = originalsBytes + previewCacheBytes
}

internal data class StorageMaintenanceReport(
    val removedTempFiles: Int = 0,
    val removedOrphanCacheFiles: Int = 0,
    val evictedLruFiles: Int = 0,
    val freedBytes: Long = 0L,
)

internal data class CacheClearResult(
    val freedBytes: Long,
    val deletedFiles: Int,
    val after: StorageUsageBreakdown,
)

internal object StorageManager {
    const val RENDERS_DIR = "captured_renders"
    const val THUMBS_DIR = "captured_thumbs"
    /** Linear float32 decode proxy cache (`cacheDir/proxy-cache-v2`). */
    const val PROXY_CACHE_DIR = "proxy-cache-v${ProxyDiskCache.FORMAT_VERSION}"
    const val EXPORT_CACHE_DIR = "export-cache"
    const val PRERENDER_DIR = "prerender"

    /** Global LRU ceiling across all rebuildable preview & decode caches (300 MB, SI). */
    const val PREVIEW_CACHE_MAX_BYTES: Long = 300_000_000L

    /** Long-edge ceiling for on-disk developed preview renders (`captured_renders`). */
    const val RENDER_PREVIEW_LONG_EDGE_PX: Int = 1600

    /** Long-edge ceiling for Lightbox grid thumbnails (`captured_thumbs`). */
    const val THUMB_LONG_EDGE_PX: Int = 512

    /** Lossy WebP quality (80–85 target band) for preview renders and thumbnails. */
    const val PREVIEW_COMPRESS_QUALITY: Int = 82

    /** Preferred file extension for newly generated previews & thumbnails. */
    const val PREVIEW_FILE_EXT: String = "webp"

    /** Temp files older than this are treated as abandoned leftovers from killed ops. */
    const val STALE_TEMP_AGE_MS: Long = 2L * 60L * 1000L

    /** Age threshold (24 hours) for idle private temporary/orphan cache housekeeping. */
    const val ORPHAN_CACHE_TTL_MS: Long = 24L * 60L * 60L * 1000L

    /** Minimum interval between mtime updates on repeated cache hits. */
    private const val LRU_TOUCH_INTERVAL_MS: Long = 60_000L

    /** Throttle background budget checks triggered after rapid consecutive renders. */
    private const val BUDGET_THROTTLE_MS: Long = 5_000L

    private val maintenanceLock = Any()
    private val lastBudgetCheckMs = AtomicLong(0L)

    private val _cacheRevision = MutableStateFlow(0L)
    val cacheRevision: StateFlow<Long> = _cacheRevision.asStateFlow()

    @Suppress("DEPRECATION")
    fun preferredPreviewCompressFormat(): Bitmap.CompressFormat =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            Bitmap.CompressFormat.WEBP_LOSSY
        } else {
            Bitmap.CompressFormat.WEBP
        }

    /** Atomically compress [bitmap] into [target] using WebP (q82) and guarantee no `.tmp` survives. */
    fun writePreviewAtomically(
        target: File,
        bitmap: Bitmap,
        quality: Int = PREVIEW_COMPRESS_QUALITY,
    ) {
        target.parentFile?.mkdirs()
        val tmp = File(target.parentFile, "${target.name}.${System.nanoTime()}.tmp")
        try {
            FileOutputStream(tmp).use { fos ->
                val bos = BufferedOutputStream(fos, 32 * 1024)
                check(bitmap.compress(preferredPreviewCompressFormat(), quality.coerceIn(70, 90), bos)) {
                    "预览图 WebP 压缩失败"
                }
                bos.flush()
            }
            if (!tmp.renameTo(target)) {
                FileOutputStream(target).use { fos ->
                    val bos = BufferedOutputStream(fos, 32 * 1024)
                    check(bitmap.compress(preferredPreviewCompressFormat(), quality.coerceIn(70, 90), bos)) {
                        "预览图 WebP 写入失败"
                    }
                    bos.flush()
                }
            }
        } finally {
            if (tmp.exists()) {
                runCatching { tmp.delete() }
            }
        }
    }

    /** Record an LRU access timestamp on [file] (throttled to avoid excessive filesystem writes). */
    fun touchForLru(file: File?) {
        if (file == null || !file.isFile) return
        val now = System.currentTimeMillis()
        if (now - file.lastModified() >= LRU_TOUCH_INTERVAL_MS) {
            runCatching { file.setLastModified(now) }
        }
    }

    /** Pure temp-file detector matching every staging suffix used across the app. */
    internal fun isTempFileName(name: String): Boolean =
        name.endsWith(".tmp") ||
            name.endsWith(".part") ||
            name.contains(".partial-")

    /**
     * Guards GPU shader / Vulkan pipeline / SPIR-V caches from ever being swept by temp
     * housekeeping, even if a driver or helper places them under `cacheDir`.
     */
    internal fun isProtectedShaderOrPipelineCache(name: String): Boolean {
        val lower = name.lowercase(Locale.US)
        return lower.contains("shader") ||
            lower.contains("pipeline") ||
            lower.contains("spirv") ||
            lower.contains("vulkan") ||
            lower.contains("vk_cache") ||
            lower.contains("gpu_cache") ||
            lower.endsWith(".spv") ||
            lower == "code_cache"
    }

    /**
     * Idle-delayed 24h private temporary/cache housekeeping (intended to run on `Dispatchers.IO`
     * after app startup settles).
     *
     * Deletes ONLY files strictly aged >= [maxAgeMs] (default 24h) inside app-private temp/cache
     * locations that do NOT belong to:
     *   - any tracked [CaptureFilmRoll] record or valid thumbnail/render,
     *   - any active develop/export task,
     *   - any shader / Vulkan pipeline cache,
     *   - any original negative (DNG/JPG), Sidecar recipe, or external `Pictures/Vora` output.
     */
    fun sweepExpiredPrivateTempCaches(
        context: Context,
        nowMs: Long = System.currentTimeMillis(),
        maxAgeMs: Long = ORPHAN_CACHE_TTL_MS,
    ): StorageMaintenanceReport = synchronized(maintenanceLock) {
        val app = context.applicationContext
        val ttl = maxAgeMs.coerceAtLeast(1L)
        val exportRunning = ExportWorkRuntime.state.value is ExportRuntimeState.Running

        var removedTemp = 0
        var removedOrphan = 0
        var freedBytes = 0L

        fun isExpired(f: File): Boolean = (nowMs - f.lastModified()) >= ttl

        // 1. Loose leftover temp/staging files directly inside app.cacheDir (e.g. vora-exif-seg-*.jpg,
        //    abandoned *.part / *.tmp). Skip when an export is actively running, and NEVER touch
        //    directories or shader/pipeline/GPU cache files.
        if (!exportRunning) {
            app.cacheDir.listFiles()?.forEach { f ->
                if (!f.isFile) return@forEach
                if (isProtectedShaderOrPipelineCache(f.name)) return@forEach
                if (isExpired(f)) {
                    val len = f.length().coerceAtLeast(0L)
                    if (f.delete()) {
                        removedTemp++
                        freedBytes += len
                    }
                }
            }
        }

        // 2. Expired temp/orphan files inside known private cache subdirectories.
        val cacheSubdirs = listOf(
            File(app.cacheDir, PROXY_CACHE_DIR),
            File(app.cacheDir, PRERENDER_DIR),
        )
        for (dir in cacheSubdirs) {
            dir.listFiles()?.forEach { f ->
                if (!f.isFile || isProtectedShaderOrPipelineCache(f.name)) return@forEach
                if (isTempFileName(f.name) && isExpired(f)) {
                    val len = f.length().coerceAtLeast(0L)
                    if (f.delete()) {
                        removedTemp++
                        freedBytes += len
                    }
                }
            }
        }

        if (!exportRunning) {
            val exportDir = File(app.cacheDir, EXPORT_CACHE_DIR)
            exportDir.listFiles()?.forEach { f ->
                if (!f.isFile || isProtectedShaderOrPipelineCache(f.name)) return@forEach
                val isOrphanBin = f.name.endsWith(".bin") &&
                    !File(exportDir, f.name.removeSuffix(".bin") + ".json").isFile
                if ((isTempFileName(f.name) || isOrphanBin) && isExpired(f)) {
                    val len = f.length().coerceAtLeast(0L)
                    if (f.delete()) {
                        if (isTempFileName(f.name)) removedTemp++ else removedOrphan++
                        freedBytes += len
                    }
                }
            }
        }

        // 3. Expired (>24h) orphan renders & thumbnails not linked to any CaptureFilmRoll record
        //    and not belonging to an in-progress develop job. Valid DB records & active thumbs
        //    are strictly preserved.
        CaptureFilmRoll.ensureLoaded(app)
        val records = CaptureFilmRoll.records.value
        val activeRenderPaths = records.mapNotNull { it.renderedFilePath }.toHashSet()
        val activeThumbPaths = records.mapNotNull { it.thumbFilePath }.toHashSet()
        val activeIds = records.map { it.id }.toHashSet()

        File(app.filesDir, RENDERS_DIR).listFiles()?.forEach { f ->
            if (!f.isFile || !isExpired(f)) return@forEach
            if (isTempFileName(f.name)) {
                val len = f.length().coerceAtLeast(0L)
                if (f.delete()) {
                    removedTemp++
                    freedBytes += len
                }
                return@forEach
            }
            val baseId = f.name.substringBeforeLast('.')
            if (f.absolutePath in activeRenderPaths ||
                baseId in activeIds ||
                com.spectrafilm.app.camera.CameraDevelopQueue.isRecordActive(baseId)
            ) {
                return@forEach
            }
            val len = f.length().coerceAtLeast(0L)
            if (f.delete()) {
                LightboxThumbCache.evict(f.absolutePath)
                removedOrphan++
                freedBytes += len
            }
        }

        File(app.filesDir, THUMBS_DIR).listFiles()?.forEach { f ->
            if (!f.isFile || !isExpired(f)) return@forEach
            if (isTempFileName(f.name)) {
                val len = f.length().coerceAtLeast(0L)
                if (f.delete()) {
                    removedTemp++
                    freedBytes += len
                }
                return@forEach
            }
            val baseId = f.name.substringBefore('_')
            if (f.absolutePath in activeThumbPaths ||
                baseId in activeIds ||
                com.spectrafilm.app.camera.CameraDevelopQueue.isRecordActive(baseId)
            ) {
                return@forEach
            }
            val len = f.length().coerceAtLeast(0L)
            if (f.delete()) {
                LightboxThumbCache.evict(f.absolutePath)
                removedOrphan++
                freedBytes += len
            }
        }

        val report = StorageMaintenanceReport(
            removedTempFiles = removedTemp,
            removedOrphanCacheFiles = removedOrphan,
            evictedLruFiles = 0,
            freedBytes = freedBytes,
        )
        if (report.freedBytes > 0L) {
            Diag.i(
                "StorageManager 24h idle sweep: temp=${report.removedTempFiles} " +
                    "orphan=${report.removedOrphanCacheFiles} freed=${formatBytes(report.freedBytes)}",
            )
        }
        report
    }

    /** Inspect current storage usage without modifying any files. */
    fun inspectUsage(context: Context): StorageUsageBreakdown {
        val app = context.applicationContext
        CaptureFilmRoll.ensureLoaded(app)
        val rollCount = CaptureFilmRoll.records.value.size

        var originalsBytes = 0L
        var privateOriginalsCount = 0
        var tempFilesBytes = 0L
        var tempFilesCount = 0

        fun scanOriginalsDir(dir: File) {
            dir.listFiles()?.forEach { f ->
                if (!f.isFile) return@forEach
                val len = f.length().coerceAtLeast(0L)
                if (isTempFileName(f.name)) {
                    tempFilesBytes += len
                    tempFilesCount++
                } else {
                    originalsBytes += len
                    privateOriginalsCount++
                }
            }
        }

        scanOriginalsDir(File(app.filesDir, GrainCameraController.CAPTURED_DIR))
        scanOriginalsDir(File(app.filesDir, ExternalPhotoImporter.IMPORTED_DIR))
        scanOriginalsDir(File(app.filesDir, SharedSourceCopies.DIR))

        // Sidecar recipes live under filesDir/recipes and are always preserved with originals.
        var recipesBytes = 0L
        var recipesCount = 0
        File(app.filesDir, "recipes").listFiles()?.forEach { f ->
            if (!f.isFile) return@forEach
            val len = f.length().coerceAtLeast(0L)
            if (isTempFileName(f.name)) {
                tempFilesBytes += len
                tempFilesCount++
            } else {
                recipesBytes += len
                recipesCount++
                originalsBytes += len
            }
        }

        // Rebuildable preview renders (`filesDir/captured_renders`).
        var rendersBytes = 0L
        var rendersCount = 0
        File(app.filesDir, RENDERS_DIR).listFiles()?.forEach { f ->
            if (!f.isFile) return@forEach
            val len = f.length().coerceAtLeast(0L)
            if (isTempFileName(f.name)) {
                tempFilesBytes += len
                tempFilesCount++
            } else {
                rendersBytes += len
                rendersCount++
            }
        }

        // Rebuildable Lightbox thumbnails (`filesDir/captured_thumbs`).
        var thumbsBytes = 0L
        var thumbsCount = 0
        File(app.filesDir, THUMBS_DIR).listFiles()?.forEach { f ->
            if (!f.isFile) return@forEach
            val len = f.length().coerceAtLeast(0L)
            if (isTempFileName(f.name)) {
                tempFilesBytes += len
                tempFilesCount++
            } else {
                thumbsBytes += len
                thumbsCount++
            }
        }

        // Cache subdirectories under `cacheDir`.
        fun scanCacheSubdir(dir: File): Long {
            var sum = 0L
            dir.listFiles()?.forEach { f ->
                if (!f.isFile) return@forEach
                val len = f.length().coerceAtLeast(0L)
                if (isTempFileName(f.name)) {
                    tempFilesBytes += len
                    tempFilesCount++
                } else {
                    sum += len
                }
            }
            return sum
        }

        val proxyBytes = scanCacheSubdir(File(app.cacheDir, PROXY_CACHE_DIR))
        val exportBytes = scanCacheSubdir(File(app.cacheDir, EXPORT_CACHE_DIR))
        val prerenderBytes = scanCacheSubdir(File(app.cacheDir, PRERENDER_DIR))

        // Loose temporary files directly inside cacheDir (e.g. abandoned export stages or publish temps).
        app.cacheDir.listFiles()?.forEach { f ->
            if (f.isFile) {
                val len = f.length().coerceAtLeast(0L)
                tempFilesBytes += len
                tempFilesCount++
            }
        }

        return StorageUsageBreakdown(
            originalsBytes = originalsBytes,
            privateOriginalsCount = privateOriginalsCount,
            trackedRollCount = rollCount,
            recipesCount = recipesCount,
            recipesBytes = recipesBytes,
            previewRendersBytes = rendersBytes,
            previewRendersCount = rendersCount,
            thumbnailsBytes = thumbsBytes,
            thumbnailsCount = thumbsCount,
            proxyCacheBytes = proxyBytes,
            exportCacheBytes = exportBytes,
            prerenderCacheBytes = prerenderBytes,
            tempFilesBytes = tempFilesBytes,
            tempFilesCount = tempFilesCount,
        )
    }

    /**
     * Startup background maintenance: sweeps stale temp files, removes orphan preview/thumbnail
     * caches with no matching film roll entry, and trims rebuildable caches to [PREVIEW_CACHE_MAX_BYTES].
     * Never deletes original negatives or Sidecar recipes.
     */
    fun runStartupMaintenance(context: Context): StorageMaintenanceReport =
        enforcePreviewCacheBudget(
            context = context,
            maxBytes = PREVIEW_CACHE_MAX_BYTES,
            staleTempAgeMs = STALE_TEMP_AGE_MS,
            force = true,
        )

    /**
     * Throttled LRU enforcement invoked after writing a new preview render, thumbnail, or proxy.
     */
    fun enforcePreviewCacheBudgetThrottled(context: Context) {
        val now = System.currentTimeMillis()
        val prev = lastBudgetCheckMs.get()
        if (now - prev < BUDGET_THROTTLE_MS) return
        if (!lastBudgetCheckMs.compareAndSet(prev, now)) return
        runCatching {
            enforcePreviewCacheBudget(
                context = context,
                maxBytes = PREVIEW_CACHE_MAX_BYTES,
                staleTempAgeMs = STALE_TEMP_AGE_MS,
                force = true,
            )
        }.onFailure {
            Diag.w("StorageManager throttled budget check failed: ${it.message}")
        }
    }

    /**
     * Removes stale temp files and orphan preview/thumbnail caches (files without a live
     * [CaptureFilmRoll] record or superseded by a newer file path/hash).
     * Never touches original negatives (`captured/`, `lumi_imported/`, `shared-sources/`)
     * or Sidecar recipes (`recipes/`).
     */
    fun cleanupTempAndOrphanCaches(
        context: Context,
        staleTempAgeMs: Long = STALE_TEMP_AGE_MS,
    ): StorageMaintenanceReport = synchronized(maintenanceLock) {
        cleanupTempAndOrphanCachesLocked(context.applicationContext, staleTempAgeMs)
    }

    /**
     * Runs temp/orphan cleanup and then enforces a strict [maxBytes] LRU cap across all
     * rebuildable preview caches (renders, thumbs, linear proxy cache, export cache, prerender).
     * Never touches original negatives or Sidecar recipes.
     */
    fun enforcePreviewCacheBudget(
        context: Context,
        maxBytes: Long = PREVIEW_CACHE_MAX_BYTES,
        staleTempAgeMs: Long = STALE_TEMP_AGE_MS,
        force: Boolean = true,
    ): StorageMaintenanceReport = synchronized(maintenanceLock) {
        val app = context.applicationContext
        if (force) lastBudgetCheckMs.set(System.currentTimeMillis())

        val base = cleanupTempAndOrphanCachesLocked(app, staleTempAgeMs)
        val cap = maxBytes.coerceAtLeast(0L)

        // Collect all rebuildable cache entries in two eviction tiers:
        //   Tier 1 (heavy caches): prerender, export-cache pairs, proxy-cache, captured_renders
        //   Tier 2 (tiny 512px thumbs): captured_thumbs (evicted only if Tier 1 alone is still > cap)
        val tier1 = ArrayList<LruCacheEntry>()
        val tier2 = ArrayList<LruCacheEntry>()

        // Prerender (atomic bundle: payload.bin + payload.json + scene.bin)
        val prerenderDir = File(app.cacheDir, PRERENDER_DIR)
        val prerenderFiles = prerenderDir.listFiles()?.filter { it.isFile && !isTempFileName(it.name) }.orEmpty()
        if (prerenderFiles.isNotEmpty()) {
            val bytes = prerenderFiles.sumOf { it.length().coerceAtLeast(0L) }
            val newestMtime = prerenderFiles.maxOf { it.lastModified() }
            tier1.add(
                LruCacheEntry(
                    files = prerenderFiles,
                    bytes = bytes,
                    lastAccessMs = newestMtime,
                    evictFromMemory = false,
                ),
            )
        }

        // Export cache (paired <key>.bin + <key>.json)
        val exportDir = File(app.cacheDir, EXPORT_CACHE_DIR)
        val exportBins = exportDir.listFiles { f -> f.isFile && f.name.endsWith(".bin") }.orEmpty()
        for (bin in exportBins) {
            val meta = File(exportDir, bin.name.removeSuffix(".bin") + ".json")
            val bundle = if (meta.isFile) listOf(bin, meta) else listOf(bin)
            tier1.add(
                LruCacheEntry(
                    files = bundle,
                    bytes = bundle.sumOf { it.length().coerceAtLeast(0L) },
                    lastAccessMs = bundle.maxOf { it.lastModified() },
                    evictFromMemory = false,
                ),
            )
        }

        // Linear decode proxy cache
        val proxyDir = File(app.cacheDir, PROXY_CACHE_DIR)
        proxyDir.listFiles()?.forEach { f ->
            if (f.isFile && !isTempFileName(f.name)) {
                tier1.add(
                    LruCacheEntry(
                        files = listOf(f),
                        bytes = f.length().coerceAtLeast(0L),
                        lastAccessMs = f.lastModified(),
                        evictFromMemory = false,
                    ),
                )
            }
        }

        // Developed preview renders
        val rendersDir = File(app.filesDir, RENDERS_DIR)
        rendersDir.listFiles()?.forEach { f ->
            if (f.isFile && !isTempFileName(f.name)) {
                tier1.add(
                    LruCacheEntry(
                        files = listOf(f),
                        bytes = f.length().coerceAtLeast(0L),
                        lastAccessMs = f.lastModified(),
                        evictFromMemory = true,
                    ),
                )
            }
        }

        // Lightbox thumbnails
        val thumbsDir = File(app.filesDir, THUMBS_DIR)
        thumbsDir.listFiles()?.forEach { f ->
            if (f.isFile && !isTempFileName(f.name)) {
                tier2.add(
                    LruCacheEntry(
                        files = listOf(f),
                        bytes = f.length().coerceAtLeast(0L),
                        lastAccessMs = f.lastModified(),
                        evictFromMemory = true,
                    ),
                )
            }
        }

        var totalBytes = tier1.sumOf { it.bytes } + tier2.sumOf { it.bytes }
        var evictedFiles = 0
        var evictedBytes = 0L

        fun evictFrom(list: MutableList<LruCacheEntry>) {
            if (totalBytes <= cap || list.isEmpty()) return
            list.sortBy { it.lastAccessMs }
            for (entry in list) {
                if (totalBytes <= cap) break
                var entryFreed = 0L
                for (f in entry.files) {
                    val len = f.length().coerceAtLeast(0L)
                    if (f.delete()) {
                        evictedFiles++
                        entryFreed += len
                        if (entry.evictFromMemory) {
                            LightboxThumbCache.evict(f.absolutePath)
                        }
                    }
                }
                evictedBytes += entryFreed
                totalBytes -= entryFreed
            }
        }

        evictFrom(tier1)
        evictFrom(tier2)

        val report = StorageMaintenanceReport(
            removedTempFiles = base.removedTempFiles,
            removedOrphanCacheFiles = base.removedOrphanCacheFiles,
            evictedLruFiles = evictedFiles,
            freedBytes = base.freedBytes + evictedBytes,
        )
        if (report.freedBytes > 0L) {
            Diag.i(
                "StorageManager maintenance: temp=${report.removedTempFiles} " +
                    "orphanCache=${report.removedOrphanCacheFiles} " +
                    "lruEvicted=${report.evictedLruFiles} freed=${formatBytes(report.freedBytes)}",
            )
        }
        report
    }

    /**
     * One-tap user action in Settings -> Storage Management:
     * Clears ALL rebuildable preview caches (renders, thumbnails, proxy cache, export cache,
     * pre-render cache) and temporary files while 100% preserving all original negatives and
     * Sidecar recipes.
     */
    fun clearPreviewCaches(context: Context): CacheClearResult = synchronized(maintenanceLock) {
        val app = context.applicationContext
        var freedBytes = 0L
        var deletedFiles = 0

        fun deleteAllFilesIn(dir: File) {
            dir.listFiles()?.forEach { f ->
                if (f.isFile) {
                    val len = f.length().coerceAtLeast(0L)
                    if (f.delete()) {
                        freedBytes += len
                        deletedFiles++
                    }
                }
            }
        }

        // 1. Developed preview renders & Lightbox thumbnails
        deleteAllFilesIn(File(app.filesDir, RENDERS_DIR))
        deleteAllFilesIn(File(app.filesDir, THUMBS_DIR))

        // 2. Decode proxy cache, export cache, and speculative pre-render payload
        val (proxyFreed, proxyDeleted) = ProxyDiskCache.clearAll(app)
        freedBytes += proxyFreed
        deletedFiles += proxyDeleted

        val (exportFreed, exportDeleted) = ExportCaches.of(app).clearAll()
        freedBytes += exportFreed
        deletedFiles += exportDeleted

        val prerenderDir = File(app.cacheDir, PRERENDER_DIR)
        val prerenderFilesBefore = prerenderDir.listFiles()?.filter { it.isFile }.orEmpty()
        val prerenderBytesBefore = prerenderFilesBefore.sumOf { it.length().coerceAtLeast(0L) }
        val prerenderCountBefore = prerenderFilesBefore.size
        RenderPayloads.of(app).discard()
        prerenderDir.listFiles()?.forEach { f ->
            if (f.isFile) runCatching { f.delete() }
        }
        val prerenderFilesAfter = prerenderDir.listFiles()?.filter { it.isFile }.orEmpty()
        val prerenderBytesAfter = prerenderFilesAfter.sumOf { it.length().coerceAtLeast(0L) }
        freedBytes += (prerenderBytesBefore - prerenderBytesAfter).coerceAtLeast(0L)
        deletedFiles += (prerenderCountBefore - prerenderFilesAfter.size).coerceAtLeast(0)

        // 3. Stale temp files in cacheDir root and private directories (NEVER touching valid originals/recipes)
        val now = System.currentTimeMillis()
        val activeJobs = com.spectrafilm.app.camera.CameraDevelopQueue.uiState.value.pendingCount > 0 ||
            ExportWorkRuntime.state.value is ExportRuntimeState.Running
        fun canDeleteTemp(f: File): Boolean =
            !activeJobs || now - f.lastModified() >= STALE_TEMP_AGE_MS

        app.cacheDir.listFiles()?.forEach { f ->
            if (f.isFile && (!isTempFileName(f.name) || canDeleteTemp(f))) {
                val len = f.length().coerceAtLeast(0L)
                if (f.delete()) {
                    freedBytes += len
                    deletedFiles++
                }
            }
        }
        val tempOnlyDirs = listOf(
            File(app.filesDir, GrainCameraController.CAPTURED_DIR),
            File(app.filesDir, ExternalPhotoImporter.IMPORTED_DIR),
            File(app.filesDir, SharedSourceCopies.DIR),
            File(app.filesDir, "recipes"),
        )
        for (dir in tempOnlyDirs) {
            dir.listFiles()?.forEach { f ->
                if (f.isFile && isTempFileName(f.name) && canDeleteTemp(f)) {
                    val len = f.length().coerceAtLeast(0L)
                    if (f.delete()) {
                        freedBytes += len
                        deletedFiles++
                    }
                }
            }
        }

        // 4. Clear in-memory Lightbox thumbnail cache & reset cached preview pointers on roll records
        //    so returning to Lightbox triggers clean non-destructive rebuild from originals + Sidecars.
        LightboxThumbCache.clearAll()
        CaptureFilmRoll.clearCachedPreviewPaths(app)
        _cacheRevision.value = _cacheRevision.value + 1L

        val after = inspectUsage(app)
        Diag.i("StorageManager clearPreviewCaches: deleted=$deletedFiles freed=${formatBytes(freedBytes)}")
        CacheClearResult(
            freedBytes = freedBytes,
            deletedFiles = deletedFiles,
            after = after,
        )
    }

    private fun cleanupTempAndOrphanCachesLocked(
        app: Context,
        staleTempAgeMs: Long,
    ): StorageMaintenanceReport {
        val now = System.currentTimeMillis()
        var removedTemp = 0
        var removedOrphanCache = 0
        var freedBytes = 0L

        fun sweepStaleTemps(dir: File) {
            dir.listFiles()?.forEach { f ->
                if (!f.isFile) return@forEach
                if (isTempFileName(f.name) && now - f.lastModified() >= staleTempAgeMs) {
                    val len = f.length().coerceAtLeast(0L)
                    if (f.delete()) {
                        removedTemp++
                        freedBytes += len
                    }
                }
            }
        }

        // Sweep stale temp files across cache & working directories (never valid originals/recipes).
        sweepStaleTemps(app.cacheDir)
        sweepStaleTemps(File(app.cacheDir, PROXY_CACHE_DIR))
        sweepStaleTemps(File(app.cacheDir, EXPORT_CACHE_DIR))
        sweepStaleTemps(File(app.cacheDir, PRERENDER_DIR))
        sweepStaleTemps(File(app.filesDir, RENDERS_DIR))
        sweepStaleTemps(File(app.filesDir, THUMBS_DIR))
        sweepStaleTemps(File(app.filesDir, GrainCameraController.CAPTURED_DIR))
        sweepStaleTemps(File(app.filesDir, ExternalPhotoImporter.IMPORTED_DIR))
        sweepStaleTemps(File(app.filesDir, "recipes"))

        // Sweep export-cache orphan `.bin` without metadata `.json`.
        val exportDir = File(app.cacheDir, EXPORT_CACHE_DIR)
        exportDir.listFiles()?.forEach { f ->
            if (f.isFile && f.name.endsWith(".bin")) {
                val meta = File(exportDir, f.name.removeSuffix(".bin") + ".json")
                if (!meta.isFile && now - f.lastModified() >= staleTempAgeMs) {
                    val len = f.length().coerceAtLeast(0L)
                    if (f.delete()) {
                        removedOrphanCache++
                        freedBytes += len
                    }
                }
            }
        }

        // Reconcile captured_renders & captured_thumbs against CaptureFilmRoll:
        // remove any preview/thumb whose record no longer exists or was superseded by a newer file.
        CaptureFilmRoll.ensureLoaded(app)
        val records = CaptureFilmRoll.records.value
        val activeRenderPaths = records.mapNotNull { it.renderedFilePath }.toHashSet()
        val activeThumbPaths = records.mapNotNull { it.thumbFilePath }.toHashSet()
        val activeIds = records.map { it.id }.toHashSet()

        val rendersDir = File(app.filesDir, RENDERS_DIR)
        rendersDir.listFiles()?.forEach { f ->
            if (!f.isFile || isTempFileName(f.name)) return@forEach
            val baseId = f.name.substringBeforeLast('.')
            val isReferenced = f.absolutePath in activeRenderPaths
            val belongsToActive = baseId in activeIds
            // Keep if referenced directly; remove if orphan (no record) or superseded old extension.
            if (!isReferenced && (!belongsToActive || activeRenderPaths.any { it.contains("/$baseId.") })) {
                if (now - f.lastModified() >= staleTempAgeMs || !belongsToActive) {
                    val len = f.length().coerceAtLeast(0L)
                    if (f.delete()) {
                        LightboxThumbCache.evict(f.absolutePath)
                        removedOrphanCache++
                        freedBytes += len
                    }
                }
            }
        }

        val thumbsDir = File(app.filesDir, THUMBS_DIR)
        thumbsDir.listFiles()?.forEach { f ->
            if (!f.isFile || isTempFileName(f.name)) return@forEach
            if (f.absolutePath !in activeThumbPaths) {
                val baseId = f.name.substringBefore('_')
                val belongsToActive = baseId in activeIds
                val isDeveloping = com.spectrafilm.app.camera.CameraDevelopQueue.isRecordActive(baseId)
                val recordHasThumb = belongsToActive && activeThumbPaths.any { it.contains("/${baseId}_") }
                if (isDeveloping) return@forEach
                if (belongsToActive && !recordHasThumb && now - f.lastModified() < staleTempAgeMs) {
                    return@forEach
                }
                val len = f.length().coerceAtLeast(0L)
                if (f.delete()) {
                    LightboxThumbCache.evict(f.absolutePath)
                    removedOrphanCache++
                    freedBytes += len
                }
            }
        }

        return StorageMaintenanceReport(
            removedTempFiles = removedTemp,
            removedOrphanCacheFiles = removedOrphanCache,
            evictedLruFiles = 0,
            freedBytes = freedBytes,
        )
    }

    /** Formats a byte count using SI units (1000-based, matching Android Settings storage display). */
    fun formatBytes(bytes: Long): String {
        val safe = bytes.coerceAtLeast(0L)
        return when {
            safe >= 1_000_000_000L -> String.format(Locale.US, "%.2f GB", safe / 1_000_000_000.0)
            safe >= 1_000_000L -> String.format(Locale.US, "%.1f MB", safe / 1_000_000.0)
            safe >= 1_000L -> String.format(Locale.US, "%.0f KB", safe / 1_000.0)
            else -> "$safe B"
        }
    }

    private data class LruCacheEntry(
        val files: List<File>,
        val bytes: Long,
        val lastAccessMs: Long,
        val evictFromMemory: Boolean,
    )
}
