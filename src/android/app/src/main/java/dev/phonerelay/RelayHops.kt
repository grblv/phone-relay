package dev.phonerelay

import androidx.annotation.StringRes

/** One part of the relay, or a link between two parts, as this phone sees it. */
enum class HopState(
    /** The part's colour, icon and word; null for a part this phone cannot see. */
    val tone: StatusTone?,
) {
    OK(StatusTone.OK),
    WAITING(StatusTone.WAITING),
    ACTION(StatusTone.ACTION),
    FAILED(StatusTone.FAILED),
    OFF(StatusTone.OFF),
    UNKNOWN(null),
    ;

    @get:StringRes val word: Int get() = tone?.label ?: R.string.relay_unknown
}

/** This phone, the receiver and the paired browsers, and the two links between them. */
data class RelayHops(
    val phone: HopState,
    val phoneLink: HopState,
    val receiver: HopState,
    val browserLink: HopState,
    val browsers: HopState,
)

/**
 * Which part of the relay the home statuses are about, so a break shows where it is. A link out of a phone that
 * is not fine carries the phone's state, because nothing leaves it. The browsers are fine only once a sync has
 * reached them; until then this phone cannot tell, and after a restart it cannot read its pairing before unlock.
 */
internal fun relayHops(
    connection: ConnectionStatus,
    checkFailure: String?,
    mirroring: MirroringReadiness,
    reset: PhoneResetStatus,
): RelayHops {
    val notSetUp =
        connection == ConnectionStatus.NotEnrolled || (connection as? ConnectionStatus.Failed)?.problem?.requiresSetup == true
    val phone =
        when {
            reset == PhoneResetStatus.PENDING -> HopState.WAITING
            reset != PhoneResetStatus.NONE -> HopState.FAILED
            notSetUp -> HopState.ACTION
            else ->
                when (mirroring) {
                    MirroringReadiness.STOPPED -> HopState.OFF
                    MirroringReadiness.RESETTING, MirroringReadiness.UNLOCK_REQUIRED, MirroringReadiness.AWAITING_LISTENER ->
                        HopState.WAITING
                    MirroringReadiness.ACCESS_REQUIRED -> HopState.ACTION
                    MirroringReadiness.PAYLOAD_TOO_LARGE -> HopState.FAILED
                    else -> HopState.OK
                }
        }
    val receiver =
        when {
            notSetUp -> HopState.UNKNOWN
            checkFailure != null || connection is ConnectionStatus.Failed -> HopState.FAILED
            connection == ConnectionStatus.Unregistered -> HopState.UNKNOWN
            else -> HopState.OK
        }
    val phoneLink =
        when {
            phone != HopState.OK -> phone
            receiver == HopState.FAILED -> HopState.FAILED
            connection == ConnectionStatus.Unregistered -> HopState.WAITING
            mirroring == MirroringReadiness.AWAITING_SYNC -> HopState.WAITING
            mirroring == MirroringReadiness.CREDENTIALS_REJECTED -> HopState.ACTION
            mirroring == MirroringReadiness.FAILED -> HopState.FAILED
            else -> HopState.OK
        }
    val browsers =
        when {
            notSetUp || reset != PhoneResetStatus.NONE -> HopState.UNKNOWN
            mirroring == MirroringReadiness.SYNCED -> HopState.OK
            mirroring == MirroringReadiness.PAIRING_REQUIRED || mirroring == MirroringReadiness.UNAPPROVED_RECIPIENT -> HopState.ACTION
            mirroring == MirroringReadiness.RECIPIENT_CHANGE_PENDING || mirroring == MirroringReadiness.AWAITING_BROWSER ||
                mirroring == MirroringReadiness.CLEANUP_PENDING -> HopState.WAITING
            else -> HopState.UNKNOWN
        }
    return RelayHops(phone, phoneLink, receiver, browsers, browsers)
}
