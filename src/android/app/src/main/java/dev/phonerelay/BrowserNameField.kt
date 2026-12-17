package dev.phonerelay

import android.app.AlertDialog
import android.content.Context
import android.content.DialogInterface
import android.text.InputType
import android.widget.EditText
import android.widget.FrameLayout
import androidx.core.widget.doAfterTextChanged

/** A single-line field for a browser's name, inset for an alert dialog. */
internal class BrowserNameField(context: Context, initial: String?) {
    val input =
        EditText(context).apply {
            setSingleLine()
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_WORDS
            hint = context.getString(R.string.browser_name_hint)
            setText(initial.orEmpty())
        }
    val view =
        FrameLayout(context).apply {
            val inset = (20 * context.resources.displayMetrics.density).toInt()
            setPadding(inset, 0, inset, 0)
            addView(input)
        }

    /** The name the phone accepts, or null while the text is not one. */
    val name: String? get() = PairingProtocol.browserName(input.text.toString())

    /** Shows [dialog] with its positive button enabled only while the field holds an accepted name. */
    fun show(dialog: AlertDialog): AlertDialog {
        dialog.show()
        val positive = dialog.getButton(DialogInterface.BUTTON_POSITIVE)
        positive.isEnabled = name != null
        input.doAfterTextChanged { positive.isEnabled = name != null }
        return dialog
    }
}
