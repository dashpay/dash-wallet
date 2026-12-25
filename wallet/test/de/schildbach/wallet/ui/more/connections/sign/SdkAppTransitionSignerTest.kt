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

package de.schildbach.wallet.ui.more.connections.sign

import android.app.Application
import de.schildbach.wallet.ui.more.connections.IdentityKeyChanges
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import org.bitcoinj.core.Base58
import org.dashfoundation.dashsdk.errors.DashSdkError
import org.dashfoundation.dashsdk.identity.AppTransitionOutcome
import org.dashfoundation.dashsdk.identity.AppTransitionReview
import org.dashfoundation.dashsdk.identity.AppTransitionSigningKey
import org.dashfoundation.dashsdk.identity.AppTransitions
import org.dashfoundation.dashsdk.identity.ContractBounds
import org.dashfoundation.dashsdk.identity.IdentityUpdates
import org.dashfoundation.dashsdk.identity.KeyPurpose
import org.dashfoundation.dashsdk.identity.KeyType
import org.dashfoundation.dashsdk.identity.ParsedStateTransition
import org.dashfoundation.dashsdk.identity.ParsedStateTransitionKind
import org.dashfoundation.dashsdk.identity.SecurityLevel
import org.dashfoundation.dashsdk.identity.SignedAppTransition
import org.dashfoundation.dashsdk.identity.StateTransitionParser
import org.dashfoundation.dashsdk.persistence.dao.PublicKeyDao
import org.dashfoundation.dashsdk.persistence.entities.PublicKeyEntity
import org.dashfoundation.dashsdk.wallet.ManagedPlatformWallet
import org.dashfoundation.dashsdk.wallet.PlatformWalletManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.IOException
import java.util.Base64
import org.dashfoundation.dashsdk.identity.AppTransitionException as SdkException

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [29], manifest = Config.NONE)
class SdkAppTransitionSignerTest {
    private val handle = 5L
    private val wallet = mockk<ManagedPlatformWallet>().also { every { it.handle } returns handle }
    private val owner = Base58.decode(OWNER)
    private val transitions = mockk<AppTransitions>()
    private val updates = mockk<IdentityUpdates>()
    private val keys = mockk<PublicKeyDao>()
    private val keyChanges = mockk<IdentityKeyChanges>(relaxed = true)
    private var held = mapOf(WALLET to wallet)
    private val signer = SdkAppTransitionSigner(
        mockk {
            coEvery { ensureStarted() } returns mockk()
            every { walletManagerOrNull() } returns mockk<PlatformWalletManager> {
                every { appTransitions } returns transitions
                every { identityUpdates } returns updates
                every { wallets } answers { MutableStateFlow(held) }
            }
            every { databaseOrNull() } returns mockk { every { publicKeyDao() } returns keys }
        },
        keyChanges
    )

    private fun reviewed(summary: ParsedStateTransition) = AppTransitionReview(
        owner,
        ByteArray(32) { 9 },
        AppTransitionSigningKey(3, KeyPurpose.TRANSFER, SecurityLevel.CRITICAL, KeyType.ECDSA_SECP256K1),
        summary
    )

    private fun ownedBy(owner: ByteArray, kindName: String, kind: ParsedStateTransitionKind) =
        ParsedStateTransition(kindName, owner, true, 0, true, SIGNED_BYTES, null, kind)

    private fun row(id: Int, level: Int = 0) = PublicKeyEntity(
        keyId = id,
        purpose = "0",
        securityLevel = level.toString(),
        keyType = "0",
        publicKeyData = ByteArray(33) { 2 },
        identityId = OWNER
    )

    @Test
    fun `the hash of the shown review is what the SDK signs by`() = runTest {
        val shown = reviewed(transfer())
        coEvery { transitions.review(handle, TRANSITION) } returns shown
        coEvery { transitions.sign(any(), any(), any(), any()) } returns
            SignedAppTransition(SIGNED_BYTES, ByteArray(32))
        signer.sign(TRANSITION, signer.review(TRANSITION))
        coVerify(exactly = 1) { transitions.sign(handle, TRANSITION, 3, refEq(shown.transitionHash)) }
    }

    @Test
    fun `another wallet than the reviewed one signs nothing`() = runTest {
        coEvery { transitions.review(handle, TRANSITION) } returns reviewed(transfer())
        val shown = signer.review(TRANSITION)
        held = mapOf("0c" to wallet)
        try {
            signer.sign(TRANSITION, shown)
            fail()
        } catch (e: AppTransitionException.WalletChanged) {
            coVerify(exactly = 0) { transitions.sign(any(), any(), any(), any()) }
        }
    }

    @Test
    fun `a disabled key that is not known here is looked up once more`() = runTest {
        val update = ParsedStateTransitionKind.IdentityUpdate(owner, emptyList(), listOf(0))
        coEvery { transitions.review(handle, TRANSITION) } returns reviewed(ownedBy(owner, "IdentityUpdate", update))
        coEvery { updates.refreshIdentity(handle, owner) } returns Unit
        coEvery { keys.getByIdentityId(OWNER) } returnsMany listOf(listOf(row(1)), listOf(row(1), row(0)))
        assertEquals(SecurityLevel.MASTER, signer.review(TRANSITION).namedKeys.single().securityLevel)
        coVerify(exactly = 1) { updates.refreshIdentity(handle, owner) }

        coEvery { keys.getByIdentityId(OWNER) } returns listOf(row(1))
        try {
            signer.review(TRANSITION)
            fail("a request that disables an unknown key must not be offered")
        } catch (e: AppTransitionException.Unavailable) {
            // Expected.
        }
    }

    @Test
    fun `a stored key is read with its bounds or not at all`() {
        val bounds = "[\"${Base64.getEncoder().encodeToString(owner)}\"]".toByteArray()
        assertEquals(null, storedKey(row(1))!!.contractBounds)
        assertEquals(
            ContractBounds.SingleContract(owner),
            storedKey(row(1).copy(contractBoundsData = bounds, contractBoundsKind = 1))!!.contractBounds
        )
        val withType = row(1).copy(contractBoundsData = bounds, contractBoundsDocumentTypeName = "note")
        assertEquals(
            ContractBounds.SingleContractDocumentType(owner, "note"),
            storedKey(withType)!!.contractBounds
        )
        assertEquals(
            ContractBounds.ContractGroup(owner),
            storedKey(row(1).copy(contractBoundsData = bounds, contractBoundsKind = 3))!!.contractBounds
        )
        assertNull(storedKey(row(1).copy(contractBoundsData = byteArrayOf(1))))
        assertNull(storedKey(row(1, level = 9)))
    }

    @Test
    fun `the stored bytes and whether they may be out reach the SDK as they are`() = runTest {
        coEvery { transitions.submit(any(), any(), any()) } returns AppTransitionOutcome.Pending
        listOf(false, true).forEach { mayHaveBeenSent ->
            assertEquals(SubmitOutcome.Pending, signer.submit(WALLET, SIGNED_BYTES, mayHaveBeenSent))
            coVerify(exactly = 1) { transitions.submit(handle, refEq(SIGNED_BYTES), mayHaveBeenSent) }
        }
    }

    @Test
    fun `without the wallet that signed nothing is sent`() = runTest {
        for (wallets in listOf(emptyMap(), mapOf("0c" to wallet), mapOf(WALLET to wallet, "0c" to wallet))) {
            held = wallets
            assertEquals(SubmitOutcome.NotSent, signer.submit(WALLET, SIGNED_BYTES, true))
        }
        coVerify(exactly = 0) { transitions.submit(any(), any(), any()) }
    }

    @Test
    fun `a confirmed key change refreshes the identity and stays confirmed whatever comes of that`() = runTest {
        coEvery { transitions.submit(any(), any(), any()) } returns AppTransitionOutcome.Confirmed
        mockkObject(StateTransitionParser)
        try {
            every { StateTransitionParser.parse(SIGNED_BYTES) } returns transfer()
            assertEquals(SubmitOutcome.Confirmed, signer.submit(WALLET, SIGNED_BYTES, false))
            coVerify(exactly = 0) { updates.refreshIdentity(any(), any()) }
            coVerify(exactly = 0) { keyChanges.onKeysChanged(any()) }

            every { StateTransitionParser.parse(SIGNED_BYTES) } returns
                ownedBy(
                    owner,
                    "IdentityUpdate",
                    ParsedStateTransitionKind.IdentityUpdate(owner, emptyList(), listOf(0))
                )
            coEvery { updates.refreshIdentity(handle, owner) } returns Unit andThenThrows
                IOException() andThenThrows CancellationException()
            repeat(3) { assertEquals(SubmitOutcome.Confirmed, signer.submit(WALLET, SIGNED_BYTES, false)) }
            coVerify(exactly = 3) { updates.refreshIdentity(handle, owner) }
            coVerify(exactly = 3) { keyChanges.onKeysChanged(owner) }

            every { StateTransitionParser.parse(SIGNED_BYTES) } returns
                ownedBy(owner, "IdentityKeyLimitsUpdate", ParsedStateTransitionKind.Other)
            coEvery { updates.refreshIdentity(handle, owner) } returns Unit
            assertEquals(SubmitOutcome.Confirmed, signer.submit(WALLET, SIGNED_BYTES, false))
            coVerify(exactly = 4) { keyChanges.onKeysChanged(owner) }

            coEvery { keyChanges.onKeysChanged(owner) } throws IOException()
            assertEquals(SubmitOutcome.Confirmed, signer.submit(WALLET, SIGNED_BYTES, false))
            every { StateTransitionParser.parse(SIGNED_BYTES) } throws IllegalArgumentException()
            assertEquals(SubmitOutcome.Confirmed, signer.submit(WALLET, SIGNED_BYTES, false))
        } finally {
            unmockkObject(StateTransitionParser)
        }
    }

    @Test
    fun `each SDK outcome keeps its meaning`() = runTest {
        mapOf(
            AppTransitionOutcome.Confirmed to SubmitOutcome.Confirmed,
            AppTransitionOutcome.Pending to SubmitOutcome.Pending,
            AppTransitionOutcome.NotSent to SubmitOutcome.NotSent,
            AppTransitionOutcome.Stale to SubmitOutcome.Stale,
            AppTransitionOutcome.InsufficientCredits to SubmitOutcome.InsufficientCredits,
            AppTransitionOutcome.Rejected("code 1") to SubmitOutcome.Rejected("code 1")
        ).forEach { (sdk, outcome) -> assertEquals(outcome, outcomeOf { sdk }) }
    }

    @Test
    fun `only the SDK's own error means that nothing was sent`() = runTest {
        assertEquals(SubmitOutcome.NotSent, outcomeOf { throw DashSdkError.SerializationError("x") })
        listOf(IllegalStateException(), IOException(), CancellationException(), OutOfMemoryError()).forEach { error ->
            try {
                outcomeOf { throw error }
                fail("${error.javaClass.simpleName} must not become an outcome")
            } catch (e: Throwable) {
                assertSame(error.javaClass, e.javaClass)
            }
        }
    }

    @Test
    fun `each refusal keeps its meaning and names the identity`() {
        val refusal = { error: Exception -> refusalOf(error) { OWNER } }
        assertTrue(refusal(SdkException.Unsupported("")) is AppTransitionException.Unsupported)
        assertTrue(refusal(SdkException.Invalid("")) is AppTransitionException.Invalid)
        assertTrue(refusal(SdkException.KeyChanged(4, "")) is AppTransitionException.KeyChanged)
        assertTrue(refusal(SdkException.SigningFailed("")) is AppTransitionException.SigningFailed)
        assertTrue(refusal(SdkException.ReadFailed("")) is AppTransitionException.Unavailable)
        assertTrue(refusal(DashSdkError.SerializationError("x")) is AppTransitionException.Unavailable)
        val notHeld = refusal(SdkException.NotHeld(Base58.decode(OTHER_IDENTITY), ""))
        assertEquals(OTHER_IDENTITY, (notHeld as AppTransitionException.NotHeld).identityId)
        val noKey = refusal(SdkException.NoEligibleKey(""))
        assertEquals(OWNER, (noKey as AppTransitionException.NoEligibleKey).identityId)
    }
}
