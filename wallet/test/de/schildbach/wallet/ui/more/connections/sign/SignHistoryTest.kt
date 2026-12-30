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
import de.schildbach.wallet.database.dao.TxDisplayCacheDao
import de.schildbach.wallet.database.entity.DashPayProfile
import de.schildbach.wallet.database.entity.TxDisplayCacheEntry
import de.schildbach.wallet.service.platform.sdk.OwnIdentityWithdrawals
import de.schildbach.wallet.service.platform.sdk.OwnWithdrawal
import de.schildbach.wallet_test.R
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkAll
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import org.bitcoinj.core.Base58
import org.dash.wallet.common.data.WalletUIConfig
import org.dash.wallet.common.data.entity.ExchangeRate
import org.dash.wallet.common.money.Dash
import org.dashfoundation.dashsdk.identity.ParsedStateTransition
import org.dashfoundation.dashsdk.identity.ParsedStateTransitionKind
import org.dashfoundation.dashsdk.identity.StateTransitionParser
import org.dashfoundation.dashsdk.wallet.ManagedPlatformWallet
import org.dashfoundation.dashsdk.wallet.PlatformWalletManager
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.IOException
import java.math.BigInteger

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [29])
class SignHistoryTest {
    private val recipient = Base58.encode(ByteArray(32) { 2 })
    private val wallet = FakeWallet()
    private val written = mutableListOf<TxDisplayCacheEntry>()
    private val rows = mockk<TxDisplayCacheDao> {
        coEvery { insertMissing(any()) } answers { written += firstArg<List<TxDisplayCacheEntry>>() }
    }
    private val withdrawals = mockk<OwnIdentityWithdrawals>(relaxed = true)
    private val profile = mockk<DashPayProfile> {
        every { displayName } returns "Carol C."
        every { avatarUrl } returns ""
    }
    private val ownerHex = "12da8c5025bda98d7aa169fcabdc07236bc7686346f76dd1008137fc7a5a1d3e"
    private var ownIdentity: ByteArray? = null
    private var rate: () -> ExchangeRate? = { null }
    private var currency: () -> String? = { "USD" }
    private var coreAccount: Long? = null
    private var ownPlatformHash: ByteArray? = null
    private val history = HomeSignHistory(
        service = mockk {
            coEvery { ensureStarted() } returns mockk()
            every { walletManagerOrNull() } returns mockk<PlatformWalletManager> {
                every { wallets } returns MutableStateFlow(mapOf("0b".repeat(32) to mockk<ManagedPlatformWallet>()))
            }
            coEvery { databaseOrNull() } returns mockk {
                every { identityDao() } returns mockk {
                    coEvery { getByIdentityId(any()) } answers { mockk { every { walletId } returns ownIdentity } }
                }
                every { coreAddressDao() } returns mockk {
                    coEvery { getByAddress(any()) } answers {
                        coreAccount?.let { id -> mockk { every { accountId } returns id } }
                    }
                }
                every { accountDao() } returns mockk {
                    coEvery { getById(any()) } returns mockk {
                        every { walletId } returns ByteArray(32) { 0x0b }
                        every { accountType } returns 0
                    }
                }
                every { platformAddressDao() } returns mockk {
                    coEvery { getByWalletAndAddressHash(any(), any()) } answers {
                        if (secondArg<ByteArray>().contentEquals(ownPlatformHash)) mockk() else null
                    }
                }
            }
        },
        rows = rows,
        refreshBus = mockk(relaxed = true),
        exchangeRates = mockk { coEvery { getExchangeRateForCurrency(any()) } answers { rate() } },
        walletUIConfig = mockk {
            coEvery { getPreservingErrors(WalletUIConfig.SELECTED_CURRENCY) } answers { currency() }
        },
        ownWithdrawals = withdrawals,
        wallet = wallet,
        profiles = mockk { coEvery { loadByUserId(any()) } returns profile },
        context = RuntimeEnvironment.getApplication()
    ).also { it.clock = { 77 } }

    private val walletId = "0b".repeat(32)

    @After
    fun tearDown() = unmockkAll()

    private fun record() = SignRecord(
        SCOPE.copy(walletId = walletId), "00".repeat(32), OWNER, TX_ID, SIGNED_BYTES, SignRecordState.SENT, PROCESS, 1
    )

    private suspend fun add(transition: ParsedStateTransition, isKept: Boolean = true) {
        mockkObject(StateTransitionParser)
        every { StateTransitionParser.parse(SIGNED_BYTES) } returns transition
        history.add(record()) { isKept }
    }

    private fun string(id: Int, vararg args: Any) = RuntimeEnvironment.getApplication().getString(id, *args)

    @Test
    fun `a currency or rate that cannot be read costs the row its rate only`() = runTest {
        rate = { throw IOException("disk") }
        add(transfer())
        rate = { null }
        currency = { throw IOException("disk") }
        add(transfer())
        assertEquals(listOf(null, null), written.map { it.exchangeRateFiatCode })
    }

    @Test
    fun `a transfer to someone is sent, with the name the wallet knows`() = runTest {
        add(transfer(amount = 123_456_001uL))
        val row = written.single()
        assertEquals(string(R.string.transaction_row_status_sent), row.title)
        assertEquals("rounded up to whole duffs", -123_457L, row.valueSatoshis)
        assertEquals(TxDisplayCacheEntry.SOURCE_SIGNED, row.source)
        assertEquals(TxDisplayCacheEntry.FLAG_SENT, row.filterFlags)
        assertEquals("the confirmation, not the writing", 1L, row.time)
        assertFalse(row.signless)
        assertTrue(row.rowId.contains(TX_ID) && isSignedRowId(row.rowId))
        assertEquals(recipient, signedActivityDetail(row)!!.toAddress)

        wallet.names[recipient] = "carol"
        add(transfer())
        assertEquals("carol", written.last().routeLabel)
        assertEquals("the same request has the same row", row.rowId, written.last().rowId)
    }

    @Test
    fun `a transfer to a contact names the contact`() = runTest {
        wallet.names[recipient] = "carol"
        wallet.contacts += recipient
        add(transfer())
        val row = written.single()
        assertEquals(string(R.string.transaction_row_sent_to, "Carol C."), row.title)
        assertEquals(listOf("carol", recipient), listOf(row.contactUsername, row.contactUserId))
    }

    @Test
    fun `a transfer to an own identity is an internal transfer`() = runTest {
        ownIdentity = ByteArray(32) { 0x0b }
        add(transfer())
        val row = written.single()
        assertEquals(string(R.string.transaction_row_internal_transfer), row.title)
        assertEquals(string(R.string.transaction_route_identity_to_identity), row.routeLabel)
        assertTrue(row.signless)
        val detail = signedActivityDetail(row)!!
        assertNull(detail.toAddress)
        assertEquals(recipient, detail.ownAddress)
    }

    private fun withdrawal() = named(
        "IdentityCreditWithdrawal",
        "0501${ownerHex}fc3b9aca000100011976a914${"11".repeat(20)}88ac050a0000"
    )

    private fun named(kindName: String, hex: String): ParsedStateTransition {
        val bytes = { value: String -> value.chunked(2).map { it.toInt(16).toByte() }.toByteArray() }
        return ParsedStateTransition(
            kindName, bytes(ownerHex), true, 0, false, bytes(hex), "the rest", ParsedStateTransitionKind.Other
        )
    }

    @Test
    fun `a withdrawal to someone is sent to the address`() = runTest {
        add(withdrawal())
        val row = written.single()
        assertEquals(string(R.string.transaction_row_status_sent), row.title)
        assertEquals(-1_000_000L, row.valueSatoshis)
        assertEquals("yMsgnH1xKGa85n4bq2imrZbG2KgrmGttAV", signedActivityDetail(row)!!.toAddress)
        coVerify(exactly = 0) { withdrawals.add(any()) }
    }

    @Test
    fun `a withdrawal to an own address is left to its payout`() = runTest {
        coreAccount = 4
        add(withdrawal())
        assertTrue(written.isEmpty())
        coVerify(exactly = 1) { withdrawals.add(OwnWithdrawal("yMsgnH1xKGa85n4bq2imrZbG2KgrmGttAV", 1_000_000, 190)) }
    }

    @Test
    fun `nothing is added once the wallet that signed is gone`() = runTest {
        add(transfer(), isKept = false)
        coreAccount = 4
        add(withdrawal(), isKept = false)
        assertTrue(written.isEmpty())
        coVerify(exactly = 0) { withdrawals.add(any()) }
    }

    @Test
    fun `each output to a Platform address has its own row, an own one as an internal transfer`() = runTest {
        ownPlatformHash = ByteArray(20) { 0x44 }
        add(
            named(
                "IdentityCreditTransferToAddresses",
                "0900${ownerHex}0200${"33".repeat(20)}fc004c4b4001${"44".repeat(20)}fd000000174876e80007000000"
            )
        )
        assertEquals(listOf(false, true), written.map { it.signless })
        assertEquals(listOf(-5_000L, -100_000_000L), written.map { it.valueSatoshis })
        assertEquals(string(R.string.transaction_route_identity_to_platform), written.last().routeLabel)
        assertEquals(2, written.map { it.rowId }.toSet().size)
    }

    @Test
    fun `a top-up from Platform is an internal transfer to the identity`() = runTest {
        repeat(2) { history.addTopUp(walletId, Dash(60_000)) }
        history.addTopUp("0c".repeat(32), Dash(60_000))
        assertEquals("each one is its own", 2, written.map { it.rowId }.toSet().size)
        val row = written.first()
        assertEquals(-60_000L, row.valueSatoshis)
        assertEquals(string(R.string.transaction_route_platform_to_identity), row.routeLabel)
        val detail = signedActivityDetail(row)!!
        assertEquals(R.string.external_send_balance_name_platform, detail.fromBalanceRes)
        assertEquals(R.string.external_send_balance_name_identity, detail.toBalanceRes)
        assertNull(detail.ownAddress)
    }

    @Test
    fun `a request that moves no money gets no row`() = runTest {
        add(parsed(ParsedStateTransitionKind.IdentityUpdate(ByteArray(32), emptyList(), listOf(1))))
        add(parsed(ParsedStateTransitionKind.Batch(ByteArray(32), emptyList())))
        assertTrue(written.isEmpty())
        coVerify(exactly = 0) { rows.insertMissing(any()) }
    }

    @Test
    fun `an id that is not one of these rows has no detail`() {
        assertFalse(isSignedRowId(TX_ID))
        val row = signedRow(SignedMove(BigInteger.TEN, recipient, "other"), TX_ID, 0, 1) { _, _ -> "" }
        assertNull(signedActivityDetail(row.copy(rowId = "signed:other")))
        assertNull(signedActivityDetail(row.copy(rowId = TX_ID)))
    }
}
