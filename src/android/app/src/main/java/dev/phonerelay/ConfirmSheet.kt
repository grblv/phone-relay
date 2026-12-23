package dev.phonerelay

import android.annotation.SuppressLint
import android.app.Activity
import android.view.LayoutInflater
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.TextView
import androidx.annotation.StringRes
import androidx.core.view.isVisible
import androidx.core.widget.doAfterTextChanged
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialog

/**
 * Asks in a bottom sheet before [confirmed] runs. Only its own button does that; closing the sheet in any other way
 * changes nothing. With [browserName], the owner edits that name, and can confirm only one the phone accepts.
 */
@SuppressLint("InflateParams")
internal fun Activity.confirmSheet(
    title: String,
    text: String,
    @StringRes confirm: Int,
    address: String? = null,
    details: String? = null,
    browserName: String? = null,
    confirmed: (String?) -> Unit,
): BottomSheetDialog {
    val dialog = BottomSheetDialog(this)
    // A dialog's content has no parent view to inflate against.
    val view = LayoutInflater.from(dialog.context).inflate(R.layout.sheet_confirm, null)

    fun show(
        id: Int,
        value: String?,
    ) = view.findViewById<TextView>(id).run {
        this.text = value
        isVisible = value != null
    }
    show(R.id.confirm_title, title)
    show(R.id.confirm_address, address)
    show(R.id.confirm_text, text)
    show(R.id.confirm_details, details)
    val yes = view.findViewById<Button>(R.id.confirm_yes)
    yes.setText(confirm)
    val field = view.findViewById<EditText>(R.id.confirm_name)

    fun name() = PairingProtocol.browserName(field.text.toString())
    if (browserName != null) {
        view.findViewById<View>(R.id.confirm_name_input).isVisible = true
        field.setText(browserName)
        yes.isEnabled = name() != null
        field.doAfterTextChanged { yes.isEnabled = name() != null }
    }
    yes.setOnClickListener {
        dialog.dismiss()
        confirmed(if (browserName == null) null else name())
    }
    view.findViewById<View>(R.id.confirm_cancel).setOnClickListener { dialog.dismiss() }
    dialog.setContentView(view)
    dialog.keepSecure(this)
    // Its buttons are never below the edge of the screen.
    dialog.behavior.skipCollapsed = true
    dialog.behavior.state = BottomSheetBehavior.STATE_EXPANDED
    dialog.show()
    return dialog
}
