package com.legitimateapps.dulcet.core

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import java.util.UUID
import kotlin.test.*

/** Independent acceptance for remote-contact publication ordering across asynchronous probes. */
@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class AndroidServerIdentityRaceTest {
    @Test fun validationWaitsForEveryProbeAndCancellationOrFailureReleasesTheWaiter() = runTest {
        for (throws in listOf(false, true)) {
            val id = UUID.randomUUID().toString()
            val release = CompletableDeferred<Unit>()
            val cancelled = async { AndroidServerIdentity.validate(id) { kotlinx.coroutines.awaitCancellation() } }
            val probe = async {
                runCatching { AndroidServerIdentity.validate(id) {
                    release.await()
                    if (throws) error("identity fixture failure") else null
                } }
            }
            runCurrent()
            val waiter = async { AndroidServerIdentity.awaitValidation(id) }
            runCurrent()
            assertFalse(waiter.isCompleted)
            cancelled.cancel()
            runCurrent()
            assertFalse(waiter.isCompleted, "One cancelled probe cannot release another active probe")
            release.complete(Unit)
            probe.await()
            waiter.await()
            assertEquals(!throws, AndroidServerIdentity.isVerified(id))
        }
    }

    @Test fun verifiedContactSurvivesTransportLossButClosesOnServerAnswersAndUnverifiedStaysClosed() = runTest {
        val cases: List<Pair<String, suspend () -> DomainError?>> = listOf(
            "success" to { null },
            "unreachable" to { DomainError.Transport.Unreachable },
            "timeout" to { DomainError.Transport.Timeout },
            "cancelled-error" to { DomainError.Transport.Cancelled },
            "io-exception" to { throw java.io.IOException("dead spot") },
            "cancellation" to { kotlinx.coroutines.awaitCancellation() },
            "swap" to { DomainError.Protocol.ServerIdentityChanged },
            "auth-refused" to { DomainError.Auth.InvalidCredentials },
            "server-error" to { DomainError.Server.Unknown(500) },
            "throw" to { error("identity fixture failure") },
        )
        val preservesVerified = setOf("success", "unreachable", "timeout", "cancelled-error", "io-exception", "cancellation")
        for (alreadyVerified in listOf(true, false)) {
            for ((name, action) in cases) {
                val id = UUID.randomUUID().toString()
                if (alreadyVerified) assertNull(AndroidServerIdentity.validate(id) { null })
                val acceptedAuthorization = AndroidServerIdentity.authorizationEpoch(id)
                val release = CompletableDeferred<Unit>()
                val probe = async {
                    runCatching { AndroidServerIdentity.validate(id) { release.await(); action() } }
                }
                runCurrent()
                assertEquals(alreadyVerified, AndroidServerIdentity.isVerified(id),
                    "Starting a background probe cannot change verification state ($name, verified=$alreadyVerified)")
                release.complete(Unit)
                if (name == "cancellation") {
                    runCurrent()
                    probe.cancel()
                }
                probe.join()
                val expectedVerified = if (alreadyVerified) name in preservesVerified else name == "success"
                assertEquals(expectedVerified, AndroidServerIdentity.isVerified(id),
                    "Case $name (alreadyVerified=$alreadyVerified)")
                if (alreadyVerified && name in preservesVerified) {
                    assertEquals(acceptedAuthorization, AndroidServerIdentity.authorizationEpoch(id),
                        "Preserving contact must not retire accepted work ($name)")
                }
                if (alreadyVerified && name == "swap") {
                    assertNull(AndroidServerIdentity.validate(id) { null })
                    assertTrue(AndroidServerIdentity.isVerified(id), "A fresh saved-identity negotiation reopens contact")
                }
            }
        }
    }

    @Test fun aLateSuccessfulProbeCannotReopenContactAfterANewerSwapDetection() = runTest {
        val id = UUID.randomUUID().toString()
        val releaseOld = CompletableDeferred<Unit>()
        val old = async { AndroidServerIdentity.validate(id) { releaseOld.await(); null } }
        runCurrent()
        assertEquals(DomainError.Protocol.ServerIdentityChanged,
            AndroidServerIdentity.validate(id) { DomainError.Protocol.ServerIdentityChanged })
        assertFalse(AndroidServerIdentity.isVerified(id))
        releaseOld.complete(Unit)
        old.await()
        assertFalse(AndroidServerIdentity.isVerified(id), "late success must not restore old remote IDs")
        AndroidServerIdentity.validate(id) { null }
        assertTrue(AndroidServerIdentity.isVerified(id), "A fresh saved-identity negotiation reopens contact")
    }

    @Test fun reconnectRecoveryCannotAdoptAReadStartedBeforeRejection() = readerTest { env ->
        val id = UUID.randomUUID().toString()
        var failure: DomainError? = null
        val reader = env.reader(
            identityAuthorization = { AndroidServerIdentity.authorizationEpoch(id) },
            validateServerIdentity = { AndroidServerIdentity.validate(id) { failure } },
        )
        reader.connect()
        val originalAuthorization = AndroidServerIdentity.authorizationEpoch(id)
        env.server.holdMatching = { it.endpoint == "getArtists" }
        val oldReply = async { runCatching { reader.sendChecked("getArtists") } }
        advanceUntilIdle()
        assertEquals(1, env.server.heldCount)
        failure = DomainError.Protocol.ServerIdentityChanged
        assertIs<ReaderConnectionOutcome.Failed>(reader.reconnect())
        assertNull(AndroidServerIdentity.authorizationEpoch(id))
        failure = null
        assertIs<ReaderConnectionOutcome.Read>(reader.reconnect(), "Saved-identity Reconnect must recover")
        assertNotEquals(originalAuthorization, AndroidServerIdentity.authorizationEpoch(id),
            "Reopening cannot restore the authorization captured before rejection")
        env.server.release()
        assertIs<ReaderSendRefused>(oldReply.await().exceptionOrNull(),
            "A recovered account must still discard a reply crossing its rejection")
    }

    @Test fun olderNegotiationsCannotRevokeOrReopenTheRecoveredAuthorization() = runTest {
        for (oldResult in listOf(null, DomainError.Protocol.ServerIdentityChanged)) {
            val id = UUID.randomUUID().toString()
            AndroidServerIdentity.validate(id) { null }
            val originalAuthorization = AndroidServerIdentity.authorizationEpoch(id)
            val release = CompletableDeferred<Unit>()
            val oldProbe = async { AndroidServerIdentity.validate(id) { release.await(); oldResult } }
            runCurrent()
            AndroidServerIdentity.validate(id) { DomainError.Protocol.ServerIdentityChanged }
            assertNull(AndroidServerIdentity.authorizationEpoch(id))
            assertNull(AndroidServerIdentity.validate(id) { null }, "The current saved-identity negotiation recovers")
            val recoveredAuthorization = AndroidServerIdentity.authorizationEpoch(id)
            assertNotNull(recoveredAuthorization)
            assertNotEquals(originalAuthorization, recoveredAuthorization)
            release.complete(Unit)
            assertEquals(DomainError.Transport.Cancelled, oldProbe.await(), "An older negotiation is never adopted")
            assertTrue(AndroidServerIdentity.isVerified(id))
            assertEquals(recoveredAuthorization, AndroidServerIdentity.authorizationEpoch(id))
        }
    }

    @Test fun invalidatingAProbeBeforeItCompletesLeavesContactClosedAndOtherAccountsVerified() = runTest {
        val id = UUID.randomUUID().toString()
        val other = UUID.randomUUID().toString()
        AndroidServerIdentity.validate(other) { null }
        assertTrue(AndroidServerIdentity.isVerified(other))
        val release = CompletableDeferred<Unit>()
        val probe = async { AndroidServerIdentity.validate(id) { release.await(); null } }
        runCurrent()
        AndroidServerIdentity.requireValidation(id)
        release.complete(Unit)
        probe.await()
        assertFalse(AndroidServerIdentity.isVerified(id))
        assertTrue(AndroidServerIdentity.isVerified(other), "independent server verification cannot be lost")
        AndroidServerIdentity.validate(id) { null }
        assertTrue(AndroidServerIdentity.isVerified(id))
    }
}
