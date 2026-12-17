package dev.phonerelay

import android.content.Context
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject

/** Confirms the enrollment by reading the receiver's session over Tailscale Serve, which knows the owner by login. */
internal class ReceiverRegistrationGateway(private val context: Context) : RegistrationGateway {
    override suspend fun currentOwner(): String? =
        withContext(Dispatchers.IO) { PairingIdentityStore(context).read()?.takeIf { it.optBoolean("enrolled") }?.getString("owner") }

    override suspend fun confirm(owner: String) =
        withContext(Dispatchers.IO) {
            val identities = PairingIdentityStore(context)
            val identity =
                identities.read()?.takeIf { it.optBoolean("enrolled") && it.getString("owner") == owner }
                    ?: throw ConnectionCheckException(setUpLostProblem)
            val session =
                try {
                    PairingReceiverClient(identity.getString("origin")).call("/api/mirroring/session") { identities.current() }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    throw ConnectionCheckException(connectionProblem(error), error)
                }
            requireEnrolled(identity, session)
        }
}

/** The receiver's session must name this installation and key; another phone, or none, means setting up again. */
internal fun requireEnrolled(
    identity: JSONObject,
    session: JSONObject,
) {
    try {
        PairingProtocol.matchSession(identity, session)
    } catch (error: Exception) {
        throw ConnectionCheckException(setUpLostProblem, error)
    }
}
