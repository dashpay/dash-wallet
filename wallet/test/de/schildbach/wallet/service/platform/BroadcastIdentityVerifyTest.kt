/*
 * Copyright 2026 Dash Core Group.
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program.  If not, see <http://www.gnu.org/licenses/>.
 */

package de.schildbach.wallet.service.platform

import de.schildbach.wallet.service.platform.sdk.PublishedVerificationLink
import de.schildbach.wallet.service.platform.sdk.SdkIdentityVerifyWrites
import de.schildbach.wallet.service.platform.sdk.SdkWalletBinder
import de.schildbach.wallet.service.platform.sdk.SdkWriteResult
import de.schildbach.wallet.service.platform.sdk.WalletUnlock
import de.schildbach.wallet.ui.dashpay.PlatformRepo
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.runBlocking
import org.bouncycastle.crypto.params.KeyParameter
import org.dashj.platform.dashpay.BlockchainIdentity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [PlatformDocumentBroadcastService.broadcastIdentityVerify] publishes through the Kotlin SDK
 * only. The legacy client ([PlatformService], [PlatformRepo]) is a strict mock here, so any call
 * into it fails the test: there is no second writer for an attempt the SDK did not send.
 */
class BroadcastIdentityVerifyTest {

    private val ownUserId = "5DbLwAxGBzUzo81VewMUwn4b5P4bpv9FNFybi25XB5Bk"
    private val username = "Alice"
    private val url = "https://example.com/proof"
    private val link = PublishedVerificationLink("a11ce", url)

    private val legacyClient = mockk<PlatformService>()
    private val legacyRepo = mockk<PlatformRepo>()
    private val identityRepository = mockk<IdentityRepository>()
    private val writes = mockk<SdkIdentityVerifyWrites>()
    private val binder = mockk<SdkWalletBinder>(relaxed = true)

    private fun service() = PlatformDocumentBroadcastService(
        dashSystemService = mockk(),
        platform = legacyClient,
        identityRepository = identityRepository,
        platformRepo = legacyRepo,
        analytics = mockk(relaxed = true),
        walletDataProvider = mockk(),
        platformSyncService = mockk(),
        sdkDashPayWrites = mockk(),
        sdkIdentityVerifyWrites = writes,
        sdkWalletBinder = binder,
        sdkMasternodeQueries = mockk(),
        sdkVoteCasting = mockk(),
        sdkProfileQueries = mockk(),
        sdkContactRequestQueries = mockk()
    )

    private fun identityLoaded() {
        every { identityRepository.blockchainIdentity } returns mockk<BlockchainIdentity> {
            every { uniqueIdString } returns ownUserId
        }
    }

    private fun sdkAnswers(result: SdkWriteResult<PublishedVerificationLink>) {
        coEvery { writes.createForDashDomain(ownUserId, username, url) } returns result
    }

    @Test
    fun aPublishedLink_isReturnedAsBroadcast() = runBlocking {
        identityLoaded()
        sdkAnswers(SdkWriteResult.Broadcast(link))

        val result = service().broadcastIdentityVerify(username, url, null)

        assertEquals(SdkWriteResult.Broadcast(link), result)
        coVerify(exactly = 1) { writes.createForDashDomain(ownUserId, username, url) }
    }

    @Test
    fun anAttemptTheSdkDidNotSend_isReturnedAsNotBroadcast_withNoSecondWriter() = runBlocking {
        identityLoaded()
        val notSent = SdkWriteResult.NotBroadcast("identity not managed by the SDK wallet")
        sdkAnswers(notSent)

        // The strict legacy mocks throw on any call: this once ran the dashj writer instead.
        val result = service().broadcastIdentityVerify(username, url, KeyParameter(ByteArray(32)))

        assertSame(notSent, result)
        coVerify(exactly = 1) { writes.createForDashDomain(ownUserId, username, url) }
    }

    @Test
    fun anAttemptTheSdkDidNotSend_asksForOneMoreIdentityScan() = runBlocking {
        // Nothing else looks for the identity again once the bounded retry gave up, and this
        // write has no other client: without the request it stays refused until a restart.
        identityLoaded()
        sdkAnswers(SdkWriteResult.NotBroadcast("identity not managed by the SDK wallet"))

        service().broadcastIdentityVerify(username, url, null)

        verify(exactly = 1) { binder.rearmIdentityDiscovery() }
    }

    @Test
    fun aSentOrPossiblySentAttempt_asksForNoIdentityScan() = runBlocking {
        identityLoaded()
        sdkAnswers(SdkWriteResult.Broadcast(link))
        service().broadcastIdentityVerify(username, url, null)
        sdkAnswers(SdkWriteResult.Ambiguous(RuntimeException("connection dropped mid-submit")))
        service().broadcastIdentityVerify(username, url, null)

        verify(exactly = 0) { binder.rearmIdentityDiscovery() }
    }

    @Test
    fun anAmbiguousAttempt_isReturned_notThrown() = runBlocking {
        identityLoaded()
        val ambiguous = SdkWriteResult.Ambiguous(RuntimeException("connection dropped mid-submit"))
        sdkAnswers(ambiguous)

        val result = service().broadcastIdentityVerify(username, url, null)

        assertSame(ambiguous, result)
    }

    @Test
    fun withoutALoadedIdentity_nothingIsSubmitted() = runBlocking {
        every { identityRepository.blockchainIdentity } returns null

        val result = service().broadcastIdentityVerify(username, url, null)

        assertTrue(result is SdkWriteResult.NotBroadcast)
        coVerify(exactly = 0) { writes.createForDashDomain(any(), any(), any()) }
    }

    @Test
    fun anIdentityWithoutItsIdYet_submitsNothing() = runBlocking {
        every { identityRepository.blockchainIdentity } returns mockk<BlockchainIdentity> {
            every { uniqueIdString } throws UninitializedPropertyAccessException("uniqueIdString")
        }

        val result = service().broadcastIdentityVerify(username, url, null)

        assertTrue(result is SdkWriteResult.NotBroadcast)
        coVerify(exactly = 0) { writes.createForDashDomain(any(), any(), any()) }
    }

    @Test
    fun theUnlockKey_onlyRebindsTheWalletToTheSdk_whateverTheFlagsSay() = runBlocking {
        identityLoaded()
        sdkAnswers(SdkWriteResult.Broadcast(link))
        val key = KeyParameter(ByteArray(32))

        service().broadcastIdentityVerify(username, url, key)

        verify(exactly = 1) {
            binder.bindForSdkOnlyWriteInBackground(
                match<WalletUnlock> { it is WalletUnlock.EncryptionKey && it.key === key }
            )
        }
        // The ordinary trigger does nothing with every Kotlin-SDK flag off.
        verify(exactly = 0) { binder.bindInBackground(any<WalletUnlock>()) }
    }
}
