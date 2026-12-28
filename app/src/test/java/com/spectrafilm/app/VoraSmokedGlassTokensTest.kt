package com.spectrafilm.app

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class VoraSmokedGlassTokensTest {

    private fun assertPureNeutral(color: Color, label: String) {
        val argb = color.toArgb()
        val r = (argb ushr 16) and 0xFF
        val g = (argb ushr 8) and 0xFF
        val b = argb and 0xFF
        assertEquals("$label red must equal green (no cool/warm cast)", r, g)
        assertEquals("$label green must equal blue (no cool/warm cast)", g, b)
    }

    private fun alphaFraction(color: Color): Float = ((color.toArgb() ushr 24) and 0xFF) / 255f

    @Test
    fun tierFillsArePureNeutralCharcoalWithinSpecOpacityRanges() {
        val fills = listOf(
            "Tier 1 top" to VoraSmokedGlassTokens.CapsuleFillTop,
            "Tier 1 bottom" to VoraSmokedGlassTokens.CapsuleFillBottom,
            "Tier 2 top" to VoraSmokedGlassTokens.PanelFillTop,
            "Tier 2 bottom" to VoraSmokedGlassTokens.PanelFillBottom,
            "Tier 3 top" to VoraSmokedGlassTokens.InsetFillTop,
            "Tier 3 bottom" to VoraSmokedGlassTokens.InsetFillBottom,
        )
        fills.forEach { (name, color) -> assertPureNeutral(color, name) }

        // Tier 1: 74%..82%
        assertTrue(alphaFraction(VoraSmokedGlassTokens.CapsuleFillBottom) in 0.74f..0.82f)
        assertTrue(alphaFraction(VoraSmokedGlassTokens.CapsuleFillTop) in 0.74f..0.825f)

        // Tier 2: 82%..88%
        assertTrue(alphaFraction(VoraSmokedGlassTokens.PanelFillBottom) in 0.82f..0.885f)
        assertTrue(alphaFraction(VoraSmokedGlassTokens.PanelFillTop) in 0.82f..0.885f)

        // Tier 3: 88%..94%
        assertTrue(alphaFraction(VoraSmokedGlassTokens.InsetFillBottom) in 0.88f..0.94f)
        assertTrue(alphaFraction(VoraSmokedGlassTokens.InsetFillTop) in 0.88f..0.94f)
    }

    @Test
    fun rimHighlightsArePureNeutralWhiteTopWeighted() {
        val rims = listOf(
            VoraSmokedGlassTokens.CapsuleRimTop to VoraSmokedGlassTokens.CapsuleRimBottom,
            VoraSmokedGlassTokens.PanelRimTop to VoraSmokedGlassTokens.PanelRimBottom,
            VoraSmokedGlassTokens.InsetRimTop to VoraSmokedGlassTokens.InsetRimBottom,
        )
        rims.forEach { (top, bottom) ->
            assertPureNeutral(top, "rim top")
            assertPureNeutral(bottom, "rim bottom")
            assertEquals(0xFF, (top.toArgb() ushr 16) and 0xFF)
            assertEquals(0xFF, (bottom.toArgb() ushr 16) and 0xFF)
            assertTrue("top specular rim must be brighter than bottom", alphaFraction(top) > alphaFraction(bottom))
        }
        // Tier 2 top highlight in ~16%..22%
        assertTrue(alphaFraction(VoraSmokedGlassTokens.PanelRimTop) in 0.16f..0.22f)
    }

    @Test
    fun geometryAndDarkroomScrimMatchSpec() {
        assertTrue(VoraSmokedGlassTokens.DialogRadius in 24.dp..28.dp)
        assertTrue(VoraSmokedGlassTokens.SheetTopRadius in 26.dp..28.dp)
        assertPureNeutral(VoraSmokedGlassTokens.DarkroomScrim, "darkroom scrim")
        assertEquals(0, (VoraSmokedGlassTokens.DarkroomScrim.toArgb() ushr 16) and 0xFF)
    }
}
