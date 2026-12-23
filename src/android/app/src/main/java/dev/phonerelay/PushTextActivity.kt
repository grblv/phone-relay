package dev.phonerelay

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity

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

/**
 * What the chat shows: why the box is hidden, unless the browsers are still being cleared, or can't be until the owner
 * acts. Turning mirroring off doesn't settle that.
 */
internal fun chatReadiness(
    blocker: MirroringReadiness?,
    readiness: MirroringReadiness,
): MirroringReadiness =
    when (readiness) {
        MirroringReadiness.CLEANUP_PENDING,
        MirroringReadiness.RESETTING,
        MirroringReadiness.CREDENTIALS_REJECTED,
        MirroringReadiness.UNAPPROVED_RECIPIENT,
        -> readiness
        else -> blocker ?: readiness
    }

/** What another app shared: its title, unless the text repeats it, on the line above the text. */
internal fun sharedText(intent: Intent): String {
    val text = intent.getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString().orEmpty()
    val title = intent.getStringExtra(Intent.EXTRA_SUBJECT)?.trim().orEmpty()
    return if (title.isEmpty() || title in text) text else "$title\n$text"
}

/** The chat on its own, for sharing to Phone Relay and for a received text's notification: Back returns to the other app. */
class PushTextActivity : ComponentActivity() {
    private lateinit var chat: ChatPanel

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // mirroringHomeStatus offers nothing else.
        chat = ChatPanel(this, savedInstanceState, ::runMirroringAction)
        val received = intent.getStringExtra(RECEIVED_TEXT)
        received?.let(chat::reveal)
        if (savedInstanceState == null) {
            received?.let(chat::expand)
            if (intent.action == Intent.ACTION_SEND) chat.field.setText(sharedText(intent))
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        chat.save(outState)
    }

    override fun onResume() {
        super.onResume()
        chat.resume()
    }

    companion object {
        /** The received text whose notification was tapped. */
        const val RECEIVED_TEXT = "received-text"
    }
}
