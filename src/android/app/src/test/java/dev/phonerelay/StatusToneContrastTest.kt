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

/** The chat design's palette, and the WCAG 2.1 contrast of every text pair it uses, in light and dark mode. */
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
        val pairs =
            listOf(R.color.relay_background, R.color.relay_surface, R.color.relay_well).flatMap { background ->
                listOf(R.color.relay_text to background, R.color.relay_muted to background)
            } +
                listOf(R.color.relay_background, R.color.relay_surface).flatMap { background ->
                    StatusTone.entries.map { it.color to background } + (R.color.relay_accent to background)
                } +
                listOf(
                    R.color.relay_on_accent to R.color.relay_accent,
                    R.color.relay_on_soft to R.color.relay_soft,
                    R.color.relay_text to R.color.relay_failure_card,
                    R.color.relay_muted to R.color.relay_failure_card,
                    R.color.relay_failure to R.color.relay_failure_card,
                )
        for ((foreground, background) in pairs) {
            val ratio = contrast(colour(foreground), colour(background))
            val name = context.resources::getResourceEntryName
            // 4.5:1 is the AA level for text, above the 3:1 needed for the icons.
            assertTrue("${name(foreground)} on ${name(background)}: $ratio", ratio >= 4.5)
        }
    }

    private fun assertPalette(expected: Map<Int, Int>) {
        for ((id, hex) in expected) {
            assertEquals(context.resources.getResourceEntryName(id), 0xFF000000.toInt() or hex, colour(id))
        }
        // Red is only for failures; every other status is neutral, with an icon and words.
        for (tone in StatusTone.entries) {
            assertEquals(tone.name, tone == StatusTone.FAILED, colour(tone.color) == colour(R.color.relay_failure))
        }
    }

    @Test
    fun everyTextPairIsReadableInLightMode() = assertReadable()

    @Test
    @Config(qualifiers = "night")
    fun everyTextPairIsReadableInDarkMode() = assertReadable()

    @Test
    fun theColoursAreTheChatPaletteInLightMode() =
        assertPalette(
            mapOf(
                R.color.relay_background to 0xF2F4F7,
                R.color.relay_surface to 0xFFFFFF,
                R.color.relay_well to 0xECEFF3,
                R.color.relay_text to 0x1B1D21,
                R.color.relay_muted to 0x5A606A,
                R.color.relay_divider to 0xE1E5EA,
                R.color.relay_accent to 0x1B62D1,
                R.color.relay_on_accent to 0xFFFFFF,
                R.color.relay_soft to 0xDDE8FB,
                R.color.relay_on_soft to 0x0D2F6B,
                R.color.relay_failure to 0xB3261E,
                R.color.relay_failure_card to 0xFCE8E6,
            ),
        )

    @Test
    @Config(qualifiers = "night")
    fun theColoursAreTheChatPaletteInDarkMode() =
        assertPalette(
            mapOf(
                R.color.relay_background to 0x111316,
                R.color.relay_surface to 0x1C1F23,
                R.color.relay_well to 0x282C31,
                R.color.relay_text to 0xE8EAED,
                R.color.relay_muted to 0xA4ABB5,
                R.color.relay_divider to 0x2F343A,
                R.color.relay_accent to 0xA3C3FA,
                R.color.relay_on_accent to 0x0B2A5E,
                R.color.relay_soft to 0x263D66,
                R.color.relay_on_soft to 0xDBE7FF,
                R.color.relay_failure to 0xFFB4AB,
                R.color.relay_failure_card to 0x46201D,
            ),
        )
}
