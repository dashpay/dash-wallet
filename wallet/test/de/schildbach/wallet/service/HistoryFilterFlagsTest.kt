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

package de.schildbach.wallet.service

import de.schildbach.wallet.database.entity.TxDisplayCacheEntry
import de.schildbach.wallet.database.entity.TxDisplayCacheEntry.Companion.FLAG_COINJOIN
import de.schildbach.wallet.database.entity.TxDisplayCacheEntry.Companion.FLAG_GIFT_CARD
import de.schildbach.wallet.database.entity.TxDisplayCacheEntry.Companion.FLAG_MASTERNODE
import de.schildbach.wallet.database.entity.TxDisplayCacheEntry.Companion.FLAG_RECEIVED
import de.schildbach.wallet.database.entity.TxDisplayCacheEntry.Companion.FLAG_REWARDS
import de.schildbach.wallet.database.entity.TxDisplayCacheEntry.Companion.FLAG_SENT
import de.schildbach.wallet.database.entity.TxDisplayCacheEntry.Companion.FLAG_SHIELDED_RECEIVED
import de.schildbach.wallet.database.entity.TxDisplayCacheEntry.Companion.FLAG_SHIELDED_SENT
import de.schildbach.wallet.service.platform.sdk.AssetLockKind
import de.schildbach.wallet.service.platform.sdk.L1TxUiDirection
import de.schildbach.wallet.service.platform.sdk.L1TxUiRecord
import de.schildbach.wallet.service.platform.sdk.L1TxUiStatus
import de.schildbach.wallet.service.platform.sdk.ResolvedTxContact
import de.schildbach.wallet.service.platform.sdk.ShieldedActivityDirection
import de.schildbach.wallet.service.platform.sdk.TX_TYPE_KIND_ASSET_LOCK
import de.schildbach.wallet.service.platform.sdk.TX_TYPE_KIND_COINBASE
import de.schildbach.wallet.service.platform.sdk.TX_TYPE_KIND_COINJOIN
import de.schildbach.wallet.service.platform.sdk.TX_TYPE_KIND_STANDARD
import de.schildbach.wallet.service.platform.sdk.TX_TYPE_KIND_UNKNOWN
import de.schildbach.wallet.service.platform.sdk.l1CategoryFlags
import de.schildbach.wallet.service.platform.sdk.planL1DisplaySync
import de.schildbach.wallet.service.platform.sdk.planL1TxRow
import de.schildbach.wallet.service.platform.sdk.shieldedRowFilterFlags
import de.schildbach.wallet_test.R
import io.mockk.every
import io.mockk.mockk
import org.bitcoinj.core.Transaction
import org.dash.wallet.common.data.PresentableTxMetadata
import org.dash.wallet.common.data.ServiceName
import org.dash.wallet.common.data.TxId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Every writer of the Home filter's category flags (dashwallet-ios `categories(of:)` /
 * `passesShieldedFilter` parity): the SDK row planner and its re-flag of cached rows,
 * the shielded rows, the dashj-era writer and its legacy re-flag, gift cards.
 */
class HistoryFilterFlagsTest {
    private val now = 1_700_000_000_000L
    private val resolve: (Int) -> String = { id -> "str:$id" }
    private val txid = "ab".repeat(32)

    private fun record(
        direction: L1TxUiDirection,
        net: Long,
        typeKind: Int = TX_TYPE_KIND_STANDARD
    ) = L1TxUiRecord(
        txidHex = txid,
        netAmountDuffs = net,
        feeDuffs = if (net < 0) 200L else null,
        timestampMs = now,
        status = L1TxUiStatus.CHAINLOCKED,
        direction = direction,
        blockTimestampMs = now,
        transactionTypeKind = typeKind
    )

    private fun cached(title: String, flags: Int, value: Long = 100_000L) = TxDisplayCacheEntry(
        rowId = txid,
        title = title,
        valueSatoshis = value,
        iconType = TxDisplayCacheEntry.ICON_RECEIVED,
        iconBgType = TxDisplayCacheEntry.BG_RECEIVED,
        statusText = "",
        comment = "",
        transactionAmount = 1,
        time = now,
        hasErrors = false,
        service = null,
        exchangeRateFiatCode = "USD",
        exchangeRateFiatValue = 42L,
        contactUsername = null,
        contactDisplayName = null,
        contactAvatarUrl = null,
        contactUserId = null,
        filterFlags = flags
    )

    // ── SDK row planner (post-cutover) ────────────────────────────────

    @Test
    fun coinbase_isRewardsOnly_neverReceived() {
        val plan = planL1TxRow(record(L1TxUiDirection.INCOMING, 450_000_000L, TX_TYPE_KIND_COINBASE))
        assertEquals(FLAG_REWARDS, plan.filterFlags)
        assertEquals(R.string.transaction_row_status_mining_reward, plan.titleRes)
    }

    @Test
    fun everyMasternodeSpecialTx_isMasternodeOnly_inAnyDirection() {
        for (kind in listOf(2, 3, 4, 5)) {
            for ((direction, net) in listOf(
                L1TxUiDirection.OUTGOING to -1_000L,
                L1TxUiDirection.INCOMING to 1_000L,
                L1TxUiDirection.INTERNAL to -200L
            )) {
                val plan = planL1TxRow(record(direction, net, kind))
                assertEquals("kind $kind $direction", FLAG_MASTERNODE, plan.filterFlags)
            }
        }
    }

    @Test
    fun plainShapes_keepTheirDirectionFlags() {
        assertEquals(FLAG_SENT, planL1TxRow(record(L1TxUiDirection.OUTGOING, -1_000L)).filterFlags)
        assertEquals(FLAG_RECEIVED, planL1TxRow(record(L1TxUiDirection.INCOMING, 1_000L)).filterFlags)
        // An internal transfer fits no category: it shows only under "All".
        assertEquals(0, planL1TxRow(record(L1TxUiDirection.INTERNAL, -200L)).filterFlags)
        // A record whose type kind is not known yet (the per-account event feed) stays plain.
        assertEquals(FLAG_RECEIVED, planL1TxRow(record(L1TxUiDirection.INCOMING, 1_000L, TX_TYPE_KIND_UNKNOWN)).filterFlags)
        assertEquals(FLAG_SENT, planL1TxRow(record(L1TxUiDirection.OUTGOING, -1_000L, TX_TYPE_KIND_COINJOIN)).filterFlags)
    }

    @Test
    fun everyAssetLockKind_takesItsCategories() {
        val lockOut = record(L1TxUiDirection.OUTGOING, -3_000_241L, TX_TYPE_KIND_ASSET_LOCK)
        val lockInternal = record(L1TxUiDirection.INTERNAL, -241L, TX_TYPE_KIND_ASSET_LOCK)
        val unlock = record(L1TxUiDirection.INCOMING, 300_000L, 7)
        val shieldSend = FLAG_SENT or FLAG_SHIELDED_SENT
        val expectedOutgoing = mapOf(
            AssetLockKind.UPGRADE to FLAG_SENT,
            AssetLockKind.TOPUP to FLAG_SENT,
            AssetLockKind.INVITE to FLAG_SENT,
            AssetLockKind.PLATFORM to FLAG_SENT,
            // Own pool move: iOS `.moved`, no Sent.
            AssetLockKind.SHIELD to FLAG_SHIELDED_SENT,
            AssetLockKind.SHIELD_EXTERNAL to shieldSend,
            AssetLockKind.SHIELD_UNDECIDED to shieldSend
        )
        for ((kind, flags) in expectedOutgoing) {
            assertEquals("outgoing $kind", flags, planL1TxRow(lockOut, kind).filterFlags)
            assertEquals("internal $kind", flags, planL1TxRow(lockInternal, kind).filterFlags)
        }
        assertEquals(FLAG_SHIELDED_RECEIVED, planL1TxRow(unlock, AssetLockKind.UNSHIELD).filterFlags)
        assertEquals(FLAG_RECEIVED, planL1TxRow(unlock, AssetLockKind.UNSHIELD_EXTERNAL).filterFlags)
        // A kind on a direction its shape does not apply it to changes nothing.
        assertEquals(FLAG_SENT, l1CategoryFlags(FLAG_SENT, lockOut, AssetLockKind.UNSHIELD, false))
        assertEquals(FLAG_RECEIVED, l1CategoryFlags(FLAG_RECEIVED, unlock, AssetLockKind.SHIELD, false))
    }

    @Test
    fun categoryFlags_keepTheGiftCardAndCoinJoinBits() {
        val coinbase = record(L1TxUiDirection.INCOMING, 1_000L, TX_TYPE_KIND_COINBASE)
        assertEquals(
            FLAG_COINJOIN or FLAG_REWARDS,
            l1CategoryFlags(FLAG_COINJOIN or FLAG_RECEIVED, coinbase, null, false)
        )
        val lock = record(L1TxUiDirection.INTERNAL, -241L, TX_TYPE_KIND_ASSET_LOCK)
        assertEquals(
            FLAG_GIFT_CARD or FLAG_SHIELDED_SENT,
            l1CategoryFlags(FLAG_GIFT_CARD or FLAG_SENT, lock, AssetLockKind.SHIELD, false)
        )
        // A kind change replaces the previous kind's categories.
        assertEquals(FLAG_SHIELDED_SENT, l1CategoryFlags(FLAG_SENT or FLAG_SHIELDED_SENT, lock, AssetLockKind.SHIELD, false))
    }

    // ── Proven plain internal transfers: no movement category ─────────

    @Test
    fun plainInternal_clearsAStaleSentOrReceived_keepsGiftCardAndCoinJoin_idempotent() {
        for (direction in listOf(L1TxUiDirection.INTERNAL, L1TxUiDirection.COINJOIN)) {
            for (typeKind in listOf(TX_TYPE_KIND_STANDARD, TX_TYPE_KIND_COINJOIN)) {
                val internal = record(direction, -200L, typeKind)
                val label = "$direction/$typeKind"
                assertEquals(label, 0, l1CategoryFlags(FLAG_SENT, internal, null, false))
                assertEquals(label, 0, l1CategoryFlags(FLAG_SENT or FLAG_RECEIVED, internal, null, false))
                assertEquals(label, FLAG_COINJOIN, l1CategoryFlags(FLAG_COINJOIN or FLAG_SENT, internal, null, false))
                assertEquals(label, FLAG_GIFT_CARD, l1CategoryFlags(FLAG_GIFT_CARD or FLAG_SENT, internal, null, false))
                // Idempotent.
                assertEquals(label, 0, l1CategoryFlags(0, internal, null, false))
                assertEquals(label, FLAG_COINJOIN, l1CategoryFlags(FLAG_COINJOIN, internal, null, false))
            }
        }
    }

    @Test
    fun internalWithoutProof_keepsItsFlags() {
        // An asset lock / unlock recorded INTERNAL whose kind is unresolved: never cleared.
        val lock = record(L1TxUiDirection.INTERNAL, -241L, TX_TYPE_KIND_ASSET_LOCK)
        assertEquals(FLAG_SENT, l1CategoryFlags(FLAG_SENT, lock, null, false))
        val unlock = record(L1TxUiDirection.INTERNAL, -241L, 7)
        assertEquals(FLAG_SENT, l1CategoryFlags(FLAG_SENT, unlock, null, false))
        // A type kind not known yet (the per-account event feed), or one this app does not know.
        val unknown = record(L1TxUiDirection.INTERNAL, -200L, TX_TYPE_KIND_UNKNOWN)
        assertEquals(FLAG_SENT, l1CategoryFlags(FLAG_SENT, unknown, null, false))
        val future = record(L1TxUiDirection.INTERNAL, -200L, 9)
        assertEquals(FLAG_SENT, l1CategoryFlags(FLAG_SENT, future, null, false))
        // A contact-shaped row takes its direction from the engine's signed net.
        val internal = record(L1TxUiDirection.INTERNAL, -200L)
        assertEquals(FLAG_SENT, l1CategoryFlags(FLAG_SENT, internal, null, true))
        // Plain sends and receives are unaffected.
        assertEquals(FLAG_SENT, l1CategoryFlags(FLAG_SENT, record(L1TxUiDirection.OUTGOING, -1_000L), null, false))
        assertEquals(FLAG_RECEIVED, l1CategoryFlags(FLAG_RECEIVED, record(L1TxUiDirection.INCOMING, 1_000L), null, false))
    }

    @Test
    fun internalCoinbaseAndMasternode_keepTheirOwnCategory() {
        val coinbase = record(L1TxUiDirection.INTERNAL, 1_000L, TX_TYPE_KIND_COINBASE)
        assertEquals(FLAG_REWARDS, l1CategoryFlags(FLAG_SENT, coinbase, null, false))
        for (kind in listOf(2, 3, 4, 5)) {
            val mn = record(L1TxUiDirection.INTERNAL, -200L, kind)
            assertEquals("kind $kind", FLAG_MASTERNODE, l1CategoryFlags(FLAG_SENT, mn, null, false))
        }
    }

    @Test
    fun contactRowWithInternalRecord_keepsItsSignedNetDirection() {
        val internal = record(L1TxUiDirection.INTERNAL, -200L)
        val contact = ResolvedTxContact(username = "name", displayName = null, avatarUrl = null, userId = "user")
        assertEquals(FLAG_SENT, planL1TxRow(internal, contact = contact, contactSignedNet = -100_000L).filterFlags)
        assertEquals(FLAG_RECEIVED, planL1TxRow(internal, contact = contact, contactSignedNet = 100_000L).filterFlags)
        // No engine net: the shape falls through to "Internal", which fits no category.
        assertEquals(0, planL1TxRow(internal, contact = contact, contactSignedNet = null).filterFlags)
    }

    // ── SDK display pass: re-flag of rows cached before the categories ──

    @Test
    fun displayPass_reflagsACachedCoinbaseAndMasternodeRow_flagsOnly_idempotent() {
        val coinbase = record(L1TxUiDirection.INCOMING, 100_000L, TX_TYPE_KIND_COINBASE)
        val oldRow = cached(resolve(R.string.transaction_row_status_mining_reward), FLAG_RECEIVED)
        val plan = planL1DisplaySync(listOf(coinbase), mapOf(txid to oldRow), emptySet(), resolve, now)
        assertEquals(oldRow.copy(filterFlags = FLAG_REWARDS), plan.updates.single())
        val again = planL1DisplaySync(listOf(coinbase), mapOf(txid to plan.updates.single()), emptySet(), resolve, now)
        assertTrue(again.updates.isEmpty())

        val proReg = record(L1TxUiDirection.OUTGOING, -1_000L, 2)
        val sentRow = cached(resolve(R.string.transaction_row_status_sent), FLAG_SENT, value = -800L)
        val mn = planL1DisplaySync(listOf(proReg), mapOf(txid to sentRow), emptySet(), resolve, now)
        assertEquals(FLAG_MASTERNODE, mn.updates.single().filterFlags)
    }

    @Test
    fun displayPass_reflagsNeverTouchRowsToo_butKeepsTheirOwnBits() {
        // A CoinJoin row (taking nothing else) still takes the categories its record proves.
        val lock = record(L1TxUiDirection.INTERNAL, -241L, TX_TYPE_KIND_ASSET_LOCK)
        val row = cached("Mixing", FLAG_COINJOIN)
        val plan = planL1DisplaySync(
            listOf(lock), mapOf(txid to row), emptySet(), resolve, now,
            kindByTxid = mapOf(txid to AssetLockKind.SHIELD)
        )
        assertEquals(FLAG_COINJOIN or FLAG_SHIELDED_SENT, plan.updates.single().filterFlags)
    }

    @Test
    fun displayPass_clearsTheSentOfAPreCutoverInternalRow_idempotent() {
        // The dashj writer cached a self-payment as "Internal" with Sent; nothing else
        // rewrites a non-plain title, so the category pass is what repairs it.
        // Net includes the 200-duff fee; the row shows the fee-free value.
        val internal = record(L1TxUiDirection.INTERNAL, -10_200L)
        val row = cached(resolve(R.string.transaction_row_status_sent_internally), FLAG_SENT, value = -10_000L)
            .copy(iconType = TxDisplayCacheEntry.ICON_INTERNAL, iconBgType = TxDisplayCacheEntry.BG_SENT)
        val plan = planL1DisplaySync(listOf(internal), mapOf(txid to row), emptySet(), resolve, now)
        assertEquals(row.copy(filterFlags = 0), plan.updates.single())
        val again = planL1DisplaySync(listOf(internal), mapOf(txid to plan.updates.single()), emptySet(), resolve, now)
        assertTrue(again.updates.isEmpty())

        // A CoinJoin row keeps its CoinJoin bit, a gift-card row its gift-card bit.
        val mixing = cached("Mixing", FLAG_COINJOIN or FLAG_SENT)
        val mixed = planL1DisplaySync(
            listOf(record(L1TxUiDirection.COINJOIN, -200L, TX_TYPE_KIND_COINJOIN)),
            mapOf(txid to mixing), emptySet(), resolve, now
        )
        assertEquals(FLAG_COINJOIN, mixed.updates.single().filterFlags)
        val giftCard = row.copy(filterFlags = FLAG_GIFT_CARD or FLAG_SENT)
        val gift = planL1DisplaySync(listOf(internal), mapOf(txid to giftCard), emptySet(), resolve, now)
        assertEquals(FLAG_GIFT_CARD, gift.updates.single().filterFlags)
    }

    @Test
    fun displayPass_leavesAnInternalRowWithoutProofOrWithAContact() {
        val row = cached(resolve(R.string.transaction_row_status_sent_internally), FLAG_SENT, value = -200L)
            .copy(iconType = TxDisplayCacheEntry.ICON_INTERNAL, iconBgType = TxDisplayCacheEntry.BG_SENT)
        for (typeKind in listOf(TX_TYPE_KIND_UNKNOWN, TX_TYPE_KIND_ASSET_LOCK, 7)) {
            val plan = planL1DisplaySync(
                listOf(record(L1TxUiDirection.INTERNAL, -200L, typeKind)), mapOf(txid to row), emptySet(), resolve, now
            )
            assertTrue("type $typeKind", plan.updates.all { it.filterFlags == FLAG_SENT })
        }
        // A cached contact payment whose record reads INTERNAL keeps its Sent.
        val contactRow = cached(resolve(R.string.transaction_row_status_sent), FLAG_SENT, value = -100_000L)
            .copy(contactUserId = "user", contactUsername = "name")
        val plan = planL1DisplaySync(
            listOf(record(L1TxUiDirection.INTERNAL, -200L)), mapOf(txid to contactRow), emptySet(), resolve, now
        )
        assertTrue(plan.updates.all { it.filterFlags == FLAG_SENT })
    }

    @Test
    fun displayPass_withoutAResolvedKind_leavesTheFlags() {
        // Fail closed: an asset lock whose kind this pass did not resolve keeps what it has.
        val lock = record(L1TxUiDirection.OUTGOING, -3_000_241L, TX_TYPE_KIND_ASSET_LOCK)
        val row = cached(resolve(R.string.transaction_row_status_sent), FLAG_SENT, value = -3_000_000L)
            .copy(iconType = TxDisplayCacheEntry.ICON_SENT, iconBgType = TxDisplayCacheEntry.BG_SENT)
        val plan = planL1DisplaySync(listOf(lock), mapOf(txid to row), emptySet(), resolve, now)
        assertTrue(plan.updates.all { it.filterFlags == FLAG_SENT })
        // An undecided kind keeps the txid out of the pass altogether (the caller groups it).
        val skipped = planL1DisplaySync(listOf(lock), mapOf(txid to row), setOf(txid), resolve, now)
        assertTrue(skipped.updates.isEmpty())
    }

    // ── Shielded rows ─────────────────────────────────────────────────

    @Test
    fun shieldedRows_takeOnlyTheShieldedCategories() {
        assertEquals(FLAG_SHIELDED_SENT, shieldedRowFilterFlags(ShieldedActivityDirection.OUT, outgoing = true))
        assertEquals(FLAG_SHIELDED_RECEIVED, shieldedRowFilterFlags(ShieldedActivityDirection.IN, outgoing = false))
        // A self-transfer inside the pool is both.
        assertEquals(
            FLAG_SHIELDED_SENT or FLAG_SHIELDED_RECEIVED,
            shieldedRowFilterFlags(ShieldedActivityDirection.INTERNAL, outgoing = true)
        )
        assertEquals(
            FLAG_SHIELDED_SENT or FLAG_SHIELDED_RECEIVED,
            shieldedRowFilterFlags(ShieldedActivityDirection.INTERNAL, outgoing = false)
        )
    }

    // ── dashj-era writer (pre-cutover) and its legacy re-flag ─────────

    private fun dashjTx(coinbase: Boolean = false, type: Transaction.Type = Transaction.Type.TRANSACTION_NORMAL) =
        mockk<Transaction> {
            every { isCoinBase } returns coinbase
            every { this@mockk.type } returns type
        }

    @Test
    fun dashjFlags_directionGiftCardCoinJoinAndTheExclusiveCategories() {
        assertEquals(FLAG_COINJOIN, dashjFilterFlags(isCoinJoinSet = true, anySent = true))
        assertEquals(FLAG_SENT, dashjFilterFlags(false, anySent = true))
        assertEquals(FLAG_RECEIVED, dashjFilterFlags(false, anyReceived = true))
        assertEquals(0, dashjFilterFlags(false))
        assertEquals(FLAG_GIFT_CARD or FLAG_SENT, dashjFilterFlags(false, isGiftCard = true))
        assertEquals(FLAG_REWARDS, dashjFilterFlags(false, anyReceived = true, special = FLAG_REWARDS))
        assertEquals(FLAG_MASTERNODE, dashjFilterFlags(false, anySent = true, special = FLAG_MASTERNODE))
    }

    @Test
    fun dashjSpecialCategory_coinbaseAndEveryProviderType() {
        assertEquals(FLAG_REWARDS, dashjSpecialCategory(listOf(dashjTx(coinbase = true))))
        assertEquals(FLAG_REWARDS, dashjSpecialCategory(listOf(dashjTx(type = Transaction.Type.TRANSACTION_COINBASE))))
        for (type in listOf(
            Transaction.Type.TRANSACTION_PROVIDER_REGISTER,
            Transaction.Type.TRANSACTION_PROVIDER_UPDATE_SERVICE,
            Transaction.Type.TRANSACTION_PROVIDER_UPDATE_REGISTRAR,
            Transaction.Type.TRANSACTION_PROVIDER_UPDATE_REVOKE
        )) {
            assertEquals("$type", FLAG_MASTERNODE, dashjSpecialCategory(listOf(dashjTx(type = type))))
        }
        assertEquals(0, dashjSpecialCategory(listOf(dashjTx())))
        assertEquals(0, dashjSpecialCategory(listOf(dashjTx(type = Transaction.Type.TRANSACTION_ASSET_LOCK))))
        assertEquals(0, dashjSpecialCategory(emptyList()))
        // A group mixing a coinbase with a plain tx has no exclusive category.
        assertEquals(0, dashjSpecialCategory(listOf(dashjTx(coinbase = true), dashjTx())))
    }

    @Test
    fun legacyReflag_updatesOnlyCachedRowsThatDiffer_flagsOnly() {
        val coinbaseId = "01".repeat(32)
        val proRegId = "02".repeat(32)
        val settledId = "03".repeat(32)
        val missingId = "04".repeat(32)
        val rows = mapOf(
            coinbaseId to cached("Mining Reward", FLAG_RECEIVED).copy(rowId = coinbaseId),
            proRegId to cached("Masternode Registration", FLAG_SENT or FLAG_GIFT_CARD).copy(rowId = proRegId),
            settledId to cached("Mining Reward", FLAG_REWARDS).copy(rowId = settledId)
        )
        val updates = planLegacyCategoryReflag(
            rows,
            mapOf(
                coinbaseId to FLAG_REWARDS,
                proRegId to FLAG_MASTERNODE,
                settledId to FLAG_REWARDS,
                missingId to FLAG_REWARDS
            )
        )
        assertEquals(
            setOf(
                FilterFlagsUpdate(coinbaseId, FLAG_RECEIVED, FLAG_REWARDS),
                FilterFlagsUpdate(proRegId, FLAG_SENT or FLAG_GIFT_CARD, FLAG_MASTERNODE or FLAG_GIFT_CARD)
            ),
            updates.toSet()
        )
    }

    // ── Gift cards ────────────────────────────────────────────────────

    @Test
    fun giftCardDecoration_isGiftCardAndSent() {
        assertEquals(FLAG_GIFT_CARD or FLAG_SENT, GIFT_CARD_ROW_FLAGS)
        val row = cached(resolve(R.string.transaction_row_status_sent), FLAG_SENT, value = -5_000L)
        val meta = PresentableTxMetadata(TxId.wrap(txid), service = ServiceName.CTXSpend).apply { title = "Merchant" }
        val decorated = planGiftCardRowDecorations(listOf(meta), mapOf(txid to row)) { "Gift card · $it" }
        assertEquals(FLAG_GIFT_CARD or FLAG_SENT, decorated.single().filterFlags)
    }
}
