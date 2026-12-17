package dev.phonerelay

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.view.View
import dev.phonerelay.HopState.ACTION
import dev.phonerelay.HopState.FAILED
import dev.phonerelay.HopState.OFF
import dev.phonerelay.HopState.OK
import dev.phonerelay.HopState.UNKNOWN
import dev.phonerelay.HopState.WAITING
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import kotlin.math.abs

/** What the relay row draws: a dot per part and a line per link, read from the rendered pixels. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], qualifiers = "w400dp-xxhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class RelayLineTest {
    private val context = RuntimeEnvironment.getApplication()

    private class Rendered(val view: RelayLine, val bitmap: Bitmap) {
        fun dot(hop: Int): Int = bitmap.getPixel(view.hopCentres[hop].toInt(), view.lineY.toInt())

        /** The pixel on the ring of a dot, half a stroke inside its edge. */
        fun ring(hop: Int): Int = bitmap.getPixel((view.hopCentres[hop] + view.dotRadius - view.ringWidth / 2).toInt(), view.lineY.toInt())

        /** Every pixel along the middle of a link, leaving out a pixel at each end. */
        fun link(link: Int): List<Int> {
            val start = view.linkStarts[link].toInt() + 1
            val end = view.linkEnds[link].toInt() - 1
            return (start until end).map { bitmap.getPixel(it, view.lineY.toInt()) }
        }
    }

    private fun render(
        hops: RelayHops,
        width: Int = 1080,
        direction: Int = View.LAYOUT_DIRECTION_LTR,
    ): Rendered {
        val view = RelayLine(context)
        view.layoutDirection = direction
        view.show(hops)
        view.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY), View.MeasureSpec.UNSPECIFIED)
        view.layout(0, 0, view.measuredWidth, view.measuredHeight)
        val bitmap = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
        view.draw(Canvas(bitmap))
        return Rendered(view, bitmap)
    }

    private fun colour(id: Int) = context.getColor(id)

    private fun assertPainted(
        what: String,
        expected: Int,
        pixel: Int,
    ) {
        val close = { a: Int, b: Int -> abs(a - b) <= 2 }
        assertTrue(
            "$what: expected #%06X, got #%08X".format(expected and 0xFFFFFF, pixel),
            Color.alpha(pixel) > 200 &&
                close(Color.red(pixel), Color.red(expected)) &&
                close(Color.green(pixel), Color.green(expected)) &&
                close(Color.blue(pixel), Color.blue(expected)),
        )
    }

    private fun assertSolid(
        what: String,
        expected: Int,
        pixels: List<Int>,
    ) {
        assertTrue(what, pixels.size > 10)
        pixels.forEachIndexed { index, pixel -> assertPainted("$what at $index", expected, pixel) }
    }

    private fun assertDashed(
        what: String,
        expected: Int,
        pixels: List<Int>,
    ) {
        val (painted, gaps) = pixels.partition { Color.alpha(it) > 200 }
        assertTrue("$what has gaps", gaps.any { Color.alpha(it) == 0 })
        assertTrue("$what has dashes", painted.size > pixels.size / 3)
        painted.forEach { assertPainted(what, expected, it) }
    }

    @Test
    fun aFinePartIsAFilledNeutralDotAndAFineLinkIsASolidLine() {
        val relay = render(RelayHops(OK, OK, OK, OK, OK))
        for (hop in 0..2) assertPainted("dot $hop", colour(R.color.relay_text), relay.dot(hop))
        for (link in 0..1) assertSolid("link $link", colour(R.color.relay_line), relay.link(link))
    }

    @Test
    fun aPartThatIsNotFineIsAFilledDotInItsToneBesideADashedLineInThatTone() {
        for (state in listOf(WAITING, ACTION, FAILED, OFF)) {
            val relay = render(RelayHops(state, state, OK, OK, OK))
            val tone = colour(state.tone!!.color)
            assertPainted("$state phone", tone, relay.dot(0))
            assertDashed("$state link", tone, relay.link(0))
            assertPainted("$state receiver", colour(R.color.relay_text), relay.dot(1))
            assertSolid("$state browser link", colour(R.color.relay_line), relay.link(1))
        }
    }

    @Test
    fun aPartThePhoneCannotSeeIsAHollowRingBesideAFaintDashedLine() {
        val relay = render(RelayHops(OK, OK, OK, UNKNOWN, UNKNOWN))
        assertEquals("hollow", 0, Color.alpha(relay.dot(2)))
        assertPainted("ring", colour(R.color.relay_unknown), relay.ring(2))
        assertDashed("unknown link", colour(R.color.relay_line), relay.link(1))
    }

    @Test
    fun theDotsUseTheNightLineColoursInLightMode() {
        val relay = render(RelayHops(OK, WAITING, WAITING, UNKNOWN, UNKNOWN))
        assertPainted("fine", 0x18181B, relay.dot(0))
        assertPainted("waiting", 0x8A5A00, relay.dot(1))
        assertPainted("unknown", 0x8A8A8F, relay.ring(2))
    }

    @Test
    @Config(qualifiers = "+night")
    fun theDotsUseTheNightLineColoursInDarkMode() {
        val relay = render(RelayHops(OK, WAITING, WAITING, UNKNOWN, UNKNOWN))
        assertPainted("fine", 0xEDEDED, relay.dot(0))
        assertPainted("waiting", 0xE5B567, relay.dot(1))
        assertPainted("unknown", 0x6E6E73, relay.ring(2))
    }

    @Test
    fun theRowIsHiddenWhileEveryPartAndLinkIsOkAndShownOnEachBreak() {
        assertEquals(View.GONE, render(RelayHops(OK, OK, OK, OK, OK)).view.visibility)
        for (state in listOf(WAITING, ACTION, FAILED, OFF, UNKNOWN)) {
            for (hop in 0..4) {
                val states = MutableList(5) { OK }.also { it[hop] = state }
                val hops = RelayHops(states[0], states[1], states[2], states[3], states[4])
                assertEquals("$state at $hop", View.VISIBLE, render(hops).view.visibility)
            }
        }
    }

    @Test
    fun theRowIsHeardAsOneSentence() {
        assertEquals("This phone OK, receiver OK, browsers OK", render(RelayHops(OK, OK, OK, OK, OK)).view.contentDescription)
        assertEquals(
            "This phone Action needed, receiver unknown, browsers unknown",
            render(RelayHops(ACTION, ACTION, UNKNOWN, UNKNOWN, UNKNOWN)).view.contentDescription,
        )
        // A break between two fine parts is said too, or a failed upload would go unheard.
        assertEquals(
            "This phone OK, link to receiver Failed, receiver OK, browsers Off",
            render(RelayHops(OK, FAILED, OK, OFF, OFF)).view.contentDescription,
        )
    }

    @Test
    fun inARightToLeftLayoutThisPhoneIsOnTheRight() {
        for (width in listOf(1080, 600)) {
            val relay = render(RelayHops(WAITING, WAITING, OK, OK, OK), width, View.LAYOUT_DIRECTION_RTL)
            assertTrue(relay.view.hopCentres[0] > relay.view.hopCentres[1] && relay.view.hopCentres[1] > relay.view.hopCentres[2])
            assertPainted("$width phone", colour(R.color.tone_waiting), relay.dot(0))
            assertDashed("$width link", colour(R.color.tone_waiting), relay.link(0))
            assertSolid("$width browser link", colour(R.color.relay_line), relay.link(1))
        }
    }

    @Test
    fun whenTheLabelsDoNotFitTheyMoveUnderTheDots() {
        val wide = render(RelayHops(OK, OK, OK, OK, OK))
        // 200 dp: too narrow for three labels and two links on one line.
        val narrow = render(RelayHops(OK, WAITING, OK, OK, OK), width = 600)
        assertTrue(narrow.view.height > wide.view.height)
        assertPainted("narrow phone", colour(R.color.relay_text), narrow.dot(0))
        assertDashed("narrow link", colour(R.color.tone_waiting), narrow.link(0))
        // The dots still run the full width, in order.
        assertTrue(narrow.view.hopCentres[0] < narrow.view.hopCentres[1] && narrow.view.hopCentres[1] < narrow.view.hopCentres[2])
        assertTrue(narrow.view.linkEnds[1] - narrow.view.linkStarts[1] > 30)
    }
}
