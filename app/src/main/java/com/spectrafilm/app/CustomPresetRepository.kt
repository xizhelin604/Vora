/*
 * Vora (Spektrafilm for Android) — App-scoped singleton CustomPresetRepository. GPLv3.
 * Film modeling powered by spektrafilm.
 *
 * Single source of truth for user-created custom film presets across Editor and Camera:
 *   - Persists atomically to `filesDir/custom_presets/presets.json` via [AtomicJsonStore]
 *     (temp sibling + fsync + atomic rename).
 *   - Exposes `StateFlow<List<CustomPreset>>` so creating, renaming, overwriting, or deleting
 *     a preset in either screen refreshes the other screen immediately without restarting.
 *   - Self-heals corrupt `presets.json` by quarantining the broken file and falling back to an
 *     empty list without ever crashing app startup.
 *   - Cleans up obsolete 33^3 LUT disk cache files on overwrite or delete.
 */
package com.spectrafilm.app

import android.content.Context
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID

internal sealed interface CustomPresetSaveResult {
    data class Saved(val preset: CustomPreset, val overwritten: Boolean) : CustomPresetSaveResult
    data class InvalidName(val validation: CustomPresetNameValidation) : CustomPresetSaveResult
    data class NameConflict(val existing: CustomPreset) : CustomPresetSaveResult
}

internal sealed interface CustomPresetRenameResult {
    data class Renamed(val preset: CustomPreset) : CustomPresetRenameResult
    data class InvalidName(val validation: CustomPresetNameValidation) : CustomPresetRenameResult
    data class NameConflict(val existing: CustomPreset) : CustomPresetRenameResult
    data object NotFound : CustomPresetRenameResult
}

internal class CustomPresetRepository(
    private val storeFile: File,
    private val lutCacheDir: File,
    loadScope: CoroutineScope? = null,
    private val ioDispatcher: CoroutineDispatcher = ProcessDispatchers.io,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    constructor(
        context: Context,
        loadScope: CoroutineScope? = null,
        ioDispatcher: CoroutineDispatcher = ProcessDispatchers.io,
    ) : this(
        storeFile = File(File(context.applicationContext.filesDir, STORE_DIR), STORE_FILE),
        lutCacheDir = File(context.applicationContext.filesDir, CustomPresetLutCache.CACHE_DIR),
        loadScope = loadScope,
        ioDispatcher = ioDispatcher,
    )

    private val lock = Any()
    @Volatile private var loaded = false
    private val _presets = MutableStateFlow<List<CustomPreset>>(emptyList())
    val presets: StateFlow<List<CustomPreset>> = _presets.asStateFlow()

    init {
        if (loadScope != null) {
            loadScope.launch(ioDispatcher) {
                ensureLoaded()
            }
        } else {
            ensureLoaded()
        }
    }

    fun ensureLoaded() {
        if (loaded) return
        synchronized(lock) {
            ensureLoadedLocked()
        }
    }

    private fun ensureLoadedLocked() {
        if (loaded) return
        _presets.value = loadFromDisk()
        loaded = true
    }

    suspend fun saveOrOverwriteIo(
        rawName: String,
        baseFilmId: String,
        look: CustomPresetLookParams,
        allowOverwrite: Boolean = false,
        customAccentColorArgb: Long? = null,
        overwritePresetId: String? = null,
    ): Result<CustomPresetSaveResult> = withContext(ioDispatcher) {
        try {
            Result.success(
                saveOrOverwrite(
                    rawName = rawName,
                    baseFilmId = baseFilmId,
                    look = look,
                    allowOverwrite = allowOverwrite,
                    customAccentColorArgb = customAccentColorArgb,
                    overwritePresetId = overwritePresetId,
                ),
            )
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            runCatching { Diag.w("CustomPresetRepository save failed: ${t.message}") }
            Result.failure(t)
        }
    }

    suspend fun renameIo(id: String, rawNewName: String): Result<CustomPresetRenameResult> =
        withContext(ioDispatcher) {
            try {
                Result.success(rename(id, rawNewName))
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                runCatching { Diag.w("CustomPresetRepository rename failed: ${t.message}") }
                Result.failure(t)
            }
        }

    suspend fun deleteIo(id: String): Result<CustomPreset?> = withContext(ioDispatcher) {
        try {
            Result.success(delete(id))
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            runCatching { Diag.w("CustomPresetRepository delete failed: ${t.message}") }
            Result.failure(t)
        }
    }

    fun findById(id: String?): CustomPreset? {
        if (id.isNullOrBlank()) return null
        return _presets.value.firstOrNull { it.id == id }
    }

    fun findByNameIgnoreCase(rawName: String): CustomPreset? {
        val trimmed = rawName.trim()
        if (trimmed.isEmpty()) return null
        return _presets.value.firstOrNull { it.name.equals(trimmed, ignoreCase = true) }
    }

    /**
     * Create a new custom preset or overwrite an existing one (either by [overwritePresetId] or by
     * matching name when [allowOverwrite] is true). Never allows shadowing any of the 4 built-in
     * film presets.
     */
    fun saveOrOverwrite(
        rawName: String,
        baseFilmId: String,
        look: CustomPresetLookParams,
        allowOverwrite: Boolean = false,
        customAccentColorArgb: Long? = null,
        overwritePresetId: String? = null,
        recipeAuthor: String? = null,
    ): CustomPresetSaveResult = synchronized(lock) {
        ensureLoadedLocked()
        val validation = CustomPresetRules.validateName(rawName)
        if (validation !is CustomPresetNameValidation.Valid) {
            return@synchronized CustomPresetSaveResult.InvalidName(validation)
        }
        val cleanName = validation.trimmedName
        val safeBase = CustomPresetRules.sanitizeBaseFilmId(baseFilmId)
        val current = _presets.value
        val now = clock()

        if (!overwritePresetId.isNullOrBlank()) {
            val targetIdx = current.indexOfFirst { it.id == overwritePresetId }
            if (targetIdx >= 0) {
                val nameConflict = current.firstOrNull {
                    it.id != overwritePresetId && it.name.equals(cleanName, ignoreCase = true)
                }
                if (nameConflict != null) {
                    return@synchronized CustomPresetSaveResult.NameConflict(nameConflict)
                }
                val existing = current[targetIdx]
                val updatedPreset = existing.copy(
                    name = cleanName,
                    baseFilmId = safeBase,
                    schemaVersion = CUSTOM_PRESET_SCHEMA_VERSION,
                    updatedAt = now,
                    look = look,
                    customAccentColorArgb = customAccentColorArgb ?: existing.customAccentColorArgb,
                    recipeAuthor = recipeAuthor ?: existing.recipeAuthor,
                )
                val next = current.toMutableList().apply { this[targetIdx] = updatedPreset }
                persistLocked(next)
                _presets.value = next
                CustomPresetLutCache.deleteForPreset(lutCacheDir, existing.id)
                return@synchronized CustomPresetSaveResult.Saved(updatedPreset, overwritten = true)
            }
        }

        val existingIdx = current.indexOfFirst { it.name.equals(cleanName, ignoreCase = true) }

        if (existingIdx >= 0) {
            val existing = current[existingIdx]
            if (!allowOverwrite) {
                return@synchronized CustomPresetSaveResult.NameConflict(existing)
            }
            val updatedPreset = existing.copy(
                name = cleanName,
                baseFilmId = safeBase,
                schemaVersion = CUSTOM_PRESET_SCHEMA_VERSION,
                updatedAt = now,
                look = look,
                customAccentColorArgb = customAccentColorArgb ?: existing.customAccentColorArgb,
                recipeAuthor = recipeAuthor ?: existing.recipeAuthor,
            )
            val next = current.toMutableList().apply { this[existingIdx] = updatedPreset }
            persistLocked(next)
            _presets.value = next
            CustomPresetLutCache.deleteForPreset(lutCacheDir, existing.id)
            return@synchronized CustomPresetSaveResult.Saved(updatedPreset, overwritten = true)
        }

        val created = CustomPreset(
            id = UUID.randomUUID().toString(),
            name = cleanName,
            baseFilmId = safeBase,
            schemaVersion = CUSTOM_PRESET_SCHEMA_VERSION,
            createdAt = now,
            updatedAt = now,
            look = look,
            customAccentColorArgb = customAccentColorArgb,
            recipeAuthor = recipeAuthor.orEmpty(),
        )
        val next = listOf(created) + current
        persistLocked(next)
        _presets.value = next
        CustomPresetSaveResult.Saved(created, overwritten = false)
    }

    /** Check the exact conflict the user saw under the same lock as the atomic write. */
    suspend fun importRecipe(
        recipe: FilmRecipe,
        copy: Boolean = false,
        replace: CustomPreset? = null,
    ): CustomPresetSaveResult = withContext(ioDispatcher) {
        synchronized(lock) {
            ensureLoadedLocked()
            val existing = findByNameIgnoreCase(recipe.name)
            if (!copy && existing != null && existing != replace) {
                return@synchronized CustomPresetSaveResult.NameConflict(existing)
            }
            var name = recipe.name
            if (copy) {
                var index = 2
                do {
                    val suffix = " ($index)"
                    name = recipe.name.take(CUSTOM_PRESET_NAME_MAX_LEN - suffix.length)
                        .dropLastWhile { it.isHighSurrogate() || it.isWhitespace() } + suffix
                    index++
                } while (findByNameIgnoreCase(name) != null || CustomPresetRules.isReservedBuiltInName(name))
            }
            saveOrOverwrite(name, recipe.base, recipe.look, allowOverwrite = replace != null && !copy,
                recipeAuthor = recipe.author)
        }
    }

    fun rename(id: String, rawNewName: String): CustomPresetRenameResult = synchronized(lock) {
        ensureLoadedLocked()
        val validation = CustomPresetRules.validateName(rawNewName)
        if (validation !is CustomPresetNameValidation.Valid) {
            return@synchronized CustomPresetRenameResult.InvalidName(validation)
        }
        val cleanName = validation.trimmedName
        val current = _presets.value
        val idx = current.indexOfFirst { it.id == id }
        if (idx < 0) return@synchronized CustomPresetRenameResult.NotFound

        val conflict = current.firstOrNull { it.id != id && it.name.equals(cleanName, ignoreCase = true) }
        if (conflict != null) {
            return@synchronized CustomPresetRenameResult.NameConflict(conflict)
        }

        val updated = current[idx].copy(
            name = cleanName,
            updatedAt = clock(),
        )
        val next = current.toMutableList().apply { this[idx] = updated }
        persistLocked(next)
        _presets.value = next
        CustomPresetRenameResult.Renamed(updated)
    }

    /**
     * Permanently deletes the custom preset with [id] and purges its disk/memory 33^3 LUT caches.
     * Built-in presets are never stored here and cannot be deleted.
     */
    fun delete(id: String): CustomPreset? = synchronized(lock) {
        ensureLoadedLocked()
        val current = _presets.value
        val idx = current.indexOfFirst { it.id == id }
        if (idx < 0) return@synchronized null
        val removed = current[idx]
        val next = current.toMutableList().apply { removeAt(idx) }
        persistLocked(next)
        _presets.value = next
        CustomPresetLutCache.deleteForPreset(lutCacheDir, removed.id)
        removed
    }

    /** Reload from disk (useful in tests simulating process restart). */
    internal fun reloadFromDisk() {
        synchronized(lock) {
            _presets.value = loadFromDisk()
            loaded = true
        }
    }

    private fun loadFromDisk(): List<CustomPreset> {
        return AtomicJsonStore.withPathLock(storeFile) {
            if (!storeFile.isFile) return@withPathLock emptyList()
            try {
                val text = AtomicJsonStore.readUtf8(storeFile, MAX_STORE_BYTES)
                decodeList(text)
            } catch (failure: Throwable) {
                runCatching { Diag.w("CustomPresetRepository corrupt presets.json; quarantining: ${failure.message}") }
                runCatching { AtomicJsonStore.quarantine(storeFile, clock()) }
                    .onFailure { qErr ->
                        runCatching { Diag.w("CustomPresetRepository quarantine failed: ${qErr.message}") }
                    }
                emptyList()
            }
        }
    }

    private fun persistLocked(list: List<CustomPreset>) {
        val payload = encodeList(list)
        AtomicJsonStore.writeUtf8(storeFile, payload, MAX_STORE_BYTES)
    }

    companion object {
        const val STORE_DIR = "custom_presets"
        const val STORE_FILE = "presets.json"
        private const val MAX_STORE_BYTES = 2 * 1024 * 1024

        internal fun encodeList(list: List<CustomPreset>): String = JSONObject().apply {
            put("schemaVersion", CUSTOM_PRESET_SCHEMA_VERSION)
            put(
                "presets",
                JSONArray().apply {
                    for (preset in list) put(preset.toJson())
                },
            )
        }.toString(2)

        internal fun decodeList(text: String): List<CustomPreset> {
            val root = AtomicJsonStore.parseObject(text)
            val arr = root.optJSONArray("presets")
                ?: throw IllegalArgumentException("missing 'presets' array")
            val seenIds = HashSet<String>(arr.length())
            val out = ArrayList<CustomPreset>(arr.length())
            for (i in 0 until arr.length()) {
                val item = arr.optJSONObject(i) ?: continue
                val parsed = CustomPreset.fromJson(item) ?: continue
                if (CustomPresetRules.isReservedBuiltInName(parsed.name)) continue
                if (seenIds.add(parsed.id)) {
                    out.add(parsed)
                }
            }
            return out
        }
    }
}
