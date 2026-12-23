package dev.phonerelay

import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.EditText
import androidx.activity.ComponentActivity
import com.google.android.material.bottomsheet.BottomSheetDialog
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class ConfirmSheetTest {
    private lateinit var screen: ComponentActivity
    private val confirmed = mutableListOf<String?>()

    @Before
    fun setUp() {
        val controller = Robolectric.buildActivity(ComponentActivity::class.java)
        screen = controller.get()
        screen.setTheme(R.style.Theme_PhoneRelay)
        controller.setup()
    }

    private fun ask(browserName: String? = null) =
        screen.confirmSheet("Pair a browser", "Approve?", R.string.pairing_approve, browserName = browserName, confirmed = confirmed::add)

    private val BottomSheetDialog.yes get() = findViewById<Button>(R.id.confirm_yes)!!

    @Test
    fun onlyTheButtonConfirms() {
        ask().findViewById<View>(R.id.confirm_cancel)!!.performClick()
        ask().cancel()
        ask().dismiss()
        assertEquals(emptyList<String?>(), confirmed)
        val sheet = ask()
        assertEquals("Approve", sheet.yes.text.toString())
        sheet.yes.performClick()
        assertEquals(listOf<String?>(null), confirmed)
        assertFalse(sheet.isShowing)
    }

    @Test
    fun aBrowserIsConfirmedOnlyWithANameThePhoneAccepts() {
        val sheet = ask(browserName = "")
        assertFalse(sheet.yes.isEnabled)
        sheet.findViewById<EditText>(R.id.confirm_name)!!.setText("Work laptop")
        assertTrue(sheet.yes.isEnabled)
        sheet.yes.performClick()
        assertEquals(listOf<String?>("Work laptop"), confirmed)
    }

    @Test
    fun overAScreenThatBlocksScreenshotsTheSheetBlocksThemToo() {
        fun secure(sheet: BottomSheetDialog) = sheet.window!!.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE != 0
        assertFalse(secure(ask()))
        screen.window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        assertTrue(secure(ask()))
    }
}
