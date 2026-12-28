/*
 * Spektrafilm for Android — compatibility facade over [CameraCapabilityProber]. GPLv3.
 * Film modeling powered by spektrafilm.
 */
package com.spectrafilm.app.camera

import android.content.Context

internal object CameraLensCatalog {
    fun discover(context: Context): CameraLensCatalogResult = CameraCapabilityProber.probe(context)

    internal fun formatZoomLabel(equiv35mm: Float, refFocalMm: Float): String =
        CameraCapabilityProber.formatZoomLabel(equiv35mm, refFocalMm)
}
