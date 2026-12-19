package dev.phonerelay

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat

/** Why a push can't be sent even later without the owner, or null when pushing works. */
internal fun pushTextBlocker(
    undecided: Boolean,
    enabled: Boolean,
    access: Boolean,
    readiness: MirroringReadiness,
): MirroringReadiness? =
    when {
        undecided -> MirroringReadiness.PAIRING_REQUIRED
        !enabled -> MirroringReadiness.STOPPED
        !access -> MirroringReadiness.ACCESS_REQUIRED
        readiness == MirroringReadiness.PAIRING_REQUIRED -> readiness
        else -> null
    }

/** What another app shared: its title, unless the text repeats it, on the line above the text. */
internal fun sharedText(intent: Intent): String {
    val text = intent.getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString().orEmpty()
    val title = intent.getStringExtra(Intent.EXTRA_SUBJECT)?.trim().orEmpty()
    return if (title.isEmpty() || title in text) text else "$title\n$text"
}

/** **Push text**: the screen that sharing to Phone Relay and a received text's notification open. */
class PushTextActivity : ComponentActivity() {
    private lateinit var panel: PushTextPanel

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_push_text)
        ViewCompat.setOnApplyWindowInsetsListener(findViewById(R.id.push_text_screen)) { view, insets ->
            val bars =
                insets.getInsets(
                    WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout() or WindowInsetsCompat.Type.ime(),
                )
            view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }
        panel = PushTextPanel(this, savedInstanceState, showsProblem = true)
        if (savedInstanceState == null) {
            intent.getStringExtra(RECEIVED_TEXT)?.let(panel.expanded::add)
            if (intent.action == Intent.ACTION_SEND) panel.field.setText(sharedText(intent))
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        panel.save(outState)
    }

    override fun onResume() {
        super.onResume()
        panel.resume()
    }

    companion object {
        /** The received text whose notification was tapped. */
        const val RECEIVED_TEXT = "received-text"
    }
}
