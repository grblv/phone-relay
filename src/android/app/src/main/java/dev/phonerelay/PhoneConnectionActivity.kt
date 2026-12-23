package dev.phonerelay

import android.os.Bundle
import android.view.View
import android.widget.Button
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Phone connection settings: the connection status and **Disconnect this phone**. */
class PhoneConnectionActivity : ComponentActivity() {
    private lateinit var connection: RegistrationChecker
    private var disconnecting = false
    private var checkFailure: String? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_phone_connection)
        ViewCompat.setOnApplyWindowInsetsListener(findViewById(R.id.phone_connection_screen)) { view, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }
        connection = PhoneRegistration.checker(applicationContext)
        findViewById<Button>(R.id.disconnect).setOnClickListener { disconnect() }
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                connection.status.collect { render() }
            }
        }
    }

    private fun run(action: HomeAction) {
        when (action) {
            HomeAction.SET_UP -> startActivity(SetupActivity.guide(this))
            HomeAction.SET_UP_AGAIN -> confirmSetUpAgain()
            HomeAction.RETRY_CONNECTION ->
                lifecycleScope.launch {
                    checkFailure =
                        try {
                            PhoneRegistration.checkForeground(applicationContext, ConnectionCheck.APP_OPEN)
                            null
                        } catch (exception: Exception) {
                            if (exception is CancellationException) throw exception
                            getString(R.string.connection_failed, failureReason(exception))
                        }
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

    private fun render() {
        findViewById<StatusCard>(R.id.phone_connection_status)
            .show(phoneConnectionStatus(connection.status.value, checkFailure).content(this, run = ::run))
        val setUp = connection.connected
        findViewById<TextView>(R.id.phone_connection_state).text =
            getString(if (setUp) R.string.phone_connection_set_up else R.string.phone_connection_not_set_up)
        val unconfirmed = AndroidPhoneSecurityReset.get(applicationContext).unconfirmedReceivers()
        findViewById<TextView>(R.id.phone_connection_old_receiver).apply {
            visibility = if (unconfirmed.isEmpty()) View.GONE else View.VISIBLE
            text = getString(R.string.phone_connection_old_receiver, unconfirmed.joinToString())
        }
        findViewById<Button>(R.id.disconnect).apply {
            // An enrollment the receiver refused for good is saved but never connected; only a reset clears it.
            visibility = if (setUp || PairingIdentityStore(applicationContext).saved) View.VISIBLE else View.GONE
            isEnabled = !disconnecting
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
