/*
 * Spektrafilm for Android — captured film roll index & persistence. GPLv3.
 * Film modeling powered by spektrafilm.
 *
 * Tracks every photo captured by the in-app Grain camera (original RAW DNG or fallback JPEG
 * content:// URI, live developing stage, developed full-res JPEG cache, 512px thumbnail,
 * per-stage timing metrics, and normalization baseline). Persisted atomically to
 * `filesDir/lumi_film_roll.json` so both the camera review drawer and the Module 2 darkroom
 * lightbox read from one durable source of truth.
 */
package com.spectrafilm.app.camera

import android.content.Context
import com.spectrafilm.app.AtomicJsonStore
import com.spectrafilm.app.Diag
import com.spectrafilm.app.ProcessDispatchers
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

internal enum class DevelopStatus {
    DEVELOPING,
    READY,
    FAILED,
}

internal enum class PhotoOrigin {
    CAMERA,
    IMPORTED,
}

internal data class CapturedPhotoRecord(
    val id: String,
    val sourceUri: String,
    val sourceName: String,
    val isRaw: Boolean,
    val lensLabel: String,
    val equivFocalMm: Int,
    val capturedAtMs: Long,
    val status: DevelopStatus,
    val stageText: String = "",
    val renderedFilePath: String? = null,
    val thumbFilePath: String? = null,
    val galleryUri: String? = null,
    val captureMs: Long = 0L,
    val dngWriteMs: Long = 0L,
    val decodeMs: Long = 0L,
    val normMs: Long = 0L,
    val simMs: Long = 0L,
    val encodeMs: Long = 0L,
    val totalDevelopMs: Long = 0L,
    val autoWbTemp: Float = 0f,
    val autoWbTint: Float = 0f,
    val meteredEv: Float = 0f,
    val iso: Int? = null,
    val exposureNs: Long? = null,
    val engineTimingSummary: String = "",
    val errorMessage: String? = null,
    val origin: PhotoOrigin = PhotoOrigin.CAMERA,
    val sourceExtension: String = "",
    val progress: Float = if (status == DevelopStatus.READY) 1f else 0f,
    val filmDisplayName: String = com.spectrafilm.app.GrainDefaultLook.LOOK_DISPLAY_NAME,
    val revision: Long = 0L,
    /** Hash of active preset/baselineVersion/sidecar recipe + rotation used to render the thumbnail. */
    val renderConfigHash: String = "",
    /** Non-destructive film-gate aspect ratio ("4:3", "3:2", "1:1", "65:24"). */
    val aspectRatio: String = com.spectrafilm.app.GrainAspectRatio.DEFAULT_ID,
    /** Authentic camera model (e.g. "ILCE-7M4" for external RAWs), empty for legacy records. */
    val cameraModel: String = "",
    /** Authentic lens model when available from EXIF/LibRaw. */
    val lensModel: String = "",
)

internal object CaptureFilmRoll {
    private const val STORE_FILE = "lumi_film_roll.json"
    private const val MAX_STORE_BYTES = 2 * 1024 * 1024

    private val lock = Any()
    @Volatile private var loaded = false
    private val persistScope = CoroutineScope(SupervisorJob() + ProcessDispatchers.io)
    private val persistChannel = Channel<Context>(Channel.CONFLATED)
    private val persistWorkerStarted = AtomicBoolean(false)

    private val _records = MutableStateFlow<List<CapturedPhotoRecord>>(emptyList())
    val records: StateFlow<List<CapturedPhotoRecord>> = _records.asStateFlow()

    fun ensureLoaded(context: Context) {
        if (loaded) return
        synchronized(lock) {
            if (loaded) return
            val file = storeFile(context)
            val list = runCatching {
                if (!file.isFile) emptyList()
                else decode(AtomicJsonStore.readUtf8(file, MAX_STORE_BYTES))
            }.onFailure {
                Diag.w("CaptureFilmRoll load failed: ${it.message}")
            }.getOrDefault(emptyList())
            // Any item stuck in DEVELOPING across process death is marked FAILED so UI doesn't spin forever.
            val cleaned = list.map { rec ->
                if (rec.status == DevelopStatus.DEVELOPING) {
                    rec.copy(
                        status = DevelopStatus.FAILED,
                        stageText = "",
                        progress = 0f,
                        errorMessage = "显影被中断，点击重试或进入编辑页重新打开原片",
                    )
                } else rec
            }
            _records.value = cleaned
            loaded = true
        }
    }

    /**
     * All external content:// URIs currently tracked by the Lightbox film roll so
     * [com.spectrafilm.app.SourceAccessCoordinator] does not revoke their persisted SAF grants.
     */
    fun retainedUris(context: Context): Set<String> {
        ensureLoaded(context)
        return _records.value.mapTo(HashSet()) { it.sourceUri }
    }

    fun findBySourceUri(context: Context, sourceUri: String): CapturedPhotoRecord? {
        ensureLoaded(context)
        return _records.value.firstOrNull { it.sourceUri == sourceUri }
    }

    /**
     * Chronological 1-based film-roll sequence number for [id] (1 = oldest shot on the roll),
     * or null when not tracked in the Lightbox. Never fabricates a frame number.
     */
    fun frameNumberForId(context: Context, id: String?): Int? {
        if (id.isNullOrBlank()) return null
        ensureLoaded(context)
        val list = _records.value
        val idx = list.indexOfFirst { it.id == id }
        return if (idx >= 0) list.size - idx else null
    }

    /**
     * Chronological 1-based film-roll sequence number for [sourceUri], or null when not tracked
     * in the Lightbox. Never fabricates a frame number.
     */
    fun frameNumberForSourceUri(context: Context, sourceUri: String?): Int? {
        if (sourceUri.isNullOrBlank()) return null
        ensureLoaded(context)
        val list = _records.value
        val idx = list.indexOfFirst { it.sourceUri == sourceUri }
        return if (idx >= 0) list.size - idx else null
    }

    fun upsert(context: Context, record: CapturedPhotoRecord) {
        ensureLoaded(context)
        synchronized(lock) {
            val cur = _records.value.toMutableList()
            val idx = cur.indexOfFirst { it.id == record.id }
            if (idx >= 0) cur[idx] = record else cur.add(0, record)
            _records.value = cur.sortedByDescending { it.capturedAtMs }
        }
        schedulePersist(context)
    }

    fun updateById(
        context: Context,
        id: String,
        transform: (CapturedPhotoRecord) -> CapturedPhotoRecord,
    ) {
        ensureLoaded(context)
        synchronized(lock) {
            val cur = _records.value
            val idx = cur.indexOfFirst { it.id == id }
            if (idx < 0) return
            _records.value = cur.toMutableList().apply { this[idx] = transform(this[idx]) }
        }
        schedulePersist(context)
    }

    /**
     * Removes a record from the Lightbox and permanently cleans up all associated app-owned
     * files (render/thumb caches, Sidecar recipe, and app-private camera/imported original),
     * preventing orphan DNG/JPG buildup on disk. Never deletes external user files referenced
     * by SAF URIs.
     */
    fun removeById(context: Context, id: String): CapturedPhotoRecord? =
        deletePermanentlyByIds(context, listOf(id)).firstOrNull()

    /**
     * Clears cached preview/thumbnail file pointers on all records without touching any original
     * negative, Sidecar recipe, or film roll entry. Bumps [CapturedPhotoRecord.revision] so UI
     * observers drop stale references and rebuild thumbnails lazily from originals + Sidecars.
     */
    fun clearCachedPreviewPaths(context: Context) {
        val app = context.applicationContext
        ensureLoaded(app)
        synchronized(lock) {
            val cur = _records.value
            if (cur.isEmpty()) return
            _records.value = cur.map { rec ->
                if (rec.renderedFilePath != null || rec.thumbFilePath != null) {
                    rec.copy(
                        renderedFilePath = null,
                        thumbFilePath = null,
                        revision = rec.revision + 1L,
                    )
                } else {
                    rec
                }
            }
        }
        schedulePersist(app)
    }

    /**
     * Permanently deletes all records matching [ids] from the Lightbox, cleaning up:
     *   1. Rendered full-res preview cache (`filesDir/captured_renders/<id>.jpg`)
     *   2. All cached thumbnails (in-memory LRU + `filesDir/captured_thumbs/<id>*_thumb.jpg`)
     *   3. Non-destructive Sidecar JSON (`filesDir/recipes/<sha256>.json`)
     *   4. Original negative files for app-owned camera captures (`filesDir/captured/`) and
     *      private imported copies (`filesDir/lumi_imported/`), plus `file://` paths when unused.
     * Persists the film-roll index atomically once for the whole batch.
     */
    fun deletePermanentlyByIds(context: Context, ids: Collection<String>): List<CapturedPhotoRecord> {
        if (ids.isEmpty()) return emptyList()
        val app = context.applicationContext
        ensureLoaded(app)
        val idSet = ids.toHashSet()
        val removed = ArrayList<CapturedPhotoRecord>(idSet.size)
        val updated = synchronized(lock) {
            val cur = _records.value
            val kept = ArrayList<CapturedPhotoRecord>(cur.size)
            for (rec in cur) {
                if (rec.id in idSet) removed.add(rec) else kept.add(rec)
            }
            if (removed.isEmpty()) return emptyList()
            _records.value = kept
            kept
        }
        schedulePersist(app)
        val stillTrackedUris = updated.mapTo(HashSet()) { it.sourceUri }
        val rendersDir = File(app.filesDir, "captured_renders")
        val thumbsDir = File(app.filesDir, "captured_thumbs")
        val capturedDir = File(app.filesDir, GrainCameraController.CAPTURED_DIR)

        for (rec in removed) {
            // 1. Evict memory thumbnail cache & delete disk preview/thumbnails (including old hashes).
            com.spectrafilm.app.lightbox.LightboxThumbCache.evict(rec.thumbFilePath)
            com.spectrafilm.app.lightbox.LightboxThumbCache.evict(rec.renderedFilePath)
            rec.renderedFilePath?.let { path -> runCatching { File(path).delete() } }
            runCatching { File(rendersDir, "${rec.id}.jpg").takeIf { it.isFile }?.delete() }
            runCatching { File(rendersDir, "${rec.id}.webp").takeIf { it.isFile }?.delete() }
            rec.thumbFilePath?.let { path -> runCatching { File(path).delete() } }
            runCatching {
                val prefix = "${rec.id}_"
                thumbsDir.listFiles()?.forEach { f ->
                    if (f.isFile &&
                        f.name.startsWith(prefix) &&
                        (f.name.endsWith("_thumb.jpg") || f.name.endsWith("_thumb.webp"))
                    ) {
                        runCatching { f.delete() }
                    }
                }
            }

            // 2. Clean up Sidecar JSON & original negative file only if no remaining entry shares the URI.
            if (rec.sourceUri !in stillTrackedUris) {
                val parsedUri = runCatching { android.net.Uri.parse(rec.sourceUri) }.getOrNull()
                if (parsedUri != null) {
                    val recipeKey = com.spectrafilm.app.Recipes.keyFor(parsedUri)
                    runCatching { com.spectrafilm.app.Recipes.delete(app, recipeKey) }
                }
                when {
                    GrainCameraController.isCapturedCopy(app, rec.sourceUri) -> {
                        val fileName = parsedUri?.lastPathSegment
                        if (!fileName.isNullOrBlank()) {
                            runCatching { File(capturedDir, fileName).delete() }
                        }
                    }
                    com.spectrafilm.app.lightbox.ExternalPhotoImporter.isImportedCopy(app, rec.sourceUri) -> {
                        com.spectrafilm.app.lightbox.ExternalPhotoImporter.deleteOwnedCopyIfUnused(
                            context = app,
                            uri = rec.sourceUri,
                            stillTrackedUris = stillTrackedUris,
                        )
                    }
                    rec.sourceUri.startsWith("file://") -> {
                        val filePath = parsedUri?.path
                        if (!filePath.isNullOrBlank()) {
                            runCatching { File(filePath).delete() }
                        }
                    }
                    parsedUri != null && parsedUri.scheme.equals("content", ignoreCase = true) -> {
                        runCatching {
                            app.contentResolver.releasePersistableUriPermission(
                                parsedUri,
                                android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION,
                            )
                        }
                    }
                }
            }
        }
        return removed
    }

    /** Test hook to reset singleton in-memory cache between Robolectric test cases. */
    internal fun resetInMemoryForTest() {
        synchronized(lock) {
            loaded = false
            _records.value = emptyList()
        }
    }

    private fun storeFile(context: Context): File =
        File(context.applicationContext.filesDir, STORE_FILE)

    private fun schedulePersist(context: Context) {
        val app = context.applicationContext
        if (persistWorkerStarted.compareAndSet(false, true)) {
            persistScope.launch {
                for (ctx in persistChannel) {
                    val latest = synchronized(lock) { _records.value }
                    persistNow(ctx, latest)
                }
            }
        }
        persistChannel.trySend(app)
    }

    private fun persistNow(context: Context, list: List<CapturedPhotoRecord>) {
        val file = storeFile(context)
        runCatching {
            AtomicJsonStore.withPathLock(file) {
                AtomicJsonStore.writeUtf8(file, encode(list), MAX_STORE_BYTES)
            }
        }.onFailure {
            Diag.w("CaptureFilmRoll save failed: ${it.message}")
        }
    }

    internal fun encode(list: List<CapturedPhotoRecord>): String = JSONObject()
        .put("version", 3)
        .put(
            "items",
            JSONArray().apply {
                for (r in list) {
                    put(
                        JSONObject()
                            .put("id", r.id)
                            .put("sourceUri", r.sourceUri)
                            .put("sourceName", r.sourceName)
                            .put("isRaw", r.isRaw)
                            .put("lensLabel", r.lensLabel)
                            .put("equivFocalMm", r.equivFocalMm)
                            .put("capturedAtMs", r.capturedAtMs)
                            .put("status", r.status.name)
                            .put("stageText", r.stageText)
                            .putOpt("renderedFilePath", r.renderedFilePath)
                            .putOpt("thumbFilePath", r.thumbFilePath)
                            .putOpt("galleryUri", r.galleryUri)
                            .put("captureMs", r.captureMs)
                            .put("dngWriteMs", r.dngWriteMs)
                            .put("decodeMs", r.decodeMs)
                            .put("normMs", r.normMs)
                            .put("simMs", r.simMs)
                            .put("encodeMs", r.encodeMs)
                            .put("totalDevelopMs", r.totalDevelopMs)
                            .put("autoWbTemp", r.autoWbTemp.toDouble())
                            .put("autoWbTint", r.autoWbTint.toDouble())
                            .put("meteredEv", r.meteredEv.toDouble())
                            .putOpt("iso", r.iso)
                            .putOpt("exposureNs", r.exposureNs)
                            .put("engineTimingSummary", r.engineTimingSummary)
                            .putOpt("errorMessage", r.errorMessage)
                            .put("origin", r.origin.name)
                            .put("sourceExtension", r.sourceExtension)
                            .put("progress", r.progress.toDouble())
                            .put("filmDisplayName", r.filmDisplayName)
                            .put("revision", r.revision)
                            .put("renderConfigHash", r.renderConfigHash)
                            .put("aspectRatio", com.spectrafilm.app.GrainAspectRatio.sanitize(r.aspectRatio))
                            .put("cameraModel", r.cameraModel)
                            .put("lensModel", r.lensModel),
                    )
                }
            },
        ).toString()

    internal fun decode(text: String): List<CapturedPhotoRecord> {
        val root = AtomicJsonStore.parseObject(text)
        val arr = root.optJSONArray("items") ?: return emptyList()
        return (0 until arr.length()).mapNotNull { i ->
            val o = arr.optJSONObject(i) ?: return@mapNotNull null
            val id = o.optString("id").takeIf { it.isNotBlank() } ?: return@mapNotNull null
            val uri = o.optString("sourceUri").takeIf { it.startsWith("content://") } ?: return@mapNotNull null
            val status = runCatching { DevelopStatus.valueOf(o.optString("status")) }
                .getOrDefault(DevelopStatus.READY)
            val isRaw = o.optBoolean("isRaw", true)
            val sourceName = o.optString("sourceName", "$id.dng")
            val inferredExt = sourceName.substringAfterLast('.', missingDelimiterValue = "")
                .uppercase(java.util.Locale.ROOT)
                .take(8)
            CapturedPhotoRecord(
                id = id,
                sourceUri = uri,
                sourceName = sourceName,
                isRaw = isRaw,
                lensLabel = o.optString("lensLabel", "1x"),
                equivFocalMm = o.optInt("equivFocalMm", 0),
                capturedAtMs = o.optLong("capturedAtMs", 0L),
                status = status,
                stageText = o.optString("stageText", ""),
                renderedFilePath = o.optString("renderedFilePath").takeIf { it.isNotEmpty() },
                thumbFilePath = o.optString("thumbFilePath").takeIf { it.isNotEmpty() },
                galleryUri = o.optString("galleryUri").takeIf { it.isNotEmpty() },
                captureMs = o.optLong("captureMs", 0L),
                dngWriteMs = o.optLong("dngWriteMs", 0L),
                decodeMs = o.optLong("decodeMs", 0L),
                normMs = o.optLong("normMs", 0L),
                simMs = o.optLong("simMs", 0L),
                encodeMs = o.optLong("encodeMs", 0L),
                totalDevelopMs = o.optLong("totalDevelopMs", 0L),
                autoWbTemp = o.optDouble("autoWbTemp", 0.0).toFloat(),
                autoWbTint = o.optDouble("autoWbTint", 0.0).toFloat(),
                meteredEv = o.optDouble("meteredEv", 0.0).toFloat(),
                iso = if (o.has("iso") && !o.isNull("iso")) o.optInt("iso") else null,
                exposureNs = if (o.has("exposureNs") && !o.isNull("exposureNs")) o.optLong("exposureNs") else null,
                engineTimingSummary = o.optString("engineTimingSummary", ""),
                errorMessage = o.optString("errorMessage").takeIf { it.isNotEmpty() },
                origin = runCatching { PhotoOrigin.valueOf(o.optString("origin")) }
                    .getOrDefault(PhotoOrigin.CAMERA),
                sourceExtension = o.optString("sourceExtension", "").ifEmpty { inferredExt },
                progress = o.optDouble("progress", if (status == DevelopStatus.READY) 1.0 else 0.0)
                    .toFloat().coerceIn(0f, 1f),
                filmDisplayName = com.spectrafilm.app.GrainFilmLibrary.normalizeDisplayName(
                    o.optString("filmDisplayName", ""),
                ).ifEmpty { com.spectrafilm.app.GrainDefaultLook.LOOK_DISPLAY_NAME },
                revision = o.optLong("revision", 0L),
                renderConfigHash = o.optString("renderConfigHash", ""),
                aspectRatio = com.spectrafilm.app.GrainAspectRatio.sanitize(
                    o.optString("aspectRatio", com.spectrafilm.app.GrainAspectRatio.DEFAULT_ID),
                ),
                cameraModel = o.optString("cameraModel", ""),
                lensModel = o.optString("lensModel", ""),
            )
        }
    }
}
