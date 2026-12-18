package dev.phonerelay

import android.content.Context
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject

/** Confirms the enrollment by reading the receiver's session over Tailscale Serve, which knows the owner by login. */
internal class ReceiverRegistrationGateway(private val context: Context) : RegistrationGateway {
    override suspend fun currentOwner(): String? =
        withContext(Dispatchers.IO) { EnrolledInstallation.of(PairingIdentityStore(context).read())?.owner }

    override suspend fun confirm(owner: String) =
        withContext(Dispatchers.IO) {
            val identities = PairingIdentityStore(context)
            val installation =
                EnrolledInstallation.of(identities.read())?.takeIf { it.owner == owner }
                    ?: throw ConnectionCheckException(setUpLostProblem)
            val session =
                try {
                    PairingReceiverClient(installation.origin).call("/api/mirroring/session") { identities.current() }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    throw ConnectionCheckException(connectionProblem(error), error)
                }
            requireEnrolled(installation, session)
        }
}

/** The receiver's session must name this installation and key; another phone, or none, means setting up again. */
internal fun requireEnrolled(
    installation: EnrolledInstallation,
    session: JSONObject,
) {
    try {
        installation.matchSession(session)
    } catch (error: Exception) {
        throw ConnectionCheckException(setUpLostProblem, error)
    }
}
