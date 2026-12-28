/*
 * Spektrafilm for Android — fast header-only RAW camera & optical metadata. GPLv3.
 * Film modeling powered by spektrafilm.
 */
package com.spectrafilm.libraw

/**
 * Authentic camera/lens/exposure metadata parsed directly from a RAW container's headers by
 * LibRaw (`open_datastream` only — no pixel unpack). Supports containers that Android's
 * `ExifInterface` cannot parse reliably (.CR3, .RAF, .RW2, .ORF, newer .ARW/.NEF).
 */
data class RawFileMetadata(
    val make: String,
    val model: String,
    val lensMake: String,
    val lensModel: String,
    val focalLengthMm: Float,
    val equivFocalLength35mm: Int,
    val aperture: Float,
    val exposureTimeSec: Double,
    val iso: Int,
    val timestampSec: Long,
    val libRawFlip: Int,
    val width: Int,
    val height: Int,
)
