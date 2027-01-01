/* Vora — portable film recipes. GPLv3. */
package com.spectrafilm.app

import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.util.zip.DeflaterOutputStream
import java.util.zip.Inflater
import kotlin.io.encoding.Base64

internal data class FilmRecipe(
    val name: String,
    val base: String,
    val look: CustomPresetLookParams,
    val author: String = "",
) {
    val stock get() = requireNotNull(GrainFilmLibrary.findQuickPresetById(base))
}

internal sealed interface RecipeRead {
    data class Valid(val recipe: FilmRecipe) : RecipeRead
    enum class Error : RecipeRead { NOT_VORA, DAMAGED, MISSING, VERSION, INVALID }
}

/** Wire keys are permanent, independent of JVM names and the order of the local preset fields.
 * Deflater's zlib envelope includes an Adler-32 checksum, checked by Inflater before finished(). */
internal object RecipeCodec {
    const val PREFIX = "VORA-RECIPE://v1/"
    const val MAX_AUTHOR = 32
    private const val LIMIT = 8192
    private const val MAX_CODE = 2300 // fits QR v40-M even with prefix
    private val token = Regex("""VORA-RECIPE://v([0-9]+)/([A-Za-z0-9_-]*)""")
    private val base64 = Base64.UrlSafe.withPadding(Base64.PaddingOption.ABSENT)
    private val keys = mapOf(
        "f" to "filmProfile", "p" to "printProfile", "s" to "scanFilm", "g" to "paperGrade",
        "v" to "presetVersion", "e" to "exposureCompensationEv", "c" to "contrast",
        "h" to "highlights", "d" to "shadows", "fg" to "filmGammaFactor", "pg" to "printGammaFactor",
        "t" to "toneCurveActive", "tm" to "toneCurveMaster", "tr" to "toneCurveRed",
        "tg" to "toneCurveGreen", "tb" to "toneCurveBlue", "m" to "contrastMaskActive",
        "mh" to "contrastMaskHighlights", "ms" to "contrastMaskShadows", "mc" to "contrastMaskCore",
        "mz" to "contrastMaskScale", "w" to "creativeWbTemp", "i" to "creativeWbTint",
        "b" to "balanceToFilmStock", "a" to "saturation", "r" to "vibrance",
        "k" to "skinTone", "u" to "gamutCompress", "x" to "preflashExposure",
        "xy" to "preflashYFilterShift", "xm" to "preflashMFilterShift", "y" to "printYFilterShift",
        "j" to "printMFilterShift", "pe" to "printExposureCompensation", "q" to "couplersActive",
        "qa" to "couplersAmount", "n" to "grainActive", "np" to "grainPercent",
        "ns" to "grainSublayersActive", "nb" to "grainBlur", "z" to "vignette", "l" to "halationActive",
        "la" to "halHalationAmount", "ls" to "halHalationSpatialScale", "lr" to "halHalationStrengthPct",
        "lc" to "halScatterAmount", "lb" to "halNBounces",
    )
    // Pin the v1 defaults. A future change to the app's initial look must not retint old cards.
    private val defaults = CustomPresetLookParams(
        filmProfile = "kodak_portra_400", printProfile = "kodak_portra_endura", paperGrade = "2",
        exposureCompensationEv = .3f, highlights = 0f, filmGammaFactor = 1f,
        creativeWbTemp = 0f, creativeWbTint = 4f, skinTone = 10f, preflashExposure = .02f,
        preflashYFilterShift = 14f, preflashMFilterShift = 22f, couplersAmount = .3f,
        grainPercent = 15f, halHalationAmount = 1f, halHalationSpatialScale = .7f,
        halHalationStrengthPct = Triple(1.5f, .5f, 0f),
    ).toJson()

    private fun compact(value: Any): Any = when (value) {
        is Double -> value.toFloat()
        is JSONArray -> JSONArray().apply {
            for (i in 0 until value.length()) put(compact(value.get(i)))
        }
        else -> value
    }

    fun validLabel(value: String) = value.none { it.isISOControl() || it in '\u202a'..'\u202e' } &&
        value.encodeToByteArray().decodeToString() == value

    fun encode(recipe: FilmRecipe): String {
        require(recipe.base in CustomPresetRules.ALLOWED_BASE_FILM_IDS)
        require(CustomPresetRules.validateName(recipe.name) is CustomPresetNameValidation.Valid)
        require(validLabel(recipe.name) && validLabel(recipe.author) && recipe.author.length <= MAX_AUTHOR)
        val fields = recipe.look.toJson()
        val params = JSONObject()
        for ((key, field) in keys) {
            val value = fields.get(field)
            if (value.toString() != defaults.get(field).toString()) params.put(key, compact(value))
        }
        val json = JSONObject().put("v", 1).put("n", recipe.name.trim()).put("b", recipe.base).put("p", params)
        if (recipe.author.isNotBlank()) json.put("a", recipe.author.trim())
        val bytes = json.toString().encodeToByteArray()
        require(bytes.size <= LIMIT)
        val out = ByteArrayOutputStream()
        DeflaterOutputStream(out).use { it.write(bytes) }
        return (PREFIX + base64.encode(out.toByteArray())).also { require(it.length <= MAX_CODE) }
    }

    fun decode(text: String): RecipeRead {
        val match = token.find(text.take(65536)) ?: return if (text.contains("VORA-RECIPE://")) {
            RecipeRead.Error.DAMAGED
        } else RecipeRead.Error.NOT_VORA
        if (match.groupValues[1] != "1") return RecipeRead.Error.VERSION
        return try {
            val encoded = match.groupValues[2]
            require(encoded.length in 1..MAX_CODE)
            val bytes = base64.decode(encoded)
            require(base64.encode(bytes) == encoded)
            val buffer = ByteArray(LIMIT + 1)
            val inflater = Inflater()
            val count = try {
                inflater.setInput(bytes)
                inflater.inflate(buffer).also {
                    require(it in 1..LIMIT && inflater.finished() && inflater.remaining == 0)
                }
            } finally {
                inflater.end()
            }
            val json = buffer.decodeToString(0, count, throwOnInvalidSequence = true)
            // Bound recursion before passing untrusted input to Android's JSONTokener.
            var depth = 0
            var quote = false
            var escape = false
            for (ch in json) {
                when {
                    escape -> escape = false
                    quote && ch == '\\' -> escape = true
                    ch == '"' -> quote = !quote
                    !quote && (ch == '[' || ch == '{') -> require(++depth <= 8)
                    !quote && (ch == ']' || ch == '}') -> require(--depth >= 0)
                    !quote && (ch == '/' || ch == '#' || ch == '\'') -> return RecipeRead.Error.DAMAGED
                }
            }
            require(depth == 0 && !quote)
            parse(JSONObject(json))
        } catch (_: Exception) {
            RecipeRead.Error.DAMAGED
        }
    }

    private fun parse(json: JSONObject): RecipeRead {
        if (listOf("v", "n", "b", "p").any { json.isNull(it) }) return RecipeRead.Error.MISSING
        if (json.get("v") != 1) return RecipeRead.Error.VERSION
        val name = (json.get("n") as String).trim()
        val base = json.get("b") as String
        val author = if (json.has("a")) (json.get("a") as String).trim() else ""
        if (base !in CustomPresetRules.ALLOWED_BASE_FILM_IDS || !validLabel(name) || !validLabel(author) ||
            CustomPresetRules.validateName(name) !is CustomPresetNameValidation.Valid || author.length > MAX_AUTHOR
        ) return RecipeRead.Error.INVALID
        val params = json.getJSONObject("p")
        val fields = JSONObject()
        for ((key, field) in keys) {
            val default = defaults.get(field)
            val value = if (params.has(key)) params.get(key) else default
            fields.put(field, when (default) {
                is Boolean -> value as Boolean
                is String -> (value as String).also { require(it.matches(Regex("[a-z0-9_]{1,80}"))) }
                is JSONArray -> array(key, value as JSONArray)
                else -> number(value, key)
            })
        }
        val look = CustomPresetLookParams.fromJson(fields)
        if (SilverPrint.GRADES.none { it.label == look.paperGrade }) return RecipeRead.Error.INVALID
        return RecipeRead.Valid(FilmRecipe(name, base, look, author))
    }

    private fun number(value: Any, key: String): Number {
        val d = (value as Number).toDouble()
        require(d.isFinite())
        if (key == "lb" || key == "v") {
            require(d % 1.0 == 0.0)
            return d.toInt().coerceIn(if (key == "lb") OperationalParamLimits.HALATION_BOUNCES else 0..1)
        }
        val range = when (key) {
            "e" -> -3f..3f
            "fg", "pg" -> GAMMA_FACTOR_RANGE
            "mh", "ms" -> OperationalParamLimits.CONTRAST_MASK_AMOUNT
            "mc" -> OperationalParamLimits.CONTRAST_MASK_CORE
            "mz" -> OperationalParamLimits.CONTRAST_MASK_SCALE
            "u", "np", "lr" -> 0f..100f
            "x" -> 0f..2f
            "xy" -> -20f..20f
            "xm" -> -20f..22f // Clear uses +22
            "y", "j" -> -50f..50f
            "qa", "la", "ls", "lc" -> 0f..4f
            "nb" -> 0f..3f
            "point" -> 0f..1f
            "c", "h", "d", "w", "i", "a", "r", "k", "z" -> -100f..100f
            else -> error("Unknown numeric field")
        }
        return d.toFloat().coerceIn(range)
    }

    private fun array(key: String, values: JSONArray): JSONArray = JSONArray().apply {
        if (key == "lr") {
            require(values.length() == 3)
            repeat(3) { put(number(values.get(it), key)) }
        } else {
            require(values.length() == 0 || values.length() in 2..64)
            var previous = -1f
            repeat(values.length()) {
                val pair = values.getJSONArray(it)
                require(pair.length() == 2)
                val x = number(pair.get(0), "point").toFloat()
                require(x > previous)
                previous = x
                put(JSONArray().put(x.toDouble()).put(number(pair.get(1), "point")))
            }
        }
    }
}
