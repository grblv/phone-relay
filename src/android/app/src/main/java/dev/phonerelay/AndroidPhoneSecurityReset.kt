package dev.phonerelay

import android.content.Context

internal val PhoneResetStatus.messageResource: Int?
    get() =
        when (this) {
            PhoneResetStatus.NONE -> null
            PhoneResetStatus.PENDING -> R.string.mirroring_reset_pending
            PhoneResetStatus.FAILED -> R.string.mirroring_reset_failed
            PhoneResetStatus.LOCAL_FAILED -> R.string.mirroring_reset_local_failed
            PhoneResetStatus.UNAVAILABLE -> R.string.mirroring_reset_unavailable
        }

internal object AndroidPhoneSecurityReset {
    @Volatile private var instance: PhoneSecurityReset? = null

    fun get(context: Context): PhoneSecurityReset =
        instance ?: synchronized(this) {
            instance ?: context.applicationContext.let { app ->
                PhoneSecurityReset(
                    PhoneResetStore(app),
                    prepareLegacy = {
                        val identities = PairingIdentityStore(app)
                        identities.read()?.let { state ->
                            // Legacy pending enrollment also needs its code commitment, never the code itself.
                            val pending = state.optJSONObject("pending")
                            if (!state.has("enrollmentHash") && pending?.optString("path") == "/api/mirroring/enroll") {
                                state.put("enrollmentHash", PairingProtocol.digest(pending.getJSONObject("body").getString("token")))
                            }
                            identities.prepareReset(state)
                        }
                    },
                    forgetConnection = { PhoneRegistration.forgetConnection(app) },
                    send = { origin, jws -> PairingReceiverClient(origin).destroy(jws) },
                )
            }.also { instance = it }
        }
}
