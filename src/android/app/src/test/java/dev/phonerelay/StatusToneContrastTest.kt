package dev.phonerelay

import android.graphics.Color
import androidx.core.content.ContextCompat
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import kotlin.math.pow

/** The Night Line palette, and WCAG 2.1 contrast of its tones against the card and the page, in light and dark mode. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class StatusToneContrastTest {
    private val context = RuntimeEnvironment.getApplication()

    private fun colour(id: Int) = ContextCompat.getColor(context, id)

    private fun luminance(color: Int): Double {
        fun channel(value: Int): Double = (value / 255.0).let { if (it <= 0.03928) it / 12.92 else ((it + 0.055) / 1.055).pow(2.4) }
        return 0.2126 * channel(Color.red(color)) + 0.7152 * channel(Color.green(color)) + 0.0722 * channel(Color.blue(color))
    }

    private fun contrast(
        a: Int,
        b: Int,
    ): Double {
        val (light, dark) = listOf(luminance(a), luminance(b)).sortedDescending()
        return (light + 0.05) / (dark + 0.05)
    }

    private fun assertReadable() {
        val foregrounds =
            StatusTone.entries.map { it.name to it.color } +
                listOf("text" to R.color.relay_text, "secondary" to R.color.relay_muted, "tertiary" to R.color.relay_faint)
        for (background in listOf(R.color.relay_surface, R.color.relay_background)) {
            val name = context.resources.getResourceEntryName(background)
            for ((foreground, id) in foregrounds) {
                val ratio = contrast(colour(id), colour(background))
                // 4.5:1 is the AA level for text, above the 3:1 needed for the icons.
                assertTrue("$foreground on $name: $ratio", ratio >= 4.5)
            }
            // The unknown ring is a graphic, not text: 3:1.
            val ring = contrast(colour(R.color.relay_unknown), colour(background))
            assertTrue("unknown ring on $name: $ring", ring >= 3.0)
        }
    }

    private fun assertPalette(expected: Map<Int, Int>) {
        for ((id, hex) in expected) {
            assertEquals(context.resources.getResourceEntryName(id), 0xFF000000.toInt() or hex, colour(id))
        }
        // Fine is not a colour: it is the text colour, and so is the accent.
        assertEquals(colour(R.color.relay_text), colour(StatusTone.OK.color))
        assertEquals(colour(R.color.relay_text), colour(R.color.relay_accent))
    }

    @Test
    fun everyToneAndTextColourIsReadableInLightMode() = assertReadable()

    @Test
    @Config(qualifiers = "night")
    fun everyToneAndTextColourIsReadableInDarkMode() = assertReadable()

    @Test
    fun theColoursAreTheNightLinePaletteInLightMode() =
        assertPalette(
            mapOf(
                R.color.relay_background to 0xF4F4F5,
                R.color.relay_surface to 0xFFFFFF,
                R.color.relay_border to 0xE4E4E7,
                R.color.relay_divider to 0xEEEEF0,
                R.color.relay_line to 0xD4D4D8,
                R.color.relay_text to 0x18181B,
                R.color.relay_muted to 0x52525B,
                R.color.relay_faint to 0x6B6B73,
                R.color.relay_unknown to 0x8A8A8F,
                R.color.tone_waiting to 0x8A5A00,
                R.color.tone_action to 0x1D5FC2,
                R.color.tone_failed to 0xB3261E,
                R.color.tone_off to 0x6B6B73,
            ),
        )

    @Test
    @Config(qualifiers = "night")
    fun theColoursAreTheNightLinePaletteInDarkMode() =
        assertPalette(
            mapOf(
                R.color.relay_background to 0x0B0B0C,
                R.color.relay_surface to 0x141415,
                R.color.relay_border to 0x262628,
                R.color.relay_divider to 0x1F1F21,
                R.color.relay_line to 0x3A3A3D,
                R.color.relay_text to 0xEDEDED,
                R.color.relay_muted to 0xA1A1A6,
                R.color.relay_faint to 0x8A8A8F,
                R.color.relay_unknown to 0x6E6E73,
                R.color.tone_waiting to 0xE5B567,
                R.color.tone_action to 0x8AB4F8,
                R.color.tone_failed to 0xF28B82,
                R.color.tone_off to 0x8A8A8F,
            ),
        )
}
