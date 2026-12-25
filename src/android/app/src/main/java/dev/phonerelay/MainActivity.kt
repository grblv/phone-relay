package dev.phonerelay

import android.content.Intent
import android.os.Bundle
import android.view.View
import androidx.activity.ComponentActivity
import androidx.core.view.isVisible
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : ComponentActivity() {
    private lateinit var connection: RegistrationChecker
    private var checkInProgress = false

    /** The owner asked for a check, so it shows; the one at every opening runs unseen. */
    private var retrying = false
    private var checkFailure: String? = null
    private lateinit var reset: PhoneSecurityReset

    /** Internal for tests and the emulator screenshot showcase. */
    internal lateinit var chat: ChatPanel
        private set

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (openGuide()) return
        connection = PhoneRegistration.checker(applicationContext)
        reset = AndroidPhoneSecurityReset.get(applicationContext)
        chat =
            ChatPanel(this, savedInstanceState, ::run) {
                PhoneConnection(if (retrying) ConnectionStatus.Unregistered else connection.status.value, checkFailure, retrying)
            }
        findViewById<View>(R.id.home_mirroring_settings).apply {
            isVisible = true
            setOnClickListener { run(HomeAction.OPEN_MIRRORING) }
        }
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                connection.status.collect { chat.render() }
            }
        }
    }

    /** The setup guide stands in for this screen until setup is finished. */
    private fun openGuide(): Boolean =
        SetupActivity.needed(applicationContext).also { needed ->
            if (needed) {
                startActivity(SetupActivity.guide(this))
                finish()
            }
        }

    override fun onResume() {
        super.onResume()
        // Disconnecting on another screen leaves nothing for this one to show.
        if (isFinishing || openGuide()) return
        // Settings, permissions and enrollment may have changed on another screen.
        chat.resume()
        lifecycleScope.launch {
            try {
                withContext(Dispatchers.IO) { reset.resumeLocalReset() }
                // Also before enrollment is known: the check learns the owner from a new enrollment.
                checkConnection()
                if (reset.status.value != PhoneResetStatus.NONE) {
                    withContext(Dispatchers.IO) { PhoneResetWorker.enqueue(applicationContext) }
                }
            } catch (exception: Exception) {
                if (exception is CancellationException) throw exception
                chat.render(PhoneResetStatus.LOCAL_FAILED)
                withContext(Dispatchers.IO) { PhoneResetWorker.enqueue(applicationContext) }
            }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        if (::chat.isInitialized) chat.save(outState)
    }

    private fun run(action: HomeAction) {
        when (action) {
            HomeAction.SET_UP -> startActivity(SetupActivity.guide(this))
            HomeAction.SET_UP_AGAIN -> confirmSetUpAgain()
            HomeAction.RETRY_CONNECTION -> {
                checkFailure = null
                retrying = true
                checkConnection()
                chat.render()
            }
            HomeAction.OPEN_PHONE_CONNECTION -> startActivity(Intent(this, PhoneConnectionActivity::class.java))
            else -> runMirroringAction(action)
        }
    }

    private fun checkConnection() {
        if (checkInProgress) return
        lifecycleScope.launch {
            checkInProgress = true
            try {
                PhoneRegistration.checkForeground(applicationContext, ConnectionCheck.APP_OPEN)
                checkFailure = null
            } catch (exception: Exception) {
                if (exception is CancellationException) throw exception
                checkFailure = getString(R.string.connection_failed, failureReason(exception))
            } finally {
                checkInProgress = false
                retrying = false
                chat.render()
            }
        }
    }
}
