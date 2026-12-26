package dev.phonerelay

import android.app.Dialog
import android.os.Bundle
import android.view.View
import android.widget.Button
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.google.android.material.button.MaterialButton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Phone connection settings: the connection status and **Disconnect this phone**. */
class PhoneConnectionActivity : ComponentActivity() {
    private lateinit var connection: RegistrationChecker
    private var disconnecting = false

    /** The owner asked for a check, and it runs. */
    private var checking = false
    private var checkFailure: String? = null
    private var consent: Dialog? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_phone_connection)
        findViewById<View>(R.id.phone_connection_screen).padForSystemBars()
        connection = PhoneRegistration.checker(applicationContext)
        findViewById<Button>(R.id.disconnect).setOnClickListener { confirmDisconnect() }
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                connection.status.collect { render() }
            }
        }
    }

    private fun run(action: HomeAction) {
        when (action) {
            HomeAction.SET_UP -> startActivity(SetupActivity.guide(this))
            HomeAction.SET_UP_AGAIN -> consent = confirmSetUpAgain()
            HomeAction.RETRY_CONNECTION ->
                lifecycleScope.launch {
                    checking = true
                    checkFailure = null
                    render()
                    checkFailure =
                        try {
                            PhoneRegistration.checkForeground(applicationContext, ConnectionCheck.APP_OPEN)
                            null
                        } catch (exception: Exception) {
                            if (exception is CancellationException) throw exception
                            getString(R.string.connection_failed, failureReason(exception))
                        }
                    checking = false
                    render()
                }
            // phoneConnectionStatus never offers these.
            HomeAction.OPEN_NOTIFICATION_ACCESS, HomeAction.SELECT_APPS, HomeAction.PAIR_BROWSER, HomeAction.REVIEW_BROWSERS,
            HomeAction.OPEN_MIRRORING, HomeAction.SYNC_NOW, HomeAction.OPEN_PHONE_CONNECTION,
            -> Unit
        }
    }

    override fun onResume() {
        super.onResume()
        render()
    }

    override fun onPause() {
        consent?.dismiss()
        consent = null
        super.onPause()
    }

    private fun render() {
        val status = if (checking) ConnectionStatus.Unregistered else connection.status.value
        findViewById<StatusCard>(R.id.phone_connection_status)
            .show(phoneConnectionStatus(status, checkFailure).content(this, run = ::run))
        val setUp = connection.connected
        findViewById<TextView>(R.id.phone_connection_state).text =
            getString(if (setUp) R.string.phone_connection_set_up else R.string.phone_connection_not_set_up)
        val unconfirmed = AndroidPhoneSecurityReset.get(applicationContext).unconfirmedReceivers()
        findViewById<TextView>(R.id.phone_connection_old_receiver).apply {
            visibility = if (unconfirmed.isEmpty()) View.GONE else View.VISIBLE
            text = getString(R.string.phone_connection_old_receiver, unconfirmed.joinToString())
        }
        findViewById<MaterialButton>(R.id.disconnect).apply {
            // An enrollment the receiver refused for good is saved but never connected; only a reset clears it.
            visibility = if (setUp || PairingIdentityStore(applicationContext).saved) View.VISIBLE else View.GONE
            isEnabled = !disconnecting
            val loading = if (disconnecting) StatusTone.WAITING.icon(loading = true) else 0
            if (needsIcon(loading)) {
                setIconResource(loading)
                icon.startMoving()
            }
        }
    }

    private fun confirmDisconnect() {
        if (consent?.isShowing == true) return
        consent =
            confirmSheet(getString(R.string.disconnect_title), getString(R.string.disconnect_text), R.string.disconnect_confirm) {
                disconnect()
            }
    }

    private fun disconnect() {
        if (disconnecting) return
        val failure = findViewById<TextView>(R.id.phone_connection_failure)
        lifecycleScope.launch {
            disconnecting = true
            failure.visibility = View.GONE
            render()
            try {
                // A connection check still in flight is fenced by the checker's generation.
                withContext(Dispatchers.IO) { PhoneRegistration.disconnect(applicationContext) }
            } catch (exception: Exception) {
                if (exception is CancellationException) throw exception
                failure.text = getString(R.string.disconnect_failed, failureReason(exception))
                failure.visibility = View.VISIBLE
            } finally {
                disconnecting = false
                render()
            }
        }
    }
}
