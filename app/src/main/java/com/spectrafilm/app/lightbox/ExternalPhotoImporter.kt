/*
 * Spektrafilm for Android — external photo & RAW importer for the darkroom Lightbox. GPLv3.
 * Film modeling powered by spektrafilm.
 *
 * Accepts URIs returned by the system Photo Picker (PickMultipleVisualMedia / ACTION_PICK_IMAGES)
 * or the document picker fallback (ACTION_OPEN_DOCUMENT with wildcard MIME, supporting
 * camera RAW formats such as DNG, ARW, CR2, CR3, NEF, RAF, RW2, etc. without hardcoding suffixes).
 * Enforces an explicit batch cap ([ExternalPhotoImporter.MAX_BATCH_IMPORT_COUNT]), two-tier
 * deduplication (intra-batch + Lightbox film-roll), cancellable chunked copying with durable read
 * access fallback, live per-item progress reporting, and feeds every accepted frame into
 * [CameraDevelopQueue] for Auto-WB/AE normalization + Vulkan film developing + sidecar persistence.
 */
package com.spectrafilm.app.lightbox

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.webkit.MimeTypeMap
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.FileProvider
import com.spectrafilm.app.Diag
import com.spectrafilm.app.ExternalShareHandler
import com.spectrafilm.app.ImageShare
import com.spectrafilm.app.ImportedBatch
import com.spectrafilm.app.R
import com.spectrafilm.app.SharedSourceCopies
import com.spectrafilm.app.SourceFileKind
import com.spectrafilm.app.appContainer
import com.spectrafilm.app.camera.CameraDevelopQueue
import com.spectrafilm.app.camera.CaptureFilmRoll
import com.spectrafilm.app.camera.CapturedPhotoRecord
import com.spectrafilm.app.camera.DevelopStatus
import com.spectrafilm.app.detectSourceKind
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger

internal sealed interface ExternalImportClassification {
    data class Accepted(val isRaw: Boolean, val extension: String) : ExternalImportClassification
    data class Rejected(val reasonZh: String) : ExternalImportClassification
}

internal sealed interface ExternalImportItemOutcome {
    data object Enqueued : ExternalImportItemOutcome
    data object Duplicate : ExternalImportItemOutcome
    data class Rejected(val reasonZh: String) : ExternalImportItemOutcome
}

internal data class PreparedImportBatch<T>(
    val items: List<T>,
    val batchDuplicateCount: Int,
    val truncatedCount: Int,
)

internal data class ExternalImportProgress(
    val total: Int,
    /** 1-based index of the item currently being inspected or copied ("正在导入 X / N"). */
    val currentIndex: Int,
    val enqueuedCount: Int,
    val duplicateCount: Int,
    val rejectedCount: Int,
    val currentName: String,
    val stageLabel: String,
    val finished: Boolean = false,
    val cancelled: Boolean = false,
) {
    val completedCount: Int
        get() = enqueuedCount + duplicateCount + rejectedCount

    val fraction: Float
        get() = if (total <= 0) 0f else (completedCount.toFloat() / total).coerceIn(0f, 1f)
}

internal data class ImportBatchSummary(
    val enqueuedCount: Int,
    val duplicateCount: Int,
    val rejectedReasons: List<String>,
    val truncatedCount: Int = 0,
    val cancelled: Boolean = false,
) {
    /** Concise Chinese feedback banner/snackbar text for the user. */
    fun toUserMessage(): String? {
        if (cancelled) {
            return if (enqueuedCount > 0) {
                "已取消导入，已保留 $enqueuedCount 张照片在后台显影"
            } else {
                "已取消导入"
            }
        }
        if (enqueuedCount == 0 && duplicateCount == 0 && rejectedReasons.isEmpty() && truncatedCount == 0) {
            return null
        }
        val parts = ArrayList<String>(4)
        if (enqueuedCount > 0) {
            parts.add("已导入 $enqueuedCount 张照片，正在后台显影")
        }
        if (duplicateCount > 0) {
            parts.add("$duplicateCount 张已在观片台中")
        }
        if (truncatedCount > 0) {
            parts.add("单次最多导入 ${ExternalPhotoImporter.MAX_BATCH_IMPORT_COUNT} 张，已跳过超出上限的 $truncatedCount 张")
        }
        if (rejectedReasons.isNotEmpty()) {
            if (enqueuedCount == 0 && duplicateCount == 0 && truncatedCount == 0 && rejectedReasons.size == 1) {
                return rejectedReasons.first()
            }
            parts.add("${rejectedReasons.size} 个文件无法导入：${rejectedReasons.first()}")
        }
        return parts.joinToString(" · ")
    }
}

/**
 * Pure, JVM-testable serial batch importer runner with deduplication, explicit cap,
 * live progress updates, per-item fault isolation, and cooperative cancellation.
 */
internal suspend fun <T> executeSerialImportBatch(
    rawItems: List<T>,
    maxCount: Int = ExternalPhotoImporter.MAX_BATCH_IMPORT_COUNT,
    labelOf: (T) -> String = { it.toString() },
    onProgress: (ExternalImportProgress) -> Unit = {},
    importOne: suspend (
        item: T,
        index: Int,
        total: Int,
        reportStage: (name: String, stage: String) -> Unit,
    ) -> ExternalImportItemOutcome,
): ImportBatchSummary {
    val prepared = ExternalPhotoImporter.prepareBatch(rawItems, maxCount)
    val total = prepared.items.size
    if (total == 0) {
        return ImportBatchSummary(
            enqueuedCount = 0,
            duplicateCount = 0,
            rejectedReasons = emptyList(),
            truncatedCount = 0,
            cancelled = false,
        )
    }

    var enqueued = 0
    var duplicates = 0
    val rejected = ArrayList<String>()

    try {
        for ((index, item) in prepared.items.withIndex()) {
            currentCoroutineContext().ensureActive()
            val initialLabel = labelOf(item)
            val reportStage: (String, String) -> Unit = { name, stage ->
                onProgress(
                    ExternalImportProgress(
                        total = total,
                        currentIndex = index + 1,
                        enqueuedCount = enqueued,
                        duplicateCount = duplicates,
                        rejectedCount = rejected.size,
                        currentName = name,
                        stageLabel = stage,
                        finished = false,
                        cancelled = false,
                    ),
                )
            }
            reportStage(initialLabel, "正在校验文件…")

            val outcome = try {
                importOne(item, index, total, reportStage)
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (err: Throwable) {
                runCatching {
                    Diag.w("ExternalPhotoImporter item ${index + 1}/$total failed: ${err.message}")
                }
                ExternalImportItemOutcome.Rejected("导入文件失败（$initialLabel）")
            }

            when (outcome) {
                ExternalImportItemOutcome.Enqueued -> enqueued++
                ExternalImportItemOutcome.Duplicate -> duplicates++
                is ExternalImportItemOutcome.Rejected -> rejected.add(outcome.reasonZh)
            }
        }
    } catch (cancel: CancellationException) {
        onProgress(
            ExternalImportProgress(
                total = total,
                currentIndex = (enqueued + duplicates + rejected.size).coerceIn(1, total),
                enqueuedCount = enqueued,
                duplicateCount = duplicates,
                rejectedCount = rejected.size,
                currentName = "",
                stageLabel = "已取消导入",
                finished = true,
                cancelled = true,
            ),
        )
        return ImportBatchSummary(
            enqueuedCount = enqueued,
            duplicateCount = duplicates,
            rejectedReasons = rejected,
            truncatedCount = prepared.truncatedCount,
            cancelled = true,
        )
    }

    onProgress(
        ExternalImportProgress(
            total = total,
            currentIndex = total,
            enqueuedCount = enqueued,
            duplicateCount = duplicates,
            rejectedCount = rejected.size,
            currentName = "",
            stageLabel = "导入完成",
            finished = true,
            cancelled = false,
        ),
    )
    return ImportBatchSummary(
        enqueuedCount = enqueued,
        duplicateCount = duplicates,
        rejectedReasons = rejected,
        truncatedCount = prepared.truncatedCount,
        cancelled = false,
    )
}

internal enum class ExternalImportStart { STARTED, BUSY, EMPTY }

internal data class ExternalImportSessionResult(
    val id: Long,
    val summary: ImportBatchSummary,
)

/**
 * Process-owned single-flight coordinator for Lightbox batch imports.
 * Keeps copy/inspection work alive across transient configuration changes, exposes live
 * [progress] for the modal darkroom progress dialog, and supports cooperative cancellation
 * without freezing the UI thread.
 */
internal object ExternalImportController {
    private val _progress = MutableStateFlow<ExternalImportProgress?>(null)
    val progress: StateFlow<ExternalImportProgress?> = _progress.asStateFlow()

    private val _completedResult = MutableStateFlow<ExternalImportSessionResult?>(null)
    val completedResult: StateFlow<ExternalImportSessionResult?> = _completedResult.asStateFlow()

    private val lock = Any()
    private val runSeq = AtomicInteger(0)
    @Volatile private var activeJob: Job? = null

    fun start(
        context: Context,
        uris: List<Uri>,
        maxCount: Int = ExternalPhotoImporter.MAX_BATCH_IMPORT_COUNT,
    ): ExternalImportStart {
        if (uris.isEmpty()) return ExternalImportStart.EMPTY
        val app = context.applicationContext
        val container = app.appContainer
        synchronized(lock) {
            if (activeJob?.isActive == true) return ExternalImportStart.BUSY
            val runId = runSeq.incrementAndGet().toLong()
            val prepared = ExternalPhotoImporter.prepareBatch(uris, maxCount)
            val initialTotal = prepared.items.size
            if (initialTotal == 0) return ExternalImportStart.EMPTY
            _progress.value = ExternalImportProgress(
                total = initialTotal,
                currentIndex = 1,
                enqueuedCount = 0,
                duplicateCount = 0,
                rejectedCount = 0,
                currentName = "",
                stageLabel = "正在准备导入…",
                finished = false,
                cancelled = false,
            )
            val job = container.processScope.launch(container.dispatchers.io) {
                try {
                    val summary = ExternalPhotoImporter.importUris(
                        context = app,
                        uris = uris,
                        maxCount = maxCount,
                        onProgress = { snap -> _progress.value = snap },
                    )
                    _completedResult.value = ExternalImportSessionResult(id = runId, summary = summary)
                } finally {
                    synchronized(lock) {
                        if (activeJob == coroutineContext[Job]) {
                            activeJob = null
                        }
                    }
                    // Ensure dialog never lingers if an unexpected error bypassed onProgress.
                    val cur = _progress.value
                    if (cur != null && !cur.finished) {
                        _progress.value = cur.copy(finished = true)
                    }
                }
            }
            activeJob = job
            return ExternalImportStart.STARTED
        }
    }

    fun cancel() {
        synchronized(lock) {
            activeJob?.cancel()
        }
    }

    fun acknowledgeFinished(resultId: Long? = null) {
        if (resultId == null || _completedResult.value?.id == resultId) {
            _completedResult.value = null
        }
        if (_progress.value?.finished == true) {
            _progress.value = null
        }
    }
}

internal object ExternalPhotoImporter {
    const val IMPORTED_DIR = "lumi_imported"

    /** Explicit single-batch upper bound shared by Photo Picker and ACTION_OPEN_DOCUMENT fallback. */
    const val MAX_BATCH_IMPORT_COUNT = 30

    private const val COPY_BUFFER_BYTES = 64 * 1024
    private const val PARTIAL_SUFFIX = ".partial-"

    private val seq = AtomicInteger(0)

    /**
     * Clearly non-image extensions blocked up-front when the user picks with wildcard MIME.
     * Camera RAW extensions (DNG, ARW, CR2, CR3, NEF, NRW, RAF, ORF, RW2, PEF, RWL, 3FR,
     * IIQ, SRW, X3F, etc.) and extension-less SAF URIs are NEVER listed here and flow freely
     * through [detectSourceKind] -> LibRaw.
     */
    private val NON_IMAGE_EXTENSIONS = setOf(
        "pdf", "txt", "md", "rtf", "log", "csv", "tsv", "json", "xml", "yaml", "yml",
        "html", "htm", "css", "js", "kt", "java", "py", "c", "cpp", "h",
        "doc", "docx", "xls", "xlsx", "ppt", "pptx", "odt", "ods", "odp", "pages", "numbers", "key",
        "zip", "rar", "7z", "tar", "gz", "bz2", "xz", "apk", "aab", "exe", "dmg", "iso",
        "mp3", "wav", "flac", "aac", "m4a", "ogg", "opus", "wma", "mid", "midi",
        "ttf", "otf", "woff", "woff2", "db", "sqlite", "cube", "lut", "xmp",
    )

    private val NON_IMAGE_MIME_PREFIXES = listOf("text/", "audio/", "font/")
    private val NON_IMAGE_EXACT_MIMES = setOf(
        "application/pdf",
        "application/zip",
        "application/x-zip-compressed",
        "application/x-rar-compressed",
        "application/x-7z-compressed",
        "application/gzip",
        "application/json",
        "application/xml",
        "application/javascript",
        "application/vnd.android.package-archive",
        "application/msword",
        "application/vnd.ms-excel",
        "application/vnd.ms-powerpoint",
    )

    /** True when [uri] is a private working copy managed by [ExternalPhotoImporter]. */
    fun isImportedCopy(context: Context, uri: String): Boolean =
        uri.startsWith("content://${SharedSourceCopies.authority(context)}/lumi_imported/")

    /**
     * Pure JVM-testable resolver for `PickMultipleVisualMedia(maxItems)` limit.
     * Clamps [configuredMax] against the device's `MediaStore.getPickImagesMaxLimit()` while
     * maintaining the contract's `>= 2` lower bound.
     */
    internal fun resolvePhotoPickerMaxItems(
        systemMaxLimit: Int?,
        configuredMax: Int = MAX_BATCH_IMPORT_COUNT,
    ): Int {
        val safeConfigured = configuredMax.coerceAtLeast(2)
        if (systemMaxLimit == null || systemMaxLimit < 2) return safeConfigured
        return minOf(safeConfigured, systemMaxLimit).coerceAtLeast(2)
    }

    /** Queries the system Photo Picker max limit safely across Android versions & OEM ROMs. */
    fun resolveSystemPhotoPickerMaxItems(
        context: Context,
        configuredMax: Int = MAX_BATCH_IMPORT_COUNT,
    ): Int {
        val systemMax = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            runCatching { MediaStore.getPickImagesMaxLimit() }.getOrNull()
        } else {
            null
        }
        return resolvePhotoPickerMaxItems(systemMax, configuredMax)
    }

    /**
     * Returns true when the device exposes the system Photo Picker (`ACTION_PICK_IMAGES` /
     * AndroidX `PickVisualMedia`). Callers fall back to `ACTION_OPEN_DOCUMENT` when false or
     * when launching the Photo Picker fails.
     */
    fun isSystemPhotoPickerAvailable(context: Context): Boolean =
        runCatching {
            ActivityResultContracts.PickVisualMedia.isPhotoPickerAvailable(context)
        }.getOrDefault(false)

    /**
     * Deduplicates [rawItems] preserving first-seen order and enforces [maxCount].
     */
    internal fun <T> prepareBatch(
        rawItems: List<T>,
        maxCount: Int = MAX_BATCH_IMPORT_COUNT,
    ): PreparedImportBatch<T> {
        val limit = maxCount.coerceAtLeast(1)
        val distinct = rawItems.distinct()
        val batchDuplicates = rawItems.size - distinct.size
        val accepted = if (distinct.size > limit) distinct.take(limit) else distinct
        val truncated = (distinct.size - accepted.size).coerceAtLeast(0)
        return PreparedImportBatch(
            items = accepted,
            batchDuplicateCount = batchDuplicates,
            truncatedCount = truncated,
        )
    }

    /**
     * Pure JVM-testable file classification using [detectSourceKind] (SourceDetect.kt).
     * Never whitelists RAW suffixes; only rejects videos, .mcraw, empty files, and positively
     * non-image documents so every LibRaw-supported format passes through.
     */
    internal fun classifyExternalImport(
        displayName: String,
        mimeType: String?,
        sizeBytes: Long?,
    ): ExternalImportClassification {
        val cleanName = displayName.substringAfterLast('/').ifBlank { "未命名文件" }
        if (sizeBytes != null && sizeBytes == 0L) {
            return ExternalImportClassification.Rejected("文件为空或已损坏（$cleanName）")
        }

        val kind = detectSourceKind(cleanName, mimeType)
        when (kind) {
            SourceFileKind.VIDEO ->
                return ExternalImportClassification.Rejected("暂不支持导入视频文件（$cleanName），请选择照片或 RAW 底片")
            SourceFileKind.MCRAW ->
                return ExternalImportClassification.Rejected("暂不支持 .mcraw RAW 视频格式（$cleanName）")
            SourceFileKind.PHOTO, SourceFileKind.RAW -> Unit
        }

        val ext = cleanName.substringAfterLast('.', missingDelimiterValue = "")
            .lowercase(Locale.ROOT)
        val mime = mimeType?.lowercase(Locale.ROOT)

        if (ext in NON_IMAGE_EXTENSIONS) {
            return ExternalImportClassification.Rejected("不支持的文件格式 .$ext（$cleanName）")
        }
        if (mime != null) {
            val blockedMime = NON_IMAGE_MIME_PREFIXES.any { mime.startsWith(it) } ||
                mime in NON_IMAGE_EXACT_MIMES ||
                mime.startsWith("application/vnd.openxmlformats-") ||
                mime.startsWith("application/vnd.oasis.opendocument.")
            if (blockedMime) {
                return ExternalImportClassification.Rejected("不支持此文件类型（$cleanName）")
            }
        }

        val isRaw = kind == SourceFileKind.RAW
        val resolvedExt = ext.ifEmpty {
            if (isRaw) "RAW" else (mime?.substringAfter('/')?.uppercase(Locale.ROOT) ?: "JPG")
        }.uppercase(Locale.ROOT).take(8)
        return ExternalImportClassification.Accepted(isRaw = isRaw, extension = resolvedExt)
    }

    /**
     * Import one or many external URIs selected via system Photo Picker or `ACTION_OPEN_DOCUMENT`.
     * Runs file inspection, deduplication, SAF grant persistence / cancellable private copy
     * fallback off the main thread, reports progress via [onProgress], and enqueues every valid
     * photo into [CameraDevelopQueue].
     */
    suspend fun importUris(
        context: Context,
        uris: List<Uri>,
        maxCount: Int = MAX_BATCH_IMPORT_COUNT,
        onProgress: (ExternalImportProgress) -> Unit = {},
    ): ImportBatchSummary =
        withContext(Dispatchers.IO) {
            val app = context.applicationContext
            CaptureFilmRoll.ensureLoaded(app)
            val baseTimeMs = System.currentTimeMillis()

            val summary = executeSerialImportBatch(
                rawItems = uris,
                maxCount = maxCount,
                labelOf = { uri ->
                    uri.lastPathSegment?.substringAfterLast('/')?.ifBlank { null } ?: "照片"
                },
                onProgress = onProgress,
            ) { uri, index, total, reportStage ->
                if (!uri.scheme.equals("content", ignoreCase = true)) {
                    return@executeSerialImportBatch ExternalImportItemOutcome.Rejected(
                        "不支持的文件来源，请从系统相册或文件选择器导入",
                    )
                }

                val meta = queryMetadata(app, uri)
                reportStage(meta.displayName, "正在校验文件…")

                val classification = classifyExternalImport(
                    displayName = meta.displayName,
                    mimeType = meta.mimeType,
                    sizeBytes = meta.sizeBytes,
                )
                if (classification is ExternalImportClassification.Rejected) {
                    return@executeSerialImportBatch ExternalImportItemOutcome.Rejected(classification.reasonZh)
                }
                val accepted = classification as ExternalImportClassification.Accepted

                // Fast duplicate check before reading/copying: match either original URI or the
                // deterministic private-copy URI from an earlier Photo Picker import.
                val existingByOrigin = CaptureFilmRoll.findBySourceUri(app, uri.toString())
                if (existingByOrigin != null && existingByOrigin.status != DevelopStatus.FAILED) {
                    return@executeSerialImportBatch ExternalImportItemOutcome.Duplicate
                }
                val predictedCopy = predictedCopyTarget(app, uri, meta.displayName, meta.mimeType)
                if (predictedCopy != null && predictedCopy.first.isFile && predictedCopy.first.length() > 0L) {
                    val existingByCopy = CaptureFilmRoll.findBySourceUri(app, predictedCopy.second.toString())
                    if (existingByCopy != null && existingByCopy.status != DevelopStatus.FAILED) {
                        return@executeSerialImportBatch ExternalImportItemOutcome.Duplicate
                    }
                }

                // Verify the URI is actually openable before adding to the Lightbox.
                val readable = runCatching {
                    app.contentResolver.openFileDescriptor(uri, "r")?.use { pfd ->
                        pfd.statSize != 0L
                    } ?: false
                }.getOrDefault(false)
                if (!readable) {
                    return@executeSerialImportBatch ExternalImportItemOutcome.Rejected(
                        "无法读取文件或文件已损坏（${meta.displayName}）",
                    )
                }

                val coroutineCtx = currentCoroutineContext()
                coroutineCtx.ensureActive()

                // Prefer keeping the original persistable SAF grant (zero copy for 40MB+ RAWs).
                // Fall back to a cancellable private copy under filesDir/lumi_imported/ if the
                // provider (such as Photo Picker) only grants temporary read access.
                val durableUri = resolveDurableUri(
                    app = app,
                    uri = uri,
                    displayName = meta.displayName,
                    mimeType = meta.mimeType,
                    onCopyStart = { reportStage(meta.displayName, "正在复制底片…") },
                    checkCancelled = { coroutineCtx.ensureActive() },
                )
                if (durableUri == null) {
                    return@executeSerialImportBatch ExternalImportItemOutcome.Rejected(
                        "复制导入文件失败（${meta.displayName}）",
                    )
                }

                val durableStr = durableUri.toString()
                val existing = CaptureFilmRoll.findBySourceUri(app, durableStr)
                if (existing != null && existing.status != DevelopStatus.FAILED) {
                    return@executeSerialImportBatch ExternalImportItemOutcome.Duplicate
                }

                reportStage(meta.displayName, "正在加入显影队列…")
                enqueue(app, durableUri, meta.displayName, accepted, baseTimeMs, index, total, existing)
                ExternalImportItemOutcome.Enqueued
            }

            Diag.i(
                "ExternalPhotoImporter batch done: input=${uris.size} enqueued=${summary.enqueuedCount} " +
                    "duplicates=${summary.duplicateCount} rejected=${summary.rejectedReasons.size} " +
                    "truncated=${summary.truncatedCount} cancelled=${summary.cancelled}",
            )
            summary
        }

    private fun enqueue(
        app: Context,
        uri: Uri,
        name: String,
        accepted: ExternalImportClassification.Accepted,
        baseTimeMs: Long,
        index: Int,
        total: Int,
        existing: CapturedPhotoRecord?,
    ) {
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US).format(Date(baseTimeMs + index))
        CameraDevelopQueue.enqueueImported(
            context = app,
            id = existing?.id ?: "IMP_${stamp}_${seq.incrementAndGet()}",
            contentUri = uri,
            displayName = name,
            isRaw = accepted.isRaw,
            sourceExtension = accepted.extension,
            importedAtMs = baseTimeMs + (total - index),
        )
    }

    /** Shares always get a validated snapshot. Reuse the picker’s serial runner, film roll
     * and external develop entry, without attempting to keep a sender's temporary grant. */
    suspend fun importShare(
        app: Context,
        share: ImageShare,
        onProgress: (ExternalImportProgress) -> Unit,
    ): ImportedBatch = withContext(Dispatchers.IO) {
        CaptureFilmRoll.ensureLoaded(app)
        val baseTime = System.currentTimeMillis()
        val frames = linkedMapOf<String, CapturedPhotoRecord>()
        val rejected = ExternalImportItemOutcome.Rejected(app.getString(R.string.share_unreadable))
        val summary = executeSerialImportBatch(
            rawItems = share.uris,
            maxCount = ExternalShareHandler.LIMIT,
            onProgress = onProgress,
        ) { uri, index, total, _ ->
            if (uri.scheme != "content" || uri.authority?.substringAfterLast('@') == SharedSourceCopies.authority(app)) {
                return@executeSerialImportBatch rejected
            }
            val meta = queryMetadata(app, uri)
            if (classifyExternalImport(meta.displayName, meta.mimeType, meta.sizeBytes) is ExternalImportClassification.Rejected) {
                return@executeSerialImportBatch rejected
            }
            SharedImageCopy.withCopy(app, uri) { local, ext ->
                val existing = CaptureFilmRoll.findBySourceUri(app, local.toString())
                val duplicate = existing != null && existing.status != DevelopStatus.FAILED
                if (!duplicate) {
                    val accepted = ExternalImportClassification.Accepted(ext == "dng", ext.uppercase(Locale.ROOT))
                    val name = meta.displayName.substringAfterLast('/').substringBeforeLast('.').take(240)
                    enqueue(app, local, "$name.$ext", accepted, baseTime, index, total, existing)
                }
                val record = checkNotNull(CaptureFilmRoll.findBySourceUri(app, local.toString()))
                frames[record.id] = record
                if (duplicate) ExternalImportItemOutcome.Duplicate else ExternalImportItemOutcome.Enqueued
            }
        }
        ImportedBatch(frames.values.toList(), share.multiple, share.invalid || summary.rejectedReasons.isNotEmpty())
    }

    internal fun deleteOwnedCopyIfUnused(
        context: Context,
        uri: String,
        stillTrackedUris: Set<String>,
    ) {
        val app = context.applicationContext
        if (!isImportedCopy(app, uri)) return
        if (uri in stillTrackedUris) return
        val name = Uri.parse(uri).lastPathSegment ?: return
        runCatching { File(File(app.filesDir, IMPORTED_DIR), name).delete() }
    }

    /**
     * Streams [input] in 64 KB chunks into a temporary partial file, calling [checkCancelled]
     * between chunks so cancelling a large RAW copy aborts immediately and cleans up the partial
     * file without ever publishing a half-written target.
     */
    internal fun writeCopyCancellable(
        input: InputStream,
        dir: File,
        target: File,
        maxBytes: Long = Long.MAX_VALUE,
        checkCancelled: () -> Unit = {},
    ): File {
        if (!dir.isDirectory && !dir.mkdirs()) throw IOException("cannot create $dir")
        val partial = File(dir, "${target.name}$PARTIAL_SUFFIX${System.nanoTime()}")
        val buffer = ByteArray(COPY_BUFFER_BYTES)
        try {
            var copied = 0L
            partial.outputStream().use { out ->
                while (true) {
                    checkCancelled()
                    val read = input.read(buffer)
                    if (read < 0) break
                    if (read > 0) {
                        copied += read
                        if (copied > maxBytes) throw IOException("Input exceeds copy limit")
                        out.write(buffer, 0, read)
                    }
                }
            }
            checkCancelled()
            if (!partial.renameTo(target)) throw IOException("cannot finish $target")
        } catch (failure: Throwable) {
            partial.delete()
            throw failure
        }
        return target
    }

    private data class DocumentMetadata(
        val displayName: String,
        val mimeType: String?,
        val sizeBytes: Long?,
    )

    private fun queryMetadata(app: Context, uri: Uri): DocumentMetadata {
        val resolver = app.contentResolver
        var name = uri.lastPathSegment?.substringAfterLast('/')?.ifBlank { null } ?: "imported_photo"
        var size: Long? = null
        runCatching {
            resolver.query(
                uri,
                arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE),
                null,
                null,
                null,
            )?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val nameIdx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (nameIdx >= 0 && !cursor.isNull(nameIdx)) {
                        cursor.getString(nameIdx)?.takeIf { it.isNotBlank() }?.let { name = it }
                    }
                    val sizeIdx = cursor.getColumnIndex(OpenableColumns.SIZE)
                    if (sizeIdx >= 0 && !cursor.isNull(sizeIdx)) {
                        size = cursor.getLong(sizeIdx)
                    }
                }
            }
        }
        val mime = runCatching { resolver.getType(uri) }.getOrNull()
        return DocumentMetadata(displayName = name, mimeType = mime, sizeBytes = size)
    }

    private fun predictedCopyTarget(
        app: Context,
        uri: Uri,
        displayName: String,
        mimeType: String?,
    ): Pair<File, Uri>? {
        val dir = File(app.filesDir, IMPORTED_DIR)
        val ext = mimeType?.let { MimeTypeMap.getSingleton().getExtensionFromMimeType(it) }
        val fileName = SharedSourceCopies.copyFileName(
            key = SharedSourceCopies.identityKey(uri.toString()),
            name = displayName,
            extension = ext,
        )
        val target = File(dir, fileName)
        val contentUri = runCatching {
            FileProvider.getUriForFile(app, SharedSourceCopies.authority(app), target)
        }.getOrNull() ?: return null
        return target to contentUri
    }

    private fun resolveDurableUri(
        app: Context,
        uri: Uri,
        displayName: String,
        mimeType: String?,
        onCopyStart: () -> Unit,
        checkCancelled: () -> Unit,
    ): Uri? {
        val resolver = app.contentResolver
        val persisted = runCatching {
            resolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            resolver.persistedUriPermissions.any {
                it.uri == uri && it.isReadPermission
            }
        }.getOrDefault(false)
        if (persisted) return uri

        // Provider did not grant persistable permission (e.g. Photo Picker temporary grant):
        // make an atomic, cancellable app-private copy.
        val dir = File(app.filesDir, IMPORTED_DIR)
        val ext = mimeType?.let { MimeTypeMap.getSingleton().getExtensionFromMimeType(it) }
        val fileName = SharedSourceCopies.copyFileName(
            key = SharedSourceCopies.identityKey(uri.toString()),
            name = displayName,
            extension = ext,
        )
        val target = File(dir, fileName)
        try {
            if (!target.isFile || target.length() == 0L) {
                onCopyStart()
                resolver.openInputStream(uri)?.use { input ->
                    writeCopyCancellable(input, dir, target, checkCancelled = checkCancelled)
                } ?: return null
            }
            return FileProvider.getUriForFile(app, SharedSourceCopies.authority(app), target)
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (err: Throwable) {
            Diag.w("ExternalPhotoImporter private copy failed for $displayName: ${err.message}")
            return null
        }
    }
}
