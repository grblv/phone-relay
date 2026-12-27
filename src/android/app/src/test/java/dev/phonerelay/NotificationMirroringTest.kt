package dev.phonerelay

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.OutputStream
import java.net.HttpURLConnection

class NotificationMirroringTest {
    @Test
    fun mirroringTurnsItselfOnOnceABrowserIsPairedAndSendsOnlyWithNotificationAccess() =
        runBlocking {
            val platform = Platform()
            platform.paired = false
            platform.access = false
            platform.sources = listOf(MirroringSource("one", "App", "Title", "Body", 1))
            val mirror = NotificationMirroring(platform)
            assertEquals(MirroringReadiness.PAIRING_REQUIRED, mirror.status.value.readiness)
            mirror.sourceChanged()
            assertEquals(MirroringReadiness.PAIRING_REQUIRED, mirror.status.value.readiness)
            assertTrue(platform.undecided)

            platform.paired = true
            mirror.recipientsChanged()
            mirror.sourceChanged()
            assertTrue(platform.enabled)
            assertEquals(MirroringReadiness.ACCESS_REQUIRED, mirror.status.value.readiness)
            assertEquals(0, platform.attempts)

            platform.access = true
            mirror.sourceObserved()
            mirror.sourceChanged()
            assertEquals(listOf("one"), platform.published.last().map { it.id })
            assertEquals(MirroringReadiness.SYNCED, mirror.status.value.readiness)
        }

    @Test
    fun theAppsAreOfferedBeforeAccessUntilTheOwnerOpensThemOrAllowsAccess() =
        runBlocking {
            for (opened in listOf(true, false)) {
                val platform = Platform()
                platform.access = false
                val mirror = NotificationMirroring(platform)
                mirror.sourceChanged()
                assertEquals(MirroringReadiness.ACCESS_REQUIRED, mirror.status.value.readiness)
                assertEquals(false, mirror.status.value.appsReviewed)
                if (opened) {
                    mirror.appsReviewed()
                } else {
                    platform.access = true
                    mirror.sourceChanged()
                    platform.access = false
                    mirror.sourceObserved()
                }
                assertEquals(MirroringReadiness.ACCESS_REQUIRED, mirror.status.value.readiness)
                assertEquals(true, mirror.status.value.appsReviewed)
            }
        }

    @Test
    fun aSwitchTheOwnerTurnedOffStaysOffWhenABrowserIsPaired() =
        runBlocking {
            val platform = Platform()
            platform.paired = false
            val mirror = NotificationMirroring(platform)
            mirror.settingsChanged(false)
            platform.paired = true
            mirror.recipientsChanged()
            mirror.sourceChanged()
            assertEquals(false, platform.choice)
            assertEquals(MirroringReadiness.STOPPED, mirror.status.value.readiness)
            assertTrue(platform.published.all { it.isEmpty() })
        }

    @Test
    fun aBoundedOutTestNeverClaimsPendingUploadEvenWhenPublicationFailsOrBacksOff() =
        runBlocking {
            val platform = Platform()
            platform.enabled = true
            val mirror = NotificationMirroring(platform)
            mirror.sendTestNotification()
            platform.testObservation = TestNotificationStage.AWAITING_UPLOAD
            platform.sources =
                (1..200).map { MirroringSource("newer-$it", "App", "Title", "Body", it.toLong()) } +
                MirroringSource("test", "Phone Relay", "Test", "Sample", 0, testAttempt = platform.testAttempt)
            platform.failure = java.io.IOException("Synthetic lost acknowledgement")
            mirror.sourceChanged()
            assertEquals(TestNotificationStage.NOT_INCLUDED, mirror.testStatus.value.stage)
            platform.connected = false
            mirror.observationChanged()
            assertEquals(TestNotificationStage.BLOCKED, mirror.testStatus.value.stage)
            platform.connected = true
            mirror.observationChanged()
            mirror.sourceChanged()
            assertEquals(TestNotificationStage.NOT_INCLUDED, mirror.testStatus.value.stage)
            assertEquals(1, platform.attempts)
        }

    @Test
    fun aConfirmedTestUploadRemainsConfirmedWhenLaterRenewalFailsOrTheListenerDisconnects() =
        runBlocking {
            val platform = Platform()
            platform.enabled = true
            val mirror = NotificationMirroring(platform)
            mirror.sendTestNotification()
            platform.testObservation = TestNotificationStage.AWAITING_UPLOAD
            platform.sources = listOf(MirroringSource("test", "Phone Relay", "Test", "Sample", 1, testAttempt = platform.testAttempt))
            mirror.sourceChanged()
            assertEquals(TestNotificationStage.UPLOADED, mirror.testStatus.value.stage)
            platform.failure = ReceiverOperationRejected(500)
            mirror.observationChanged()
            mirror.sourceChanged()
            assertEquals(MirroringReadiness.FAILED, mirror.status.value.readiness)
            assertEquals(TestNotificationStage.UPLOADED, mirror.testStatus.value.stage)
            platform.connected = false
            mirror.observationChanged()
            assertEquals(TestNotificationStage.UPLOADED, mirror.testStatus.value.stage)
        }

    @Test
    fun testUploadRequiresAcknowledgementOfThatExactObservedAttempt() =
        runBlocking {
            val platform = Platform()
            platform.enabled = true
            val mirror = NotificationMirroring(platform)
            mirror.sendTestNotification()
            assertEquals(TestNotificationStage.POSTED, mirror.testStatus.value.stage)
            platform.sources = listOf(MirroringSource("test", "Phone Relay", "Test", "Sample", 1, testAttempt = platform.testAttempt))
            platform.testObservation = TestNotificationStage.AWAITING_UPLOAD
            platform.acknowledgement = CompletableDeferred()
            val pending = async { mirror.sourceChanged() }
            yield()
            assertEquals(TestNotificationStage.AWAITING_UPLOAD, mirror.testStatus.value.stage)
            platform.acknowledgement!!.complete(Unit)
            pending.await()
            assertEquals(TestNotificationStage.UPLOADED, mirror.testStatus.value.stage)
            mirror.sendTestNotification()
            platform.acknowledgement = null
            mirror.sourceChanged() // A successful snapshot of the old test cannot acknowledge the new attempt.
            assertEquals(TestNotificationStage.NOT_INCLUDED, mirror.testStatus.value.stage)
        }

    @Test
    fun testFiltersAndEveryReadinessGateStayTruthfulWithoutForcingCaptureOrPostingSuccess() =
        runBlocking {
            val platform = Platform()
            platform.enabled = true
            val mirror = NotificationMirroring(platform)
            for (result in listOf(
                TestNotificationStage.POSTING_DENIED,
                TestNotificationStage.CHANNEL_BLOCKED,
                TestNotificationStage.POST_FAILED,
            )) {
                platform.testPostResult = result
                mirror.sendTestNotification()
                mirror.sourceChanged()
                assertEquals(result, mirror.testStatus.value.stage)
            }
            platform.testPostResult = TestNotificationStage.POSTED
            mirror.sendTestNotification()
            platform.sources = listOf(MirroringSource("test", "Phone Relay", "Test", "Sample", 1, testAttempt = platform.testAttempt))
            platform.testObservation = TestNotificationStage.AWAITING_UPLOAD
            platform.sourcePackages = mapOf("test" to "io.github.grblv.phonerelay")
            for (gate in listOf(
                MirroringReadiness.RESETTING,
                MirroringReadiness.STOPPED,
                MirroringReadiness.UNLOCK_REQUIRED,
                MirroringReadiness.ACCESS_REQUIRED,
                MirroringReadiness.PAIRING_REQUIRED,
                MirroringReadiness.AWAITING_LISTENER,
                MirroringReadiness.RECIPIENT_CHANGE_PENDING,
            )) {
                platform.resetFinished = gate != MirroringReadiness.RESETTING
                platform.enabled = gate != MirroringReadiness.STOPPED
                platform.storageAvailable = gate != MirroringReadiness.UNLOCK_REQUIRED
                platform.access = gate != MirroringReadiness.ACCESS_REQUIRED
                platform.paired = gate != MirroringReadiness.PAIRING_REQUIRED
                platform.connected = gate != MirroringReadiness.AWAITING_LISTENER
                platform.recipientChange = gate == MirroringReadiness.RECIPIENT_CHANGE_PENDING
                val observations = platform.observations
                mirror.observationChanged()
                mirror.sourceChanged()
                assertEquals(TestNotificationStatus(TestNotificationStage.BLOCKED, gate), mirror.testStatus.value)
                assertEquals(observations, platform.observations)
            }
            platform.recipientChange = false
            mirror.setAppSelected("io.github.grblv.phonerelay", false)
            mirror.sourceChanged()
            assertEquals(TestNotificationStage.FILTERED_APP, mirror.testStatus.value.stage)
            mirror.setAppSelected("io.github.grblv.phonerelay", true)
            mirror.setSkipSilentNotifications(true)
            for (importance in listOf(1, 2, 3, 4, null)) {
                platform.importance = if (importance == null) emptyMap() else mapOf("test" to importance)
                platform.sourcePackages = mapOf("test" to "io.github.grblv.phonerelay")
                mirror.observationChanged()
                mirror.sourceChanged()
                assertEquals(
                    if (importance in listOf(1, 2)) TestNotificationStage.FILTERED_IMPORTANCE else TestNotificationStage.UPLOADED,
                    mirror.testStatus.value.stage,
                )
                assertEquals(importance !in listOf(1, 2), platform.published.last().isNotEmpty())
            }
        }

    @Test
    fun offlineTestRemovalAndNewAttemptFenceLateAcknowledgementsAndOnlyCurrentStateRecovers() =
        runBlocking {
            val platform = Platform()
            platform.enabled = true
            val mirror = NotificationMirroring(platform)
            mirror.sendTestNotification()
            val first = MirroringSource("test", "Phone Relay", "Test", "Sample", 1, testAttempt = platform.testAttempt)
            platform.sources = listOf(first)
            platform.sourcePackages = mapOf("test" to "io.github.grblv.phonerelay")
            platform.testObservation = TestNotificationStage.AWAITING_UPLOAD
            platform.failure = java.io.IOException("Synthetic offline transport")
            mirror.sourceChanged()
            assertEquals(TestNotificationStage.AWAITING_UPLOAD, mirror.testStatus.value.stage)
            platform.sources = emptyList()
            platform.testObservation = TestNotificationStage.NOT_OBSERVED
            mirror.observationChanged()
            mirror.sourceChanged()
            assertEquals(TestNotificationStage.NOT_OBSERVED, mirror.testStatus.value.stage)
            platform.failure = null
            platform.time += 30_000
            mirror.sourceChanged()
            assertTrue(platform.published.last().isEmpty())
            assertEquals(TestNotificationStage.NOT_OBSERVED, mirror.testStatus.value.stage)

            mirror.sendTestNotification()
            platform.sources = listOf(first.copy(testAttempt = platform.testAttempt))
            platform.testObservation = TestNotificationStage.AWAITING_UPLOAD
            platform.acknowledgement = CompletableDeferred()
            val pending = async { mirror.sourceChanged() }
            yield()
            mirror.sendTestNotification()
            platform.acknowledgement!!.complete(Unit)
            pending.await()
            assertEquals(TestNotificationStage.POSTED, mirror.testStatus.value.stage)
            platform.acknowledgement = null
            platform.sources = listOf(first.copy(testAttempt = platform.testAttempt))
            platform.failure = ReceiverOperationRejected(500)
            mirror.sourceChanged()
            assertEquals(TestNotificationStage.UPLOAD_FAILED, mirror.testStatus.value.stage)
            platform.time += 30_000
            platform.failure = null
            mirror.sourceChanged()
            assertEquals(TestNotificationStage.UPLOADED, mirror.testStatus.value.stage)
        }

    @Test
    fun autonomousReconciliationReobservesUnchangedAndEmptyStateButNeverRenewsWithoutListenerOrStorage() =
        runBlocking {
            val platform = Platform()
            platform.enabled = true
            platform.sources = listOf(MirroringSource("active", "App", "Title", "Current", 1))
            val mirror = NotificationMirroring(platform)
            mirror.sourceChanged()
            platform.time += 12 * 60 * 60_000L
            platform.acceptedAt = 9_000_000L // Receiver acknowledgement, not the phone's observation clock.
            mirror.sourceChanged()
            assertEquals(2, platform.observations)
            assertEquals(platform.published.first(), platform.published.last())
            assertEquals(9_000_000L, mirror.status.value.acceptedAt)
            platform.connected = false
            mirror.sourceChanged()
            assertEquals(MirroringReadiness.AWAITING_LISTENER, mirror.status.value.readiness)
            assertEquals(2, platform.attempts)
            platform.connected = true
            platform.storageAvailable = false
            mirror.sourceChanged()
            assertEquals(MirroringReadiness.UNLOCK_REQUIRED, mirror.status.value.readiness)
            assertEquals(2, platform.observations)
            assertEquals(2, platform.attempts)
            platform.storageAvailable = true
            platform.sources = emptyList()
            platform.acceptedAt++
            mirror.sourceChanged()
            assertTrue(platform.published.last().isEmpty())
            assertEquals(MirroringReadiness.SYNCED, mirror.status.value.readiness)
            assertEquals(9_000_001L, mirror.status.value.acceptedAt)
        }

    @Test
    fun stoppingReportsPendingCleanupUntilAcknowledgedAndDoesNotKeepRenewingTheStoppedSnapshot() =
        runBlocking {
            val platform = Platform()
            val mirror = NotificationMirroring(platform)
            mirror.settingsChanged(true)
            mirror.sourceChanged()
            mirror.settingsChanged(false)
            assertTrue(mirror.status.value.cleanupPending)
            assertTrue(mirror.retryNeeded)
            platform.failure = java.io.IOException("Synthetic receiver unavailable")
            mirror.sourceChanged()
            // Mirroring is off, whether or not the receiver knows yet.
            assertEquals(MirroringReadiness.STOPPED, mirror.status.value.readiness)
            assertTrue(mirror.status.value.cleanupPending)
            repeat(10) {
                mirror.observationChanged()
                mirror.sourceChanged()
            }
            assertEquals(2, platform.attempts)
            platform.time += 30_000
            platform.failure = null
            mirror.sourceChanged()
            assertEquals(MirroringReadiness.STOPPED, mirror.status.value.readiness)
            assertEquals(false, mirror.status.value.cleanupPending)
            assertEquals(false, mirror.retryNeeded)
            val attempts = platform.attempts
            repeat(10) {
                mirror.observationChanged()
                mirror.sourceChanged()
            }
            assertEquals(attempts, platform.attempts)
            assertEquals(listOf("synced", "stopped"), platform.states)
        }

    @Test
    fun accessLossFencesInflightContentAndDurablyClearsBeforeRegrantRebuildsOnlyCurrentState() =
        runBlocking {
            val platform = Platform()
            var mirror = NotificationMirroring(platform)
            mirror.settingsChanged(true)
            platform.sources = listOf(MirroringSource("old", "App", "Old", "Obsolete", 1))
            platform.beforePublication = CompletableDeferred()
            val inflight = async { mirror.sourceChanged() }
            yield()
            platform.access = false
            mirror.observationChanged()
            assertEquals(MirroringReadiness.ACCESS_REQUIRED, mirror.status.value.readiness)
            platform.beforePublication!!.complete(Unit)
            inflight.await()
            platform.beforePublication = null
            assertTrue(platform.published.isEmpty())
            platform.failure = java.io.IOException("Synthetic offline receiver")
            mirror.sourceChanged()
            val observations = platform.observations
            assertTrue(platform.enabled)
            assertTrue(mirror.retryNeeded)
            mirror = NotificationMirroring(platform)
            platform.time += 30_000
            platform.failure = null
            platform.access = true
            platform.sources = listOf(MirroringSource("new", "App", "Now", "Current", 2))
            mirror.sourceChanged()
            assertEquals(listOf("setup-required", "synced"), platform.states)
            assertEquals(observations + 1, platform.observations)
            assertEquals(listOf("new"), platform.published.last().map { it.id })
            assertTrue(platform.paired)
        }

    @Test
    fun offlineStopSurvivesServiceRecreationAndClearsBeforeReenableWithoutLosingPairings() =
        runBlocking {
            val platform = Platform()
            var mirror = NotificationMirroring(platform)
            mirror.settingsChanged(true)
            platform.sources = listOf(MirroringSource("old", "App", "Old", "Removed while stopped", 1))
            mirror.sourceChanged()
            platform.failure = java.io.IOException("Synthetic offline receiver")
            mirror.settingsChanged(false)
            mirror.sourceChanged()
            mirror = NotificationMirroring(platform)
            platform.time += 30_000
            platform.failure = null
            platform.sources = listOf(MirroringSource("new", "App", "New", "Currently active", 2))
            mirror.settingsChanged(true)
            mirror.sourceChanged()
            assertEquals(listOf("synced", "stopped", "synced"), platform.states)
            assertEquals(listOf("new"), platform.published.last().map { it.id })
            assertTrue(platform.paired)
            assertEquals(MirroringReadiness.SYNCED, mirror.status.value.readiness)
        }

    @Test
    fun sourceChangesDuringAFailingRequestCannotBypassBackoffOrCredentialRejection() =
        runBlocking {
            for (credentials in listOf(false, true)) {
                val platform = Platform()
                platform.enabled = true
                platform.beforePublication = CompletableDeferred()
                platform.failure =
                    if (credentials) {
                        ReceiverOperationRejected(401, loginRefused = true)
                    } else {
                        java.io.IOException("Synthetic connection loss")
                    }
                val mirror = NotificationMirroring(platform)
                val inflight = async { mirror.sourceChanged() }
                yield()
                mirror.observationChanged()
                platform.beforePublication!!.complete(Unit)
                inflight.await()
                platform.beforePublication = null
                platform.failure = null
                mirror.sourceChanged()
                assertEquals(1, platform.attempts)
                assertEquals(
                    if (credentials) MirroringReadiness.CREDENTIALS_REJECTED else MirroringReadiness.FAILED,
                    mirror.status.value.readiness,
                )
                if (credentials) mirror.authorizationChanged() else platform.time += 30_000
                mirror.sourceChanged()
                assertEquals(2, platform.attempts)
                assertEquals(MirroringReadiness.SYNCED, mirror.status.value.readiness)
            }
        }

    @Test
    fun autonomousRevocationRecoveryBacksOffAndSurfacesCredentialRejectionWithoutLosingThePublicationFence() =
        runBlocking {
            val platform = Platform()
            platform.enabled = true
            platform.recipientFailure = RecipientRecoveryPendingException()
            val mirror = NotificationMirroring(platform)
            mirror.sourceChanged()
            assertEquals(MirroringReadiness.RECIPIENT_CHANGE_PENDING, mirror.status.value.readiness)
            repeat(20) {
                mirror.observationChanged()
                mirror.sourceChanged()
            }
            assertEquals(1, platform.recipientRecoveries)
            platform.time += 30_000
            platform.recipientFailure = ReceiverOperationRejected(401, loginRefused = true)
            mirror.sourceChanged()
            assertEquals(MirroringReadiness.CREDENTIALS_REJECTED, mirror.status.value.readiness)
            assertEquals(false, mirror.retryNeeded)
            assertTrue(platform.published.isEmpty())
            assertEquals(0, platform.observations)
            platform.recipientFailure = null
            mirror.authorizationChanged()
            mirror.sourceChanged()
            assertEquals(MirroringReadiness.SYNCED, mirror.status.value.readiness)
        }

    @Test
    fun anOlderInstallationWaitsForUnlockWithoutBackoffAndPublishesAtOnceWhenUnlocked() =
        runBlocking {
            val platform = Platform()
            platform.enabled = true
            platform.storageAvailable = false
            val mirror = NotificationMirroring(platform)
            platform.sources = listOf(MirroringSource("locked", "App", "Arrived", "While locked", 1))
            repeat(5) { mirror.sourceChanged() }
            assertEquals(MirroringReadiness.UNLOCK_REQUIRED, mirror.status.value.readiness)
            assertEquals(MirroringRetryState(), platform.retryState)
            assertEquals(0, platform.attempts)

            platform.storageAvailable = true
            mirror.sourceChanged()
            assertEquals(MirroringReadiness.SYNCED, mirror.status.value.readiness)
            assertEquals(listOf("locked"), platform.published.single().map { it.id })
        }

    @Test
    fun anUnapprovedRecipientRefusesPublicationVisiblyAndRetriesWithBackoffUntilRevoked() =
        runBlocking {
            val platform = Platform()
            platform.enabled = true
            platform.failure = UnapprovedRecipientException()
            val mirror = NotificationMirroring(platform)
            platform.sources = listOf(MirroringSource("held", "App", "Private", "Not for an unapproved browser", 1))
            mirror.sourceChanged()
            assertEquals(MirroringReadiness.UNAPPROVED_RECIPIENT, mirror.status.value.readiness)
            assertEquals(MirroringRetryState(1, 31_000, reason = MirroringReadiness.UNAPPROVED_RECIPIENT), platform.retryState)
            assertTrue(mirror.retryNeeded)
            assertTrue(platform.published.isEmpty())
            repeat(20) {
                mirror.observationChanged()
                mirror.sourceChanged()
            }
            assertEquals(1, platform.attempts)
            // The waiting phone keeps explaining why, also after the service is recreated.
            assertEquals(MirroringReadiness.UNAPPROVED_RECIPIENT, mirror.status.value.readiness)
            val recreated = NotificationMirroring(platform)
            recreated.sourceChanged()
            assertEquals(MirroringReadiness.UNAPPROVED_RECIPIENT, recreated.status.value.readiness)
            assertEquals(1, platform.attempts)
            platform.time += 30_000
            mirror.sourceChanged()
            assertEquals(2, platform.attempts)
            assertEquals(MirroringReadiness.UNAPPROVED_RECIPIENT, mirror.status.value.readiness)
            assertEquals(MirroringRetryState(2, 91_000, reason = MirroringReadiness.UNAPPROVED_RECIPIENT), platform.retryState)
            platform.failure = null
            platform.time += 60_000
            mirror.sourceChanged()
            assertEquals(MirroringReadiness.SYNCED, mirror.status.value.readiness)
            assertEquals(listOf("held"), platform.published.single().map { it.id })
        }

    @Test
    fun aNewNotificationEventLetsThePublishInFlightFinish() =
        runBlocking {
            val platform = Platform()
            platform.enabled = true
            val mirror = NotificationMirroring(platform)
            platform.sources = listOf(MirroringSource("download", "App", "Downloading", "40%", 1))
            platform.acknowledgement = CompletableDeferred()
            val pending = async { mirror.sourceChanged() }
            yield()
            platform.sources = listOf(MirroringSource("download", "App", "Downloading", "41%", 2))
            mirror.sourceObserved()
            platform.acknowledgement!!.complete(Unit)
            pending.await()
            assertEquals(MirroringReadiness.SYNCED, mirror.status.value.readiness)
        }

    @Test
    fun losingNotificationAccessStillFencesThePublishInFlight() =
        runBlocking {
            val platform = Platform()
            platform.enabled = true
            val mirror = NotificationMirroring(platform)
            platform.sources = listOf(MirroringSource("held", "App", "Title", "Body", 1))
            platform.acknowledgement = CompletableDeferred()
            val pending = async { mirror.sourceChanged() }
            yield()
            platform.access = false
            mirror.sourceObserved()
            platform.acknowledgement!!.complete(Unit)
            pending.await()
            assertEquals(MirroringReadiness.ACCESS_REQUIRED, mirror.status.value.readiness)
        }

    @Test
    fun aTestNotificationHeldUpByAnUnconfirmedBrowserSaysSoAndIsUploadedAfterwards() =
        runBlocking {
            val platform = Platform()
            platform.enabled = true
            val mirror = NotificationMirroring(platform)
            platform.testPostResult = TestNotificationStage.POSTED
            mirror.sendTestNotification()
            platform.sources = listOf(MirroringSource("test", "Phone Relay", "Test", "Sample", 1, testAttempt = platform.testAttempt))
            platform.testObservation = TestNotificationStage.AWAITING_UPLOAD
            platform.sourcePackages = mapOf("test" to "io.github.grblv.phonerelay")
            platform.failure = BrowserUnconfirmedException()
            repeat(2) {
                mirror.sourceChanged()
                assertEquals(
                    TestNotificationStatus(TestNotificationStage.BLOCKED, MirroringReadiness.AWAITING_BROWSER),
                    mirror.testStatus.value,
                )
            }

            platform.failure = null
            mirror.retryNow()
            mirror.sourceChanged()
            assertEquals(TestNotificationStage.UPLOADED, mirror.testStatus.value.stage)
        }

    @Test
    fun syncNowReplacesEveryResultAndLiftedWaitWithSyncingAtOnce() =
        runBlocking {
            val answers =
                mapOf<MirroringReadiness, Platform.() -> Unit>(
                    MirroringReadiness.SYNCED to {},
                    MirroringReadiness.FAILED to { failure = ReceiverOperationRejected(500) },
                    MirroringReadiness.CREDENTIALS_REJECTED to { failure = ReceiverOperationRejected(401, loginRefused = true) },
                    MirroringReadiness.PAYLOAD_TOO_LARGE to { failure = NotificationCapacityException() },
                    MirroringReadiness.UNAPPROVED_RECIPIENT to { failure = UnapprovedRecipientException() },
                    MirroringReadiness.AWAITING_BROWSER to { failure = BrowserUnconfirmedException() },
                    MirroringReadiness.UNLOCK_REQUIRED to { storageAvailable = false },
                    MirroringReadiness.AWAITING_LISTENER to { connected = false },
                )
            for ((readiness, cause) in answers) {
                val platform = Platform()
                platform.enabled = true
                platform.cause()
                val mirror = NotificationMirroring(platform)
                mirror.sourceChanged()
                assertEquals(readiness, mirror.status.value.readiness)
                mirror.syncNow()
                assertEquals("$readiness", MirroringReadiness.AWAITING_SYNC, mirror.status.value.readiness)
                // What still applies comes back.
                mirror.sourceChanged()
                assertEquals(readiness, mirror.status.value.readiness)
            }
        }

    @Test
    fun aSyncTheOwnerDidNotAskForLeavesTheLastSyncedTimeUntilItEnds() =
        runBlocking {
            val platform = Platform()
            platform.enabled = true
            val mirror = NotificationMirroring(platform)

            suspend fun statusesOfAPass(): List<Pair<MirroringReadiness, Long?>> {
                platform.acknowledgement = CompletableDeferred()
                val pending = async { mirror.sourceChanged() }
                yield()
                val during = mirror.status.value
                platform.acknowledgement!!.complete(Unit)
                pending.await()
                return listOf(during, mirror.status.value).map { it.readiness to it.acceptedAt }
            }
            val syncing = MirroringReadiness.AWAITING_SYNC to null
            assertEquals(listOf(syncing, MirroringReadiness.SYNCED to 1234L), statusesOfAPass())
            platform.acceptedAt = 5678
            assertEquals(listOf(MirroringReadiness.SYNCED to 1234L, MirroringReadiness.SYNCED to 5678L), statusesOfAPass())
            mirror.syncNow()
            assertEquals(listOf(syncing, MirroringReadiness.SYNCED to 5678L), statusesOfAPass())
        }

    @Test
    fun aRetryLeavesTheFailureInViewUntilItEndsButAWaitThatIsOverGivesWayToSyncing() =
        runBlocking {
            val results =
                mapOf<MirroringReadiness, Platform.() -> Unit>(
                    MirroringReadiness.FAILED to { failure = ReceiverOperationRejected(500) },
                    MirroringReadiness.CREDENTIALS_REJECTED to { failure = ReceiverOperationRejected(401, loginRefused = true) },
                    MirroringReadiness.PAYLOAD_TOO_LARGE to { failure = NotificationCapacityException() },
                    MirroringReadiness.UNAPPROVED_RECIPIENT to { failure = UnapprovedRecipientException() },
                    MirroringReadiness.AWAITING_BROWSER to { failure = BrowserUnconfirmedException() },
                )
            val waits =
                mapOf<MirroringReadiness, Platform.() -> Unit>(
                    MirroringReadiness.UNLOCK_REQUIRED to { storageAvailable = false },
                    MirroringReadiness.AWAITING_LISTENER to { connected = false },
                    MirroringReadiness.ACCESS_REQUIRED to { access = false },
                    MirroringReadiness.PAIRING_REQUIRED to { paired = false },
                    MirroringReadiness.RECIPIENT_CHANGE_PENDING to { recipientChange = true },
                )
            for ((readiness, cause) in results + waits) {
                val platform = Platform()
                platform.enabled = true
                platform.cause()
                val mirror = NotificationMirroring(platform)
                mirror.sourceChanged()
                val last = mirror.status.value
                assertEquals(readiness, last.readiness)

                platform.failure = null
                platform.storageAvailable = true
                platform.connected = true
                platform.access = true
                platform.paired = true
                platform.recipientChange = false
                mirror.ownerAsked()
                platform.acknowledgement = CompletableDeferred()
                val pending = async { mirror.sourceChanged() }
                yield()
                val during = mirror.status.value
                if (readiness in results) {
                    assertEquals(last, during)
                } else {
                    assertEquals("$readiness", MirroringReadiness.AWAITING_SYNC, during.readiness)
                }
                platform.acknowledgement!!.complete(Unit)
                pending.await()
                assertEquals("$readiness", MirroringReadiness.SYNCED, mirror.status.value.readiness)
            }
        }

    @Test
    fun aFilteredTestNotificationSaysSoDuringASyncThatLeavesTheLastSyncedTime() =
        runBlocking {
            val platform = Platform()
            platform.enabled = true
            val mirror = NotificationMirroring(platform)
            mirror.sourceChanged()
            platform.excludedPackages = setOf("io.github.grblv.phonerelay")
            mirror.sendTestNotification()
            platform.acknowledgement = CompletableDeferred()
            val pending = async { mirror.sourceChanged() }
            yield()
            assertEquals(MirroringReadiness.SYNCED, mirror.status.value.readiness)
            assertEquals(TestNotificationStage.FILTERED_APP, mirror.testStatus.value.stage)
            platform.acknowledgement!!.complete(Unit)
            pending.await()
        }

    @Test
    fun syncNowDoesNotClaimToSyncWhatCannotSync() =
        runBlocking {
            val blocked =
                mapOf<MirroringReadiness, Platform.() -> Unit>(
                    MirroringReadiness.STOPPED to { enabled = false },
                    MirroringReadiness.ACCESS_REQUIRED to { access = false },
                    MirroringReadiness.PAIRING_REQUIRED to { paired = false },
                    MirroringReadiness.RESETTING to { resetFinished = false },
                    MirroringReadiness.UNLOCK_REQUIRED to {
                        enabled = false
                        storageAvailable = false
                    },
                )
            for ((readiness, cause) in blocked) {
                val platform = Platform()
                platform.enabled = true
                platform.cause()
                val mirror = NotificationMirroring(platform)
                mirror.sourceChanged()
                assertEquals(readiness, mirror.status.value.readiness)
                mirror.syncNow()
                assertEquals(readiness, mirror.status.value.readiness)
            }
        }

    @Test
    fun aRestartedAppSaysThatMirroringIsOffOnlyWhenItIs() {
        val platform = Platform()
        platform.enabled = true
        assertEquals(MirroringReadiness.AWAITING_SYNC, NotificationMirroring(platform).status.value.readiness)
        platform.enabled = false
        assertEquals(MirroringReadiness.STOPPED, NotificationMirroring(platform).status.value.readiness)
    }

    @Test
    fun syncNowAndRecipientChangesLiftTheBackoffWait() =
        runBlocking {
            val platform = Platform()
            platform.enabled = true
            platform.failure = ReceiverOperationRejected(500)
            val mirror = NotificationMirroring(platform)
            platform.sources = listOf(MirroringSource("held", "App", "Title", "Body", 1))
            mirror.sourceChanged()
            assertEquals(MirroringReadiness.FAILED, mirror.status.value.readiness)

            mirror.syncNow()
            mirror.sourceChanged()
            assertEquals(2, platform.attempts)

            mirror.recipientsChanged()
            mirror.sourceChanged()
            assertEquals(3, platform.attempts)

            // Source events alone keep waiting.
            mirror.sourceObserved()
            mirror.sourceChanged()
            assertEquals(3, platform.attempts)
        }

    @Test
    fun theFirstAnswerAfterAnOutageLiftsTheWaitButNoneDoesWhileOnlyTheSyncFails() =
        runBlocking {
            val platform = Platform()
            platform.enabled = true
            platform.failure = ReceiverOperationRejected(500)
            val mirror = NotificationMirroring(platform)
            assertFalse("nothing waits", mirror.receiverAnswered(true))
            mirror.sourceChanged()
            repeat(3) { assertFalse(mirror.receiverAnswered(true)) }
            assertEquals(30_000L, mirror.retryDelayMillis)

            assertFalse(mirror.receiverAnswered(false))
            assertEquals(30_000L, mirror.retryDelayMillis)
            assertTrue(mirror.receiverAnswered(true))
            mirror.sourceChanged()
            assertEquals(2, platform.attempts)
            // The failure still counts, and the next answer changes nothing.
            assertFalse(mirror.receiverAnswered(true))
            assertEquals(60_000L, mirror.retryDelayMillis)
        }

    @Test
    fun aFailedSyncSaysWhatWentWrongUntilOneSucceedsWithoutQuotingContent() =
        runBlocking {
            val reasons =
                mapOf(
                    java.io.IOException("timeout") to "timeout",
                    ReceiverOperationRejected(500) to "Receiver rejected the operation [HTTP 500]",
                    org.json.JSONException("Value Private body cannot be converted") to "JSONException",
                )
            for ((failure, reason) in reasons) {
                val platform = Platform()
                platform.enabled = true
                platform.failure = failure
                NotificationMirroring(platform).sourceChanged()
                // A restarted app still waits, and still knows why.
                val mirror = NotificationMirroring(platform)
                mirror.sourceChanged()
                assertEquals(MirroringReadiness.FAILED, mirror.status.value.readiness)
                assertEquals(reason, mirror.status.value.failure)
                platform.failure = null
                mirror.syncNow()
                mirror.sourceChanged()
                assertEquals(MirroringReadiness.SYNCED, mirror.status.value.readiness)
                assertEquals(null, mirror.status.value.failure)
            }
        }

    @Test
    fun turningMirroringOffDuringABackoffClearsTheReceiverAtOnceAndStaysOffWhenThatFails() =
        runBlocking {
            val platform = Platform()
            platform.enabled = true
            platform.failure = java.io.IOException("Synthetic offline receiver")
            val mirror = NotificationMirroring(platform)
            repeat(3) {
                mirror.sourceChanged()
                platform.time = platform.retryState.notBefore
            }
            platform.time -= 60_000

            mirror.settingsChanged(false)
            mirror.sourceChanged()
            assertEquals(4, platform.attempts)
            assertEquals(MirroringReadiness.STOPPED, mirror.status.value.readiness)
            assertTrue(mirror.status.value.cleanupPending)
            assertTrue(mirror.retryNeeded)
            // The failure still counts: the next retry waits longer than the one before.
            assertEquals(240_000L, mirror.retryDelayMillis)
            mirror.sourceChanged()
            assertEquals(MirroringReadiness.STOPPED, mirror.status.value.readiness)

            platform.failure = null
            mirror.settingsChanged(false)
            mirror.sourceChanged()
            assertEquals(listOf("stopped"), platform.states)
            assertEquals(false, mirror.status.value.cleanupPending)
        }

    @Test
    fun transientBackoffSurvivesNewSourcesAndServiceRecreationButRetriesOnlyTheLatestActiveState() =
        runBlocking {
            val platform = Platform()
            platform.enabled = true
            platform.failure = java.io.IOException("Synthetic offline receiver")
            var mirror = NotificationMirroring(platform)
            platform.sources = listOf(MirroringSource("offline", "App", "Old", "Removed offline", 1))
            mirror.sourceChanged()
            assertEquals(1, platform.attempts)
            repeat(20) {
                mirror.observationChanged()
                mirror.sourceChanged()
            }
            mirror = NotificationMirroring(platform)
            mirror.sourceChanged()
            assertEquals(1, platform.attempts)
            platform.time += 30_000
            mirror.sourceChanged()
            assertEquals(2, platform.attempts)
            platform.time += 59_999
            mirror.sourceChanged()
            assertEquals(2, platform.attempts)
            platform.sources = listOf(MirroringSource("now", "App", "Current", "Only current state", 2))
            platform.failure = null
            platform.time++
            mirror.sourceChanged()
            assertEquals(3, platform.attempts)
            assertEquals(listOf("now"), platform.published.single().map { it.id })
            assertEquals(MirroringReadiness.SYNCED, mirror.status.value.readiness)
        }

    @Test
    fun unavailableStorageNeverObservesOrRenewsAndCredentialRejectionIsNotNetworkFailure() =
        runBlocking {
            val platform = Platform()
            platform.enabled = true
            platform.storageAvailable = false
            val mirror = NotificationMirroring(platform)
            mirror.sourceChanged()
            assertEquals(MirroringReadiness.UNLOCK_REQUIRED, mirror.status.value.readiness)
            assertTrue(mirror.retryNeeded)
            assertEquals(0, platform.observations)
            assertTrue(platform.published.isEmpty())
            platform.storageAvailable = true
            platform.failure = ReceiverOperationRejected(401, loginRefused = true)
            mirror.sourceChanged()
            assertEquals(MirroringReadiness.CREDENTIALS_REJECTED, mirror.status.value.readiness)
            assertEquals(false, mirror.retryNeeded)
            assertEquals(null, mirror.status.value.acceptedAt)
            assertTrue(platform.resetFinished)
            mirror.authorizationChanged()
            platform.failure = java.io.IOException("Synthetic network loss")
            mirror.sourceChanged()
            assertEquals(MirroringReadiness.FAILED, mirror.status.value.readiness)
            assertTrue(mirror.retryNeeded)
            platform.time += 30_000
            platform.connected = false
            platform.failure = null
            mirror.sourceChanged()
            assertEquals(MirroringReadiness.AWAITING_LISTENER, mirror.status.value.readiness)
            platform.sources = listOf(MirroringSource("current", "App", "Now", "Not an offline arrival", 10))
            platform.connected = true
            mirror.sourceChanged()
            assertEquals(listOf("current"), platform.published.last().map { it.id })
            assertEquals(MirroringReadiness.SYNCED, mirror.status.value.readiness)
            assertEquals(false, mirror.retryNeeded)
        }

    @Test
    fun pendingRecipientCutoverFencesInflightUploadStopsObservationAndRePairingRebuildsCurrentState() =
        runBlocking {
            val platform = Platform()
            val mirror = NotificationMirroring(platform)
            mirror.settingsChanged(true)
            platform.sources = listOf(MirroringSource("old", "Synthetic", "Old", "Before revocation", 1))
            platform.beforePublication = CompletableDeferred()
            val inflight = async { mirror.sourceChanged() }
            yield()
            platform.recipientChange = true
            mirror.recipientsChanged()
            platform.beforePublication!!.complete(Unit)
            inflight.await()
            assertTrue(platform.published.isEmpty())
            platform.beforePublication = null
            val observations = platform.observations
            mirror.sourceChanged()
            assertEquals(MirroringReadiness.RECIPIENT_CHANGE_PENDING, mirror.status.value.readiness)
            assertEquals(observations, platform.observations)
            platform.recipientChange = false
            platform.paired = false
            mirror.recipientsChanged()
            mirror.sourceChanged()
            assertEquals(MirroringReadiness.PAIRING_REQUIRED, mirror.status.value.readiness)
            assertEquals(observations, platform.observations)
            platform.sources = listOf(MirroringSource("new", "Synthetic", "New", "Currently active", 2))
            platform.paired = true
            mirror.recipientsChanged()
            mirror.sourceChanged()
            assertEquals(listOf("new"), platform.published.last().map { it.id })
            assertEquals(MirroringReadiness.SYNCED, mirror.status.value.readiness)
        }

    @Test
    fun aRecipientChangeOnALockedPhoneThatSyncsOnlyWhileUnlockedWaitsForUnlockWithoutBackoff() =
        runBlocking {
            val platform = Platform()
            platform.enabled = true
            val mirror = NotificationMirroring(platform)
            platform.sources = listOf(MirroringSource("waiting", "App", "Arrived", "Before the browser confirmed", 1))
            // Sync only while unlocked is on and the phone locked straight after approving the browser.
            platform.storageAvailable = false
            mirror.recipientsChanged()
            mirror.sourceChanged()
            assertEquals(MirroringReadiness.UNLOCK_REQUIRED, mirror.status.value.readiness)
            assertEquals(MirroringRetryState(), platform.retryState)
            assertEquals(0, platform.attempts)
            platform.storageAvailable = true
            mirror.sourceChanged()
            assertEquals(listOf("waiting"), platform.published.single().map { it.id })
            assertEquals(MirroringReadiness.SYNCED, mirror.status.value.readiness)
        }

    @Test
    fun skipSilentDefaultsOffAndOnlyLowAndMinAreExcludedWhenEnabled() =
        runBlocking {
            val platform = Platform()
            val mirror = NotificationMirroring(platform)
            mirror.settingsChanged(true)
            val ids = listOf("min", "low", "default-dnd", "high-muted", "max", "missing", "unspecified", "none")
            platform.sources = ids.map { MirroringSource(it, "Synthetic", it, "Sample", 10) }
            platform.importance =
                mapOf("min" to 1, "low" to 2, "default-dnd" to 3, "high-muted" to 4, "max" to 5, "unspecified" to -1000, "none" to 0)
            assertEquals(false, mirror.skipSilentNotifications)
            mirror.sourceChanged()
            assertEquals(ids.toSet(), platform.published.last().map { it.id }.toSet())
            mirror.setSkipSilentNotifications(true)
            mirror.sourceChanged()
            assertEquals(
                setOf("default-dnd", "high-muted", "max", "missing", "unspecified", "none"),
                platform.published.last().map { it.id }.toSet(),
            )
            assertEquals(true, NotificationMirroring(platform).skipSilentNotifications)
        }

    @Test
    fun rankingChangesAndCombinedFiltersRebuildOnlyCurrentSourcesWithoutNewPosts() =
        runBlocking {
            val platform = Platform()
            val mirror = NotificationMirroring(platform)
            mirror.settingsChanged(true)
            mirror.setSkipSilentNotifications(true)
            val low = MirroringSource("low", "Background", "Low", "Sample", 30)
            val default = MirroringSource("default", "Phone Relay", "Default", "Sample", 20)
            val removed = MirroringSource("removed", "Background", "Min", "Sample", 10)
            platform.sources = listOf(low, default, removed)
            platform.importance = mapOf("low" to 2, "default" to 3, "removed" to 1)
            platform.sourcePackages = mapOf("low" to "background", "removed" to "background", "default" to "io.github.grblv.phonerelay")
            mirror.sourceChanged()
            assertEquals(listOf(default), platform.published.last())
            platform.importance = mapOf("low" to 3, "default" to 2, "removed" to 1)
            mirror.sourceChanged() // Ranking change, not a new post.
            assertEquals(listOf(low), platform.published.last())
            mirror.setAppSelected("background", false)
            mirror.sourceChanged()
            assertTrue(platform.published.last().isEmpty())
            platform.sources = listOf(low, default) // Removed while excluded; must never replay.
            mirror.setSkipSilentNotifications(false)
            mirror.sourceChanged()
            assertEquals(listOf(default), platform.published.last())
            mirror.setAppSelected("background", true)
            mirror.sourceChanged()
            assertEquals(listOf(low, default), platform.published.last())
            assertEquals(0, platform.omitted)
        }

    @Test
    fun selectingOrDeselectingSeveralAppsAtOnceChangesOnlyThoseApps() =
        runBlocking {
            val platform = Platform()
            platform.excludedPackages = setOf("dev.synthetic.kept")
            val mirror = NotificationMirroring(platform)
            mirror.setAppsSelected(listOf("dev.synthetic.a", "dev.synthetic.b"), false)
            assertEquals(setOf("dev.synthetic.kept", "dev.synthetic.a", "dev.synthetic.b"), platform.excludedPackages)
            mirror.setAppsSelected(listOf("dev.synthetic.a", "dev.synthetic.kept"), true)
            assertEquals(setOf("dev.synthetic.b"), platform.excludedPackages)
            mirror.setAppsSelected(emptyList(), false)
            assertEquals(setOf("dev.synthetic.b"), platform.excludedPackages)
        }

    @Test
    fun fullPersonalInventoryDefaultsToSelectedAndPersistsExclusionsAcrossServiceRecreation() =
        runBlocking {
            val platform = Platform()
            platform.enabled = false
            platform.apps =
                listOf(
                    InstalledMirroringApp("dev.synthetic.background", "Background service"),
                    InstalledMirroringApp("io.github.grblv.phonerelay", "Phone Relay"),
                )
            val mirror = NotificationMirroring(platform)
            assertEquals(listOf("Background service", "Phone Relay"), mirror.appSelection().map { it.appName })
            assertTrue(mirror.appSelection().all { it.selected })
            mirror.setAppSelected("dev.synthetic.background", false)
            val recreated = NotificationMirroring(platform)
            assertEquals(false, recreated.appSelection().first().selected)
            assertEquals(setOf("dev.synthetic.background"), platform.excludedPackages)
            platform.apps = platform.apps + InstalledMirroringApp("dev.synthetic.new", "New install")
            recreated.observationChanged()
            assertEquals(true, recreated.appSelection().single { it.packageName == "dev.synthetic.new" }.selected)
            assertEquals(false, recreated.appSelection().single { it.packageName == "dev.synthetic.background" }.selected)
            recreated.setAppSelected("dev.synthetic.background", true)
            assertTrue(platform.excludedPackages.isEmpty())
            assertEquals(MirroringReadiness.STOPPED, recreated.status.value.readiness)
            assertTrue(platform.published.isEmpty())
        }

    @Test
    fun captureRequiresEveryReadinessGate() =
        runBlocking {
            val platform = Platform()
            platform.enabled = false
            val mirror = NotificationMirroring(platform)
            mirror.sourceChanged()
            assertEquals(MirroringReadiness.STOPPED, mirror.status.value.readiness)
            assertEquals(0, platform.observations)
            mirror.settingsChanged(true)
            mirror.setSkipSilentNotifications(true)
            platform.resetFinished = false
            mirror.setAppSelected("dev.synthetic.background", false)
            mirror.sourceChanged()
            assertEquals(MirroringReadiness.RESETTING, mirror.status.value.readiness)
            platform.resetFinished = true
            platform.access = false
            mirror.setAppSelected("dev.synthetic.background", true)
            mirror.sourceChanged()
            assertEquals(MirroringReadiness.ACCESS_REQUIRED, mirror.status.value.readiness)
            platform.access = true
            platform.paired = false
            mirror.observationChanged()
            mirror.sourceChanged()
            assertEquals(MirroringReadiness.PAIRING_REQUIRED, mirror.status.value.readiness)
            assertEquals(0, platform.observations)
            platform.paired = true
            platform.connected = false
            mirror.sourceChanged()
            assertEquals(MirroringReadiness.AWAITING_LISTENER, mirror.status.value.readiness)
            assertEquals(0, platform.observations)
            platform.connected = true
            mirror.sourceChanged()
            assertEquals(MirroringReadiness.SYNCED, mirror.status.value.readiness)
            assertTrue(platform.published.last().isEmpty())
            assertEquals(1234L, mirror.status.value.acceptedAt)
        }

    @Test
    fun pushedTextsSyncBesideNotificationsAndCountAsSyncedOnceAccepted() =
        runBlocking {
            val platform = Platform()
            platform.enabled = true
            platform.sources = listOf(MirroringSource("chat", "Chat", "Alice", "Hi", 10))
            platform.texts = listOf(PushedText("text", "Buy milk\n", 20))
            val mirror = NotificationMirroring(platform)
            mirror.sourceChanged()
            val (text, chat) = platform.published.single().sortedByDescending { it.notificationTime }
            assertEquals(MirroringSource("text", "", "", "Buy milk\n", 20, pushedText = true, dismissable = true), text)
            assertEquals("chat", chat.id)
            assertEquals(setOf("text"), platform.syncedTexts)
        }

    @Test
    fun aPushedTextIsPublishedForTheBrowserItWasPushedTo() =
        runBlocking {
            val platform = Platform()
            platform.enabled = true
            platform.texts = listOf(PushedText("one", "Buy milk", 20, browserId = "laptop"), PushedText("all", "Eggs", 10))
            NotificationMirroring(platform).sourceChanged()
            assertEquals(mapOf("one" to "laptop", "all" to null), platform.published.single().associate { it.id to it.browserId })
        }

    @Test
    fun aPushedTextIsNotSyncedWhenTheUploadFails() =
        runBlocking {
            val platform = Platform()
            platform.enabled = true
            platform.texts = listOf(PushedText("text", "Buy milk", 20))
            platform.failure = java.io.IOException("Synthetic lost acknowledgement")
            NotificationMirroring(platform).sourceChanged()
            assertEquals(null, platform.syncedTexts)
        }

    @Test
    fun aFullSnapshotKeepsAnOldPushedTextAndCountsTheNotificationItDisplaced() =
        runBlocking {
            val platform = Platform()
            platform.enabled = true
            platform.sources = (1..200).map { MirroringSource("n$it", "App", "Title", "Body", 100L + it) }
            platform.texts = listOf(PushedText("text", "Buy milk", 1))
            NotificationMirroring(platform).sourceChanged()
            val ids = platform.published.single().map { it.id }
            assertEquals(200, ids.size)
            assertTrue("text" in ids)
            assertTrue("n1" !in ids)
            assertEquals(1, platform.omitted)
        }

    @Test
    fun losingNotificationAccessTakesPushedTextsOffTheReceiverSoTheyWaitAgain() =
        runBlocking {
            val platform = Platform()
            platform.enabled = true
            platform.texts = listOf(PushedText("text", "Buy milk", 20))
            val mirror = NotificationMirroring(platform)
            mirror.sourceChanged()
            platform.access = false
            mirror.sourceObserved()
            mirror.sourceChanged()
            assertEquals("setup-required", platform.states.last())
            assertEquals(emptySet<String>(), platform.syncedTexts)
            platform.access = true
            mirror.sourceChanged()
            assertEquals(listOf("text"), platform.published.last().map { it.id })
            assertEquals(setOf("text"), platform.syncedTexts)
        }

    @Test
    fun aSyncIsReportedBeforeItReadsTheNotificationsAndOnceItIsAcceptedButACleanupIsNot() =
        runBlocking {
            val platform = Platform()
            val reports = mutableListOf<String>()
            val mirror =
                NotificationMirroring(
                    platform,
                    syncStarted = { reports.add("started with ${platform.observations} read, ${platform.states.size} accepted") },
                    syncAccepted = { reports.add("accepted with ${platform.observations} read, ${platform.states.size} accepted") },
                )
            mirror.settingsChanged(true)
            mirror.sourceChanged()
            assertEquals(listOf("started with 0 read, 0 accepted", "accepted with 1 read, 1 accepted"), reports)

            reports.clear()
            platform.failure = java.io.IOException("Synthetic receiver unavailable")
            mirror.observationChanged()
            mirror.sourceChanged()
            assertEquals(listOf("started with 1 read, 1 accepted"), reports)

            reports.clear()
            platform.failure = null
            platform.time += 30_000
            mirror.settingsChanged(false)
            mirror.sourceChanged()
            assertEquals(listOf("synced", "stopped"), platform.states)
            assertEquals(emptyList<String>(), reports)
        }

    private class Platform : MirroringPlatform {
        var texts = emptyList<PushedText>()
        var syncedTexts: Set<String>? = null

        override suspend fun pushedTexts() = texts

        override suspend fun pushedTextsSynced(ids: Set<String>) {
            syncedTexts = ids
        }

        var testAttempt: String? = null
        var testObservation = TestNotificationStage.NOT_OBSERVED
        var testPostResult = TestNotificationStage.POSTED

        override fun postTestNotification(attempt: String): TestNotificationStage {
            testAttempt = attempt
            return testPostResult
        }

        override fun testNotificationStage(
            attempt: String,
            filter: MirroringFilter,
        ) = when {
            "io.github.grblv.phonerelay" in filter.excludedPackages -> TestNotificationStage.FILTERED_APP
            !filter.includes("io.github.grblv.phonerelay", importance["test"]) -> TestNotificationStage.FILTERED_IMPORTANCE
            else -> testObservation
        }

        var apps = emptyList<InstalledMirroringApp>()
        override var excludedPackages = emptySet<String>()
        override var skipSilentNotifications = false
        var importance = emptyMap<String, Int>()

        override fun installedApps() = apps

        /** Null until the owner, or a first pairing, sets the switch. */
        var choice: Boolean? = null
        override var enabled: Boolean
            get() = choice == true
            set(value) {
                choice = value
            }
        override val undecided get() = choice == null
        override var appsReviewed = false
        override var cleanup: MirroringCleanup? = null
        var resetFinished = true
        var access = true
        var paired = true
        var recipientChange = false

        var recipientFailure: Exception? = null
        var recipientRecoveries = 0

        override suspend fun recoverRecipientChange(): Boolean {
            recipientRecoveries++
            recipientFailure?.let { throw it }
            return recipientChange
        }

        var connected = true
        var storageAvailable = true
        var failure: Exception? = null
        var time = 1000L
        var attempts = 0
        override var retryState = MirroringRetryState()

        override fun now() = time

        override fun storageAvailable() = storageAvailable

        var observations = 0
        val published = mutableListOf<List<MirroringSource>>()
        var sources = emptyList<MirroringSource>()
        var sourcePackages = emptyMap<String, String>()
        val states = mutableListOf<String>()
        var omitted = 0
        var acknowledgement: CompletableDeferred<Unit>? = null
        var beforePublication: CompletableDeferred<Unit>? = null
        var receiver: PairingReceiverClient? = null
        var acceptedAt = 1234L

        override fun resetFinished() = resetFinished

        override fun hasAccess() = access

        override fun listenerConnected() = connected

        override suspend fun pairing() = MirroringPairing(paired)

        override suspend fun activeNotifications(filter: MirroringFilter): MirroringObservation {
            observations++
            return MirroringObservation(sources.filter { filter.includes(sourcePackages[it.id] ?: "dev.synthetic", importance[it.id]) })
        }

        override suspend fun publish(
            records: List<MirroringSource>,
            state: String,
            omitted: Int,
            pairing: MirroringPairing?,
            isCurrent: () -> Boolean,
        ): Long {
            attempts++
            beforePublication?.await()
            failure?.let { throw it }
            check(isCurrent())
            receiver?.call("/api/mirroring/snapshots", JSONObject().put("synthetic", true), isCurrent = isCurrent)
            this.omitted = omitted
            published.add(records)
            states.add(state)
            acknowledgement?.await()
            return acceptedAt
        }
    }

    @Test
    fun selectionOrImportanceSettingChangeWhileTheConnectionOpensPreventsAnyUploadAndPreservesPendingState() =
        runBlocking {
            for (changeImportance in listOf(false, true)) {
                val platform = Platform()
                val mirror = NotificationMirroring(platform)
                mirror.settingsChanged(true)
                var opened = 0
                val bytes = ByteArrayOutputStream()
                platform.receiver =
                    PairingReceiverClient(
                        "https://skylab.example.ts.net",
                        openConnection = { url ->
                            opened++
                            if (changeImportance) {
                                mirror.setSkipSilentNotifications(true)
                            } else {
                                mirror.setAppSelected("io.github.grblv.phonerelay", false)
                            }
                            object : HttpURLConnection(url) {
                                override fun connect() {}

                                override fun disconnect() {}

                                override fun usingProxy() = false

                                override fun getOutputStream(): OutputStream = bytes
                            }
                        },
                    )
                mirror.sourceChanged()
                assertEquals(1, opened)
                assertEquals(0, bytes.size())
                assertTrue(platform.published.isEmpty())
                assertEquals(MirroringReadiness.AWAITING_SYNC, mirror.status.value.readiness)
            }
        }

    @Test
    fun selectionChangeFencesUncommittedPublicationAndReconcilesAfterAFailedAttempt() =
        runBlocking {
            val platform = Platform()
            val mirror = NotificationMirroring(platform)
            mirror.settingsChanged(true)
            val source = MirroringSource("opaque-own", "Phone Relay", "Synthetic", "Sample", 10)
            platform.sources = listOf(source)
            platform.sourcePackages = mapOf(source.id to "io.github.grblv.phonerelay")
            platform.beforePublication = CompletableDeferred()
            val pending = async { mirror.sourceChanged() }
            yield()
            mirror.setAppSelected("io.github.grblv.phonerelay", false)
            platform.beforePublication!!.complete(Unit)
            pending.await()
            assertTrue(platform.published.isEmpty())
            assertEquals(MirroringReadiness.AWAITING_SYNC, mirror.status.value.readiness)
            platform.beforePublication = null
            mirror.sourceChanged()
            assertTrue(platform.published.last().isEmpty())
            assertEquals(MirroringReadiness.SYNCED, mirror.status.value.readiness)
        }

    @Test
    fun deselectionRemovesExistingMirrorsFiltersUpdatesAndReselectionUsesOnlyCurrentlyActiveSources() =
        runBlocking {
            val platform = Platform()
            val mirror = NotificationMirroring(platform)
            mirror.settingsChanged(true)
            val background = MirroringSource("opaque-background", "Background service", "Synthetic", "Ongoing", 20)
            val own = MirroringSource("opaque-own", "Phone Relay", "Synthetic test", "Sample", 10)
            platform.sources = listOf(background, own)
            platform.sourcePackages = mapOf(background.id to "dev.synthetic.background", own.id to "io.github.grblv.phonerelay")
            mirror.sourceChanged()
            assertEquals(listOf(background, own), platform.published.last())

            mirror.setAppSelected("dev.synthetic.background", false)
            mirror.sourceChanged() // Settings trigger a reconciliation without another source post.
            assertEquals(listOf(own), platform.published.last())
            platform.sources = listOf(background.copy(body = "Excluded update"), own)
            mirror.sourceChanged()
            assertEquals(listOf(own), platform.published.last())
            mirror.setAppSelected("io.github.grblv.phonerelay", false)
            mirror.sourceChanged()
            assertTrue(platform.published.last().isEmpty())
            platform.sources = listOf(background.copy(body = "Currently active")) // Own source was removed while excluded.
            mirror.setAppSelected("dev.synthetic.background", true)
            mirror.setAppSelected("io.github.grblv.phonerelay", true)
            mirror.sourceChanged()
            assertEquals(listOf(background.copy(body = "Currently active")), platform.published.last())
            assertEquals(0, platform.omitted)
        }

    @Test
    fun currentObservationsReplaceUpdatesRemoveDismissedItemsAndIncludeOngoingAndOwnAppSources() =
        runBlocking {
            val platform = Platform()
            val mirror = NotificationMirroring(platform)
            mirror.settingsChanged(true)
            val own = MirroringSource("opaque-own", "Phone Relay", "Battery request", "Ongoing", 10)
            platform.sources = listOf(own, MirroringSource("opaque-other", "Navigation", "Route", "Turn left", 20))
            mirror.sourceChanged()
            assertEquals(listOf("opaque-other", "opaque-own"), platform.published.last().map { it.id })
            platform.sources = listOf(own.copy(body = "Updated"))
            mirror.sourceChanged()
            assertEquals(listOf(own.copy(body = "Updated")), platform.published.last())
            platform.sources = emptyList()
            mirror.sourceChanged()
            assertTrue(platform.published.last().isEmpty())
            assertEquals(MirroringReadiness.SYNCED, mirror.status.value.readiness)
            mirror.settingsChanged(false)
            val observations = platform.observations
            mirror.sourceChanged()
            assertEquals(observations, platform.observations)
            assertEquals("stopped", platform.states.last())
            assertEquals(MirroringReadiness.STOPPED, mirror.status.value.readiness)
        }

    @Test
    fun newest200AndAggregate16000CodepointBoundsPreserveEmoji() =
        runBlocking {
            val platform = Platform()
            val mirror = NotificationMirroring(platform)
            mirror.settingsChanged(true)
            platform.sources = (0..200).map { MirroringSource("opaque-$it", "App", "Title", "😀".repeat(16_001), it.toLong()) }
            mirror.sourceChanged()
            val records = platform.published.last()
            assertEquals(200, records.size)
            assertEquals("opaque-200", records.first().id)
            assertEquals("opaque-1", records.last().id)
            assertEquals("😀".repeat(15_992), records.first().body)
            assertTrue(records.all { it.truncated })
            assertEquals(1, platform.omitted)
        }

    @Test
    fun expandedFieldsShareOneUnicodeBudgetAndOversizedAppLabelsDoNotEraseTheTitle() =
        runBlocking {
            val platform = Platform()
            val mirror = NotificationMirroring(platform)
            mirror.settingsChanged(true)
            platform.sources =
                listOf(
                    MirroringSource(
                        "one", "App", "Title", "😀".repeat(15_990), 1,
                        expandedText = "🚀🚀🚀", sender = "Sender", conversation = "Conversation", lines = listOf("Message"),
                    ),
                )
            mirror.sourceChanged()
            val bounded = platform.published.last().single()
            assertEquals("😀".repeat(15_990), bounded.body)
            assertEquals("🚀🚀", bounded.expandedText)
            assertEquals("", bounded.sender)
            assertTrue(bounded.lines.isEmpty())
            assertTrue(bounded.truncated)
            platform.sources = listOf(MirroringSource("one", "😀".repeat(16_000), "Keep title", "Body", 1))
            mirror.sourceChanged()
            assertEquals("Keep title", platform.published.last().single().title)
            for (size in listOf(0, 1, 16_000, 16_001)) {
                platform.sources = listOf(MirroringSource("one", "", "", "😀".repeat(size), 1))
                mirror.sourceChanged()
                assertEquals("😀".repeat(minOf(size, 16_000)), platform.published.last().single().body)
                assertEquals(size > 16_000, platform.published.last().single().truncated)
            }
        }

    @Test
    fun invalidTimestampUsesFallbackBeforeChoosingNewest200() =
        runBlocking {
            val platform = Platform()
            val mirror = NotificationMirroring(platform)
            mirror.settingsChanged(true)
            platform.sources = (1..200).map { MirroringSource("valid-$it", "App", "Title", "Body", it.toLong()) } +
                MirroringSource("invalid", "App", "Title", "Body", Long.MAX_VALUE)
            mirror.sourceChanged()
            assertEquals(200, platform.published.last().size)
            assertEquals("valid-1", platform.published.last().last().id)
            assertTrue(platform.published.last().none { it.id == "invalid" })
        }

    @Test
    fun lateAcknowledgementCannotRestoreSuccessfulStateAfterStopOrADisconnect() =
        runBlocking {
            val platform = Platform()
            val mirror = NotificationMirroring(platform)
            mirror.settingsChanged(true)
            platform.acknowledgement = CompletableDeferred()
            val inflight = async { mirror.sourceChanged() }
            yield()
            mirror.settingsChanged(false)
            platform.acknowledgement!!.complete(Unit)
            inflight.await()
            assertEquals(MirroringReadiness.STOPPED, mirror.status.value.readiness)
            platform.acknowledgement = null
            mirror.sourceChanged()
            assertEquals("stopped", platform.states.last())
            mirror.settingsChanged(true)
            platform.acknowledgement = CompletableDeferred()
            val unauthorized = async { mirror.sourceChanged() }
            yield()
            platform.resetFinished = false
            mirror.authorizationChanged()
            platform.acknowledgement!!.complete(Unit)
            unauthorized.await()
            assertEquals(MirroringReadiness.RESETTING, mirror.status.value.readiness)
        }
}
