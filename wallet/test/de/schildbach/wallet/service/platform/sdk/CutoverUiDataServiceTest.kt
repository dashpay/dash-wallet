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

package de.schildbach.wallet.service.platform.sdk

import de.schildbach.wallet.database.dao.TxDisplayCacheDao
import de.schildbach.wallet.database.dao.TxGroupCacheDao
import de.schildbach.wallet.database.entity.TxDisplayCacheEntry
import de.schildbach.wallet.database.entity.TxGroupCacheEntry
import de.schildbach.wallet.ui.dashpay.utils.DashPayConfig
import de.schildbach.wallet_test.R
import io.mockk.Runs
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.slot
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.consumeAsFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.bitcoinj.core.Coin
import org.dash.wallet.common.data.PresentableTxMetadata
import org.dash.wallet.common.data.TxId
import org.dash.wallet.common.data.WalletUIConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * Host-JVM tests for the Phase 5d post-cutover UI data source:
 * - the pure SDK-row → neutral-record → display-row mappings (including
 *   the islock→status rules that fix the stuck "Sending" send and the
 *   processing-forever receive),
 * - the pure display-cache sync planner (inserts for SDK-only txs, the
 *   surgical status refresh, the notification decision), and
 * - the data-source switch: pre-cutover = dashj byte-identical
 *   (SDK never touched), post-cutover = SDK-fed balance/rows.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class CutoverUiDataServiceTest {

    private val resolve: (Int) -> String = { id -> "str:$id" }
    private val now = 1_753_000_000_000L

    private fun wireTxid(firstByte: Int): ByteArray =
        ByteArray(32) { if (it == 0) firstByte.toByte() else 0 }

    private fun displayHex(firstByte: Int): String =
        wireTxid(firstByte).reversedArray().joinToString("") { "%02x".format(it) }

    private fun record(
        firstByte: Int = 1,
        net: Long = 500_000L,
        fee: Long? = null,
        context: Int = 1,
        direction: Int = 0,
        firstSeenSec: Long = now / 1000
    ) = l1TxUiRecord(wireTxid(firstByte), net, fee, context, direction, firstSeenSec, 0)

    private fun cacheEntry(
        rowId: String,
        title: String,
        statusText: String = "",
        service: String? = null,
        hasErrors: Boolean = false,
        filterFlags: Int = TxDisplayCacheEntry.FLAG_SENT
    ) = TxDisplayCacheEntry(
        rowId = rowId,
        title = title,
        valueSatoshis = -1_000_000L,
        iconType = TxDisplayCacheEntry.ICON_SENT,
        iconBgType = TxDisplayCacheEntry.BG_SENT,
        statusText = statusText,
        comment = "memo",
        transactionAmount = 1,
        time = now - 60_000,
        hasErrors = hasErrors,
        service = service,
        exchangeRateFiatCode = "USD",
        exchangeRateFiatValue = 42L,
        contactUsername = null,
        contactDisplayName = null,
        contactAvatarUrl = null,
        contactUserId = null,
        filterFlags = filterFlags
    )

    // ── l1TxUiRecord mapping ──────────────────────────────────────────

    @Test
    fun record_txidIsDisplayOrderHex() {
        val r = record(firstByte = 0xab)
        // Wire bytes ab 00 … 00 reverse to 00 … 00 ab.
        assertTrue(r.txidHex.endsWith("ab"))
        assertEquals("00".repeat(31) + "ab", r.txidHex)
    }

    @Test
    fun record_statusCodesMap() {
        assertEquals(L1TxUiStatus.PENDING, record(context = 0).status)
        assertEquals(L1TxUiStatus.INSTANT_LOCKED, record(context = 1).status)
        assertEquals(L1TxUiStatus.IN_BLOCK, record(context = 2).status)
        assertEquals(L1TxUiStatus.CHAINLOCKED, record(context = 3).status)
        // Unknown codes never claim a lock.
        assertEquals(L1TxUiStatus.PENDING, record(context = 99).status)
    }

    @Test
    fun record_directionFallsBackToAmountSign() {
        assertEquals(L1TxUiDirection.OUTGOING, record(direction = 1).direction)
        assertEquals(L1TxUiDirection.INTERNAL, record(direction = 2).direction)
        assertEquals(L1TxUiDirection.INCOMING, record(direction = 99, net = 5).direction)
        assertEquals(L1TxUiDirection.OUTGOING, record(direction = 99, net = -5).direction)
    }

    @Test
    fun record_timestampFallsBackToBlockTimestamp() {
        assertEquals(now, record(firstSeenSec = now / 1000).timestampMs)
        val r = l1TxUiRecord(wireTxid(1), 1, null, 1, 0, 0, 1_700_000_000)
        assertEquals(1_700_000_000_000L, r.timestampMs)
        assertEquals(0L, l1TxUiRecord(wireTxid(1), 1, null, 1, 0, 0, 0).timestampMs)
    }

    // ── planL1TxRow ───────────────────────────────────────────────────

    @Test
    fun rowPlan_outgoingPendingIsSending() {
        val plan = planL1TxRow(record(net = -1_000_146, fee = 146, context = 0, direction = 1))
        assertEquals(R.string.transaction_row_status_sending, plan.titleRes)
        assertEquals(-1, plan.statusRes)
        // The list value excludes the fee (dashj's removeFee rule).
        assertEquals(-1_000_000L, plan.valueDuffs)
        assertEquals(TxDisplayCacheEntry.ICON_SENT, plan.iconType)
        assertEquals(TxDisplayCacheEntry.FLAG_SENT, plan.filterFlags)
        assertFalse(plan.isIncoming)
    }

    @Test
    fun rowPlan_outgoingLockedIsSent() {
        val locked = planL1TxRow(record(net = -1_000_146, fee = 146, context = 1, direction = 1))
        assertEquals(R.string.transaction_row_status_sent, locked.titleRes)
        val mined = planL1TxRow(record(net = -1_000_146, fee = 146, context = 2, direction = 1))
        assertEquals(R.string.transaction_row_status_sent, mined.titleRes)
    }

    @Test
    fun rowPlan_incomingStatuses() {
        val pending = planL1TxRow(record(net = 750_000, context = 0, direction = 0))
        assertEquals(R.string.transaction_row_status_received, pending.titleRes)
        assertEquals(R.string.transaction_row_status_processing, pending.statusRes)
        assertEquals(750_000L, pending.valueDuffs)
        assertEquals(TxDisplayCacheEntry.FLAG_RECEIVED, pending.filterFlags)
        assertTrue(pending.isIncoming)

        val locked = planL1TxRow(record(net = 750_000, context = 1, direction = 0))
        assertEquals(-1, locked.statusRes)
    }

    @Test
    fun rowPlan_internal() {
        val plan = planL1TxRow(record(net = -200, context = 1, direction = 2))
        assertEquals(R.string.transaction_row_status_sent_internally, plan.titleRes)
        assertEquals(TxDisplayCacheEntry.ICON_INTERNAL, plan.iconType)
        assertEquals(0, plan.filterFlags)
    }

    @Test
    fun rowPlan_shieldAndUnshieldCarryTransferIcon() {
        // Shield: an INTERNAL asset lock classified SHIELD — "Internal Transfer"
        // routed "Transparent → Shielded", signless, the double-arrows transfer
        // icon, in the Shielded sent filter bucket only (an own pool move is no
        // Sent, as on iOS; its value keeps its sign).
        val shield = planL1TxRow(
            record(net = -300_000, context = 1, direction = 2),
            AssetLockKind.SHIELD
        )
        assertEquals(R.string.transaction_row_internal_transfer, shield.titleRes)
        assertEquals(R.string.transaction_route_transparent_to_shielded, shield.routeLabelRes)
        assertTrue(shield.signless)
        assertTrue(shield.valueDuffs < 0)
        assertEquals(TxDisplayCacheEntry.ICON_INTERNAL, shield.iconType)
        assertEquals(TxDisplayCacheEntry.BG_SENT, shield.iconBgType)
        assertEquals(TxDisplayCacheEntry.FLAG_SHIELDED_SENT, shield.filterFlags)
        assertFalse(shield.isIncoming)

        // Unshield: the INCOMING AssetUnlock — "Internal Transfer" routed
        // "Shielded → Transparent", signless, the same transfer treatment,
        // positive value in the Shielded received filter bucket (not Received), and NON-incoming so it
        // can never fire a coins-received notification.
        val unshield = planL1TxRow(
            record(net = 300_000, context = 1, direction = 0),
            AssetLockKind.UNSHIELD
        )
        assertEquals(R.string.transaction_row_internal_transfer, unshield.titleRes)
        assertEquals(R.string.transaction_route_shielded_to_transparent, unshield.routeLabelRes)
        assertTrue(unshield.signless)
        assertEquals(TxDisplayCacheEntry.ICON_INTERNAL, unshield.iconType)
        assertEquals(TxDisplayCacheEntry.BG_SENT, unshield.iconBgType)
        assertEquals(TxDisplayCacheEntry.FLAG_SHIELDED_RECEIVED, unshield.filterFlags)
        assertEquals(300_000L, unshield.valueDuffs)
        assertFalse(unshield.isIncoming)
    }

    @Test
    fun rowPlan_externalUnshieldKeepsReceiveSemantics() {
        // An AssetUnlock this wallet's pool did not author (a Platform address
        // or identity credit withdrawal, or a foreign pool's unshield) is a
        // genuine receive: "Withdrawal", the green inbound arrow, Received
        // treatment and the coins-received notification.
        val plan = planL1TxRow(
            record(net = 300_000, context = 1, direction = 0),
            AssetLockKind.UNSHIELD_EXTERNAL
        )
        assertEquals(R.string.transaction_row_withdrawal, plan.titleRes)
        assertNull(plan.routeLabelRes)
        assertFalse(plan.signless)
        assertEquals(TxDisplayCacheEntry.ICON_RECEIVED, plan.iconType)
        assertEquals(TxDisplayCacheEntry.BG_RECEIVED, plan.iconBgType)
        assertEquals(TxDisplayCacheEntry.FLAG_RECEIVED, plan.filterFlags)
        assertEquals(300_000L, plan.valueDuffs)
        assertTrue(plan.isIncoming)
    }

    @Test
    fun rowPlan_feeKindsKeepSentArrow() {
        val upgrade = planL1TxRow(
            record(net = -500_000, context = 1, direction = 2),
            AssetLockKind.UPGRADE
        )
        assertEquals(R.string.dashpay_upgrade_fee, upgrade.titleRes)
        assertEquals(TxDisplayCacheEntry.ICON_SENT, upgrade.iconType)
        assertEquals(TxDisplayCacheEntry.BG_SENT, upgrade.iconBgType)
        assertEquals(TxDisplayCacheEntry.FLAG_SENT, upgrade.filterFlags)
    }

    /** A walker-corrected restored asset lock: OUTGOING −(burn + fee), typed AssetLock. */
    private fun outgoingAssetLock(firstByte: Int = 1, context: Int = 3) = l1TxUiRecord(
        wireTxid(firstByte), -3_000_241L, 241L, context, 1, now / 1000, 0,
        transactionTypeKind = TX_TYPE_KIND_ASSET_LOCK
    )

    @Test
    fun rowPlan_outgoingAssetLock_takesItsPlatformTitleAndKeepsTheSendValue() {
        val expected = mapOf(
            AssetLockKind.UPGRADE to R.string.dashpay_upgrade_fee,
            AssetLockKind.TOPUP to R.string.dashpay_topup_fee,
            AssetLockKind.INVITE to R.string.transaction_row_invitation,
            AssetLockKind.PLATFORM to R.string.transaction_row_platform,
            AssetLockKind.SHIELD_EXTERNAL to R.string.transaction_row_status_sending,
            AssetLockKind.SHIELD_UNDECIDED to R.string.transaction_row_shielded_transfer
        )
        for ((kind, title) in expected) {
            val plan = planL1TxRow(outgoingAssetLock(), kind)
            assertEquals(title, plan.titleRes)
            assertEquals(-1, plan.statusRes)
            assertEquals(TxDisplayCacheEntry.ICON_SENT, plan.iconType)
            assertEquals(TxDisplayCacheEntry.BG_SENT, plan.iconBgType)
            // A Core → Shielded payment is Shielded sent AND Sent (iOS), the Platform kinds Sent.
            val expectedFlags = if (kind.isShieldSend) {
                TxDisplayCacheEntry.FLAG_SENT or TxDisplayCacheEntry.FLAG_SHIELDED_SENT
            } else {
                TxDisplayCacheEntry.FLAG_SENT
            }
            assertEquals(expectedFlags, plan.filterFlags)
            assertEquals("the burn, fee excluded", -3_000_000L, plan.valueDuffs)
            assertFalse(plan.isIncoming)
        }
        // Pending: the Platform title, not "Sending".
        assertEquals(
            R.string.dashpay_upgrade_fee,
            planL1TxRow(outgoingAssetLock(context = 0), AssetLockKind.UPGRADE).titleRes
        )
        // A shield keeps its pool-transfer treatment.
        val shield = planL1TxRow(outgoingAssetLock(), AssetLockKind.SHIELD)
        assertEquals(R.string.transaction_row_internal_transfer, shield.titleRes)
        assertTrue(shield.signless)
        assertEquals(TxDisplayCacheEntry.ICON_INTERNAL, shield.iconType)
        assertEquals(TxDisplayCacheEntry.FLAG_SHIELDED_SENT, shield.filterFlags)
    }

    @Test
    fun rowPlan_outgoingWithoutAnApplicableKind_isAPlainSend() {
        val plain = planL1TxRow(outgoingAssetLock())
        for (kind in listOf(null, AssetLockKind.UNSHIELD, AssetLockKind.UNSHIELD_EXTERNAL)) {
            assertEquals(plain, planL1TxRow(outgoingAssetLock(), kind))
        }
        assertEquals(R.string.transaction_row_status_sent, plain.titleRes)
        assertEquals(-3_000_000L, plain.valueDuffs)
    }

    @Test
    fun outgoingProbeGate_onlyTypedAssetLocks() {
        assertTrue(probesOutgoingAssetLockKind(outgoingAssetLock()))
        assertFalse("a plain send", probesOutgoingAssetLockKind(record(net = -500_000, direction = 1)))
        assertFalse(
            "an INTERNAL asset lock takes the existing probe",
            probesOutgoingAssetLockKind(outgoingAssetLock().copy(direction = L1TxUiDirection.INTERNAL))
        )
    }

    @Test
    fun syncPlan_outgoingAssetLock_insertsWithItsPlatformTitle() {
        val r = outgoingAssetLock(firstByte = 0x51)
        val plan = planL1DisplaySync(
            listOf(r), emptyMap(), emptySet(), resolve, now,
            kindByTxid = mapOf(r.txidHex to AssetLockKind.UPGRADE)
        )
        val row = plan.inserts.single()
        assertEquals(resolve(R.string.dashpay_upgrade_fee), row.title)
        assertEquals(-3_000_000L, row.valueSatoshis)
        assertEquals(TxDisplayCacheEntry.ICON_SENT, row.iconType)
        assertEquals(TxDisplayCacheEntry.FLAG_SENT, row.filterFlags)
        assertTrue(plan.notifyIncoming.isEmpty())
    }

    @Test
    fun platformAddressSend_isASendNotAPoolTransfer() {
        // A Core → Platform-address External Send (funding type 4): a payment to a
        // third party, so it applies to the OUTGOING row and keeps the sent arrow.
        assertTrue(AssetLockKind.PLATFORM.appliesToOutgoing)
        assertFalse(AssetLockKind.PLATFORM.isPoolTransfer)
        assertEquals(R.string.transaction_row_platform, assetLockTitleRes(AssetLockKind.PLATFORM))
    }

    @Test
    fun externalShieldSend_isASendNotAPoolTransfer() {
        // A Core → third-party Shielded External Send: a payment, so the sent arrow; the
        // own shield keeps the transfer look. So does an undecided owner.
        assertTrue(AssetLockKind.SHIELD_UNDECIDED.appliesToOutgoing)
        assertFalse(AssetLockKind.SHIELD_UNDECIDED.isPoolTransfer)
        assertTrue(AssetLockKind.SHIELD_EXTERNAL.appliesToOutgoing)
        assertFalse(AssetLockKind.SHIELD_EXTERNAL.isPoolTransfer)
        assertTrue(AssetLockKind.SHIELD.isPoolTransfer)
        assertEquals(R.string.transaction_row_shielded, assetLockTitleRes(AssetLockKind.SHIELD_EXTERNAL))
    }

    /**
     * Field case: an External Send Core → someone else's Shielded address showed
     * "Internal Transfer · Transparent → Shielded" (signless). dashwallet-ios: "Sending"
     * until Platform consumed the lock, "Sent" after, the shortened recipient as the pill,
     * signed, the sent arrow.
     */
    @Test
    fun rowPlan_internalExternalShieldLock_isASendingThenSentPayment() {
        val r = record(net = -300_000, context = 1, direction = 2)
        val address = "tdash1" + "q".repeat(70) + "xyz123"
        val pending = planL1TxRow(
            r, AssetLockKind.SHIELD_EXTERNAL, lockPending = true, lockStatusRaw = 2, shieldRecipientAddress = address
        )
        assertEquals(R.string.transaction_row_status_sending, pending.titleRes)
        assertEquals("the title says it: no extra Pending", -1, pending.statusRes)
        assertEquals("tdash1…xyz123", pending.routeLabelText)
        assertFalse(pending.signless)
        assertEquals(TxDisplayCacheEntry.ICON_SENT, pending.iconType)
        assertEquals(TxDisplayCacheEntry.BG_SENT, pending.iconBgType)
        assertEquals(TxDisplayCacheEntry.FLAG_SENT or TxDisplayCacheEntry.FLAG_SHIELDED_SENT, pending.filterFlags)
        assertFalse(pending.isIncoming)

        val sent = planL1TxRow(r, AssetLockKind.SHIELD_EXTERNAL, lockStatusRaw = 4, shieldRecipientAddress = address)
        assertEquals(R.string.transaction_row_status_sent, sent.titleRes)
        assertEquals("tdash1…xyz123", sent.routeLabelText)
        assertFalse(sent.signless)

        // The own-pool shield in the same shape keeps the transfer look and its route.
        val own = planL1TxRow(r, AssetLockKind.SHIELD, lockStatusRaw = 4, shieldRecipientAddress = address)
        assertEquals(R.string.transaction_row_internal_transfer, own.titleRes)
        assertEquals(TxDisplayCacheEntry.ICON_INTERNAL, own.iconType)
        assertTrue(own.signless)
        assertNull("the own shield never shows a recipient", own.routeLabelText)
        assertEquals(R.string.transaction_route_transparent_to_shielded, own.routeLabelRes)
    }

    @Test
    fun rowPlan_undecidedShieldLock_isShieldedTransfer_signed() {
        val r = record(net = -300_000, context = 1, direction = 2)
        val plan = planL1TxRow(
            r, AssetLockKind.SHIELD_UNDECIDED, lockStatusRaw = 4, shieldRecipientAddress = "tdash1abcdefghijklmnop"
        )
        assertEquals(R.string.transaction_row_shielded_transfer, plan.titleRes)
        assertEquals("tdash1…klmnop", plan.routeLabelText)
        assertFalse(plan.signless)
        assertEquals(TxDisplayCacheEntry.ICON_SENT, plan.iconType)
        // No recorded recipient: the "Shielded" pill.
        val bare = planL1TxRow(r, AssetLockKind.SHIELD_UNDECIDED)
        assertNull(bare.routeLabelText)
        assertEquals(R.string.transaction_route_shielded, bare.routeLabelRes)
    }

    @Test
    fun syncPlan_externalShieldCachedAsInternal_isRelabelledAsAShieldedSend() {
        val r = outgoingAssetLock(firstByte = 0x54)
        val existing = cacheEntry(
            rowId = r.txidHex,
            title = resolve(R.string.transaction_row_internal_transfer)
        ).copy(routeLabel = resolve(R.string.transaction_route_transparent_to_shielded), signless = true)
        val address = "tdash1" + "q".repeat(70) + "xyz123"
        val plan = planL1DisplaySync(
            listOf(r), mapOf(existing.rowId to existing), emptySet(), resolve, now,
            kindByTxid = mapOf(r.txidHex to AssetLockKind.SHIELD_EXTERNAL),
            lockStatusByTxid = mapOf(r.txidHex to 4),
            shieldRecipientByTxid = mapOf(r.txidHex to address)
        )
        val row = plan.updates.single()
        assertEquals(resolve(R.string.transaction_row_status_sent), row.title)
        assertEquals("tdash1…xyz123", row.routeLabel)
        assertFalse(row.signless)
        assertEquals(-3_000_000L, row.valueSatoshis)
        assertEquals(TxDisplayCacheEntry.ICON_SENT, row.iconType)
        assertEquals(TxDisplayCacheEntry.FLAG_SENT or TxDisplayCacheEntry.FLAG_SHIELDED_SENT, row.filterFlags)
        assertTrue(plan.notifyIncoming.isEmpty())
    }

    @Test
    fun syncPlan_externalShieldInsert_isBornSending_withTheRecipientPill() {
        val r = record(firstByte = 0x55, net = -300_000, context = 1, direction = 2)
        val address = "tdash1" + "q".repeat(70) + "xyz123"
        val plan = planL1DisplaySync(
            listOf(r), emptyMap(), emptySet(), resolve, now,
            kindByTxid = mapOf(r.txidHex to AssetLockKind.SHIELD_EXTERNAL),
            lockStatusByTxid = mapOf(r.txidHex to 1),
            shieldRecipientByTxid = mapOf(r.txidHex to address)
        )
        val row = plan.inserts.single()
        assertEquals(resolve(R.string.transaction_row_status_sending), row.title)
        assertEquals("tdash1…xyz123", row.routeLabel)
        assertFalse(row.signless)
        assertEquals("", row.statusText)
    }

    @Test
    fun syncPlan_externalShield_unreadStatusAndRecipient_keepTheRowsTitleAndPill() {
        // A pass whose lock-status and recipient reads failed must not demote "Sent" to
        // "Sending" or drop the recipient pill.
        val r = outgoingAssetLock(firstByte = 0x56)
        val existing = cacheEntry(
            rowId = r.txidHex,
            title = resolve(R.string.transaction_row_status_sent)
        ).copy(routeLabel = "tdash1…xyz123", iconType = TxDisplayCacheEntry.ICON_SENT, filterFlags = TxDisplayCacheEntry.FLAG_SENT)
        val plan = planL1DisplaySync(
            listOf(r), mapOf(existing.rowId to existing), emptySet(), resolve, now,
            kindByTxid = mapOf(r.txidHex to AssetLockKind.SHIELD_EXTERNAL)
        )
        val row = plan.updates.singleOrNull() ?: existing
        assertEquals(resolve(R.string.transaction_row_status_sent), row.title)
        assertEquals("tdash1…xyz123", row.routeLabel)
    }

    @Test
    fun rowPlan_internalPlatformAddressLock_isASendTitledPlatform() {
        // Before the store walker corrects it to OUTGOING, the lock can be recorded INTERNAL:
        // it must not keep the "Internal" double-arrows treatment either.
        val plan = planL1TxRow(record(net = -300_000, context = 1, direction = 2), AssetLockKind.PLATFORM)
        assertEquals(R.string.transaction_row_platform, plan.titleRes)
        assertEquals(TxDisplayCacheEntry.ICON_SENT, plan.iconType)
        assertEquals(TxDisplayCacheEntry.BG_SENT, plan.iconBgType)
        assertEquals(TxDisplayCacheEntry.FLAG_SENT, plan.filterFlags)
        assertFalse(plan.isIncoming)
    }

    @Test
    fun syncPlan_platformAddressSendCachedAsInternal_isRelabelledAsPlatformSend() {
        val r = outgoingAssetLock(firstByte = 0x53)
        val existing = cacheEntry(
            rowId = r.txidHex,
            title = resolve(R.string.transaction_row_status_sent_internally)
        )
        val plan = planL1DisplaySync(
            listOf(r), mapOf(existing.rowId to existing), emptySet(), resolve, now,
            kindByTxid = mapOf(r.txidHex to AssetLockKind.PLATFORM)
        )
        val row = plan.updates.single()
        assertEquals(resolve(R.string.transaction_row_platform), row.title)
        assertEquals(-3_000_000L, row.valueSatoshis)
        assertEquals(TxDisplayCacheEntry.ICON_SENT, row.iconType)
        assertEquals(TxDisplayCacheEntry.FLAG_SENT, row.filterFlags)
        assertTrue(plan.notifyIncoming.isEmpty())
    }

    @Test
    fun syncPlan_outgoingAssetLockCachedAsSent_isRelabelledOnce() {
        val r = outgoingAssetLock(firstByte = 0x52)
        val existing = cacheEntry(rowId = r.txidHex, title = resolve(R.string.transaction_row_status_sent))
        val kinds = mapOf(r.txidHex to AssetLockKind.TOPUP)
        val plan = planL1DisplaySync(listOf(r), mapOf(existing.rowId to existing), emptySet(), resolve, now, kindByTxid = kinds)
        val row = plan.updates.single()
        assertEquals(resolve(R.string.dashpay_topup_fee), row.title)
        assertEquals("the stale cached value is corrected too", -3_000_000L, row.valueSatoshis)
        assertEquals(TxDisplayCacheEntry.ICON_SENT, row.iconType)
        assertEquals(TxDisplayCacheEntry.FLAG_SENT, row.filterFlags)
        assertEquals("memo", row.comment)

        val second = planL1DisplaySync(listOf(r), mapOf(row.rowId to row), emptySet(), resolve, now, kindByTxid = kinds)
        assertTrue(second.inserts.isEmpty())
        assertTrue(second.updates.isEmpty())
    }

    // ── planL1DisplaySync ─────────────────────────────────────────────

    @Test
    fun syncPlan_insertsAndNotifiesNewRecentIncoming() {
        val r = record(firstByte = 7, net = 1_000_000, context = 1, direction = 0)
        val plan = planL1DisplaySync(listOf(r), emptyMap(), emptySet(), resolve, now)

        assertEquals(1, plan.inserts.size)
        val row = plan.inserts.first()
        assertEquals(displayHex(7), row.rowId)
        assertEquals(resolve(R.string.transaction_row_status_received), row.title)
        assertEquals(1_000_000L, row.valueSatoshis)
        assertEquals("", row.statusText)
        assertEquals(TxDisplayCacheEntry.ICON_RECEIVED, row.iconType)
        assertEquals(1, row.transactionAmount)
        assertNull(row.service)
        assertEquals(listOf(displayHex(7) to 1_000_000L), plan.notifyIncoming)
        assertTrue(plan.updates.isEmpty())
    }

    // ── store stubs and block-time re-dating (restore "today" history) ──

    /** A confirmed record whose SDK row carries the block time in both timestamp columns. */
    private fun minedRecord(firstByte: Int, net: Long, blockSec: Long, direction: Int = 0) =
        l1TxUiRecord(wireTxid(firstByte), net, null, 3, direction, blockSec, blockSec.toInt())

    /** The SDK's TXO-parent stub: every column at its entity default. */
    private fun stubRecord(firstByte: Int) = l1TxUiRecord(wireTxid(firstByte), 0, null, 0, 0, 0, 0)

    private val twoYearsAgoSec = (now - 2L * 365 * 24 * 60 * 60 * 1000) / 1000

    @Test
    fun record_carriesBlockTimeAndFlagsTheStoreStub() {
        val mined = minedRecord(1, 1_000, twoYearsAgoSec)
        assertEquals(twoYearsAgoSec * 1000, mined.blockTimestampMs)
        assertFalse(mined.isStoreStub)
        // A mempool record has a first-seen time but no block time, and is no stub.
        assertEquals(0L, record(context = 0).blockTimestampMs)
        assertFalse(record(context = 0).isStoreStub)
        assertTrue(stubRecord(1).isStoreStub)
    }

    @Test
    fun syncPlan_skipsTheStoreStub() {
        val plan = planL1DisplaySync(listOf(stubRecord(7)), emptyMap(), emptySet(), resolve, now)
        // Before the fix this inserted a "Received 0" row stamped `now`.
        assertTrue(plan.inserts.isEmpty())
        assertTrue(plan.updates.isEmpty())
        assertTrue(plan.notifyIncoming.isEmpty())
    }

    @Test
    fun syncPlan_stubDoesNotDisturbAnExistingRow() {
        val row = cacheEntry(displayHex(7), resolve(R.string.transaction_row_status_sent))
        val plan = planL1DisplaySync(
            listOf(stubRecord(7)), mapOf(row.rowId to row), emptySet(), resolve, now
        )
        assertTrue(plan.updates.isEmpty())
    }

    @Test
    fun syncPlan_restoreStampedRowIsRedatedToItsBlock() {
        // The field shape: a stub was cached as "Received 0" at restore time, then
        // the real record arrived for a tx mined two years earlier.
        val stamped = cacheEntry(displayHex(7), resolve(R.string.transaction_row_status_received))
            .copy(valueSatoshis = 0L, time = now, filterFlags = TxDisplayCacheEntry.FLAG_RECEIVED)
        val mined = minedRecord(7, 1_000_000, twoYearsAgoSec)
        val plan = planL1DisplaySync(listOf(mined), mapOf(stamped.rowId to stamped), emptySet(), resolve, now)

        val updated = plan.updates.single()
        assertEquals(twoYearsAgoSec * 1000, updated.time)
        // The existing value re-stamp still applies alongside the new date.
        assertEquals(1_000_000L, updated.valueSatoshis)
        assertEquals("memo", updated.comment)
    }

    @Test
    fun syncPlan_neverTouchRowsTakeOnlyTheRedate() {
        val giftCard = cacheEntry(
            displayHex(7), "Gift card", filterFlags = TxDisplayCacheEntry.FLAG_GIFT_CARD
        ).copy(time = now)
        val mined = minedRecord(7, -1_000_000, twoYearsAgoSec, direction = 1)
        val plan = planL1DisplaySync(listOf(mined), mapOf(giftCard.rowId to giftCard), emptySet(), resolve, now)

        assertEquals(giftCard.copy(time = twoYearsAgoSec * 1000), plan.updates.single())
    }

    @Test
    fun syncPlan_genuineSightingTimesAreNotRedated() {
        val blockSec = (now - 24L * 60 * 60 * 1000) / 1000
        val blockMs = blockSec * 1000
        val sent = resolve(R.string.transaction_row_status_sent)
        val mined = minedRecord(7, -1_000_000, blockSec, direction = 1)
        // Seen in the mempool days before it was mined: earlier than the block.
        val early = cacheEntry(displayHex(7), sent).copy(time = blockMs - 3L * 24 * 60 * 60 * 1000)
        // Seen an hour after its header time (a lagging header): inside the tolerance.
        val lagging = cacheEntry(displayHex(7), sent).copy(time = blockMs + 60L * 60 * 1000)

        for (row in listOf(early, lagging)) {
            assertEquals(row, redatedFromBlock(row, mined))
        }
        // An unconfirmed record has no block time to re-date against.
        val late = cacheEntry(displayHex(7), sent).copy(time = now)
        assertEquals(late, redatedFromBlock(late, record(firstByte = 7, context = 0, firstSeenSec = blockSec)))
    }

    // ── coinbase payouts ("Mining Reward", dashj parity) ──

    private fun coinbaseRecord(firstByte: Int, kind: Int = TX_TYPE_KIND_COINBASE) =
        l1TxUiRecord(wireTxid(firstByte), 450_000_000, null, 3, 0, now / 1000, (now / 1000).toInt(), kind)

    @Test
    fun syncPlan_coinbaseInsertsAsMiningReward() {
        val plan = planL1DisplaySync(listOf(coinbaseRecord(7)), emptyMap(), emptySet(), resolve, now)
        val row = plan.inserts.single()
        assertEquals(resolve(R.string.transaction_row_status_mining_reward), row.title)
        assertEquals(TxDisplayCacheEntry.ICON_RECEIVED, row.iconType)
        // Rewards only, never Received (dashwallet-ios `categories(of:)`).
        assertEquals(TxDisplayCacheEntry.FLAG_REWARDS, row.filterFlags)
        assertEquals(450_000_000L, row.valueSatoshis)
        // Any other kind, or an unpopulated one, stays a plain receive.
        for (kind in listOf(TX_TYPE_KIND_STANDARD, TX_TYPE_KIND_UNKNOWN)) {
            val other = planL1DisplaySync(listOf(coinbaseRecord(7, kind)), emptyMap(), emptySet(), resolve, now)
            assertEquals(resolve(R.string.transaction_row_status_received), other.inserts.single().title)
        }
    }

    @Test
    fun syncPlan_cachedReceivedCoinbaseIsRelabelled() {
        val cached = cacheEntry(displayHex(7), resolve(R.string.transaction_row_status_received)).copy(
            valueSatoshis = 450_000_000L,
            iconType = TxDisplayCacheEntry.ICON_RECEIVED,
            iconBgType = TxDisplayCacheEntry.BG_RECEIVED,
            filterFlags = TxDisplayCacheEntry.FLAG_RECEIVED,
            time = now
        )
        val plan = planL1DisplaySync(listOf(coinbaseRecord(7)), mapOf(cached.rowId to cached), emptySet(), resolve, now)
        assertEquals(
            cached.copy(
                title = resolve(R.string.transaction_row_status_mining_reward),
                filterFlags = TxDisplayCacheEntry.FLAG_REWARDS
            ),
            plan.updates.single()
        )
        // Idempotent: the relabelled row produces no further update.
        val again = planL1DisplaySync(
            listOf(coinbaseRecord(7)), mapOf(cached.rowId to plan.updates.single()), emptySet(), resolve, now
        )
        assertTrue(again.updates.isEmpty())
    }

    @Test
    fun syncPlan_cachedUnshieldedRowTakesTheWithdrawalLabel() {
        // A row cached under the old shared label is relabelled by the kind re-stamp.
        val cached = cacheEntry(displayHex(7), resolve(R.string.transaction_row_unshielded)).copy(
            valueSatoshis = 300_000L,
            iconType = TxDisplayCacheEntry.ICON_RECEIVED,
            iconBgType = TxDisplayCacheEntry.BG_RECEIVED,
            filterFlags = TxDisplayCacheEntry.FLAG_RECEIVED
        )
        val plan = planL1DisplaySync(
            listOf(record(firstByte = 7, net = 300_000, context = 3, direction = 0)),
            mapOf(cached.rowId to cached), emptySet(), resolve, now,
            kindByTxid = mapOf(displayHex(7) to AssetLockKind.UNSHIELD_EXTERNAL)
        )
        assertEquals(resolve(R.string.transaction_row_withdrawal), plan.updates.single().title)
    }

    @Test
    fun overlayChoice_reportsTheSourceOfTheDisplayedFigure() {
        val sdk = Coin.valueOf(6_506_830_476)
        val held = Coin.valueOf(6_606_830_703)
        val dashj = Coin.valueOf(999)
        // Before the SDK publishes this launch: the dashj wallet's own figure.
        assertEquals(dashj to OverlayBalanceSource.DASHJ, overlayBalanceChoice(null, true, held, dashj))
        // Synced: the live SDK figure, the one the parity check compares.
        assertEquals(sdk to OverlayBalanceSource.SDK, overlayBalanceChoice(sdk, true, held, dashj))
        // Still scanning with a positive seed: the held last-known figure.
        assertEquals(held to OverlayBalanceSource.LAST_KNOWN, overlayBalanceChoice(sdk, false, held, dashj))
        // Still scanning with no usable seed: the live SDK figure.
        assertEquals(sdk to OverlayBalanceSource.SDK, overlayBalanceChoice(sdk, false, null, dashj))
        assertEquals(sdk to OverlayBalanceSource.SDK, overlayBalanceChoice(sdk, false, Coin.ZERO, dashj))
    }

    @Test
    fun syncPlan_oldIncomingInsertedButNotNotified() {
        val old = record(firstByte = 7, net = 1_000_000, firstSeenSec = (now - 3 * 24 * 60 * 60 * 1000L) / 1000)
        val plan = planL1DisplaySync(listOf(old), emptyMap(), emptySet(), resolve, now)
        assertEquals(1, plan.inserts.size)
        assertTrue(plan.notifyIncoming.isEmpty())
    }

    @Test
    fun syncPlan_insertJoinsPresentableMetadata() {
        val r = record(firstByte = 7, net = 1_000_000, context = 1, direction = 0)
        val iconId = TxId.wrap(ByteArray(32) { 0x2a })
        val meta = PresentableTxMetadata(
            txId = TxId.wrap(displayHex(7)),
            memo = "table for two",
            service = "CrowdNode",
            customIconId = iconId
        )
        val plan = planL1DisplaySync(
            listOf(r), emptyMap(), emptySet(), resolve, now,
            metadataByTxid = mapOf(displayHex(7) to meta)
        )

        val row = plan.inserts.single()
        assertEquals("table for two", row.comment)
        assertEquals("CrowdNode", row.service)
        assertEquals(iconId.toString(), row.customIconId)
        // Decoration only — the direction shape still comes from the SDK record.
        assertEquals(resolve(R.string.transaction_row_status_received), row.title)
        assertEquals(TxDisplayCacheEntry.ICON_RECEIVED, row.iconType)
        assertEquals(1_000_000L, row.valueSatoshis)
    }

    @Test
    fun syncPlan_groupedTxIsNeverTouched() {
        val r = record(firstByte = 7)
        val plan = planL1DisplaySync(listOf(r), emptyMap(), setOf(displayHex(7)), resolve, now)
        assertTrue(plan.inserts.isEmpty())
        assertTrue(plan.updates.isEmpty())
        assertTrue(plan.notifyIncoming.isEmpty())
    }

    @Test
    fun syncPlan_stuckSendingFlipsToSentOnLock() {
        val r = record(firstByte = 9, net = -1_000_146, fee = 146, context = 1, direction = 1)
        val existing = cacheEntry(
            rowId = displayHex(9),
            title = resolve(R.string.transaction_row_status_sending)
        )
        val plan = planL1DisplaySync(
            listOf(r), mapOf(existing.rowId to existing), emptySet(), resolve, now
        )
        assertTrue(plan.inserts.isEmpty())
        assertEquals(1, plan.updates.size)
        val updated = plan.updates.first()
        assertEquals(resolve(R.string.transaction_row_status_sent), updated.title)
        // Everything else on the dashj-era row is preserved.
        assertEquals(existing.valueSatoshis, updated.valueSatoshis)
        assertEquals(existing.time, updated.time)
        assertEquals(existing.comment, updated.comment)
        assertEquals(existing.exchangeRateFiatCode, updated.exchangeRateFiatCode)
    }

    @Test
    fun syncPlan_pendingOutgoingRowUntouched() {
        val r = record(firstByte = 9, net = -1_000_000, context = 0, direction = 1)
        val existing = cacheEntry(
            rowId = displayHex(9),
            title = resolve(R.string.transaction_row_status_sending)
        )
        val plan = planL1DisplaySync(
            listOf(r), mapOf(existing.rowId to existing), emptySet(), resolve, now
        )
        assertTrue(plan.updates.isEmpty())
    }

    @Test
    fun syncPlan_processingClearedOnLockAndOnPlainBlock() {
        // Consistent with the SDK record below (a +1000 receive) so the test
        // isolates the status rule: only statusText may change.
        val existing = cacheEntry(
            rowId = displayHex(5),
            title = resolve(R.string.transaction_row_status_received),
            statusText = resolve(R.string.transaction_row_status_processing),
            filterFlags = TxDisplayCacheEntry.FLAG_RECEIVED
        ).copy(
            valueSatoshis = 1000L,
            iconType = TxDisplayCacheEntry.ICON_RECEIVED,
            iconBgType = TxDisplayCacheEntry.BG_RECEIVED
        )
        val lockedPlan = planL1DisplaySync(
            listOf(record(firstByte = 5, net = 1000, context = 1, direction = 0)),
            mapOf(existing.rowId to existing), emptySet(), resolve, now
        )
        assertEquals(1, lockedPlan.updates.size)
        assertEquals("", lockedPlan.updates.first().statusText)

        // Plain IN_BLOCK (a dropped islock event): a block-confirmed tx is
        // never "Processing" under dashj display semantics either
        // (TxResourceMapper only maps PENDING to "Processing") — cleared.
        val minedPlan = planL1DisplaySync(
            listOf(record(firstByte = 5, net = 1000, context = 2, direction = 0)),
            mapOf(existing.rowId to existing), emptySet(), resolve, now
        )
        assertEquals(1, minedPlan.updates.size)
        assertEquals("", minedPlan.updates.first().statusText)
    }

    @Test
    fun syncPlan_confirmingClearedOnLockButNotOnPlainBlock() {
        val existing = cacheEntry(
            rowId = displayHex(5),
            title = resolve(R.string.transaction_row_status_received),
            statusText = resolve(R.string.transaction_row_status_confirming),
            filterFlags = TxDisplayCacheEntry.FLAG_RECEIVED
        ).copy(
            valueSatoshis = 1000L,
            iconType = TxDisplayCacheEntry.ICON_RECEIVED,
            iconBgType = TxDisplayCacheEntry.BG_RECEIVED
        )
        val lockedPlan = planL1DisplaySync(
            listOf(record(firstByte = 5, net = 1000, context = 3, direction = 0)),
            mapOf(existing.rowId to existing), emptySet(), resolve, now
        )
        assertEquals(1, lockedPlan.updates.size)
        assertEquals("", lockedPlan.updates.first().statusText)

        // Plain IN_BLOCK keeps "Confirming": dashj still shows it for a
        // building, unlocked tx under 6 confirmations.
        val minedPlan = planL1DisplaySync(
            listOf(record(firstByte = 5, net = 1000, context = 2, direction = 0)),
            mapOf(existing.rowId to existing), emptySet(), resolve, now
        )
        assertTrue(minedPlan.updates.isEmpty())
    }

    @Test
    fun syncPlan_richRowsAreNeverTouched() {
        val r = record(firstByte = 9, net = -1_000_000, context = 1, direction = 1)
        val sendingTitle = resolve(R.string.transaction_row_status_sending)
        val giftCard = cacheEntry(
            rowId = displayHex(9), title = sendingTitle,
            filterFlags = TxDisplayCacheEntry.FLAG_GIFT_CARD or TxDisplayCacheEntry.FLAG_SENT
        )
        val errored = cacheEntry(rowId = displayHex(9), title = sendingTitle, hasErrors = true)

        for (entry in listOf(giftCard, errored)) {
            val plan = planL1DisplaySync(
                listOf(r), mapOf(entry.rowId to entry), emptySet(), resolve, now
            )
            assertTrue(plan.inserts.isEmpty())
            assertTrue(plan.updates.isEmpty())
        }
    }

    // ── A gift card cached as a receipt (dashpay/dash-wallet#1745) ──────

    /** The row the dashj-side writer authors for an SDK-built purchase: the change, received. */
    private fun giftCardCachedAsReceipt(firstByte: Int) = cacheEntry(
        rowId = displayHex(firstByte),
        title = "Gift card · CVS",
        statusText = resolve(R.string.transaction_row_status_processing),
        service = "ctxspend",
        filterFlags = TxDisplayCacheEntry.FLAG_GIFT_CARD or TxDisplayCacheEntry.FLAG_SENT or
            TxDisplayCacheEntry.FLAG_RECEIVED
    ).copy(
        valueSatoshis = 3_398_163_022L,
        iconType = TxDisplayCacheEntry.ICON_GIFT_CARD,
        iconBgType = TxDisplayCacheEntry.BG_ORANGE
    )

    @Test
    fun syncPlan_giftCardCachedAsReceiptBecomesTheSendTheStoreRecords() {
        val existing = giftCardCachedAsReceipt(9)
        val sent = record(firstByte = 9, net = -35_459_933, fee = 226, context = 2, direction = 1)

        val plan = planL1DisplaySync(listOf(sent), mapOf(existing.rowId to existing), emptySet(), resolve, now)

        val expected = existing.copy(
            valueSatoshis = -35_459_707L,
            statusText = "",
            filterFlags = TxDisplayCacheEntry.FLAG_GIFT_CARD or TxDisplayCacheEntry.FLAG_SENT
        )
        assertEquals(expected, plan.updates.single())
        // Idempotent: the corrected row is left alone.
        val again = planL1DisplaySync(listOf(sent), mapOf(expected.rowId to expected), emptySet(), resolve, now)
        assertTrue(again.updates.isEmpty())
    }

    @Test
    fun syncPlan_giftCardCachedAtZeroIsAReceiptToo() {
        // No input and no change recognised: dashj values it 0, which it renders
        // as received and "Processing".
        val existing = giftCardCachedAsReceipt(9).copy(valueSatoshis = 0L)
        val sent = record(firstByte = 9, net = -35_459_933, fee = 226, context = 2, direction = 1)

        val plan = planL1DisplaySync(listOf(sent), mapOf(existing.rowId to existing), emptySet(), resolve, now)

        val updated = plan.updates.single()
        assertEquals(-35_459_707L, updated.valueSatoshis)
        assertEquals("", updated.statusText)
        assertEquals(TxDisplayCacheEntry.FLAG_GIFT_CARD or TxDisplayCacheEntry.FLAG_SENT, updated.filterFlags)
    }

    @Test
    fun syncPlan_giftCardCachedAsReceiptIsLeftWithoutADefinitiveSend() {
        val existing = giftCardCachedAsReceipt(9)
        val byRowId = mapOf(existing.rowId to existing)
        val sent = record(firstByte = 9, net = -35_459_933, fee = 226, context = 2, direction = 1)
        // The event feed's records are per account, never definitive.
        // The amount, direction and flags stay; only "Processing" clears, since the
        // transaction is in a block.
        val settledOnly = existing.copy(statusText = "")
        val fromEvent = planL1DisplaySync(
            listOf(sent), byRowId, emptySet(), resolve, now, restampFromDefinitiveRecord = false
        )
        assertEquals(settledOnly, fromEvent.updates.single())
        // A store row that itself reads incoming or internal proves nothing.
        for (direction in listOf(0, 2)) {
            val other = record(firstByte = 9, net = 3_398_163_022, context = 2, direction = direction)
            val plan = planL1DisplaySync(listOf(other), byRowId, emptySet(), resolve, now)
            assertEquals(settledOnly, plan.updates.single())
        }
    }

    // ── The stored historical exchange rate ─────────────────────────────

    @Test
    fun syncPlan_insertTakesTheStoredRateOverTheCurrentOne() {
        val received = record(firstByte = 7, net = 50_000_000, context = 2, direction = 0)
        val stored = TxStoredRate("USD", 281_500L)

        val withStored = planL1DisplaySync(
            listOf(received), emptyMap(), emptySet(), resolve, now,
            incomingFiatCode = "USD", incomingFiatValue = 359_900L,
            storedRateByTxid = mapOf(received.txidHex to stored)
        ).inserts.single()
        assertEquals("USD", withStored.exchangeRateFiatCode)
        assertEquals(281_500L, withStored.exchangeRateFiatValue)

        // No stored rate: the current rate, as before.
        val withoutStored = planL1DisplaySync(
            listOf(received), emptyMap(), emptySet(), resolve, now,
            incomingFiatCode = "USD", incomingFiatValue = 359_900L
        ).inserts.single()
        assertEquals(359_900L, withoutStored.exchangeRateFiatValue)
    }

    @Test
    fun syncPlan_storedRateArrivingLaterReplacesTheRateOnEveryKindOfRow() {
        val stored = TxStoredRate("USD", 281_500L)
        val sent = record(firstByte = 9, net = -35_459_933, fee = 226, context = 2, direction = 1)
        // A plain row stamped with the rate of the day it was first seen, a gift-card
        // row (never-touch for its shape) and a service-tagged row.
        val plain = cacheEntry(rowId = displayHex(9), title = "Sent").copy(
            valueSatoshis = -35_459_707L, exchangeRateFiatCode = "USD", exchangeRateFiatValue = 359_900L
        )
        val giftCard = plain.copy(
            title = "Gift card · CVS",
            filterFlags = TxDisplayCacheEntry.FLAG_GIFT_CARD or TxDisplayCacheEntry.FLAG_SENT
        )
        val serviced = plain.copy(service = "CrowdNode")
        for (existing in listOf(plain, giftCard, serviced)) {
            val plan = planL1DisplaySync(
                listOf(sent), mapOf(existing.rowId to existing), emptySet(), resolve, now,
                incomingFiatCode = "USD", incomingFiatValue = 400_000L,
                storedRateByTxid = mapOf(sent.txidHex to stored)
            )
            assertEquals(existing.copy(exchangeRateFiatValue = 281_500L), plan.updates.single())
            // Settled: the next pass writes nothing.
            val settled = plan.updates.single()
            assertTrue(
                planL1DisplaySync(
                    listOf(sent), mapOf(settled.rowId to settled), emptySet(), resolve, now,
                    storedRateByTxid = mapOf(sent.txidHex to stored)
                ).updates.isEmpty()
            )
        }
    }

    @Test
    fun storedRateParsesOrIsSkipped() {
        // Fiat keeps eight decimals, like the rate a history row stores.
        assertEquals(TxStoredRate("USD", 2_815_000_000L), storedRateOrNull("USD", "28.15", 2_815_000_000L))
        assertEquals(null, storedRateOrNull("USD", "not a number", 2_815_000_000L))
        // The smallest-unit form one metadata writer stores: the same rate, not
        // 2.8 billion per DASH.
        assertEquals(TxStoredRate("USD", 2_815_000_000L), storedRateOrNull("USD", "2815000000", 2_815_000_000L))
        assertEquals(storedRateOrNull("USD", "28.15", 2_815_000_000L), storedRateOrNull("USD", "2815000000", 2_815_000_000L))
        // A whole-number rate from a decimal writer still carries its decimal point.
        assertEquals(TxStoredRate("USD", 2_800_000_000L), storedRateOrNull("USD", "28.0", 2_815_000_000L))
        // No rate at all.
        assertEquals(null, storedRateOrNull("USD", "0", 2_815_000_000L))
        assertEquals(null, storedRateOrNull("USD", "0.00", 2_815_000_000L))
        assertEquals(null, storedRateOrNull("USD", "", 2_815_000_000L))
        val row = cacheEntry(rowId = displayHex(9), title = "Sent")
        assertSame(row, withStoredRate(row, null))
    }

    @Test
    fun storedRateIsWrittenAsADecimalAndReadsBackAsTheSameRate() {
        // Eight decimals survive: the display format would round them to four.
        assertEquals("0.00031245", de.schildbach.wallet.service.storedRateString(org.bitcoinj.utils.Fiat.parseFiat("USD", "0.00031245")))
        assertEquals("28.00", de.schildbach.wallet.service.storedRateString(org.bitcoinj.utils.Fiat.parseFiat("USD", "28")))
        for (text in listOf("28.15", "28.00", "0.0731", "35.4866", "0.00031245", "1500.12345678")) {
            val fiat = org.bitcoinj.utils.Fiat.parseFiat("USD", text)
            val stored = de.schildbach.wallet.service.storedRateString(fiat)
            // Never the smallest-unit integer the transaction sync used to write.
            assertTrue("$stored has a decimal point", stored.contains('.'))
            assertEquals(TxStoredRate("USD", fiat.value), storedRateOrNull("USD", stored, 2_815_000_000L))
        }
    }

    @Test
    fun aNewRowTakesTheMetadataAsItIsAtTheWrite() {
        val edited = cacheEntry(rowId = "aa", title = "Sent").copy(comment = "old memo")
        val cleared = cacheEntry(rowId = "bb", title = "Sent").copy(comment = "cleared since the plan")
        val bare = cacheEntry(rowId = "cc", title = "Sent").copy(comment = "")
        // The read returns only transactions that have metadata: "bb" has none now.
        val now = mapOf(
            "aa" to org.dash.wallet.common.data.PresentableTxMetadata(
                org.dash.wallet.common.data.TxId.wrap("aa".repeat(32)),
                memo = "edited while the pass ran",
                service = "ctx"
            )
        )

        val result = insertsWithCurrentMetadata(listOf(edited, cleared, bare), now)

        assertEquals("edited while the pass ran", result[0].comment)
        assertEquals("ctx", result[0].service)
        // A memo cleared after the plan was made does not come back with the insert.
        assertEquals("", result[1].comment)
        assertSame(bare, result[2])
    }

    @Test
    fun aRateRestoredFromPlatformInTheSmallestUnitIsRecovered() {
        val current = 2_815_000_000L // 28.15 per DASH now
        // 28.15 published as 2815000000 and restored as "2.815E9".
        assertEquals(TxStoredRate("USD", 2_815_000_000L), storedRateOrNull("USD", "2.815E9", current))
        // The same for a rate above 922, whose restored form does not fit a fiat amount.
        assertEquals(TxStoredRate("USD", 150_000_000_000L), storedRateOrNull("USD", "1.5E11", current))
        // ...and for the lowest rate DASH has traded at.
        assertEquals(TxStoredRate("USD", 25_000_000L), storedRateOrNull("USD", "2.5E7", current))
        // Real historical rates, low to high, are used as they are.
        assertEquals(TxStoredRate("USD", 25_000_000L), storedRateOrNull("USD", "0.25", current))
        assertEquals(TxStoredRate("USD", 150_000_000_000L), storedRateOrNull("USD", "1500.0", current))
        // No current rate for the currency: a whole-number decimal cannot be judged,
        // so it is not used; the row keeps its rate until a pass that has the quote.
        assertNull(storedRateOrNull("USD", "2.815E9", null))
        assertNull(storedRateOrNull("USD", "28.0", null))
        assertNull(storedRateOrNull("USD", "50000.0", null))
        // A decimal with a fraction was never the smallest-unit form: no quote needed.
        assertEquals(TxStoredRate("USD", 2_815_000_000L), storedRateOrNull("USD", "28.15", null))
        assertEquals(TxStoredRate("USD", 7_310_000L), storedRateOrNull("USD", "0.0731", null))
        assertEquals(TxStoredRate("USD", 2_815_000_000L), storedRateOrNull("USD", "28.15", 1L))
        // A whole rate as the local writers store it: Double.toString never writes
        // two decimals, so this was never the smallest-unit form either.
        assertEquals(TxStoredRate("USD", 2_800_000_000L), storedRateOrNull("USD", "28.00", null))
        assertEquals(TxStoredRate("USD", 2_800_000_000L), storedRateOrNull("USD", "28.00", 1L))
        // The local smallest-unit form is recognised by its digits and needs no quote.
        assertEquals(TxStoredRate("USD", 2_815_000_000L), storedRateOrNull("USD", "2815000000", null))
    }

    @Test
    fun aRateStoredInTheSmallestUnitIsPublishedAsItsDecimal() {
        assertEquals("28.15", de.schildbach.wallet.service.decimalRateString("2815000000"))
        assertEquals("28.0", de.schildbach.wallet.service.decimalRateString("2800000000"))
        assertEquals("0.5", de.schildbach.wallet.service.decimalRateString("50000000"))
        // Already a decimal, or what Platform hands back: unchanged.
        assertEquals("28.15", de.schildbach.wallet.service.decimalRateString("28.15"))
        assertEquals("2.815E9", de.schildbach.wallet.service.decimalRateString("2.815E9"))
        assertEquals(28.15, de.schildbach.wallet.service.decimalRateString("2815000000").toDouble(), 0.0)
    }

    @Test
    fun mixingGroupRowTakesTheRateOfItsLatestRatedTransaction() {
        fun member(groupId: String, txId: String, order: Int) =
            TxGroupCacheEntry(groupId, txId, TxGroupCacheEntry.TYPE_COINJOIN, "2026-03-01", order)
        fun groupRow(id: String, code: String?, value: Long?) =
            cacheEntry(rowId = id, title = "Mixing Transactions").copy(
                exchangeRateFiatCode = code, exchangeRateFiatValue = value
            )
        val early = TxStoredRate("USD", 3_100_000_000L, timestampMs = 1_000)
        val latest = TxStoredRate("USD", 2_815_000_000L, timestampMs = 9_000)
        val members = listOf(
            member("coinjoin_2026-03-01", "first", 0),
            member("coinjoin_2026-03-01", "newest", 1),
            // Found in a later pass and appended: the highest sort order, but older.
            member("coinjoin_2026-03-01", "foundLate", 2),
            member("coinjoin_2026-03-02", "norate", 0),
            member("coinjoin_2026-03-03", "settled", 0),
            member("coinjoin_2026-03-04", "nogrouprow", 0)
        )
        val rates = mapOf(
            "newest" to latest,
            "foundLate" to early,
            "settled" to latest,
            "nogrouprow" to latest
        )
        val rows = listOf(
            // No rate yet (a group the SDK created), or the rate of another day.
            groupRow("coinjoin_2026-03-01", null, null),
            // No member has a stored rate: it keeps what it has.
            groupRow("coinjoin_2026-03-02", "USD", 3_599_000_000L),
            // Already holds its latest transaction's rate.
            groupRow("coinjoin_2026-03-03", "USD", 2_815_000_000L)
        ).associateBy { it.rowId }

        // By transaction time, not by sort order: "newest", not "foundLate".
        assertEquals(mapOf("coinjoin_2026-03-01" to latest), planGroupRateUpdates(members, rates, rows))
        // A different rate on the row is replaced.
        val stale = rows + ("coinjoin_2026-03-01" to groupRow("coinjoin_2026-03-01", "USD", 3_599_000_000L))
        assertEquals(mapOf("coinjoin_2026-03-01" to latest), planGroupRateUpdates(members, rates, stale))
        // Equal times: the higher sort order decides.
        val tied = mapOf("first" to early.copy(timestampMs = 5), "newest" to latest.copy(timestampMs = 5))
        assertEquals(
            mapOf("coinjoin_2026-03-01" to latest.copy(timestampMs = 5)),
            planGroupRateUpdates(members.take(2), tied, rows)
        )
    }

    @Test
    fun giftCardSendKeepsItsAmountWhileTheFeeIsUnknown() {
        // Without the fee the record's sent value is the net with the fee still in it.
        val flags = TxDisplayCacheEntry.FLAG_GIFT_CARD or TxDisplayCacheEntry.FLAG_SENT
        val settled = giftCardCachedAsReceipt(9).copy(
            valueSatoshis = -35_459_707L, statusText = "", filterFlags = flags
        )
        val feeUnknown = record(firstByte = 9, net = -35_459_933, fee = null, context = 2, direction = 1)
        assertSame(settled, giftCardRowFromRecord(settled, feeUnknown, definitiveRecord = true))
        // A row cached as a receipt is still corrected, to the net for now...
        val receipt = giftCardCachedAsReceipt(9)
        assertEquals(
            -35_459_933L,
            giftCardRowFromRecord(receipt, feeUnknown, definitiveRecord = true).valueSatoshis
        )
        // ...and the pass that knows the fee settles the fee-free amount.
        val feeKnown = record(firstByte = 9, net = -35_459_933, fee = 226, context = 2, direction = 1)
        val corrected = giftCardRowFromRecord(receipt, feeUnknown, definitiveRecord = true)
        assertEquals(-35_459_707L, giftCardRowFromRecord(corrected, feeKnown, definitiveRecord = true).valueSatoshis)
    }

    @Test
    fun plannedUpdateIsDroppedWhenItsRowChangedSinceThePassReadIt() {
        val read = giftCardCachedAsReceipt(9)
        val planned = read.copy(valueSatoshis = -35_459_707L, statusText = "")
        val untouched = cacheEntry(rowId = displayHex(8), title = "Sent")
        val plannedUntouched = untouched.copy(statusText = "")
        val readByRowId = mapOf(read.rowId to read, untouched.rowId to untouched)

        // A memo saved between the read and the write: that row waits for the next pass.
        val withMemo = read.copy(comment = "birthday")
        assertEquals(
            listOf(plannedUntouched),
            updatesOfUnchangedRows(
                listOf(planned, plannedUntouched),
                readByRowId,
                mapOf(read.rowId to withMemo, untouched.rowId to untouched)
            )
        )
        // A row deleted in between (wallet wipe) is not written back.
        assertEquals(
            listOf(plannedUntouched),
            updatesOfUnchangedRows(listOf(planned, plannedUntouched), readByRowId, mapOf(untouched.rowId to untouched))
        )
        // Nothing changed: every update is written.
        assertEquals(
            listOf(planned, plannedUntouched),
            updatesOfUnchangedRows(listOf(planned, plannedUntouched), readByRowId, readByRowId)
        )
    }

    @Test
    fun syncPlan_giftCardRowLosesProcessingOnceTheTxIsLockedOrInABlock() {
        // The store recorded the purchase as incoming, so the amount is not corrected,
        // but the status still settles like a plain row's.
        val existing = giftCardCachedAsReceipt(9)
        val byRowId = mapOf(existing.rowId to existing)
        for (context in listOf(1, 2, 3)) {
            val incoming = record(firstByte = 9, net = 3_398_163_022, context = context, direction = 0)
            val plan = planL1DisplaySync(listOf(incoming), byRowId, emptySet(), resolve, now)
            assertEquals(existing.copy(statusText = ""), plan.updates.single())
        }
        // Still in the mempool: it stays.
        val pending = record(firstByte = 9, net = 3_398_163_022, context = 0, direction = 0)
        assertTrue(planL1DisplaySync(listOf(pending), byRowId, emptySet(), resolve, now).updates.isEmpty())
    }

    @Test
    fun syncPlan_giftCardRowLosesConfirmingOnALockOnly() {
        // "Confirming" is what dashj shows for a mined transaction with few
        // confirmations and no lock. With the dashj writers off, only this clears it.
        val existing = giftCardCachedAsReceipt(9).copy(
            statusText = resolve(R.string.transaction_row_status_confirming)
        )
        val byRowId = mapOf(existing.rowId to existing)
        for (context in listOf(1, 3)) {
            val locked = record(firstByte = 9, net = 3_398_163_022, context = context, direction = 0)
            val plan = planL1DisplaySync(listOf(locked), byRowId, emptySet(), resolve, now)
            assertEquals(existing.copy(statusText = ""), plan.updates.single())
        }
        // In a block but not locked: it stays, as on a plain row.
        val inBlock = record(firstByte = 9, net = 3_398_163_022, context = 2, direction = 0)
        assertTrue(planL1DisplaySync(listOf(inBlock), byRowId, emptySet(), resolve, now).updates.isEmpty())
    }

    @Test
    fun instantLock_giftCardRowLosesProcessingAndKeepsItsTitle() {
        val existing = giftCardCachedAsReceipt(9)
        assertEquals(existing.copy(statusText = ""), planL1InstantLockRowUpdate(existing, resolve))
        // Settled already: nothing to write. Its title is never re-labelled "Sent".
        assertEquals(null, planL1InstantLockRowUpdate(existing.copy(statusText = ""), resolve))
        val sendingTitled = existing.copy(
            title = resolve(R.string.transaction_row_status_sending), statusText = ""
        )
        assertEquals(null, planL1InstantLockRowUpdate(sendingTitled, resolve))
    }

    @Test
    fun syncPlan_giftCardSendFollowsALaterCorrectedNet() {
        // The store walker re-nets an OUTGOING record as its inputs' spent marks land,
        // and a row written before the cutover can hold a debit that is too small: the
        // row follows.
        val flags = TxDisplayCacheEntry.FLAG_GIFT_CARD or TxDisplayCacheEntry.FLAG_SENT
        val existing = giftCardCachedAsReceipt(9).copy(
            valueSatoshis = -5_000_000L, statusText = "", filterFlags = flags
        )
        val sent = record(firstByte = 9, net = -35_459_933, fee = 226, context = 2, direction = 1)

        val plan = planL1DisplaySync(listOf(sent), mapOf(existing.rowId to existing), emptySet(), resolve, now)

        assertEquals(existing.copy(valueSatoshis = -35_459_707L), plan.updates.single())
    }

    @Test
    fun giftCardRowFromRecord_isIdempotentAndIgnoresTheEventFeed() {
        val settled = giftCardCachedAsReceipt(9).copy(valueSatoshis = -35_459_707L, statusText = "")
        val sent = record(firstByte = 9, net = -35_459_933, fee = 226, context = 2, direction = 1)
        assertSame(settled, giftCardRowFromRecord(settled, sent, definitiveRecord = true))
        val stale = settled.copy(valueSatoshis = -5_000_000L)
        assertSame(stale, giftCardRowFromRecord(stale, sent, definitiveRecord = false))
    }

    @Test
    fun syncPlan_metadataServicedPendingRowStillSettlesOnLock() {
        // CodeRabbit #1545 regression: a row inserted (or late-decorated) while
        // pending with a METADATA-supplied service classification must keep taking
        // the SDK status transitions — the service tag is decoration, not the
        // never-touch rich-row signal, or the row sticks at "Sending"/"Processing"
        // past its confirmation.
        val pending = record(firstByte = 9, net = -1_000_146, fee = 146, context = 0, direction = 1)
        val meta = PresentableTxMetadata(
            txId = TxId.wrap(displayHex(9)),
            memo = "top-up",
            service = "CrowdNode"
        )
        val born = planL1DisplaySync(
            listOf(pending), emptyMap(), emptySet(), resolve, now,
            metadataByTxid = mapOf(displayHex(9) to meta)
        ).inserts.single()
        assertEquals("CrowdNode", born.service)
        assertEquals(resolve(R.string.transaction_row_status_sending), born.title)

        // IS lock lands on the next pass: title settles, the classification stays.
        val locked = record(firstByte = 9, net = -1_000_146, fee = 146, context = 1, direction = 1)
        val plan = planL1DisplaySync(
            listOf(locked), mapOf(born.rowId to born), emptySet(), resolve, now
        )
        val settled = plan.updates.single()
        assertEquals(resolve(R.string.transaction_row_status_sent), settled.title)
        assertEquals("CrowdNode", settled.service)
        assertEquals("top-up", settled.comment)
        assertEquals(born.valueSatoshis, settled.valueSatoshis)
    }

    @Test
    fun syncPlan_metadataServicedProcessingRowClearsOnInBlock() {
        // Same regression, receive side: metadata-classified while "Processing",
        // then a plain in-block record — the secondary status must still clear.
        val processing = cacheEntry(
            rowId = displayHex(5),
            title = resolve(R.string.transaction_row_status_received),
            statusText = resolve(R.string.transaction_row_status_processing),
            service = "uphold",
            filterFlags = TxDisplayCacheEntry.FLAG_RECEIVED
        ).copy(
            valueSatoshis = 1000L,
            iconType = TxDisplayCacheEntry.ICON_RECEIVED,
            iconBgType = TxDisplayCacheEntry.BG_RECEIVED
        )
        val plan = planL1DisplaySync(
            listOf(record(firstByte = 5, net = 1000, context = 2, direction = 0)),
            mapOf(processing.rowId to processing), emptySet(), resolve, now
        )
        val cleared = plan.updates.single()
        assertEquals("", cleared.statusText)
        assertEquals("uphold", cleared.service)
    }

    @Test
    fun syncPlan_cachedShieldRowRestampedToTransferIcon() {
        // A shield row cached under the old spec: "Shielded" title but the
        // SENT arrow — the kind re-stamp corrects icon/background/flags while
        // preserving value/time/memo/rate.
        val r = record(firstByte = 5, net = -300_000, context = 3, direction = 2)
        val existing = cacheEntry(
            rowId = displayHex(5),
            title = resolve(R.string.transaction_row_shielded)
        ) // helper defaults: ICON_SENT / BG_SENT / FLAG_SENT
        val plan = planL1DisplaySync(
            listOf(r), mapOf(existing.rowId to existing), emptySet(), resolve, now,
            kindByTxid = mapOf(displayHex(5) to AssetLockKind.SHIELD)
        )
        assertEquals(1, plan.updates.size)
        val row = plan.updates.first()
        assertEquals(resolve(R.string.transaction_row_internal_transfer), row.title)
        assertEquals(resolve(R.string.transaction_route_transparent_to_shielded), row.routeLabel)
        assertTrue(row.signless)
        assertEquals(TxDisplayCacheEntry.ICON_INTERNAL, row.iconType)
        assertEquals(TxDisplayCacheEntry.BG_SENT, row.iconBgType)
        assertEquals(TxDisplayCacheEntry.FLAG_SHIELDED_SENT, row.filterFlags)
        assertEquals(existing.valueSatoshis, row.valueSatoshis)
        assertEquals(existing.time, row.time)
        assertEquals(existing.comment, row.comment)
        assertEquals(existing.exchangeRateFiatCode, row.exchangeRateFiatCode)
        assertTrue(plan.notifyIncoming.isEmpty())
    }

    @Test
    fun syncPlan_unshieldCachedAsReceivedIsRestampedAndNeverNotifies() {
        // An unshield row cached "Received" + green arrow before its UNSHIELD
        // classification resolved (the verified on-device S22 state) — the
        // kind re-stamp rewrites title/icon/background while keeping the
        // positive value and moves it to the Shielded received filter bucket, and never notifies.
        val r = record(firstByte = 6, net = 300_000, context = 3, direction = 0)
        val existing = cacheEntry(
            rowId = displayHex(6),
            title = resolve(R.string.transaction_row_status_received),
            filterFlags = TxDisplayCacheEntry.FLAG_RECEIVED
        ).copy(
            iconType = TxDisplayCacheEntry.ICON_RECEIVED,
            iconBgType = TxDisplayCacheEntry.BG_RECEIVED,
            valueSatoshis = 300_000L
        )
        val plan = planL1DisplaySync(
            listOf(r), mapOf(existing.rowId to existing), emptySet(), resolve, now,
            kindByTxid = mapOf(displayHex(6) to AssetLockKind.UNSHIELD)
        )
        assertEquals(1, plan.updates.size)
        val row = plan.updates.first()
        assertEquals(resolve(R.string.transaction_row_internal_transfer), row.title)
        assertEquals(resolve(R.string.transaction_route_shielded_to_transparent), row.routeLabel)
        assertTrue(row.signless)
        assertEquals(TxDisplayCacheEntry.ICON_INTERNAL, row.iconType)
        assertEquals(TxDisplayCacheEntry.BG_SENT, row.iconBgType)
        assertEquals(TxDisplayCacheEntry.FLAG_SHIELDED_RECEIVED, row.filterFlags)
        assertEquals(300_000L, row.valueSatoshis)
        assertTrue(plan.notifyIncoming.isEmpty())

        // Idempotent: the corrected row produces no further writes.
        val second = planL1DisplaySync(
            listOf(r), mapOf(row.rowId to row), emptySet(), resolve, now,
            kindByTxid = mapOf(displayHex(6) to AssetLockKind.UNSHIELD)
        )
        assertTrue(second.inserts.isEmpty())
        assertTrue(second.updates.isEmpty())
        assertTrue(second.notifyIncoming.isEmpty())
    }

    @Test
    fun syncPlan_internalRowRelabeledOnceKindKnown() {
        // The pre-existing relabel race: an asset lock cached "Internal"
        // before its kind resolved is re-stamped to the Platform action.
        val r = record(firstByte = 8, net = -500_000, context = 3, direction = 2)
        val existing = cacheEntry(
            rowId = displayHex(8),
            title = resolve(R.string.transaction_row_status_sent_internally),
            filterFlags = 0
        ).copy(iconType = TxDisplayCacheEntry.ICON_INTERNAL)
        val plan = planL1DisplaySync(
            listOf(r), mapOf(existing.rowId to existing), emptySet(), resolve, now,
            kindByTxid = mapOf(displayHex(8) to AssetLockKind.UPGRADE)
        )
        assertEquals(1, plan.updates.size)
        val row = plan.updates.first()
        assertEquals(resolve(R.string.dashpay_upgrade_fee), row.title)
        assertEquals(TxDisplayCacheEntry.ICON_SENT, row.iconType)
        assertEquals(TxDisplayCacheEntry.FLAG_SENT, row.filterFlags)
    }

    @Test
    fun syncPlan_unshieldFreshInsertNeverNotifies() {
        // A brand-new unshield discovered within the notify window must insert
        // with the transfer treatment and WITHOUT a coins-received notification.
        val r = record(firstByte = 4, net = 250_000, context = 1, direction = 0)
        val plan = planL1DisplaySync(
            listOf(r), emptyMap(), emptySet(), resolve, now,
            kindByTxid = mapOf(displayHex(4) to AssetLockKind.UNSHIELD)
        )
        assertEquals(1, plan.inserts.size)
        val row = plan.inserts.first()
        assertEquals(resolve(R.string.transaction_row_internal_transfer), row.title)
        assertEquals(resolve(R.string.transaction_route_shielded_to_transparent), row.routeLabel)
        assertTrue(row.signless)
        assertEquals(TxDisplayCacheEntry.ICON_INTERNAL, row.iconType)
        assertEquals(TxDisplayCacheEntry.BG_SENT, row.iconBgType)
        assertEquals(TxDisplayCacheEntry.FLAG_SHIELDED_RECEIVED, row.filterFlags)
        assertEquals(250_000L, row.valueSatoshis)
        assertTrue(plan.notifyIncoming.isEmpty())
    }

    // ── Asset-lock funding rows: "Pending" while the lock is in flight ──

    @Test
    fun lockInFlight_isStatusOneToThreeOnly() {
        assertFalse(isAssetLockInFlight(null))
        for (status in listOf(0, 4, 5, 6, -1, 7)) assertFalse("status $status", isAssetLockInFlight(status))
        for (status in 1..3) assertTrue("status $status", isAssetLockInFlight(status))
    }

    @Test
    fun rowPlan_pendingLock_marksEveryFundingKindButNotTheUnlocks() {
        for (kind in listOf(
            AssetLockKind.UPGRADE, AssetLockKind.TOPUP, AssetLockKind.INVITE,
            AssetLockKind.PLATFORM, AssetLockKind.SHIELD, AssetLockKind.SHIELD_UNDECIDED
        )) {
            assertEquals(
                "$kind internal",
                R.string.transaction_row_status_pending,
                planL1TxRow(record(net = -300_000, context = 1, direction = 2), kind, lockPending = true).statusRes
            )
            assertEquals(
                "$kind outgoing",
                R.string.transaction_row_status_pending,
                planL1TxRow(outgoingAssetLock(), kind, lockPending = true).statusRes
            )
            assertEquals("$kind settled", -1, planL1TxRow(outgoingAssetLock(), kind, lockPending = false).statusRes)
        }
        // An AssetUnlock has no lock: its status is the transaction's own.
        assertEquals(
            -1,
            planL1TxRow(record(net = 300_000, context = 3, direction = 0), AssetLockKind.UNSHIELD, lockPending = true).statusRes
        )
        // A Core → Shielded payment to someone else says it in its "Sending" title instead.
        assertEquals(
            -1,
            planL1TxRow(outgoingAssetLock(), AssetLockKind.SHIELD_EXTERNAL, lockPending = true, lockStatusRaw = 2).statusRes
        )
    }

    @Test
    fun syncPlan_lockStatusDrivesPending_andAnUnreadStatusKeepsTheRow() {
        val r = record(firstByte = 9, net = -500_000, context = 3, direction = 2)
        val kinds = mapOf(displayHex(9) to AssetLockKind.UPGRADE)
        // Insert while the lock is in flight: "Pending".
        val inserted = planL1DisplaySync(
            listOf(r), emptyMap(), emptySet(), resolve, now,
            kindByTxid = kinds, lockStatusByTxid = mapOf(displayHex(9) to 2)
        ).inserts.single()
        assertEquals(resolve(R.string.transaction_row_status_pending), inserted.statusText)
        assertEquals(resolve(R.string.dashpay_upgrade_fee), inserted.title)
        // The status read failed this pass (absent): the row keeps "Pending".
        assertTrue(
            planL1DisplaySync(
                listOf(r), mapOf(inserted.rowId to inserted), emptySet(), resolve, now, kindByTxid = kinds
            ).updates.isEmpty()
        )
        // The lock was consumed (4): "Pending" clears, nothing else changes.
        val cleared = planL1DisplaySync(
            listOf(r), mapOf(inserted.rowId to inserted), emptySet(), resolve, now,
            kindByTxid = kinds, lockStatusByTxid = mapOf(displayHex(9) to 4)
        ).updates.single()
        assertEquals("", cleared.statusText)
        assertEquals(inserted.copy(statusText = ""), cleared)
        // No lock row at all is not pending either.
        assertEquals(
            "",
            planL1DisplaySync(
                listOf(r), mapOf(inserted.rowId to inserted), emptySet(), resolve, now,
                kindByTxid = kinds, lockStatusByTxid = mapOf(displayHex(9) to null)
            ).updates.single().statusText
        )
        // Idempotent once settled.
        assertTrue(
            planL1DisplaySync(
                listOf(r), mapOf(cleared.rowId to cleared), emptySet(), resolve, now,
                kindByTxid = kinds, lockStatusByTxid = mapOf(displayHex(9) to 4)
            ).updates.isEmpty()
        )
    }

    @Test
    fun postCutover_aLockStatusChangeReplansItsRowLive() = runTest {
        val lockTx = record(firstByte = 9, net = -500_000, context = 3, direction = 2)
        val source = FakeSource(records = MutableStateFlow(listOf(lockTx)))
        val stored = HashMap<String, TxDisplayCacheEntry>()
        val displayDao = mockk<TxDisplayCacheDao>(relaxed = true)
        coEvery { displayDao.getEntriesByIds(any()) } coAnswers {
            firstArg<List<String>>().mapNotNull { stored[it] }
        }
        coEvery { displayDao.insertAll(any()) } coAnswers {
            firstArg<List<TxDisplayCacheEntry>>().forEach { stored[it.rowId] = it }
        }
        val groupDao = mockk<TxGroupCacheDao>(relaxed = true)
        coEvery { groupDao.getGroupsForTxIds(any()) } returns emptyList<TxGroupCacheEntry>()
        var lockStatus: Int? = 2
        val service = buildService(
            source, configWithState("CUT_OVER"), backgroundScope,
            displayDao = displayDao, groupDao = groupDao,
            assetLockKind = { AssetLockKind.UPGRADE },
            assetLockStatus = { lockStatus }
        )
        service.start()
        runCurrent()
        assertEquals(resolve(R.string.transaction_row_status_pending), stored[displayHex(9)]?.statusText)

        // The lock is consumed: no transaction table changes, only the lock row.
        lockStatus = 4
        source.lockStatusChanges.emit(setOf(displayHex(9)))
        runCurrent()
        assertEquals("", stored[displayHex(9)]?.statusText)
    }

    /** A store-backed display DAO and an empty group DAO for the service-level shield tests. */
    private fun storedDaos(stored: HashMap<String, TxDisplayCacheEntry>): Pair<TxDisplayCacheDao, TxGroupCacheDao> {
        val displayDao = mockk<TxDisplayCacheDao>(relaxed = true)
        coEvery { displayDao.getEntriesByIds(any()) } coAnswers {
            firstArg<List<String>>().mapNotNull { stored[it] }
        }
        coEvery { displayDao.insertAll(any()) } coAnswers {
            firstArg<List<TxDisplayCacheEntry>>().forEach { stored[it.rowId] = it }
        }
        val groupDao = mockk<TxGroupCacheDao>(relaxed = true)
        coEvery { groupDao.getGroupsForTxIds(any()) } returns emptyList<TxGroupCacheEntry>()
        return displayDao to groupDao
    }

    @Test
    fun postCutover_externalShieldSend_isBornSendingWithItsRecipient_thenSent() = runTest {
        val lockTx = record(firstByte = 0x61, net = -500_000, context = 3, direction = 2)
        val source = FakeSource(records = MutableStateFlow(listOf(lockTx)))
        val stored = HashMap<String, TxDisplayCacheEntry>()
        val (displayDao, groupDao) = storedDaos(stored)
        var lockStatus: Int? = 2
        val service = buildService(
            source, configWithState("CUT_OVER"), backgroundScope,
            displayDao = displayDao, groupDao = groupDao,
            assetLockKind = { AssetLockKind.SHIELD_EXTERNAL },
            assetLockStatus = { lockStatus },
            shieldRecipient = { "tdash1" + "q".repeat(70) + "xyz123" }
        )
        service.start()
        runCurrent()
        val row = stored.getValue(displayHex(0x61))
        assertEquals(resolve(R.string.transaction_row_status_sending), row.title)
        assertEquals("tdash1…xyz123", row.routeLabel)
        assertFalse(row.signless)

        lockStatus = 4
        source.lockStatusChanges.emit(setOf(displayHex(0x61)))
        runCurrent()
        assertEquals(resolve(R.string.transaction_row_status_sent), stored.getValue(displayHex(0x61)).title)
    }

    @Test
    fun postCutover_undecidedKind_keepsTheExistingRow_neverInternalTransfer() = runTest {
        // A failed record/lock read on a later pass: the "Sent" shield-send row keeps its
        // title, pill and sign — the INTERNAL record must not reshape it to "Internal".
        val lockTx = record(firstByte = 0x62, net = -500_000, context = 3, direction = 2)
        val source = FakeSource(records = MutableStateFlow(listOf(lockTx)))
        val existing = cacheEntry(displayHex(0x62), resolve(R.string.transaction_row_status_sent))
            .copy(routeLabel = "tdash1…xyz123")
        val stored = hashMapOf(existing.rowId to existing)
        val (displayDao, groupDao) = storedDaos(stored)
        val service = buildService(
            source, configWithState("CUT_OVER"), backgroundScope,
            displayDao = displayDao, groupDao = groupDao,
            assetLockKind = { throw AssetLockKindUnavailableException(AssetLockKind.SHIELD_UNDECIDED) }
        )
        service.start()
        runCurrent()
        assertEquals(existing, stored.getValue(displayHex(0x62)))
    }

    @Test
    fun postCutover_undecidedKind_ofANewRow_isBornShieldedTransfer() = runTest {
        val lockTx = record(firstByte = 0x63, net = -500_000, context = 3, direction = 2)
        val source = FakeSource(records = MutableStateFlow(listOf(lockTx)))
        val stored = HashMap<String, TxDisplayCacheEntry>()
        val (displayDao, groupDao) = storedDaos(stored)
        val service = buildService(
            source, configWithState("CUT_OVER"), backgroundScope,
            displayDao = displayDao, groupDao = groupDao,
            assetLockKind = { throw AssetLockKindUnavailableException(AssetLockKind.SHIELD_UNDECIDED) }
        )
        service.start()
        runCurrent()
        val row = stored.getValue(displayHex(0x63))
        assertEquals(resolve(R.string.transaction_row_shielded_transfer), row.title)
        assertFalse(row.signless)
        assertEquals(TxDisplayCacheEntry.ICON_SENT, row.iconType)
    }

    // ── The SDK-definitive re-stamp of PLAIN (non-contact) rows ───────

    /** The exact broken row observed on-device (S22, 11.10.42) for a confirmed max-send. */
    private fun dashjMisreadSendRow(rowId: String) = cacheEntry(
        rowId = rowId,
        // dashj values an SDK-authored send at net 0 (inputs unconnected), so
        // TransactionRowView renders a green RECEIVED icon titled "Sending" and
        // TxResourceMapper stamps the PENDING secondary status "Processing".
        title = resolve(R.string.transaction_row_status_sending),
        statusText = resolve(R.string.transaction_row_status_processing),
        filterFlags = TxDisplayCacheEntry.FLAG_RECEIVED
    ).copy(
        valueSatoshis = 0L,
        iconType = TxDisplayCacheEntry.ICON_RECEIVED,
        iconBgType = TxDisplayCacheEntry.BG_RECEIVED
    )

    @Test
    fun syncPlan_plainOutgoingRowIsRestampedFromTheSdkRecord() {
        // Confirmed −0.96450513 send, no contact, no asset-lock kind.
        val r = record(firstByte = 9, net = -96_450_513, context = 3, direction = 1)
        val existing = dashjMisreadSendRow(displayHex(9))
        val plan = planL1DisplaySync(
            listOf(r), mapOf(existing.rowId to existing), emptySet(), resolve, now
        )
        assertEquals(1, plan.updates.size)
        val row = plan.updates.first()
        assertEquals(resolve(R.string.transaction_row_status_sent), row.title)
        assertEquals(-96_450_513L, row.valueSatoshis)
        assertEquals(TxDisplayCacheEntry.ICON_SENT, row.iconType)
        assertEquals(TxDisplayCacheEntry.BG_SENT, row.iconBgType)
        assertEquals(TxDisplayCacheEntry.FLAG_SENT, row.filterFlags)
        assertEquals("", row.statusText)
        // Memo / rate / time / contact columns survive the correction.
        assertEquals(existing.comment, row.comment)
        assertEquals(existing.time, row.time)
        assertEquals(existing.exchangeRateFiatCode, row.exchangeRateFiatCode)
        assertNull(row.contactUserId)

        // Idempotent: replanning the corrected row writes nothing.
        val second = planL1DisplaySync(
            listOf(r), mapOf(row.rowId to row), emptySet(), resolve, now
        )
        assertTrue(second.inserts.isEmpty())
        assertTrue(second.updates.isEmpty())
    }

    @Test
    fun syncPlan_plainSendWithWrongNonZeroValueIsCorrected() {
        // dashj's other misread class: a non-degenerate but WRONG amount (fee-only).
        // The value-0 repair cannot see this one — only the definitive-record re-stamp.
        val r = record(firstByte = 9, net = -40_000_000, context = 2, direction = 1)
        val existing = cacheEntry(
            rowId = displayHex(9),
            title = resolve(R.string.transaction_row_status_sent)
        ).copy(valueSatoshis = -260L)
        val plan = planL1DisplaySync(
            listOf(r), mapOf(existing.rowId to existing), emptySet(), resolve, now
        )
        assertEquals(1, plan.updates.size)
        assertEquals(-40_000_000L, plan.updates.first().valueSatoshis)
        assertEquals(TxDisplayCacheEntry.ICON_SENT, plan.updates.first().iconType)
    }

    @Test
    fun syncPlan_definitiveRestampSkipsEveryRicherRow() {
        // A definitive OUTGOING record whose amount disagrees with every cached row
        // below — none of them may be re-stamped by the plain path.
        val r = record(firstByte = 9, net = -40_000_000, context = 3, direction = 1)
        val richTitles = listOf(
            R.string.transaction_row_shielded,
            R.string.transaction_row_unshielded,
            R.string.transaction_row_withdrawal,
            R.string.transaction_row_invitation,
            R.string.dashpay_upgrade_fee,
            R.string.dashpay_topup_fee,
            R.string.transaction_row_status_sent_internally,
            R.string.transaction_row_status_coinjoin_mixing,
            R.string.transaction_row_status_coinjoin_mixing_fee,
            R.string.transaction_row_status_masternode_registration,
            R.string.transaction_row_status_mining_reward
        )
        for (titleRes in richTitles) {
            val existing = cacheEntry(rowId = displayHex(9), title = resolve(titleRes))
            val plan = planL1DisplaySync(
                listOf(r), mapOf(existing.rowId to existing), emptySet(), resolve, now
            )
            assertTrue("re-stamped ${resolve(titleRes)}", plan.updates.isEmpty())
        }
        // The error / CoinJoin-flag carve-outs stay untouchable.
        val sendingTitle = resolve(R.string.transaction_row_status_sending)
        // A gift-card row takes the record's amount and nothing else: its title,
        // icon and flags are not the plain path's. The amount is the fee-free one,
        // so the record must carry its fee (without it the row keeps its amount).
        val giftCard = cacheEntry(
            rowId = displayHex(9), title = sendingTitle,
            filterFlags = TxDisplayCacheEntry.FLAG_GIFT_CARD or TxDisplayCacheEntry.FLAG_SENT
        )
        val withFee = record(firstByte = 9, net = -40_000_226, fee = 226, context = 3, direction = 1)
        val giftCardPlan = planL1DisplaySync(
            listOf(withFee), mapOf(giftCard.rowId to giftCard), emptySet(), resolve, now
        )
        assertEquals(giftCard.copy(valueSatoshis = -40_000_000L), giftCardPlan.updates.single())
        assertTrue(
            planL1DisplaySync(listOf(r), mapOf(giftCard.rowId to giftCard), emptySet(), resolve, now)
                .updates.isEmpty()
        )
        val carved = listOf(
            cacheEntry(rowId = displayHex(9), title = sendingTitle, hasErrors = true),
            cacheEntry(
                rowId = displayHex(9), title = sendingTitle,
                filterFlags = TxDisplayCacheEntry.FLAG_COINJOIN
            )
        )
        for (entry in carved) {
            val plan = planL1DisplaySync(
                listOf(r), mapOf(entry.rowId to entry), emptySet(), resolve, now
            )
            assertTrue(plan.updates.isEmpty())
        }
        // A service-classified row takes ONLY the status edges: the title settles,
        // but the definitive value re-stamp stays off it.
        val serviced = cacheEntry(rowId = displayHex(9), title = sendingTitle, service = "CrowdNode")
        val servicedPlan = planL1DisplaySync(
            listOf(r), mapOf(serviced.rowId to serviced), emptySet(), resolve, now
        )
        val servicedRow = servicedPlan.updates.single()
        assertEquals(resolve(R.string.transaction_row_status_sent), servicedRow.title)
        assertEquals(serviced.valueSatoshis, servicedRow.valueSatoshis)
        assertEquals(serviced.iconType, servicedRow.iconType)
    }

    @Test
    fun syncPlan_definitiveRestampNeverTouchesAContactRow() {
        // The SDK record's own net is the wrong +change for a friendship send, so a row
        // carrying a contact identity must never be re-shaped from it — even when this
        // pass could not re-resolve the contact (contactByTxid empty).
        val r = record(firstByte = 9, net = 3_830_000, context = 3, direction = 0)
        val existing = cacheEntry(
            rowId = displayHex(9),
            title = resolve(R.string.transaction_row_status_sent)
        ).copy(
            valueSatoshis = -100_000L,
            contactUsername = "alice",
            contactUserId = "id-alice"
        )
        val plan = planL1DisplaySync(
            listOf(r), mapOf(existing.rowId to existing), emptySet(), resolve, now
        )
        assertTrue(plan.updates.isEmpty())
    }

    @Test
    fun syncPlan_definitiveRestampIgnoresNonDefinitiveRecords() {
        // A NON-degenerate cached send row (so the separate value-0 repair cannot
        // fire) that disagrees with each record below. None of these records is
        // "definitive" for a plain row, so its direction/value must survive.
        val existing = cacheEntry(
            rowId = displayHex(9),
            title = resolve(R.string.transaction_row_status_sent)
        ) // helper defaults: −1_000_000, ICON_SENT, FLAG_SENT
        val nonDefinitive = listOf(
            // CoinJoin self-moves are not plain sends. (An INTERNAL-direction
            // record is deliberately NOT in this list anymore: it now
            // corrects a plain row to the internal/transfer shape — the
            // self-send classification fix; see
            // syncPlan_internalRecordNeverReshapesAContactAttributedRow and
            // snapshotInternalRecord_correctsAPlainCachedRow for its guards.)
            record(firstByte = 9, net = -5_000_000, context = 3, direction = 3),
            // A zero-net record (e.g. a 2-participant testnet mixing round claims nothing).
            record(firstByte = 9, net = 0, context = 3, direction = 1)
        )
        for (r in nonDefinitive) {
            val plan = planL1DisplaySync(
                listOf(r), mapOf(existing.rowId to existing), emptySet(), resolve, now
            )
            assertTrue("re-stamped from direction=${r.direction} net=${r.netAmountDuffs}", plan.updates.isEmpty())
        }
        // Same for a DEFINITIVE record arriving on the engine's per-account event feed:
        // one self-spend emits both an OUTGOING and an INCOMING event for the same txid,
        // so an event may never re-shape an existing row.
        val eventPlan = planL1DisplaySync(
            listOf(record(firstByte = 9, net = 900_000, context = 0, direction = 0)),
            mapOf(existing.rowId to existing), emptySet(), resolve, now,
            restampFromDefinitiveRecord = false
        )
        assertTrue(eventPlan.updates.isEmpty())
    }

    @Test
    fun groupCacheRow_onlyMultiTxWrappersCountAsGroupRows() {
        // THE root cause: a plain single-tx wrapper's groupId is the BASE58 txid while
        // the row/txId columns are hex, so the old `groupId != txId` test classified every
        // ordinary send/receive as a group row and excluded it from all SDK repair.
        val hexTxId = displayHex(9)
        val single = TxGroupCacheEntry(
            groupId = "kfQvADvv5vb5vSykXnjpAUpJjJwABFRyseY86QucMc9",
            txId = hexTxId,
            wrapperType = TxGroupCacheEntry.TYPE_SINGLE,
            groupDate = "2026-07-31",
            sortOrder = 0
        )
        assertFalse(single.isMultiTxGroupRow)
        assertTrue(single.copy(wrapperType = TxGroupCacheEntry.TYPE_COINJOIN).isMultiTxGroupRow)
        assertTrue(single.copy(wrapperType = "crowdnode").isMultiTxGroupRow)
    }

    @Test
    fun syncPlan_settledStateProducesEmptyPlan() {
        val r = record(firstByte = 9, net = -1_000_146, fee = 146, context = 1, direction = 1)
        val existing = cacheEntry(
            rowId = displayHex(9),
            title = resolve(R.string.transaction_row_status_sent)
        )
        val plan = planL1DisplaySync(
            listOf(r), mapOf(existing.rowId to existing), emptySet(), resolve, now
        )
        assertTrue(plan.inserts.isEmpty())
        assertTrue(plan.updates.isEmpty())
        assertTrue(plan.notifyIncoming.isEmpty())
    }

    @Test
    fun syncPlan_internalRecordNeverReshapesAContactAttributedRow() {
        // A contact-attributed row means the tx was a PAYMENT (DIP-15
        // friendship match), not a self-move — an INTERNAL-direction record
        // must never strip the attribution or the send/receive shape.
        val r = record(firstByte = 9, net = -200, context = 3, direction = 2)
        val existing = cacheEntry(
            rowId = displayHex(9),
            title = resolve(R.string.transaction_row_status_received),
            filterFlags = TxDisplayCacheEntry.FLAG_RECEIVED
        ).copy(contactUserId = "user-1", contactUsername = "alice")

        val plan = planL1DisplaySync(
            listOf(r), mapOf(existing.rowId to existing), emptySet(), resolve, now
        )
        assertTrue(plan.updates.isEmpty())
    }

    // ── The gate + data-source switch ─────────────────────────────────

    private class FakeSource(
        var boundWalletId: String? = "cd".repeat(32),
        val balanceDuffs: MutableStateFlow<Long> = MutableStateFlow(0L),
        val records: MutableStateFlow<List<L1TxUiRecord>> = MutableStateFlow(emptyList())
    ) : CutoverUiSource {
        var boundCalls = 0
        var balanceSubscriptions = 0
        var recordSubscriptions = 0

        override suspend fun boundWalletIdOrNull(): String? {
            boundCalls++
            return boundWalletId
        }

        override fun observeBalanceChanges(walletIdHex: String): Flow<Unit> {
            balanceSubscriptions++
            return roomChanges ?: balanceDuffs.map { }
        }

        /**
         * The Room-change feed when a test needs a change WITHOUT a new total
         * (a StateFlow cannot repeat one); null = every [balanceDuffs] change.
         */
        var roomChanges: Flow<Unit>? = null

        /** How many of the next native balance reads throw. */
        var failingBalanceReads = 0

        var currentBalanceReads = 0

        /** The SDK's live unspent-output count (null = read unavailable). */
        var utxoCount: Int? = 0

        override suspend fun currentSpendableUtxoCount(walletIdHex: String): Int? = utxoCount

        /** The SDK's max-sendable figure (null = read unavailable). */
        var maxSendableDuffs: Long? = null

        /** When set, the max-sendable read waits on it, modelling a read held on the engine's wallet lock. */
        var maxSendableGate: kotlinx.coroutines.CompletableDeferred<Unit>? = null
        var maxSendableReadsParked = 0
        var maxSendableReads = 0

        override suspend fun currentMaxSendableDuffs(walletIdHex: String): Long? {
            maxSendableReads++
            // Captured BEFORE parking, so a parked read returns what it read
            // and not whatever the test set meanwhile.
            val answer = maxSendableDuffs
            maxSendableGate?.let { gate ->
                maxSendableReadsParked++
                gate.await()
            }
            return answer
        }

        /**
         * The ENGINE's next unused receive address (null = read unavailable),
         * and how many times it has been asked for — the refresh cadence is
         * part of the contract, since the pointer only moves when a receive
         * lands and that arrives as a tx event.
         */
        var nextReceiveAddress: String? = "yENGINEnextUnusedAddress"
        var nextReceiveAddressReads = 0

        /**
         * Holds a read inside the FFI, modelling the real blocking call: the
         * engine read cannot be cancelled, so the binding can change while a
         * caller is parked in it.
         *
         * Gated by CALLING THREAD, not by a one-shot flag: the balance
         * pipeline's own refresh reads through this same method, and if it were
         * the one parked, `collectLatest` could never finish cancelling the
         * pipeline on deactivation — the test would wedge on its own fixture,
         * or (worse, and observed) the pipeline would eat the one-shot and let
         * the read under test sail through before the wipe, passing vacuously.
         */
        val receiveAddressGate = java.util.concurrent.CountDownLatch(1)

        /** Only a read on THIS thread parks. */
        @Volatile
        var gatedReadThreadName: String? = null

        /** Set once the gated read is actually parked, so a test can sequence against it. */
        @Volatile
        var receiveAddressReadParked = false

        /** The engine's internal (change) chain — never advertised to a payer. */
        var nextChangeAddress: String? = "yENGINEinternalChangeAddress"

        override fun nextChangeAddressOrNull(walletIdHex: String, accountIndex: Int): String? =
            nextChangeAddress

        /** Match [gatedReadThreadName] as a PREFIX — the pipeline's dispatcher threads are numbered. */
        @Volatile
        var gateByThreadNamePrefix = false

        /**
         * Take the answer AFTER the gate releases instead of before it, i.e.
         * model a read that is held up BEFORE it has taken its snapshot rather
         * than after.
         *
         * Off by default, and deliberately so: the out-of-order-publication
         * tests need the snapshot taken BEFORE the park (a fake that re-read the
         * field afterwards hands back whatever the test set meanwhile, which
         * makes them pass vacuously — it did). The ordering test needs the
         * opposite, because the inversion it pins is a read that takes its
         * ordering stamp and only THEN reaches the engine.
         */
        @Volatile
        var captureAnswerAfterGate = false

        override fun nextReceiveAddressOrNull(walletIdHex: String, accountIndex: Int): String? {
            nextReceiveAddressReads++
            val gate = gatedReadThreadName
            val here = Thread.currentThread().name
            val gated = gate != null && (if (gateByThreadNamePrefix) here.startsWith(gate) else here == gate)
            // Capture the answer BEFORE parking. The engine computes its result
            // and is then slow to return; a fake that read the field after the
            // gate would hand back whatever the test set meanwhile, which makes
            // an out-of-order-publication test pass vacuously (it did).
            val answer = nextReceiveAddress
            if (gated) {
                receiveAddressReadParked = true
                check(receiveAddressGate.await(10, java.util.concurrent.TimeUnit.SECONDS)) {
                    "receive-address gate never released"
                }
            }
            return if (gated && captureAnswerAfterGate) nextReceiveAddress else answer
        }

        override suspend fun currentTotalDuffs(walletIdHex: String): Long =
            currentBalanceSplitDuffs(walletIdHex).total

        override suspend fun currentBalanceSplitDuffs(walletIdHex: String): SdkBalanceSplitDuffs {
            currentBalanceReads++
            if (failingBalanceReads > 0) {
                failingBalanceReads--
                error("native balance read failed")
            }
            return SdkBalanceSplitDuffs(confirmed = balanceDuffs.value, unconfirmed = 0L)
        }

        override fun observeWalletTxRecords(walletIdHex: String): Flow<List<L1TxUiRecord>> {
            recordSubscriptions++
            return records.map { it }
        }

        /** Reconcile-walk invocations (the ticker/re-resolve full pass). */
        var reconcileWalks = 0

        /** When set, the reconcile walk delivers THESE pages instead of one full page. */
        var reconcilePagesOverride: List<List<L1TxUiRecord>>? = null

        override suspend fun forEachWalletTxRecordPage(
            walletIdHex: String,
            onPage: suspend (List<L1TxUiRecord>) -> Unit
        ) {
            reconcileWalks++
            val pages = reconcilePagesOverride ?: listOf(records.value)
            for ((index, page) in pages.withIndex()) {
                beforePage?.invoke(reconcileWalks, index)
                if (page.isNotEmpty()) onPage(page)
            }
        }

        /** Called before each reconcile page is handed over: (walk number, page index). */
        var beforePage: (suspend (walk: Int, pageIndex: Int) -> Unit)? = null

        /** Txids that funded a CoinJoin-account TXO (historical-mixing classification probe). */
        var coinJoinFunded: Set<String> = emptySet()

        override suspend fun coinJoinFundedTxids(
            walletIdHex: String,
            txidHexes: Collection<String>
        ): Set<String> = coinJoinFunded.intersect(txidHexes.toSet())

        override fun observeSeamTxSnapshots(walletIdHex: String): Flow<SdkSeamTxSnapshot> =
            records.map { SdkSeamTxSnapshot(it, emptyMap(), emptySet(), emptyMap()) }

        /** The store's CURRENT record nets, for the mixing-group re-sum (absent = not in the store). */
        var storeNets: Map<String, Long> = emptyMap()

        /**
         * The store's CURRENT served records, for the mixing-group re-sum —
         * mapped to nets through the production [mixingMemberNets], so a
         * TXO-parent stub here is treated exactly as the real source treats it.
         */
        var storeRecords: List<L1TxUiRecord> = emptyList()

        /** [recordNetsFor] invocations — the re-sum's record-read count. */
        var recordNetsCalls = 0

        /** Called before each [recordNetsFor] answers, with its 1-based call number. */
        var beforeRecordNets: (suspend (call: Int) -> Unit)? = null

        /**
         * When set, [recordNetsFor] reports each txid it reads as corrected on
         * [corrected] — once per txid, as the store's compare-and-set write
         * corrects a record once. Models a re-sum read whose corrections come
         * back as store-correction signals.
         */
        var reportCorrectionsOnRead = false
        private val reportedCorrections = HashSet<String>()

        override suspend fun recordNetsFor(
            walletIdHex: String,
            txidHexes: Collection<String>
        ): Map<String, Long> {
            val call = ++recordNetsCalls
            beforeRecordNets?.invoke(call)
            if (reportCorrectionsOnRead) {
                val fresh = txidHexes.filterTo(HashSet()) { reportedCorrections.add(it) }
                if (fresh.isNotEmpty()) corrected.emit(fresh)
            }
            val wanted = txidHexes.toSet()
            return storeNets.filterKeys { it in wanted } +
                mixingMemberNets(storeRecords.filter { it.txidHex in wanted })
        }

        /** In-place record corrections the store reports (the walker's write-back signal). */
        val corrected = kotlinx.coroutines.flow.MutableSharedFlow<Set<String>>(extraBufferCapacity = 8)

        override fun observeCorrectedRecordTxids(): Flow<Set<String>> = corrected

        /** Asset-lock status changes the store reports (the funding rows' "Pending" trigger). */
        val lockStatusChanges = kotlinx.coroutines.flow.MutableSharedFlow<Set<String>>(extraBufferCapacity = 8)

        override fun observeAssetLockStatusChanges(walletIdHex: String): Flow<Set<String>> = lockStatusChanges

        override suspend fun recordsFor(walletIdHex: String, txidHexes: Collection<String>): List<L1TxUiRecord> =
            records.value.filter { it.txidHex in txidHexes }
    }

    private fun configWithState(state: String?): DashPayConfig = mockk {
        every { observePreservingErrors(DashPayConfig.CUTOVER_STATE) } returns flowOf(state)
    }

    /**
     * [configWithState] backed by a MUTABLE state, so a test can drive the
     * cutover flag after [CutoverUiDataService.start] — the rollback
     * (CUT_OVER → DUAL_RUNNING) path. The plain helper returns a one-shot
     * `flowOf`, which can never flip, so nothing could reach the deactivation
     * branch before this existed.
     */
    /**
     * Pump the test scheduler until [condition] holds or the deadline passes.
     *
     * The cutover pipelines hop onto a REAL dispatcher
     * ([CutoverUiDataService.refreshNativeSplit] wraps the engine reads in
     * `withContext(Dispatchers.IO)`), so a deactivation is not fully drained by
     * virtual time alone — `runCurrent()` returns before the real-threaded work
     * that the cancellation is waiting on has finished.
     */
    private fun kotlinx.coroutines.test.TestScope.pumpUntil(
        timeoutMs: Long = 10_000,
        condition: () -> Boolean
    ): Boolean {
        val deadline = System.nanoTime() + timeoutMs * 1_000_000L
        while (System.nanoTime() < deadline) {
            runCurrent()
            if (condition()) return true
            Thread.sleep(5)
        }
        runCurrent()
        return condition()
    }

    private fun configWithMutableState(state: MutableStateFlow<String?>): DashPayConfig = mockk {
        every { observePreservingErrors(DashPayConfig.CUTOVER_STATE) } returns state
    }

    private fun buildService(
        source: FakeSource,
        dashPayConfig: DashPayConfig,
        scope: kotlinx.coroutines.CoroutineScope,
        displayDao: TxDisplayCacheDao = mockk(relaxed = true),
        groupDao: TxGroupCacheDao = mockk(relaxed = true),
        walletUIConfig: WalletUIConfig = mockk(relaxed = true),
        notify: (Long) -> Unit = {},
        txEvents: Flow<L1TxEvent> = kotlinx.coroutines.flow.emptyFlow(),
        l1Synced: Flow<Boolean> = flowOf(true),
        /** The block-pipeline lag that gates the durable seed only; default = drained. */
        pipelineLagging: Flow<Boolean> = flowOf(false),
        rescanRecentlyArmed: () -> Boolean = { false },
        /** The DIP-15 contact-backfill bookkeeping; default = nothing owed. */
        dashPayBackfillStatus: DashPayBackfillStatus = DashPayBackfillStatus.SETTLED,
        deferredContactBuilds: Int? = null,
        /** When non-null, the deferred-build probe calls THIS per read (overrides [deferredContactBuilds]). */
        deferredContactBuildFeed: (suspend () -> Int?)? = null,
        /** The contact-account-build drain state read with each count; default = the drain has run. */
        drainState: () -> AccountBuildDrainState = { AccountBuildDrainState.RAN },
        /**
         * Receives (buildsSettled, backfillSettled, buildsHeldByLockedDevice,
         * buildsAwaitingFirstDrain) per publication.
         */
        publishDashPaySyncTerms: (Boolean, Boolean, Boolean, Boolean) -> Unit = { _, _, _, _ -> },
        /** When non-null, backs BOTH the IS-lock persist and the persisted-lock read (restart-safe store fake). */
        persistedIsLocks: MutableSet<String>? = null,
        /**
         * Owned-TXO involvement per txid for the negative-event validation.
         * Default `true`: the pre-existing event tests all model THIS wallet's
         * own money moving (sends/self-spends), for which the mirror answers
         * "owned" — and `true` short-circuits the mirror-retry delay a `null`
         * would incur. Noise-drop tests override per scenario.
         */
        ownedInvolvement: suspend (String) -> Boolean? = { true },
        /**
         * Self-transfer proof per txid. Default `true`: the pre-existing
         * sibling-pair tests model genuine account sweeps. Send-shaped pairs
         * override it with `false` (or `null` for "not provable yet").
         */
        selfTransfer: suspend (String) -> Boolean? = { true },
        /** Foreign-excluded store nets for the negative-event validation and contact rows. */
        walletNets: suspend (Set<String>) -> Map<String, Long> = { emptyMap() },
        /** Presentable metadata store for the build-time row join; default = none known. */
        metadata: Map<String, PresentableTxMetadata> = emptyMap(),
        /** MO-995: the bind-retry consultation the bound-wallet wait loop drives. */
        retryBind: suspend () -> Unit = {},
        /** [SdkWalletBinder.walletBindConfirmations]; default never advances. */
        walletBindConfirmations: kotlinx.coroutines.flow.StateFlow<Long> = MutableStateFlow(0L),
        /**
         * The refresh's receive-address read. Under `runTest` it stays on the
         * test scheduler, so `runCurrent()` returns only once the refresh it
         * triggered has published; elsewhere the production IO hop.
         */
        receiveRefreshDispatcher: kotlinx.coroutines.CoroutineDispatcher =
            scope.coroutineContext[kotlin.coroutines.ContinuationInterceptor] as? kotlinx.coroutines.test.TestDispatcher
                ?: Dispatchers.IO,
        /** Whether the app is on screen; the reconcile ticker walks only while true. */
        appInForeground: kotlinx.coroutines.flow.StateFlow<Boolean> = MutableStateFlow(true),
        assetLockKind: suspend (String) -> AssetLockKind? = { null },
        assetLockStatus: (suspend (String) -> Int?)? = null,
        shieldRecipient: (suspend (String) -> String?)? = null,
        onLastKnownBalanceSaved: () -> Unit = {},
        lastKnownBalanceTrusted: () -> Boolean = { true }
    ) = CutoverUiDataService(
        source = source,
        dashPayConfig = dashPayConfig,
        scope = scope,
        txDisplayCacheDao = displayDao,
        txGroupCacheDao = groupDao,
        walletUIConfig = walletUIConfig,
        resolveString = resolve,
        notifyCoinsReceived = notify,
        txEvents = txEvents,
        l1Synced = l1Synced,
        pipelineLagging = pipelineLagging,
        rescanRecentlyArmed = rescanRecentlyArmed,
        dashPayBackfillStatus = { dashPayBackfillStatus },
        deferredContactBuildCount = {
            if (deferredContactBuildFeed != null) deferredContactBuildFeed() else deferredContactBuilds
        },
        accountBuildDrainState = { drainState() },
        publishDashPaySyncTerms = publishDashPaySyncTerms,
        persistInstantLock = { txid, _ -> persistedIsLocks?.add(txid) },
        loadPersistedInstantLocks = { txids ->
            persistedIsLocks?.let { store -> txids.filterTo(mutableSetOf()) { it in store } } ?: emptySet()
        },
        resolveOwnedInvolvement = ownedInvolvement,
        resolveSelfTransfer = selfTransfer,
        resolveWalletNets = walletNets,
        resolveMetadata = { txids -> metadata.filterKeys { it in txids } },
        retryBind = retryBind,
        walletBindConfirmations = walletBindConfirmations,
        nowMs = { now },
        appInForeground = appInForeground,
        onLastKnownBalanceSaved = onLastKnownBalanceSaved,
        lastKnownBalanceTrusted = lastKnownBalanceTrusted,
        receiveRefreshDispatcher = receiveRefreshDispatcher,
        resolveAssetLockKind = assetLockKind,
        resolveAssetLockStatus = assetLockStatus,
        resolveShieldRecipient = shieldRecipient
    )

    @Test
    fun gate_activeOnlyWhenCutoverCommitted() = runBlocking {
        for ((stored, expected) in listOf(
            null to false,
            "DUAL_RUNNING" to false,
            "READY_OBSERVED" to false,
            "garbage" to false,
            "CUT_OVER" to true,
            "SETTLED" to true
        )) {
            val service = buildService(FakeSource(), configWithState(stored), this)
            assertEquals("stored=$stored", expected, service.cutoverUiActive().first())
        }
    }

    @Test
    fun preCutover_dashjPassesThroughAndSdkUntouched() = runTest {
        val source = FakeSource()
        val service = buildService(source, configWithState("DUAL_RUNNING"), backgroundScope)
        service.start()
        runCurrent()

        assertNull(service.sdkBalanceOrNull())
        assertEquals(0, source.boundCalls)
        assertEquals(0, source.balanceSubscriptions)
        assertEquals(0, source.recordSubscriptions)

        // The overlay is the dashj feed, unchanged.
        val dashj = Coin.valueOf(4242)
        assertEquals(dashj, service.overlayTotalBalance(flowOf(dashj)).first())
    }

    @Test
    fun postCutover_waitLoopReInvokesTheBindRetry_untilBound() = runTest {
        // MO-995: the 5 s bound-wallet wait loop used to only OBSERVE the
        // bound state — a single failed (keystore-denied) bind pass stranded
        // it forever. It must now consult the retry machinery every poll and
        // stop the moment the wallet binds.
        val source = FakeSource(boundWalletId = null)
        var retries = 0
        val service = buildService(
            source, configWithState("CUT_OVER"), backgroundScope,
            retryBind = { retries++ }
        )
        service.start()
        runCurrent()
        assertTrue("the first poll consults the retry machinery", retries >= 1)

        testScheduler.advanceTimeBy(CutoverUiDataService.WALLET_BIND_RETRY_MS + 1)
        runCurrent()
        assertTrue("each poll re-consults while unbound", retries >= 2)

        // The bind heals: the loop hands off to the pipelines and stops
        // consulting the retry machinery.
        source.boundWalletId = "cd".repeat(32)
        testScheduler.advanceTimeBy(CutoverUiDataService.WALLET_BIND_RETRY_MS + 1)
        runCurrent()
        val consultationsAtBind = retries
        testScheduler.advanceTimeBy(CutoverUiDataService.WALLET_BIND_RETRY_MS * 3)
        runCurrent()
        assertEquals("no consultations once bound", consultationsAtBind, retries)
        assertTrue("the pipelines actually started", source.balanceSubscriptions >= 1)
    }

    @Test
    fun postCutover_balanceServedFromSdk() = runTest {
        val source = FakeSource(balanceDuffs = MutableStateFlow(123_456L))
        val walletUIConfig = mockk<WalletUIConfig>(relaxed = true)
        val service = buildService(
            source, configWithState("CUT_OVER"), backgroundScope, walletUIConfig = walletUIConfig
        )
        service.start()
        runCurrent()

        assertEquals(Coin.valueOf(123_456), service.sdkBalanceOrNull())
        // The overlay prefers the SDK value over dashj's frozen one.
        assertEquals(
            Coin.valueOf(123_456),
            service.overlayTotalBalance(flowOf(Coin.valueOf(999))).first()
        )
        coVerify { walletUIConfig.set(WalletUIConfig.LAST_TOTAL_BALANCE, 123_456L) }

        // Live update: a new SDK balance lands without any dashj involvement.
        source.balanceDuffs.value = 200_000L
        runCurrent()
        assertEquals(Coin.valueOf(200_000), service.sdkBalanceOrNull())
    }

    @Test
    fun postCutover_midScan_holdsLastKnownBalanceAndDoesNotPersist() = runTest {
        // The SDK's from-scratch filter scan has only found part of the wallet
        // so far; the last launch knew the real figure.
        val source = FakeSource(balanceDuffs = MutableStateFlow(123_456L))
        val walletUIConfig = mockk<WalletUIConfig>(relaxed = true)
        coEvery { walletUIConfig.get(WalletUIConfig.LAST_TOTAL_BALANCE) } returns 900_000L

        val service = buildService(
            source, configWithState("CUT_OVER"), backgroundScope,
            walletUIConfig = walletUIConfig, l1Synced = flowOf(false)
        )
        service.start()
        runCurrent()

        // The header shows the LAST KNOWN figure, not the climbing partial…
        assertEquals(
            Coin.valueOf(900_000),
            service.overlayTotalBalance(flowOf(Coin.valueOf(999))).first()
        )
        // …while the live SDK figure itself is still tracked underneath.
        assertEquals(Coin.valueOf(123_456), service.sdkBalanceOrNull())
        // And the partial is NEVER written back over the seed (the
        // compounding bug: it would poison the next launch's last-known).
        coVerify(exactly = 0) { walletUIConfig.set(WalletUIConfig.LAST_TOTAL_BALANCE, any<Long>()) }
    }

    @Test
    fun postCutover_engineStopAfterASpend_holdsThePersistedFigureNotTheLaunchOne() = runTest {
        // 12.0.1-beta field report: the wallet opened on 11.03225474 DASH, was
        // shielded down to 781 duffs (saved as the last-known balance), and at
        // the next engine stop the header went back to the launch figure.
        val source = FakeSource(balanceDuffs = MutableStateFlow(1_103_225_474L))
        val walletUIConfig = mockk<WalletUIConfig>(relaxed = true)
        coEvery { walletUIConfig.get(WalletUIConfig.LAST_TOTAL_BALANCE) } returns 1_103_225_474L
        val synced = MutableStateFlow(true)
        val service = buildService(
            source, configWithState("CUT_OVER"), backgroundScope,
            walletUIConfig = walletUIConfig, l1Synced = synced
        )
        service.start()
        runCurrent()

        // The spend settles while synced and is saved as the last-known balance.
        source.balanceDuffs.value = 781L
        runCurrent()
        coVerify { walletUIConfig.set(WalletUIConfig.LAST_TOTAL_BALANCE, 781L) }

        // The engine stops: the header must fall back to the figure just
        // persisted, not the one read at process start.
        synced.value = false
        runCurrent()
        assertEquals(Coin.valueOf(781), service.overlayTotalBalance(flowOf(Coin.valueOf(999))).first())

        // The hold itself is intact: a mid-scan partial neither reaches the
        // header nor replaces the held figure.
        source.balanceDuffs.value = 500L
        runCurrent()
        assertEquals(Coin.valueOf(500), service.sdkBalanceOrNull())
        assertEquals(Coin.valueOf(781), service.overlayTotalBalance(flowOf(Coin.valueOf(999))).first())
        coVerify(exactly = 0) { walletUIConfig.set(WalletUIConfig.LAST_TOTAL_BALANCE, 500L) }
    }

    @Test
    fun postCutover_engineStopAfterSpendingEverything_showsZeroNotTheLaunchFigure() = runTest {
        // A wallet emptied in this process has nothing to hold: the overlay
        // ignores a non-positive last-known value and shows the live figure.
        val source = FakeSource(balanceDuffs = MutableStateFlow(1_103_225_474L))
        val walletUIConfig = mockk<WalletUIConfig>(relaxed = true)
        coEvery { walletUIConfig.get(WalletUIConfig.LAST_TOTAL_BALANCE) } returns 1_103_225_474L
        val synced = MutableStateFlow(true)
        val service = buildService(
            source, configWithState("CUT_OVER"), backgroundScope,
            walletUIConfig = walletUIConfig, l1Synced = synced
        )
        service.start()
        runCurrent()

        source.balanceDuffs.value = 0L
        runCurrent()
        coVerify { walletUIConfig.set(WalletUIConfig.LAST_TOTAL_BALANCE, 0L) }

        synced.value = false
        runCurrent()
        assertEquals(Coin.ZERO, service.overlayTotalBalance(flowOf(Coin.valueOf(999))).first())
    }

    @Test
    fun postCutover_failedBalanceSave_leavesTheHeldFigureAlone() = runTest {
        // The in-memory figure follows the PERSISTED one, so a write that
        // failed must not move it: memory and disk never disagree.
        val source = FakeSource(balanceDuffs = MutableStateFlow(900_000L))
        val walletUIConfig = mockk<WalletUIConfig>(relaxed = true)
        coEvery { walletUIConfig.get(WalletUIConfig.LAST_TOTAL_BALANCE) } returns 900_000L
        coEvery { walletUIConfig.set(WalletUIConfig.LAST_TOTAL_BALANCE, 781L) } throws
            java.io.IOException("disk full")
        val synced = MutableStateFlow(true)
        val service = buildService(
            source, configWithState("CUT_OVER"), backgroundScope,
            walletUIConfig = walletUIConfig, l1Synced = synced
        )
        service.start()
        runCurrent()

        source.balanceDuffs.value = 781L
        runCurrent()
        synced.value = false
        runCurrent()
        assertEquals(Coin.valueOf(900_000), service.overlayTotalBalance(flowOf(Coin.valueOf(999))).first())
    }

    /** A stored balance that could not be removed on install may be the previous wallet's: never held. */
    @Test
    fun postCutover_midScan_anUntrustedLastKnownBalanceIsNotHeld() = runTest {
        val source = FakeSource(balanceDuffs = MutableStateFlow(123_456L))
        val walletUIConfig = mockk<WalletUIConfig>(relaxed = true)
        coEvery { walletUIConfig.get(WalletUIConfig.LAST_TOTAL_BALANCE) } returns 900_000L
        val service = buildService(
            source, configWithState("CUT_OVER"), backgroundScope,
            walletUIConfig = walletUIConfig, l1Synced = flowOf(false), lastKnownBalanceTrusted = { false }
        )
        service.start()
        runCurrent()

        assertEquals(
            "the live figure, not the previous wallet's",
            Coin.valueOf(123_456),
            service.overlayTotalBalance(flowOf(Coin.valueOf(999))).first()
        )
        coVerify(exactly = 0) { walletUIConfig.get(WalletUIConfig.LAST_TOTAL_BALANCE) }
    }

    /** A saved balance is the installed wallet's: a mark left by a failed removal on install is cleared. */
    @Test
    fun postCutover_savedBalance_reportsTheSave_aFailedOneDoesNot() = runTest {
        val source = FakeSource(balanceDuffs = MutableStateFlow(900_000L))
        val walletUIConfig = mockk<WalletUIConfig>(relaxed = true)
        coEvery { walletUIConfig.set(WalletUIConfig.LAST_TOTAL_BALANCE, 781L) } throws
            java.io.IOException("disk full")
        var saves = 0
        val service = buildService(
            source, configWithState("CUT_OVER"), backgroundScope,
            walletUIConfig = walletUIConfig, onLastKnownBalanceSaved = { saves++ }
        )
        service.start()
        runCurrent()
        assertTrue("the saved 900_000 is reported", saves > 0)

        saves = 0
        source.balanceDuffs.value = 781L
        runCurrent()
        assertEquals("the failed 781 is not reported", 0, saves)
    }

    @Test
    fun postCutover_balanceSavesLandInOrder_withoutHoldingUpTheNextReading() = runTest {
        // Every balance trigger (Room change, tx event, ticker) goes through
        // ONE collector, and every save through ONE writer. With two writers
        // an older save could land after a newer one, as the last-known balance and
        // as the header's fallback. And a slow save must not keep the next
        // reading from being taken: it is judged fit to save when it is read,
        // so an engine stop during the slow save cannot lose it.
        val events = kotlinx.coroutines.flow.MutableSharedFlow<L1TxEvent>(extraBufferCapacity = 4)
        val source = FakeSource(balanceDuffs = MutableStateFlow(1_103_225_474L))
        val walletUIConfig = mockk<WalletUIConfig>(relaxed = true)
        coEvery { walletUIConfig.get(WalletUIConfig.LAST_TOTAL_BALANCE) } returns 1_103_225_474L
        val olderWriteParked = CompletableDeferred<Unit>()
        val releaseOlderWrite = CompletableDeferred<Unit>()
        coEvery { walletUIConfig.set(WalletUIConfig.LAST_TOTAL_BALANCE, 900_000L) } coAnswers {
            olderWriteParked.complete(Unit)
            releaseOlderWrite.await()
        }
        val synced = MutableStateFlow(true)
        val service = buildService(
            source, configWithState("CUT_OVER"), backgroundScope,
            walletUIConfig = walletUIConfig, txEvents = events, l1Synced = synced
        )
        try {
            service.start()
            runCurrent()

            // A reading of 900,000 is published and parks mid-save.
            source.balanceDuffs.value = 900_000L
            assertTrue("the older write must be parked", pumpUntil { olderWriteParked.isCompleted })

            // The spend lands while that save is still in flight. Its reading
            // is published at once; its save must wait its turn, not overtake.
            source.balanceDuffs.value = 781L
            events.emit(L1TxEvent.Detected(displayHex(3), -899_219L, null, contextCode = 0, directionCode = 0))
            runCurrent()
            assertEquals(Coin.valueOf(781), service.sdkBalanceOrNull())
            coVerify(exactly = 0) { walletUIConfig.set(WalletUIConfig.LAST_TOTAL_BALANCE, 781L) }

            // The engine stops BEFORE the older save is released. The 781
            // reading was taken while synced, so it is still saved.
            synced.value = false
            runCurrent()
            coVerify(exactly = 0) { walletUIConfig.set(WalletUIConfig.LAST_TOTAL_BALANCE, 781L) }
        } finally {
            releaseOlderWrite.complete(Unit)
        }

        // Once the older save finishes, the newer one follows it, in order.
        runCurrent()
        io.mockk.coVerifyOrder {
            walletUIConfig.set(WalletUIConfig.LAST_TOTAL_BALANCE, 900_000L)
            walletUIConfig.set(WalletUIConfig.LAST_TOTAL_BALANCE, 781L)
        }
        assertEquals(Coin.valueOf(781), service.overlayTotalBalance(flowOf(Coin.valueOf(999))).first())
    }

    @Test
    fun stopBalanceSavesForWalletWipe_dropsAWaitingBalance_withoutWaitingForTheAddressRead() = runTest {
        // Reset Wallet stops the balance saves before it clears wallet_ui. A
        // balance still waiting behind a slow save must be dropped by that
        // stop, or it would be written after the clear and shown by the next
        // wallet. The stop must not wait for a receive-address read parked in
        // the engine: the wallet files are deleted right after it.
        val events = kotlinx.coroutines.flow.MutableSharedFlow<L1TxEvent>(extraBufferCapacity = 4)
        val source = FakeSource(balanceDuffs = MutableStateFlow(1_103_225_474L))
        val walletUIConfig = mockk<WalletUIConfig>(relaxed = true)
        coEvery { walletUIConfig.get(WalletUIConfig.LAST_TOTAL_BALANCE) } returns 1_103_225_474L
        val olderWriteParked = CompletableDeferred<Unit>()
        val releaseOlderWrite = CompletableDeferred<Unit>()
        coEvery { walletUIConfig.set(WalletUIConfig.LAST_TOTAL_BALANCE, 900_000L) } coAnswers {
            olderWriteParked.complete(Unit)
            releaseOlderWrite.await()
        }
        val service = buildService(
            source, configWithState("CUT_OVER"), backgroundScope,
            walletUIConfig = walletUIConfig, txEvents = events, l1Synced = flowOf(true),
            receiveRefreshDispatcher = Dispatchers.IO
        )
        try {
            service.start()
            assertTrue(pumpUntil { service.sdkReceiveAddressOrNull() == "yENGINEnextUnusedAddress" })

            source.balanceDuffs.value = 900_000L
            assertTrue("the older write must be parked", pumpUntil { olderWriteParked.isCompleted })

            // A second balance is read and judged fit to save while the first
            // save is still in flight, so it waits for the writer. The same tx
            // event parks the address read in the engine.
            source.gatedReadThreadName = "DefaultDispatcher"
            source.gateByThreadNamePrefix = true
            source.receiveAddressReadParked = false
            source.balanceDuffs.value = 781L
            events.emit(L1TxEvent.Detected(displayHex(3), -899_219L, null, contextCode = 0, directionCode = 0))
            assertTrue("the address read must be parked", pumpUntil { source.receiveAddressReadParked })
            assertTrue(pumpUntil { service.sdkBalanceOrNull() == Coin.valueOf(781) })

            // The stop must complete while the address read is still parked.
            val stop = launch { service.stopBalanceSavesForWalletWipe() }
            runCurrent()
            assertTrue("the stop must finish before the address read is released", stop.isCompleted)
            assertEquals(1L, source.receiveAddressGate.count)

            releaseOlderWrite.complete(Unit)
            runCurrent()
            coVerify(exactly = 0) { walletUIConfig.set(WalletUIConfig.LAST_TOTAL_BALANCE, 781L) }
        } finally {
            releaseOlderWrite.complete(Unit)
            source.receiveAddressGate.countDown()
        }
    }

    @Test
    fun resumeAfterWalletWipe_restoresBalanceSavesAfterAnEarlyStop() = runTest {
        // A wipe that fails after the early stop re-arms the pipeline. It must
        // come back with a working balance writer.
        val source = FakeSource(balanceDuffs = MutableStateFlow(900_000L))
        val walletUIConfig = mockk<WalletUIConfig>(relaxed = true)
        coEvery { walletUIConfig.get(WalletUIConfig.LAST_TOTAL_BALANCE) } returns 900_000L
        val bindPasses = MutableStateFlow(0L)
        val service = buildService(
            source, configWithState("CUT_OVER"), backgroundScope,
            walletUIConfig = walletUIConfig, l1Synced = flowOf(true),
            walletBindConfirmations = bindPasses
        )
        service.start()
        runCurrent()

        service.stopBalanceSavesForWalletWipe()
        source.balanceDuffs.value = 781L
        runCurrent()
        coVerify(exactly = 0) { walletUIConfig.set(WalletUIConfig.LAST_TOTAL_BALANCE, 781L) }

        // The wallet was not wiped, so the pipeline waits for the next
        // confirmed bind before it restarts.
        service.resumeAfterWalletWipe()
        runCurrent()
        bindPasses.value = 1L
        testScheduler.advanceTimeBy(CutoverUiDataService.WALLET_BIND_RETRY_MS + 1)
        runCurrent()
        coVerify(atLeast = 1) { walletUIConfig.set(WalletUIConfig.LAST_TOTAL_BALANCE, 781L) }
    }

    @Test
    fun postCutover_roomChangeRetriesAfterAFailedReRead_evenWithAnUnchangedTotal() = runTest {
        // The Room feed is a trigger only. If the read it triggers fails, the
        // next Room change must still trigger one, even though the total has
        // not changed since. No tx event and no ticker tick help here.
        val room = kotlinx.coroutines.flow.MutableSharedFlow<Unit>(extraBufferCapacity = 4)
        val source = FakeSource(balanceDuffs = MutableStateFlow(900_000L)).apply { roomChanges = room }
        val service = buildService(source, configWithState("CUT_OVER"), backgroundScope, l1Synced = flowOf(true))
        service.start()
        runCurrent()
        assertEquals(Coin.valueOf(900_000), service.sdkBalanceOrNull())

        source.balanceDuffs.value = 781L
        source.failingBalanceReads = 1
        room.emit(Unit)
        runCurrent()
        assertEquals("a failed re-read keeps the prior figure", Coin.valueOf(900_000), service.sdkBalanceOrNull())

        room.emit(Unit)
        runCurrent()
        assertEquals(Coin.valueOf(781), service.sdkBalanceOrNull())
    }

    @Test
    fun postCutover_parkedBalanceSave_doesNotDropTxEvents() = runTest {
        // The balance lane subscribes to the same tx events as the history
        // feed. While a Room-triggered reading is stuck mid-save it must keep
        // taking them, or the engine drops a later event for every subscriber
        // (an InstantSend lock the history feed cannot get back from Room).
        val events = kotlinx.coroutines.flow.MutableSharedFlow<L1TxEvent>(extraBufferCapacity = 64)
        val source = FakeSource(balanceDuffs = MutableStateFlow(1_103_225_474L))
        val walletUIConfig = mockk<WalletUIConfig>(relaxed = true)
        val writeParked = CompletableDeferred<Unit>()
        val releaseWrite = CompletableDeferred<Unit>()
        coEvery { walletUIConfig.set(WalletUIConfig.LAST_TOTAL_BALANCE, 900_000L) } coAnswers {
            writeParked.complete(Unit)
            releaseWrite.await()
        }
        val service = buildService(
            source, configWithState("CUT_OVER"), backgroundScope,
            walletUIConfig = walletUIConfig, txEvents = events, l1Synced = flowOf(true)
        )
        try {
            service.start()
            runCurrent()

            // A Room-triggered reading parks mid-save.
            source.balanceDuffs.value = 900_000L
            assertTrue("the save must be parked", pumpUntil { writeParked.isCompleted })

            // A burst far larger than the buffers, while the save stays parked.
            val event = L1TxEvent.Detected(displayHex(7), 1_000L, null, contextCode = 0, directionCode = 0)
            repeat(300) { i ->
                assertTrue("tx event $i was dropped", pumpUntil(2_000) { events.tryEmit(event) })
            }
        } finally {
            releaseWrite.complete(Unit)
        }
        // Released: the readings that were due are served.
        source.balanceDuffs.value = 781L
        assertTrue(pumpUntil { service.sdkBalanceOrNull() == Coin.valueOf(781) })
    }

    @Test
    fun postCutover_parkedReceiveAddressRead_doesNotHoldUpTheBalance() = runTest {
        // The receive-address read blocks in the FFI. While it is parked, a
        // later balance reading must still be published and saved: otherwise
        // an engine stop during the park leaves the pre-spend figure as the
        // header's fallback.
        val events = kotlinx.coroutines.flow.MutableSharedFlow<L1TxEvent>(extraBufferCapacity = 4)
        val source = FakeSource(balanceDuffs = MutableStateFlow(900_000L))
        val walletUIConfig = mockk<WalletUIConfig>(relaxed = true)
        coEvery { walletUIConfig.get(WalletUIConfig.LAST_TOTAL_BALANCE) } returns 900_000L
        // The parked read below is gated on the IO worker thread it runs on.
        val service = buildService(
            source, configWithState("CUT_OVER"), backgroundScope,
            walletUIConfig = walletUIConfig, txEvents = events, l1Synced = flowOf(true),
            receiveRefreshDispatcher = Dispatchers.IO
        )
        try {
            service.start()
            assertTrue(pumpUntil { service.sdkReceiveAddressOrNull() == "yENGINEnextUnusedAddress" })

            source.gatedReadThreadName = "DefaultDispatcher"
            source.gateByThreadNamePrefix = true
            source.receiveAddressReadParked = false
            events.emit(L1TxEvent.Detected(displayHex(5), 1_000L, null, contextCode = 0, directionCode = 0))
            assertTrue("the address read must be parked", pumpUntil { source.receiveAddressReadParked })

            // The spend lands while the address read is still parked.
            source.balanceDuffs.value = 781L
            assertTrue(
                "the balance must not wait for the parked address read",
                pumpUntil(5_000) { service.sdkBalanceOrNull() == Coin.valueOf(781) }
            )
            runCurrent()
            coVerify { walletUIConfig.set(WalletUIConfig.LAST_TOTAL_BALANCE, 781L) }
        } finally {
            source.receiveAddressGate.countDown()
        }
    }

    @Test
    fun postCutover_parkedReceiveAddressRead_doesNotDropTxEvents() = runTest {
        // The engine publishes tx events with tryEmit into ONE shared buffer:
        // a subscriber that stops draining makes a later event be dropped for
        // every subscriber. The address lane must keep draining while its
        // read is parked, or an event-only spend loses its balance re-read.
        val events = kotlinx.coroutines.flow.MutableSharedFlow<L1TxEvent>(extraBufferCapacity = 64)
        val source = FakeSource(balanceDuffs = MutableStateFlow(900_000L))
        // Room stays silent: only a tx event can trigger the balance re-read.
        source.roomChanges = kotlinx.coroutines.flow.emptyFlow()
        val service = buildService(
            source, configWithState("CUT_OVER"), backgroundScope,
            txEvents = events, l1Synced = flowOf(true),
            receiveRefreshDispatcher = Dispatchers.IO
        )
        try {
            service.start()
            assertTrue(pumpUntil { service.sdkReceiveAddressOrNull() == "yENGINEnextUnusedAddress" })
            assertEquals(Coin.valueOf(900_000), service.sdkBalanceOrNull())

            source.gatedReadThreadName = "DefaultDispatcher"
            source.gateByThreadNamePrefix = true
            source.receiveAddressReadParked = false
            val event = L1TxEvent.Detected(displayHex(5), 1_000L, null, contextCode = 0, directionCode = 0)
            events.emit(event)
            assertTrue("the address read must be parked", pumpUntil { source.receiveAddressReadParked })

            // A burst far larger than the buffers, while the read stays parked.
            // Each emit may wait for the lanes that are merely busy; a lane
            // that has stopped draining never frees the buffer.
            repeat(300) { i ->
                assertTrue("tx event $i was dropped", pumpUntil(2_000) { events.tryEmit(event) })
            }

            // The spend arrives as an event only.
            source.balanceDuffs.value = 781L
            assertTrue("the spend's tx event was dropped", events.tryEmit(event))
            assertTrue(
                "the event-only spend must refresh the balance",
                pumpUntil(5_000) { service.sdkBalanceOrNull() == Coin.valueOf(781) }
            )
        } finally {
            source.receiveAddressGate.countDown()
        }
    }

    @Test
    fun postCutover_slowMaxSendableRead_doesNotHoldUpTheBalance() = runTest {
        // The per-account snapshot behind the max-sendable figure can wait on
        // the engine's wallet lock. A balance reading that arrives meanwhile
        // must still be published and saved.
        val source = FakeSource(balanceDuffs = MutableStateFlow(900_000L))
        source.maxSendableDuffs = 850_000L
        val walletUIConfig = mockk<WalletUIConfig>(relaxed = true)
        val service = buildService(
            source, configWithState("CUT_OVER"), backgroundScope,
            walletUIConfig = walletUIConfig, l1Synced = flowOf(true)
        )
        service.start()
        runCurrent()
        assertEquals(Coin.valueOf(850_000), service.sdkMaxSendable.value)

        val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
        source.maxSendableGate = gate
        source.balanceDuffs.value = 800_000L
        runCurrent()
        assertEquals("the max-sendable read must be waiting", 1, source.maxSendableReadsParked)

        // The spend lands while that read is still waiting.
        source.balanceDuffs.value = 781L
        runCurrent()
        assertEquals(Coin.valueOf(781), service.sdkBalanceOrNull())
        coVerify { walletUIConfig.set(WalletUIConfig.LAST_TOTAL_BALANCE, 781L) }

        // Released: one more read serves the reading that arrived meanwhile.
        source.maxSendableGate = null
        source.maxSendableDuffs = 700L
        val readsBeforeRelease = source.maxSendableReads
        gate.complete(Unit)
        runCurrent()
        assertEquals("exactly one re-read after the release", readsBeforeRelease + 1, source.maxSendableReads)
        assertEquals(Coin.valueOf(700), service.sdkMaxSendable.value)
    }

    @Test
    fun postCutover_armedRescan_publishesTheBalanceButDoesNotPersistIt() = runTest {
        // The app just armed an SPV rescan/replay (heal v2, reset blockchain).
        // Until the engine reflects the watermark rewind the caught-up gate
        // still reads true — the field window that persisted a partial 48.86
        // as last-known. The armed marker must hold the persist by itself.
        val source = FakeSource(balanceDuffs = MutableStateFlow(123_456L))
        val walletUIConfig = mockk<WalletUIConfig>(relaxed = true)
        val service = buildService(
            source, configWithState("CUT_OVER"), backgroundScope,
            walletUIConfig = walletUIConfig, l1Synced = flowOf(true),
            rescanRecentlyArmed = { true }
        )
        service.start()
        runCurrent()

        // The live figure still publishes for display…
        assertEquals(Coin.valueOf(123_456), service.sdkBalanceOrNull())
        // …but is never written back as the launch seed.
        coVerify(exactly = 0) { walletUIConfig.set(WalletUIConfig.LAST_TOTAL_BALANCE, any<Long>()) }
    }

    @Test
    fun postCutover_laggingBlockPipeline_publishesTheBalanceButDoesNotPersistIt() = runTest {
        // 2026-09-21: the pipeline-lag veto moved OUT of the "synced"
        // predicate (so the header reads synced when iOS would) and INTO this
        // gate alone. The field incident it guards against is unchanged:
        // filters at the tip one minute into a three-hour replay, matched
        // blocks still being processed, and a partial 48.86 DASH persisted as
        // the seed every later launch opened on. With l1Synced=true and the
        // pipeline provably lagging, the figure must display and must NOT be
        // written back.
        val source = FakeSource(balanceDuffs = MutableStateFlow(4_886_000_000L))
        val walletUIConfig = mockk<WalletUIConfig>(relaxed = true)
        val service = buildService(
            source, configWithState("CUT_OVER"), backgroundScope,
            walletUIConfig = walletUIConfig, l1Synced = flowOf(true),
            pipelineLagging = flowOf(true)
        )
        service.start()
        runCurrent()

        assertEquals(Coin.valueOf(4_886_000_000L), service.sdkBalanceOrNull())
        coVerify(exactly = 0) { walletUIConfig.set(WalletUIConfig.LAST_TOTAL_BALANCE, any<Long>()) }
    }

    @Test
    fun postCutover_drainedBlockPipeline_persistsAgain() = runTest {
        // The mirror image: the same wallet once the cursor catches the tip.
        // Nothing else holds the seed, so it must be written — the guard is
        // a veto, not a latch.
        val source = FakeSource(balanceDuffs = MutableStateFlow(10_708_173_522L))
        val walletUIConfig = mockk<WalletUIConfig>(relaxed = true)
        val service = buildService(
            source, configWithState("CUT_OVER"), backgroundScope,
            walletUIConfig = walletUIConfig, l1Synced = flowOf(true),
            pipelineLagging = flowOf(false)
        )
        service.start()
        runCurrent()

        assertEquals(Coin.valueOf(10_708_173_522L), service.sdkBalanceOrNull())
        // atLeast, not exactly: the refresh ticker republishes (and re-persists)
        // the same figure on every tick inside runCurrent().
        coVerify(atLeast = 1) { walletUIConfig.set(WalletUIConfig.LAST_TOTAL_BALANCE, 10_708_173_522L) }
    }

    @Test
    fun postCutover_deferredContactBuilds_publishTheBalanceButDoNotPersistIt() = runTest {
        // A caught-up scan is not evidence that the figure is WHOLE: while
        // DashPay contact account builds are queued, those contacts' receiving
        // addresses are not in the watched script set, so payments they sent
        // us are unmatched and the total is short by exactly those. Persisting
        // it would seed every later launch with a figure known to be wrong.
        // (A count PINNED long enough reads as settled/stuck and unblocks the
        // persist — see the permanentlyStuck test — but a freshly observed
        // non-zero count has not earned that yet.)
        val source = FakeSource(balanceDuffs = MutableStateFlow(123_456L))
        val walletUIConfig = mockk<WalletUIConfig>(relaxed = true)

        val service = buildService(
            source, configWithState("CUT_OVER"), backgroundScope,
            walletUIConfig = walletUIConfig, deferredContactBuilds = 6
        )
        service.start()
        runCurrent()

        // The live figure is still published — the header must not freeze.
        assertEquals(Coin.valueOf(123_456), service.sdkBalanceOrNull())
        coVerify(exactly = 0) { walletUIConfig.set(WalletUIConfig.LAST_TOTAL_BALANCE, any<Long>()) }
    }

    @Test
    fun postCutover_armedDashPayBackfill_publishesTheBalanceButDoesNotPersistIt() = runTest {
        // Field 11.10.86, 17:23:58: l1Synced=true, no app-armed rescan, and the
        // SDK's build queue read 0 because the process had only just started —
        // all three existing guards passed and the bip44-only 0.43841654 was
        // persisted as the launch seed, 0.11095834 short of the truth. The
        // gate's own unaccounted armed marker (written by the PREVIOUS
        // process) is the one thing that WAS knowable at that instant.
        val source = FakeSource(balanceDuffs = MutableStateFlow(43_841_654L))
        val walletUIConfig = mockk<WalletUIConfig>(relaxed = true)
        val service = buildService(
            source, configWithState("CUT_OVER"), backgroundScope,
            walletUIConfig = walletUIConfig, l1Synced = flowOf(true),
            dashPayBackfillStatus = DashPayBackfillStatus(armed = true, replaying = false),
            deferredContactBuilds = 0
        )
        service.start()
        runCurrent()

        // Display is unaffected — only the durable seed is held.
        assertEquals(Coin.valueOf(43_841_654), service.sdkBalanceOrNull())
        coVerify(exactly = 0) { walletUIConfig.set(WalletUIConfig.LAST_TOTAL_BALANCE, any<Long>()) }
    }

    @Test
    fun postCutover_midReplayBalance_isNotPublished() = runTest {
        // 11.10.86, 17:24:48: 819859264 duffs — 8.198 DASH, 15x the true
        // total — published three seconds after the backfill watch latched,
        // and gone again three seconds later. A rewind-driven replay re-applies
        // TXOs as it re-matches the rewound range, so its running total passes
        // through values that were never real.
        val balance = MutableStateFlow(77_859_264L)
        val source = FakeSource(balanceDuffs = balance)
        val service = buildService(
            source, configWithState("CUT_OVER"), backgroundScope,
            l1Synced = flowOf(false),
            dashPayBackfillStatus = DashPayBackfillStatus(armed = false, replaying = true)
        )
        service.start()
        runCurrent()
        // The FIRST figure of the session always lands — holding it would
        // leave the header on the (held) dashj value.
        assertEquals(Coin.valueOf(77_859_264), service.sdkBalanceOrNull())

        balance.value = 819_859_264L
        runCurrent()

        assertEquals(
            "a mid-replay partial must not reach any balance consumer",
            Coin.valueOf(77_859_264),
            service.sdkBalanceOrNull()
        )
    }

    @Test
    fun postCutover_replayNotInFlight_publishesEveryFigure() = runTest {
        // The hold is narrow on purpose: an ordinary not-caught-up scan (no
        // observed rewind) keeps publishing, exactly as before.
        val balance = MutableStateFlow(77_859_264L)
        val source = FakeSource(balanceDuffs = balance)
        val service = buildService(
            source, configWithState("CUT_OVER"), backgroundScope,
            l1Synced = flowOf(false),
            dashPayBackfillStatus = DashPayBackfillStatus(armed = true, replaying = false)
        )
        service.start()
        runCurrent()

        balance.value = 100_000_000L
        runCurrent()

        assertEquals(Coin.valueOf(100_000_000), service.sdkBalanceOrNull())
    }

    @Test
    fun postCutover_settledDashPayBackfill_persistsTheWholeFigure() = runTest {
        // Once coverage is recorded the ledger includes the contact payments,
        // so the seed must refresh — the hold can never become permanent.
        val source = FakeSource(balanceDuffs = MutableStateFlow(54_937_488L))
        val walletUIConfig = mockk<WalletUIConfig>(relaxed = true)
        val service = buildService(
            source, configWithState("CUT_OVER"), backgroundScope,
            walletUIConfig = walletUIConfig, l1Synced = flowOf(true),
            dashPayBackfillStatus = DashPayBackfillStatus.SETTLED,
            deferredContactBuilds = 0
        )
        service.start()
        runCurrent()

        coVerify { walletUIConfig.set(WalletUIConfig.LAST_TOTAL_BALANCE, 54_937_488L) }
    }

    @Test
    fun postCutover_drainedContactBuilds_persistTheBalanceAgain() = runTest {
        val source = FakeSource(balanceDuffs = MutableStateFlow(123_456L))
        val walletUIConfig = mockk<WalletUIConfig>(relaxed = true)

        val service = buildService(
            source, configWithState("CUT_OVER"), backgroundScope,
            walletUIConfig = walletUIConfig, deferredContactBuilds = 0
        )
        service.start()
        runCurrent()

        coVerify { walletUIConfig.set(WalletUIConfig.LAST_TOTAL_BALANCE, 123_456L) }
    }

    @Test
    fun postCutover_unknownDeferredCount_keepsPersisting() = runTest {
        // An unavailable probe is not evidence of a deferral; treating it as
        // one would stop the last-known seed being maintained forever.
        val source = FakeSource(balanceDuffs = MutableStateFlow(123_456L))
        val walletUIConfig = mockk<WalletUIConfig>(relaxed = true)

        val service = buildService(
            source, configWithState("CUT_OVER"), backgroundScope,
            walletUIConfig = walletUIConfig, deferredContactBuilds = null
        )
        service.start()
        runCurrent()

        coVerify { walletUIConfig.set(WalletUIConfig.LAST_TOTAL_BALANCE, 123_456L) }
    }

    @Test
    fun postCutover_permanentlyStuckContactBuilds_settleAfterStableReads_thenPersist() = runTest {
        // The Joel shape: the SDK re-queues entries it can never complete (a
        // sender key-purpose mismatch it never marks broken), so the count is
        // pinned at 3 FOREVER. A bare `== 0` gate would block the persist for
        // the wallet's whole life — the launch seed would freeze on a stale
        // figure, the exact staleness the gate exists to prevent. A count that
        // has stopped moving must therefore read as settled.
        val source = FakeSource(balanceDuffs = MutableStateFlow(123_456L))
        val walletUIConfig = mockk<WalletUIConfig>(relaxed = true)

        val service = buildService(
            source, configWithState("CUT_OVER"), backgroundScope,
            walletUIConfig = walletUIConfig, deferredContactBuildFeed = { 3 }
        )
        service.start()
        runCurrent()

        // The live figure publishes immediately; the pinned count has not yet
        // proven itself settled, so nothing is persisted.
        assertEquals(Coin.valueOf(123_456), service.sdkBalanceOrNull())
        coVerify(exactly = 0) { walletUIConfig.set(WalletUIConfig.LAST_TOTAL_BALANCE, any<Long>()) }

        // Still within the settling window after one more refresh.
        testScheduler.advanceTimeBy(CutoverUiDataService.REFRESH_INTERVAL_MS + 1)
        runCurrent()
        coVerify(exactly = 0) { walletUIConfig.set(WalletUIConfig.LAST_TOTAL_BALANCE, any<Long>()) }

        // Enough consecutive unchanged reads: the queue is settled (stuck, not
        // draining) and the balance persists again.
        repeat(DEFERRED_BUILDS_SETTLED_READS + 1) {
            testScheduler.advanceTimeBy(CutoverUiDataService.REFRESH_INTERVAL_MS + 1)
            runCurrent()
        }
        coVerify { walletUIConfig.set(WalletUIConfig.LAST_TOTAL_BALANCE, 123_456L) }
    }

    @Test
    fun postCutover_activelyDrainingContactBuilds_neverPersistWhileTheCountMoves() = runTest {
        // A SHRINKING count is an active drain: every completed build can add
        // previously-unmatched receives to the total, so the figure is still
        // provably incomplete — stability must not be inferred from any single
        // read, only from the count having stopped moving.
        val remaining = java.util.concurrent.atomic.AtomicInteger(60)
        val source = FakeSource(balanceDuffs = MutableStateFlow(123_456L))
        val walletUIConfig = mockk<WalletUIConfig>(relaxed = true)

        val service = buildService(
            source, configWithState("CUT_OVER"), backgroundScope,
            walletUIConfig = walletUIConfig,
            deferredContactBuildFeed = { remaining.getAndDecrement() }
        )
        service.start()
        runCurrent()
        repeat(DEFERRED_BUILDS_SETTLED_READS + 3) {
            testScheduler.advanceTimeBy(CutoverUiDataService.REFRESH_INTERVAL_MS + 1)
            runCurrent()
        }

        coVerify(exactly = 0) { walletUIConfig.set(WalletUIConfig.LAST_TOTAL_BALANCE, any<Long>()) }
    }

    // ── QA phone 2 (12.0.0-qa28, restore): builds that cannot drain ───

    @Test
    fun postCutover_buildsBlockedByTheLockedDevice_neverSettle_andHoldTheIndicator() = runTest {
        // 212 builds, every drain refused by the Keystore while the phone sat
        // locked. The count cannot move, so its standing still must never be
        // read as "stuck": no persist, and the indicator is told the builds
        // are held by the locked device.
        val source = FakeSource(balanceDuffs = MutableStateFlow(3_554_481_263L))
        val walletUIConfig = mockk<WalletUIConfig>(relaxed = true)
        var drain = AccountBuildDrainState.BLOCKED_DEVICE_LOCKED
        val published = mutableListOf<PublishedTerms>()

        val service = buildService(
            source, configWithState("CUT_OVER"), backgroundScope,
            walletUIConfig = walletUIConfig, deferredContactBuildFeed = { 212 },
            drainState = { drain },
            publishDashPaySyncTerms = { builds, backfill, held, firstDrain ->
                published += PublishedTerms(builds, backfill, held, firstDrain)
            }
        )
        service.start()
        runCurrent()
        repeat(DEFERRED_BUILDS_SETTLED_READS * 10) {
            testScheduler.advanceTimeBy(CutoverUiDataService.REFRESH_INTERVAL_MS + 1)
            runCurrent()
        }

        coVerify(exactly = 0) { walletUIConfig.set(WalletUIConfig.LAST_TOTAL_BALANCE, any<Long>()) }
        assertEquals(
            "builds unsettled and held by the locked device",
            PublishedTerms(false, true, true, false),
            published.last()
        )

        // Unlocked: the drain ran but these entries stay queued (the stuck
        // shape). Fresh evidence is gathered under the new state, then the
        // ordinary pin settles them — the protection against a truly stuck
        // queue holding the seed and the header forever is intact.
        drain = AccountBuildDrainState.RAN
        repeat(2) {
            testScheduler.advanceTimeBy(CutoverUiDataService.REFRESH_INTERVAL_MS + 1)
            runCurrent()
        }
        assertEquals(PublishedTerms(false, true, false, false), published.last())
        coVerify(exactly = 0) { walletUIConfig.set(WalletUIConfig.LAST_TOTAL_BALANCE, any<Long>()) }

        repeat(DEFERRED_BUILDS_SETTLED_READS + 1) {
            testScheduler.advanceTimeBy(CutoverUiDataService.REFRESH_INTERVAL_MS + 1)
            runCurrent()
        }
        assertEquals(PublishedTerms(true, true, false, false), published.last())
        coVerify { walletUIConfig.set(WalletUIConfig.LAST_TOTAL_BALANCE, 3_554_481_263L) }
    }

    @Test
    fun postCutover_buildsNoDrainHasTouched_doNotSettleOnTheOrdinaryPin() = runTest {
        // The restore shape: the SDK queued 211 builds during the scan, but the
        // app only drains after it recovers the identity. Three unchanged reads
        // used to "settle" them and persist a short seed.
        val source = FakeSource(balanceDuffs = MutableStateFlow(3_554_481_263L))
        val walletUIConfig = mockk<WalletUIConfig>(relaxed = true)

        val service = buildService(
            source, configWithState("CUT_OVER"), backgroundScope,
            walletUIConfig = walletUIConfig, deferredContactBuildFeed = { 211 },
            drainState = { AccountBuildDrainState.NOT_ATTEMPTED }
        )
        service.start()
        runCurrent()
        repeat(DEFERRED_BUILDS_SETTLED_READS * 5) {
            testScheduler.advanceTimeBy(CutoverUiDataService.REFRESH_INTERVAL_MS + 1)
            runCurrent()
        }

        coVerify(exactly = 0) { walletUIConfig.set(WalletUIConfig.LAST_TOTAL_BALANCE, any<Long>()) }
    }

    @Test
    fun postCutover_buildsNoDrainHasTouched_holdTheIndicatorUntilTheFirstDrainRuns() = runTest {
        // The same restore shape, as the header sees it: the builds must be
        // published as awaiting their first drain (the longer ceiling), not as
        // ordinary unsettled builds the 15-minute ceiling would clear. When the
        // first drain runs the flag drops while the builds stay unsettled, so
        // the header starts a fresh ordinary ceiling.
        val source = FakeSource(balanceDuffs = MutableStateFlow(3_554_481_263L))
        var drain = AccountBuildDrainState.NOT_ATTEMPTED
        val published = mutableListOf<PublishedTerms>()

        val service = buildService(
            source, configWithState("CUT_OVER"), backgroundScope,
            deferredContactBuildFeed = { 211 },
            drainState = { drain },
            publishDashPaySyncTerms = { builds, backfill, held, firstDrain ->
                published += PublishedTerms(builds, backfill, held, firstDrain)
            }
        )
        service.start()
        runCurrent()
        repeat(DEFERRED_BUILDS_SETTLED_READS * 5) {
            testScheduler.advanceTimeBy(CutoverUiDataService.REFRESH_INTERVAL_MS + 1)
            runCurrent()
        }
        assertEquals(
            "unsettled, awaiting the first drain",
            PublishedTerms(false, true, false, true),
            published.last()
        )

        drain = AccountBuildDrainState.RAN
        testScheduler.advanceTimeBy(CutoverUiDataService.REFRESH_INTERVAL_MS + 1)
        runCurrent()
        assertEquals(
            "the first drain ran: still unsettled, now an ordinary drain",
            PublishedTerms(false, true, false, false),
            published.last()
        )

        repeat(DEFERRED_BUILDS_SETTLED_READS + 1) {
            testScheduler.advanceTimeBy(CutoverUiDataService.REFRESH_INTERVAL_MS + 1)
            runCurrent()
        }
        assertEquals(PublishedTerms(true, true, false, false), published.last())
    }

    @Test
    fun postCutover_buildsNoDrainHasTouched_stopAwaitingOnceTheUndrainedPinSettlesThem() = runTest {
        // The producer's own ~1 h caught-up backstop still ends the hold.
        val source = FakeSource(balanceDuffs = MutableStateFlow(3_554_481_263L))
        val published = mutableListOf<PublishedTerms>()

        val service = buildService(
            source, configWithState("CUT_OVER"), backgroundScope,
            deferredContactBuildFeed = { 211 },
            drainState = { AccountBuildDrainState.NOT_ATTEMPTED },
            publishDashPaySyncTerms = { builds, backfill, held, firstDrain ->
                published += PublishedTerms(builds, backfill, held, firstDrain)
            }
        )
        service.start()
        runCurrent()
        repeat(DEFERRED_BUILDS_UNDRAINED_SETTLED_READS + 2) {
            testScheduler.advanceTimeBy(CutoverUiDataService.REFRESH_INTERVAL_MS + 1)
            runCurrent()
        }
        assertEquals(PublishedTerms(true, true, false, false), published.last())
    }

    /** One `publishDashPaySyncTerms` call. */
    private data class PublishedTerms(
        val buildsSettled: Boolean,
        val backfillSettled: Boolean,
        val heldByLockedDevice: Boolean,
        val awaitingFirstDrain: Boolean
    )

    @Test
    fun deferredBuilds_aCountThatCannotMove_isNoEvidenceOfAStuckQueue() {
        var observation = DeferredBuildObservation()
        repeat(100) {
            observation = nextDeferredBuildObservation(
                observation, 212, AccountBuildDrainState.BLOCKED_DEVICE_LOCKED, l1Synced = true
            )
        }
        assertEquals(0, observation.unchangedReads)
        assertFalse(deferredBuildsSettled(observation.count, observation.unchangedReads, observation.drainState))
        // Drained is drained, whatever the drain state.
        assertTrue(deferredBuildsSettled(0, 0, AccountBuildDrainState.BLOCKED_DEVICE_LOCKED))
    }

    @Test
    fun deferredBuilds_aNewDrainStateStartsAFreshStreak() {
        var observation = DeferredBuildObservation()
        repeat(DEFERRED_BUILDS_SETTLED_READS + 1) {
            observation = nextDeferredBuildObservation(observation, 91, AccountBuildDrainState.RAN, l1Synced = true)
        }
        assertTrue(deferredBuildsSettled(observation.count, observation.unchangedReads, observation.drainState))

        observation = nextDeferredBuildObservation(
            observation, 91, AccountBuildDrainState.BLOCKED_DEVICE_LOCKED, l1Synced = true
        )
        assertFalse(deferredBuildsSettled(observation.count, observation.unchangedReads, observation.drainState))

        observation = nextDeferredBuildObservation(observation, 91, AccountBuildDrainState.RAN, l1Synced = true)
        assertEquals(0, observation.unchangedReads)
        assertFalse(deferredBuildsSettled(observation.count, observation.unchangedReads, observation.drainState))
    }

    @Test
    fun deferredBuilds_beforeAnyDrain_onlyCaughtUpReadsCount_towardALongPin() {
        var observation = DeferredBuildObservation()
        // 2.5 h of scan on QA phone 2: none of these reads is evidence.
        repeat(150) {
            observation = nextDeferredBuildObservation(
                observation, 211, AccountBuildDrainState.NOT_ATTEMPTED, l1Synced = false
            )
        }
        assertEquals(0, observation.unchangedReads)

        repeat(DEFERRED_BUILDS_UNDRAINED_SETTLED_READS - 1) {
            observation = nextDeferredBuildObservation(
                observation, 211, AccountBuildDrainState.NOT_ATTEMPTED, l1Synced = true
            )
        }
        assertFalse(deferredBuildsSettled(observation.count, observation.unchangedReads, observation.drainState))

        // The backstop: a wallet whose app never drains still settles.
        observation = nextDeferredBuildObservation(
            observation, 211, AccountBuildDrainState.NOT_ATTEMPTED, l1Synced = true
        )
        assertTrue(deferredBuildsSettled(observation.count, observation.unchangedReads, observation.drainState))
    }

    @Test
    fun postCutover_midScan_withNoLastKnownBalance_showsLiveFigure() = runTest {
        // First ever run: there is nothing to hold, so the live figure wins.
        val source = FakeSource(balanceDuffs = MutableStateFlow(123_456L))
        val walletUIConfig = mockk<WalletUIConfig>(relaxed = true)
        coEvery { walletUIConfig.get(WalletUIConfig.LAST_TOTAL_BALANCE) } returns null

        val service = buildService(
            source, configWithState("CUT_OVER"), backgroundScope,
            walletUIConfig = walletUIConfig, l1Synced = flowOf(false)
        )
        service.start()
        runCurrent()

        assertEquals(
            Coin.valueOf(123_456),
            service.overlayTotalBalance(flowOf(Coin.valueOf(999))).first()
        )
    }

    // ── Spendable-UTXO-count overlay (shielded max-fee reserve) ───────

    @Test
    fun preCutover_spendableUtxoCountKeepsTheDashjValue() = runTest {
        val source = FakeSource().apply { utxoCount = 11 }
        val service = buildService(source, configWithState("DUAL_RUNNING"), backgroundScope)
        service.start()
        runCurrent()

        assertNull(
            "pre-cutover the overlay must not engage at all",
            service.sdkSpendableUtxoCountOrNull()
        )
    }

    @Test
    fun postCutover_spendableUtxoCountServedFromSdk() = runTest {
        // FIX-pin: this count was never overlaid, so post-cutover it reported
        // the HELD dashj wallet's frozen UTXO set — and the shielded max-fee
        // reserve sizes itself at ~148 bytes per input from it.
        val source = FakeSource(balanceDuffs = MutableStateFlow(123_456L)).apply { utxoCount = 11 }
        val service = buildService(source, configWithState("CUT_OVER"), backgroundScope)
        service.start()
        runCurrent()

        assertEquals(11, service.sdkSpendableUtxoCountOrNull())
    }

    @Test
    fun postCutover_midScan_spendableUtxoCountFallsBackToDashj() = runTest {
        // A mid-scan partial UNDER-counts, and under-reserving is the failing
        // direction — so unlike the balance this does not hold a last-known
        // value, it simply does not engage until the scan has caught up.
        val source = FakeSource(balanceDuffs = MutableStateFlow(123_456L)).apply { utxoCount = 3 }
        val service = buildService(
            source, configWithState("CUT_OVER"), backgroundScope, l1Synced = flowOf(false)
        )
        service.start()
        runCurrent()

        assertNull(service.sdkSpendableUtxoCountOrNull())
        // …while the live count itself is still tracked underneath.
        assertEquals(3, service.sdkSpendableUtxoCount.value)
    }

    @Test
    fun postCutover_spendableUtxoCountUnavailableFallsBackToDashj() = runTest {
        val source = FakeSource(balanceDuffs = MutableStateFlow(123_456L)).apply { utxoCount = null }
        val service = buildService(source, configWithState("CUT_OVER"), backgroundScope)
        service.start()
        runCurrent()

        assertNull(service.sdkSpendableUtxoCountOrNull())
    }

    // ── Receive-address overlay (SR-03 / D-003) ──────────────────────

    @Test
    fun preCutover_receiveAddressKeepsTheDashjChain() = runTest {
        // Pre-cutover dashj still owns the key chain and its pointer is live,
        // so the overlay must not engage — nor touch the SDK at all.
        val source = FakeSource()
        val service = buildService(source, configWithState("DUAL_RUNNING"), backgroundScope)
        service.start()
        runCurrent()

        assertNull(service.sdkReceiveAddressOrNull())
        assertNull(service.sdkReceiveAddressLiveOrNull())
        assertEquals(0, source.nextReceiveAddressReads)
    }

    @Test
    fun postCutover_receiveAddressServedFromTheEngine() = runTest {
        // FIX-pin (SR-03 / D-003): post-cutover the dashj wallet is HELD, so
        // its receive pointer is frozen wherever the restore left it — index 0
        // on a fresh restore, an address the chain has ALREADY paid. The
        // engine's pointer comes from the SPV scan's used-set.
        val source = FakeSource(balanceDuffs = MutableStateFlow(123_456L))
        val service = buildService(source, configWithState("CUT_OVER"), backgroundScope)
        service.start()
        assertTrue(
            "the overlay must serve the engine address once the pipeline's first read lands",
            pumpUntil { service.sdkReceiveAddressOrNull() == "yENGINEnextUnusedAddress" }
        )
    }

    @Test
    fun postCutover_receiveAddressAdvancesOnAnEngineTxEvent() = runTest {
        // The one thing that moves the engine's pointer is a receive landing on
        // the current address — which arrives as a tx event, so the cache the
        // synchronous overlay serves must be re-read on that event.
        val events = kotlinx.coroutines.flow.MutableSharedFlow<L1TxEvent>(extraBufferCapacity = 4)
        val source = FakeSource(balanceDuffs = MutableStateFlow(123_456L))
        val service = buildService(
            source, configWithState("CUT_OVER"), backgroundScope, txEvents = events
        )
        service.start()
        assertTrue(
            "the overlay must serve the engine address once the pipeline's first read lands",
            pumpUntil { service.sdkReceiveAddressOrNull() == "yENGINEnextUnusedAddress" }
        )

        source.nextReceiveAddress = "yENGINEsecondUnusedAddress"
        events.emit(
            L1TxEvent.Detected(displayHex(3), 1_000_000L, null, contextCode = 0, directionCode = 0)
        )

        // The refresh hops onto a REAL dispatcher (refreshNativeSplit wraps the
        // engine read in withContext(IO)), so virtual time alone does not drain
        // it — a bare runCurrent() here passed only by luck.
        assertTrue(
            "the cache must follow the engine pointer after a tx event",
            pumpUntil { service.sdkReceiveAddressOrNull() == "yENGINEsecondUnusedAddress" }
        )
    }

    @Test
    fun postCutover_failedEngineReadHoldsTheLastAddress() = runTest {
        // Unlike the balance split and the UTXO count, a failed read must NOT
        // drop the override to null: null sends the overlay back to the frozen
        // dashj index-0 address, which is the defect itself. A slightly stale
        // engine address is at worst one the engine has not yet marked used.
        val events = kotlinx.coroutines.flow.MutableSharedFlow<L1TxEvent>(extraBufferCapacity = 4)
        val source = FakeSource(balanceDuffs = MutableStateFlow(123_456L))
        val service = buildService(
            source, configWithState("CUT_OVER"), backgroundScope, txEvents = events
        )
        service.start()
        assertTrue(
            "the overlay must serve the engine address once the pipeline's first read lands",
            pumpUntil { service.sdkReceiveAddressOrNull() == "yENGINEnextUnusedAddress" }
        )

        source.nextReceiveAddress = null
        val readsBefore = source.nextReceiveAddressReads
        events.emit(
            L1TxEvent.Detected(displayHex(4), 1_000_000L, null, contextCode = 0, directionCode = 0)
        )
        // Wait for the refresh to have actually ATTEMPTED the read, otherwise a
        // still-correct cache would prove nothing about the hold.
        assertTrue(
            "the refresh must have attempted an engine read",
            pumpUntil { source.nextReceiveAddressReads > readsBefore }
        )

        assertEquals("yENGINEnextUnusedAddress", service.sdkReceiveAddressOrNull())
        // …but the hold is for the OVERLAY only. A LIVE caller asked for the
        // engine's answer as of now and has somewhere safe to go without one —
        // WalletApplication.decideLiveReceiveAddress refuses the dashj fallback
        // post-cutover and raises ReceiveAddressUnavailableException, which the
        // Receive screen turns into a retry. Answering it from the hold made
        // that fail-closed handling unreachable in production: cache A, take a
        // payment on A, let the refresh AND the next live read fail, and the
        // live read still returned A — so the already-paid QR stayed up.
        assertNull(
            "a live caller must not be answered from the hold",
            service.sdkReceiveAddressLiveOrNull()
        )
        // The hold itself survives that live read's own failed attempt: the
        // overlay still has somewhere better than the frozen dashj pointer.
        assertEquals("yENGINEnextUnusedAddress", service.sdkReceiveAddressOrNull())
    }

    @Test
    fun postCutover_receiveAddressUnavailableFromTheStartFallsBackToDashj() = runTest {
        val source = FakeSource(balanceDuffs = MutableStateFlow(123_456L))
            .apply { nextReceiveAddress = null }
        val service = buildService(source, configWithState("CUT_OVER"), backgroundScope)
        service.start()
        runCurrent()

        assertNull(service.sdkReceiveAddressOrNull())
    }

    @Test
    fun unshieldDestinationIsNeverTheAdvertisedReceiveAddress() = runTest {
        // The Receive screen advertises the engine's next unused RECEIVE address.
        // Post-cutover `fresh` and `current` coincide there (the engine tracks
        // USED, not ISSUED), so if a self-transfer drew from the same chain it
        // would pay the advertised address — and a counterparty handed that QR
        // who simply never pays it can watch it and learn the withdrawal and its
        // amount. Shielding exists to prevent exactly that.
        val source = FakeSource(balanceDuffs = MutableStateFlow(123_456L))
        val service = buildService(source, configWithState("CUT_OVER"), backgroundScope)
        service.start()
        runCurrent()

        val advertised = service.sdkReceiveAddressLiveBlockingOrNull()
        val selfTransfer = service.sdkUnadvertisedAddressLiveBlockingOrNull()

        assertEquals("yENGINEnextUnusedAddress", advertised)
        assertEquals("yENGINEinternalChangeAddress", selfTransfer)
        assertNotEquals(
            "a self-transfer must never be paid to the advertised receive address",
            advertised,
            selfTransfer
        )
        // …and it stays separate when the receive handout goes UNPAID, which is
        // the attack: the engine's receive pointer does not move until something
        // is actually seen on chain, so a naive implementation would keep
        // returning that same advertised address for every later withdrawal.
        repeat(3) {
            assertEquals(
                "the advertised address is unchanged while it stays unpaid",
                advertised,
                service.sdkReceiveAddressLiveBlockingOrNull()
            )
            assertNotEquals(advertised, service.sdkUnadvertisedAddressLiveBlockingOrNull())
        }
    }

    @Test
    fun liveReadWaitsForTheBindingRatherThanAnsweringEmpty() = runTest {
        // The window the fail-closed change exists for: the cutover flag is on but
        // no wallet is bound yet. Answering null here sends the caller to the HELD
        // dashj chain's frozen address, which is SR-03. The read waits instead, so
        // the ordinary initialization case resolves into a short wait.
        val source = FakeSource(boundWalletId = null, balanceDuffs = MutableStateFlow(123_456L))
        val service = buildService(source, configWithState("CUT_OVER"), backgroundScope)
        service.start()
        runCurrent()

        // Nothing bound: the read must not answer, and must not answer instantly.
        val startedAt = System.nanoTime()
        val answer = service.sdkReceiveAddressLiveBlockingOrNull()
        val waitedMs = (System.nanoTime() - startedAt) / 1_000_000

        assertNull("an unbound wallet must not yield an address", answer)
        assertTrue(
            "the read must WAIT for the binding, not answer empty immediately (waited ${waitedMs}ms)",
            waitedMs >= CutoverUiDataService.BINDING_WAIT_MS / 2
        )
    }

    @Test
    fun unadvertisedDestinationNeverFallsBackToTheWarmReceiveCache() = runTest {
        // The dangerous shape: the RECEIVE cache is warm (so anything that falls
        // back through the overlaid freshReceiveAddress() would get the
        // advertised address) while the CHANGE read is unavailable. The
        // unadvertised accessor must answer null and let the caller fail, never
        // substitute the advertised address — that would reintroduce the exact
        // leak this destination exists to prevent, and precisely when the engine
        // is already misbehaving.
        val source = FakeSource(balanceDuffs = MutableStateFlow(123_456L))
        val service = buildService(source, configWithState("CUT_OVER"), backgroundScope)
        service.start()
        assertTrue(
            "precondition: the receive cache is warm",
            pumpUntil { service.sdkReceiveAddressOrNull() == "yENGINEnextUnusedAddress" }
        )

        source.nextChangeAddress = null

        assertNull(
            "an unavailable change read must not borrow the advertised address",
            service.sdkUnadvertisedAddressLiveBlockingOrNull()
        )
        // …and the receive cache is still warm, proving the null was a refusal
        // rather than an empty overlay.
        assertEquals("yENGINEnextUnusedAddress", service.sdkReceiveAddressOrNull())
    }

    @Test
    fun unshieldDestinationIsRefusedWhenTheBindingIsGone() = runTest {
        // Same wallet-isolation rule as the receive read: paying our OWN funds to
        // an address derived from a wiped binding would send them somewhere the
        // CURRENT wallet cannot spend.
        val state = MutableStateFlow<String?>("CUT_OVER")
        val source = FakeSource(balanceDuffs = MutableStateFlow(123_456L))
        val service = buildService(source, configWithMutableState(state), backgroundScope)
        service.start()
        runCurrent()
        assertEquals("yENGINEinternalChangeAddress", service.sdkUnadvertisedAddressLiveBlockingOrNull())

        state.value = "DUAL_RUNNING"
        assertTrue(pumpUntil { service.sdkReceiveAddressOrNull() == null })

        assertNull(service.sdkUnadvertisedAddressLiveBlockingOrNull())
    }

    @Test
    fun committedOwnershipComesFromThePersistedStateNotThePipelineFlag() = runTest {
        // THE startup window. The wallet persisted CUT_OVER, so the engine owns
        // the key chain — but the SDK pipeline has not started, let alone bound,
        // so [isCutoverActive] is still false. A receive or integration request
        // landing here got null from the SDK, passed a refusal keyed on that flag
        // and fell through to the HELD dashj wallet's frozen, already-paid
        // address: SR-03 itself, with the fail-closed change in place.
        val service = buildService(
            FakeSource(balanceDuffs = MutableStateFlow(123_456L)),
            configWithState("CUT_OVER"),
            backgroundScope
        )
        // start() deliberately NOT called: this is the state before it runs.

        assertFalse(
            "precondition: the pipeline flag has not been published yet",
            service.isCutoverActive()
        )
        assertTrue(
            "ownership must be answered from the persisted state, not the pipeline flag",
            service.cutoverOwnershipCommittedBlocking()
        )
    }

    @Test
    fun preCutover_committedOwnershipIsFalseSoDashjStillAnswers() = runTest {
        // The other direction, and the reason this cannot simply fail closed
        // always: pre-cutover dashj owns the chain, and a refusal there would
        // break every Receive screen on a wallet that never cut over.
        val service = buildService(FakeSource(), configWithState("DUAL_RUNNING"), backgroundScope)

        assertFalse(service.cutoverOwnershipCommittedBlocking())
    }

    @Test
    fun aCommitRightAfterAPreCutoverObservationIsNotAnsweredFromTheStaleFalse() = runTest {
        // The remembered ownership may only answer in the FAIL-CLOSED direction.
        // A remembered `false` is the one answer that authorises
        // WalletApplication.decideLiveReceiveAddress to serve the HELD dashj
        // chain's frozen address, and it goes out of date in exactly the window
        // the service lives in: start on DUAL_RUNNING, observe `false`, the
        // cutover COMMITS, and the observing collector has not been resumed yet.
        // Answered from that `false`, a cold-cache receive read falls straight
        // back onto the already-paid address — SR-03 itself.
        val state = MutableStateFlow<String?>("DUAL_RUNNING")
        val service = buildService(FakeSource(), configWithMutableState(state), backgroundScope)
        service.start()
        // Let the ownership feed observe — and remember — the pre-cutover state.
        pumpUntil(200) { false }
        assertFalse(
            "precondition: dashj owns the chain before the cutover",
            service.cutoverOwnershipCommittedBlocking()
        )

        // The cutover COMMITS. Nothing resumes the collector until this test
        // pumps the scheduler again, so the observation is now stale — which is
        // precisely the state a process is in between the commit and the next
        // dispatch of the collector that watches for it.
        state.value = "CUT_OVER"

        assertTrue(
            "a remembered pre-cutover observation must not answer for a state that has committed",
            service.cutoverOwnershipCommittedBlocking()
        )
    }

    @Test
    fun anUnreadableCutoverStateIsNeverRememberedAsDashjOwnership() = runTest {
        // The gate and the receive refusal need OPPOSITE failure directions, so
        // they cannot share one feed. The gate must not START the SDK on a state
        // it could not read, so its flow catches and emits `false`; when the
        // ownership memory was fed from THAT flow, an unreadable state was
        // remembered as "dashj owns the key chain" — the answer that serves the
        // held chain's frozen address. A failed read is UNKNOWN, and unknown
        // ownership fails closed.
        //
        // This throws from the config boundary, so it covers only what the
        // service does with an error that REACHES it. It cannot show that one
        // ever does: `BaseConfig.data` rescues IOException into
        // `emptyPreferences()` below this seam, which is why the ownership read
        // uses `observePreservingErrors`. That path — a real DataStore
        // IOException, through the real BaseConfig — is
        // CutoverOwnershipUnreadableStateTest.
        val unreadable: DashPayConfig = mockk {
            every { observePreservingErrors(DashPayConfig.CUTOVER_STATE) } returns kotlinx.coroutines.flow.flow {
                throw IllegalStateException("the cutover state could not be read")
            }
        }
        val service = buildService(FakeSource(), unreadable, backgroundScope)
        service.start()
        // Let the feed run and fail.
        pumpUntil(200) { false }

        assertTrue(
            "an unreadable cutover state must fail closed, not authorise the held dashj chain",
            service.cutoverOwnershipCommittedBlocking(200L)
        )
    }

    @Test
    fun aDeactivationAppliedLateCannotRevokeANewerActivation() = runTest {
        // The independent deactivation collector exists so that a revocation
        // never waits behind a pipeline parked in an uncancellable FFI read —
        // but applying its `false` was ordered against nothing. The production
        // scope is Dispatchers.Default, so between observing `false` and
        // revoking, the collector can be descheduled while CUT_OVER commits, the
        // gated collector passes its own fresh-state check, publishes ownership
        // and binds. The stale `false` then landed on the NEW binding and tore
        // it down. Being deactivation-only, the `true` behind it did nothing,
        // and the gated collector was already parked on its running job, so
        // nothing re-granted: `beginReceiveRead` refuses every ticker and
        // tx-event refresh while the flag is false, and live receive and
        // self-transfer reads waited and failed until the next activation
        // trigger or a process restart. Revoking early is safe; revoking LATE is
        // not, which is what the previous round assumed away.
        //
        // Modelled by DELAYING the `false`: it is withheld from the deactivation
        // collector until the newer activation has COMPLETED (ownership granted,
        // engine address bound), while the persisted state everything else reads
        // stays CUT_OVER throughout. Nothing in the service revokes on a state
        // that never leaves CUT_OVER, so a revocation here could only be that
        // stale observation being applied over the activation that overtook it.
        val persisted = MutableStateFlow<String?>("CUT_OVER")
        val delayedDeactivation = kotlinx.coroutines.flow.MutableSharedFlow<String?>(
            replay = 1,
            extraBufferCapacity = 8
        )
        check(delayedDeactivation.tryEmit("CUT_OVER"))
        val source = FakeSource(balanceDuffs = MutableStateFlow(123_456L))
        val events = kotlinx.coroutines.flow.MutableSharedFlow<L1TxEvent>(extraBufferCapacity = 4)
        val routed = delayedDeactivationConfig(delayedDeactivation, persisted)
        val service = buildService(
            source,
            routed.config,
            backgroundScope,
            txEvents = events
        )
        service.start()
        assertTrue(
            "precondition: the newer activation completed — ownership granted and the engine bound",
            pumpUntil { service.isCutoverActive() && service.sdkReceiveAddressOrNull() != null }
        )
        // Loud precondition: the delayed feed really did reach the DEACTIVATION
        // collector, and every other subscription is reading `persisted`.
        routed.assertWired()

        // The older observation, delivered after the activation it predates.
        check(delayedDeactivation.tryEmit("DUAL_RUNNING"))
        assertFalse(
            "a deactivation older than the activation in force must not revoke it",
            pumpUntil(1_000) { !service.isCutoverActive() }
        )
        assertTrue(
            "...and the binding that activation granted must still serve the engine address",
            service.sdkReceiveAddressOrNull() != null
        )

        // The activation must survive INTACT, pipeline included — not merely keep
        // its flag.
        //
        // Attached to the deactivation collector BY NAME, not by subscription
        // order: `delayedDeactivationConfig` routes on production's
        // `cutoverDeactivationFeed` frame, and `routed.assertWired()` above has
        // already failed the test if that seam did not arrive. Swapping the
        // `scope.launch` blocks in `start()` can no longer re-point this test at
        // the gated collector — which used to leave it passing while covering
        // nothing (verified by doing it: both collectors re-read the state under
        // the fix and both then decline, so nothing observable changed).
        // The mutation that matters still bites: deleting the
        // overtaken-observation guard in `revokeReceiveOwnershipIfStillDashjOwned`
        // fails this test.
        source.nextReceiveAddress = "yENGINEaddressAfterTheStaleFalse"
        events.emit(
            L1TxEvent.Detected(displayHex(11), 1_000_000L, null, contextCode = 0, directionCode = 0)
        )
        assertTrue(
            "the pipeline that activation started must still be running and following the engine",
            pumpUntil { service.sdkReceiveAddressOrNull() == "yENGINEaddressAfterTheStaleFalse" }
        )
    }

    @Test
    fun deactivationRevokesTheCacheBeforeItPublishesDisabledOwnership() {
        // ORDER, not just eventual consistency. [sdkReceiveAddressOrNull] serves
        // the cache on the binding generation alone, so between a bare
        // `_cutoverActive = false` and the unbind that followed it the
        // synchronous overlay still handed out the RETIRED generation's address,
        // while a live reader that had already seen the flag fell through to
        // dashj's frozen one. Both halves of that window advertise an address
        // that nothing owns any more.
        //
        // Sampled from INSIDE the transition: an unconfined collector of
        // [cutoverActive] is resumed on the very thread that publishes the value,
        // so what it reads is the state at that instant rather than afterwards.
        // Hence a real scope — the collector must be resumed by the service's own
        // thread, not by a test scheduler pumping it later.
        //
        // The pipelines run for real here, against relaxed mocks, so a child can
        // fail on a path no test scheduler would have reached. Without a handler
        // that failure reaches the DEFAULT uncaught handler, and the next
        // `runTest` in the JVM fails with `UncaughtExceptionsBeforeTest` — a
        // failure attributed to an unrelated test in an unrelated class.
        val pipelineFailures = java.util.Collections.synchronizedList(mutableListOf<Throwable>())
        val realScope = CoroutineScope(
            SupervisorJob() + Dispatchers.Default +
                kotlinx.coroutines.CoroutineExceptionHandler { _, t -> pipelineFailures.add(t) }
        )
        try {
            val state = MutableStateFlow<String?>("CUT_OVER")
            val source = FakeSource(balanceDuffs = MutableStateFlow(123_456L))
            val service = buildService(source, configWithMutableState(state), realScope)
            service.start()
            assertTrue(
                "precondition: the overlay is serving an engine address",
                waitFor { service.sdkReceiveAddressOrNull() != null }
            )

            val servedWhileDisabled = java.util.concurrent.atomic.AtomicReference<String?>(null)
            val sampled = java.util.concurrent.CountDownLatch(1)
            realScope.launch(Dispatchers.Unconfined) {
                service.cutoverActive.collect { active ->
                    if (!active && sampled.count > 0L) {
                        servedWhileDisabled.set(service.sdkReceiveAddressOrNull())
                        sampled.countDown()
                    }
                }
            }

            state.value = "DUAL_RUNNING"

            assertTrue(
                "ownership must actually be published as disabled",
                sampled.await(10, java.util.concurrent.TimeUnit.SECONDS)
            )
            assertNull(
                "the retired binding's address must already be gone when ownership is disabled",
                servedWhileDisabled.get()
            )
        } finally {
            realScope.cancel()
        }
    }

    /** [pumpUntil] for the tests that run the service on a REAL scope. */
    private fun waitFor(timeoutMs: Long = 10_000, condition: () -> Boolean): Boolean {
        val deadline = System.nanoTime() + timeoutMs * 1_000_000L
        while (System.nanoTime() < deadline) {
            if (condition()) return true
            Thread.sleep(5)
        }
        return condition()
    }

    @Test
    fun anOlderReadCannotPublishAfterANewerReadCompletedEmpty() = runTest {
        // The COLD-cache hole in the completion-order fence: it advanced only
        // when a read succeeded, so a newer read that came back empty left it
        // where it was and an older read released afterwards published anyway.
        //   read 1 takes A and parks in the FFI
        //   a payment lands on A — the engine's pointer has moved on
        //   read 2 finds the engine unavailable and publishes nothing
        //   read 1 returns and publishes A
        // …which puts an already-paid address on the Receive screen AFTER a newer
        // read had established that the engine was no longer answering. A read
        // that completes is a completed read whether or not it succeeded, so the
        // fence advances for both; the cache is still HELD (not cleared) on
        // failure, which `postCutover_failedEngineReadHoldsTheLastAddress` pins.
        val source = FakeSource(balanceDuffs = MutableStateFlow(123_456L))
        // The pipeline's own startup read finds nothing, so the cache stays COLD.
        source.nextReceiveAddress = null
        val service = buildService(source, configWithState("CUT_OVER"), backgroundScope)
        service.start()
        assertTrue(
            "the pipeline's own read must have been attempted and found nothing",
            pumpUntil { source.nextReceiveAddressReads > 0 }
        )
        assertNull("precondition: the cache is cold", service.sdkReceiveAddressOrNull())

        // Start the OLDER read and hold it on its way to PUBLISHING A — the
        // window the fence governs. (It is held at the publish barrier, not
        // inside the FFI: the engine reads are serialized now, so a read parked
        // inside the FFI parks every other read behind it and the newer read
        // below could never happen at all. The window this test is about opens
        // AFTER the read, which is exactly why the fence is still needed —
        // see CutoverUiDataService.receiveEngineReadLock.)
        val readThreadName = "sr03-cold-older-read"
        source.nextReceiveAddress = "yENGINEaddressA"
        val publishGate = java.util.concurrent.CountDownLatch(1)
        val olderHeld = java.util.concurrent.atomic.AtomicBoolean(false)
        service.liveReceivePublishBarrier = {
            if (Thread.currentThread().name == readThreadName) {
                olderHeld.set(true)
                check(publishGate.await(10, java.util.concurrent.TimeUnit.SECONDS)) {
                    "publish barrier never released"
                }
            }
        }
        val older = java.util.concurrent.Executors.newSingleThreadExecutor { r ->
            Thread(r, readThreadName)
        }
        val olderResult = older.submit<String?> { service.sdkReceiveAddressLiveBlockingOrNull() }
        assertTrue("the older read never reached the publish barrier", waitFor { olderHeld.get() })

        // A NEWER read completes while it is held — and the engine has nothing
        // for it, which is the whole point: this read publishes NOTHING, and the
        // old fence therefore did not move.
        source.nextReceiveAddress = null
        assertNull(service.sdkReceiveAddressLiveBlockingOrNull())

        publishGate.countDown()
        val olderAnswer = olderResult.get()
        older.shutdown()

        assertNull(
            "an older read must not publish after a newer read has completed",
            service.sdkReceiveAddressOrNull()
        )
        assertNull(
            "…and must not hand its own superseded answer to its caller either",
            olderAnswer
        )
    }

    @Test
    fun anOlderCompletionAfterANewerFailedReadIsNotAServedRevalidation() = runTest {
        // The WARM-cache twin of the test above, and the exact shape the live
        // refusal has to survive:
        //   the cache holds A, and the chain has already paid A
        //   read 1 takes A and is held on its way to publishing it
        //   read 2 finds the engine unavailable — nothing published, A still HELD
        //   read 1 arrives and the fence rejects its publication
        // The fence already stopped read 1 REPUBLISHING A. What it did not stop
        // was read 1 being ANSWERED from the held cache, and a non-null answer
        // is one WalletApplication.decideLiveReceiveAddress returns unchanged —
        // so the failed revalidation never reached its unavailable path and the
        // paid QR stayed up. The revalidation verdict therefore rides the SAME
        // fence as the address: an older completion must not reinstate a
        // success that a newer FAILED read has already retired.
        val source = FakeSource(balanceDuffs = MutableStateFlow(123_456L))
        source.nextReceiveAddress = "yENGINEaddressA"
        val service = buildService(source, configWithState("CUT_OVER"), backgroundScope)
        service.start()
        assertTrue(
            "precondition: the cache is WARM with A",
            pumpUntil { service.sdkReceiveAddressOrNull() == "yENGINEaddressA" }
        )

        // The OLDER read takes A and is held at the publish barrier — the
        // post-read window the fence governs. (Not inside the FFI: the engine
        // reads are serialized, so a read parked there would park the newer one
        // behind it — see anOlderReadCannotPublishAfterANewerReadCompletedEmpty.)
        val readThreadName = "sr03-warm-older-read"
        val publishGate = java.util.concurrent.CountDownLatch(1)
        val olderHeld = java.util.concurrent.atomic.AtomicBoolean(false)
        service.liveReceivePublishBarrier = {
            if (Thread.currentThread().name == readThreadName) {
                olderHeld.set(true)
                check(publishGate.await(10, java.util.concurrent.TimeUnit.SECONDS)) {
                    "publish barrier never released"
                }
            }
        }
        val older = java.util.concurrent.Executors.newSingleThreadExecutor { r ->
            Thread(r, readThreadName)
        }
        val olderResult = older.submit<String?> { service.sdkReceiveAddressLiveBlockingOrNull() }
        assertTrue("the older read never reached the publish barrier", waitFor { olderHeld.get() })

        // The NEWER read completes empty while the older one is still held.
        source.nextReceiveAddress = null
        assertNull(
            "the newer read found nothing, so it must not be answered from the hold",
            service.sdkReceiveAddressLiveBlockingOrNull()
        )

        publishGate.countDown()
        val olderAnswerAfterFailure = olderResult.get()
        older.shutdown()

        assertNull(
            "an older completion must not be answered from a hold a newer FAILED read retired",
            olderAnswerAfterFailure
        )
        assertEquals(
            "…while the overlay keeps the hold, which is the whole reason it is not cleared",
            "yENGINEaddressA",
            service.sdkReceiveAddressOrNull()
        )

        // And the refusal is not latched: the next read that actually reaches
        // the engine re-authorizes the live answer.
        service.liveReceivePublishBarrier = {}
        source.nextReceiveAddress = "yENGINEaddressB"
        assertEquals("yENGINEaddressB", service.sdkReceiveAddressLiveBlockingOrNull())
    }

    @Test
    fun unadvertisedDestinationIsRefusedOnceAnotherWalletOwnsTheChain() = runTest {
        // Reset Wallet clears the cutover state IN-PROCESS and the next wallet
        // commits, so this service outlives the wallet a destination was read
        // for. Validating the generation inside the read and then reading
        // ownership separately left a gap exactly that wide: wallet A's address
        // validated, A wiped, wallet B activated, ownership read as true — and
        // B's self-transfer paid to an address only the ERASED wallet can spend.
        // The binding identity therefore travels WITH the address so the caller
        // can reject it after everything else it needs to know.
        val state = MutableStateFlow<String?>("CUT_OVER")
        val source = FakeSource(balanceDuffs = MutableStateFlow(123_456L))
        val service = buildService(source, configWithMutableState(state), backgroundScope)
        service.start()
        runCurrent()

        val boundToA = service.sdkUnadvertisedAddressLiveBlockingWithBinding()
        assertEquals("yENGINEinternalChangeAddress", boundToA?.address)
        assertTrue(
            "precondition: wallet A's binding is current while A is the wallet",
            service.receiveBindingStillCurrent(boundToA!!.generation)
        )

        // The wipe, and then wallet B commits its own cutover.
        state.value = "DUAL_RUNNING"
        assertTrue(pumpUntil { service.sdkReceiveAddressOrNull() == null })
        source.boundWalletId = "ab".repeat(32)
        state.value = "CUT_OVER"
        assertTrue(
            "wallet B must take over the binding",
            pumpUntil { service.isCutoverActive() && service.sdkReceiveAddressOrNull() != null }
        )

        assertFalse(
            "wallet A's destination must be refused once B owns the chain",
            service.receiveBindingStillCurrent(boundToA.generation)
        )
        // …and B's own destination is accepted, so the refusal is about the
        // retired binding and not a blanket no.
        val boundToB = service.sdkUnadvertisedAddressLiveBlockingWithBinding()
        assertNotEquals(boundToA.generation, boundToB?.generation)
        assertTrue(service.receiveBindingStillCurrent(boundToB!!.generation))
    }

    @Test
    fun rollback_clearsTheReceiveAddressOverlayAndTheBoundWallet() = runTest {
        // A rollback (CUT_OVER → DUAL_RUNNING) hands the key chain back to
        // dashj, whose pointer is live again. If the overlay kept serving, the
        // Receive screen would advertise an address derived from the SDK
        // binding the rollback just abandoned — and the live read would go on
        // answering from a wallet id nothing owns any more.
        val state = MutableStateFlow<String?>("CUT_OVER")
        val source = FakeSource(balanceDuffs = MutableStateFlow(123_456L))
        val service = buildService(source, configWithMutableState(state), backgroundScope)
        service.start()
        assertTrue(
            "the overlay must serve the engine address once the pipeline's first read lands",
            pumpUntil { service.sdkReceiveAddressOrNull() == "yENGINEnextUnusedAddress" }
        )

        state.value = "DUAL_RUNNING"
        runCurrent()

        assertNull("the cached overlay must stop serving", service.sdkReceiveAddressOrNull())
        assertNull("the live read must stop serving", service.sdkReceiveAddressLiveOrNull())
        // The balance overlays clear on the same branch — pinned here too, so a
        // future edit cannot drop one of them unnoticed.
        assertNull(service.sdkBalanceOrNull())
        assertNull(service.sdkSpendableUtxoCountOrNull())
    }

    @Test
    fun rollbackRevokesOwnershipEvenWhileThePipelineReadIsParked() = runTest {
        // The pipeline's own refresh blocks in an uncancellable FFI read, and
        // `collectLatest` CANCELS AND JOINS the previous run before its
        // replacement action can execute. Revoking ownership from inside that
        // action therefore left the retired binding authorized for as long as the
        // read stayed parked. Ownership must be revoked by a collector that
        // nothing can park.
        val state = MutableStateFlow<String?>("CUT_OVER")
        val events = kotlinx.coroutines.flow.MutableSharedFlow<L1TxEvent>(extraBufferCapacity = 4)
        val source = FakeSource(balanceDuffs = MutableStateFlow(123_456L))
        // The parked read below is gated on the IO worker thread it runs on.
        val service = buildService(
            source, configWithMutableState(state), backgroundScope, txEvents = events,
            receiveRefreshDispatcher = Dispatchers.IO
        )
        service.start()
        assertTrue(
            "the overlay must serve the engine address once the pipeline's first read lands",
            pumpUntil { service.sdkReceiveAddressOrNull() == "yENGINEnextUnusedAddress" }
        )

        // ACTUALLY park a pipeline read. `refreshNativeSplit` only reads at
        // pipeline start, on a tx event, or on the ticker — so without emitting
        // an event nothing is in flight when the state flips, and this test would
        // pass while proving only that the unbind EXISTS, not that it is timely.
        source.gatedReadThreadName = "DefaultDispatcher"
        source.gateByThreadNamePrefix = true
        source.receiveAddressReadParked = false
        events.emit(
            L1TxEvent.Detected(displayHex(9), 1_000_000L, null, contextCode = 0, directionCode = 0)
        )
        assertTrue(
            "the pipeline read must be parked before the rollback",
            pumpUntil(10_000) { source.receiveAddressReadParked }
        )

        // Roll back WHILE it is parked. collectLatest cannot deliver its
        // replacement action until the cancelled pipeline finishes, and the
        // parked read is what stops it finishing — so an unbind that lived in
        // that action would not run until the read is released.
        state.value = "DUAL_RUNNING"

        assertTrue(
            "ownership must be revoked without waiting for the parked read",
            pumpUntil(5_000) { service.sdkReceiveAddressOrNull() == null }
        )
        assertNull(service.sdkReceiveAddressLiveOrNull())
        assertNull(service.sdkUnadvertisedAddressLiveBlockingOrNull())

        source.receiveAddressGate.countDown()
    }

    @Test
    fun rollbackRevokesOwnershipAfterAnOvertakenFalseAndAMissedTrue() = runTest {
        // The deactivation collector used to deduplicate on the Boolean it was
        // DELIVERED (`distinctUntilChanged`), which is not the decision it
        // APPLIED after the authoritative reread. The two diverge, and then a
        // genuine rollback is swallowed as a repeat:
        //   a `false` is delivered after CUT_OVER has committed — the reread
        //     reads true and correctly leaves ownership standing, but `false`
        //     is now the last value the dedupe remembers;
        //   the intervening `true` is conflated away while this collector is
        //     descheduled, so the dedupe never advances past it;
        //   the rollback's `false` is suppressed as a repeat — no eager
        //     revocation runs at all.
        // The gated collector does see that rollback, but `collectLatest`
        // cancels AND JOINS, and the pipeline is parked in an uncancellable FFI
        // read — so until that read returns, the retired generation and its
        // cached address stay authorized. [ownershipDecisionMutex] does not
        // help: it orders a revocation that RUNS, not one deduped away.
        //
        // The feed is CONFLATED but NOT distinct, like the preferences feed: it
        // re-delivers equal values (the only reason a dedupe was ever wanted)
        // and drops an unconsumed one. A MutableStateFlow models neither.
        val persisted = MutableStateFlow<String?>("CUT_OVER")
        val gateFeed = kotlinx.coroutines.channels.Channel<String?>(
            kotlinx.coroutines.channels.Channel.CONFLATED
        )
        // The reread the deactivation collector performs, parked ON DEMAND so
        // the collector is demonstrably NOT waiting in `receive()` while the
        // `true` is emitted — a conflated channel hands a value straight to a
        // waiting receiver, so without this park nothing would be dropped and
        // the test would pass with the dedupe put back (it did).
        val parkNextReread = java.util.concurrent.atomic.AtomicBoolean(false)
        val rereadParked = CompletableDeferred<Unit>()
        val rereadHold = CompletableDeferred<String?>()
        // Routed by CALLER, not by subscription order: the conflated feed goes to
        // the independent deactivation collector and the park applies to its
        // authoritative reread (a point read), whatever order `start()` launches
        // its collectors in.
        val routed = RoutedCutoverConfig(
            routes = mapOf(
                CutoverSubscriber.DEACTIVATION to { gateFeed.consumeAsFlow() },
                CutoverSubscriber.POINT_READ to {
                    if (parkNextReread.compareAndSet(true, false)) {
                        kotlinx.coroutines.flow.flow {
                            rereadParked.complete(Unit)
                            emit(rereadHold.await())
                        }
                    } else {
                        persisted
                    }
                }
            ),
            fallback = { persisted }
        )
        val events = kotlinx.coroutines.flow.MutableSharedFlow<L1TxEvent>(extraBufferCapacity = 4)
        val source = FakeSource(balanceDuffs = MutableStateFlow(123_456L))
        // The parked read below is gated on the IO worker thread it runs on.
        val service = buildService(
            source, routed.config, backgroundScope, txEvents = events,
            receiveRefreshDispatcher = Dispatchers.IO
        )
        service.start()
        assertTrue(
            "the overlay must serve the engine address once the pipeline's first read lands",
            pumpUntil { service.sdkReceiveAddressOrNull() == "yENGINEnextUnusedAddress" }
        )
        routed.assertWired()

        // ACTUALLY park a pipeline read, so the gated collector's own revocation
        // genuinely cannot execute. Without an in-flight read this test would
        // prove only that SOMETHING eventually revokes.
        source.gatedReadThreadName = "DefaultDispatcher"
        source.gateByThreadNamePrefix = true
        source.receiveAddressReadParked = false
        events.emit(
            L1TxEvent.Detected(displayHex(12), 1_000_000L, null, contextCode = 0, directionCode = 0)
        )
        assertTrue(
            "the pipeline read must be parked before the rollback",
            pumpUntil(10_000) { source.receiveAddressReadParked }
        )

        // (1) The OVERTAKEN `false`, held inside its authoritative reread.
        parkNextReread.set(true)
        gateFeed.trySend("DUAL_RUNNING")
        assertTrue(
            "the overtaken `false` must have been consumed and be inside its reread",
            pumpUntil { rereadParked.isCompleted }
        )

        // The real rollback commits. The gated collector observes it and parks
        // on the join; nothing it does can land while the FFI read is held.
        persisted.value = "DUAL_RUNNING"

        // (2) the MISSED `true` and (3) another `false`. The collector is inside
        // its reread, so the `true` only reaches the conflated buffer — where
        // the `false` replaces it before anyone receives either.
        gateFeed.trySend("CUT_OVER")
        gateFeed.trySend("DUAL_RUNNING")

        // The parked reread finally answers, and it answers CUT_OVER: the
        // observation it belongs to was overtaken, so ownership rightly stands
        // and the dedupe's last DELIVERED value is `false`.
        rereadHold.complete("CUT_OVER")

        assertTrue(
            "the rollback must revoke eagerly even though the delivered Boolean did not change",
            pumpUntil(4_000) { service.sdkReceiveAddressOrNull() == null }
        )
        assertNull(service.sdkReceiveAddressLiveOrNull())
        assertNull(service.sdkUnadvertisedAddressLiveBlockingOrNull())
        assertEquals(
            "the pipeline read must still be parked — otherwise the gated collector could have done this",
            1L,
            source.receiveAddressGate.count
        )

        source.receiveAddressGate.countDown()
    }

    @Test
    fun aRollbackObservedWhileTheGrantIsMidDecisionStillRevokesEagerly() = runTest {
        // The applied-ownership filter decides whether a `false` is worth acting
        // on. Asking that question OUTSIDE [ownershipDecisionMutex] asks it of a
        // decision that may be half-made: `grantReceiveOwnershipIfStillCommitted`
        // takes the mutex, reads CUT_OVER, and can be descheduled before it
        // publishes `_cutoverActive` — the production scope is
        // Dispatchers.Default, so that window is real. Starting from unapplied
        // ownership, a rollback committing inside it reads "nothing applied", so
        // the independent collector DISCARDED the emission instead of waiting for
        // the grant it would have to undo. The grant then published and bound,
        // and nothing eager was left to revoke it: the gated collector sees the
        // rollback too, but `collectLatest` must JOIN a pipeline parked in an
        // uncancellable FFI read before its deactivation action can run, which is
        // the entire reason the independent collector exists.
        //
        // Staged with handshakes, not timing:
        //  - the grant is held INSIDE its authoritative read, so it provably owns
        //    the mutex and provably has not published yet;
        //  - the rollback is emitted from a `flow {}`, whose `emit` invokes the
        //    collector body synchronously in that same coroutine — so one
        //    `runCurrent()` after the emission is released is enough to have made
        //    the collector's decision, whichever shape the production code has;
        //  - the gated collector's OWN feed never delivers the rollback at all
        //    (a conflated DataStore feed is free to lag), so it can never be the
        //    thing that revokes — only the eager path can produce the revocation
        //    this test asserts on.
        val rollbackObserved = CompletableDeferred<Unit>()
        val gateFeed: Flow<String?> = kotlinx.coroutines.flow.flow {
            emit("DUAL_RUNNING")
            rollbackObserved.await()
            emit("DUAL_RUNNING")
            kotlinx.coroutines.awaitCancellation()
        }
        // The ownership feed and the GATED pipeline collector. It goes CUT_OVER
        // and stays there: the rollback is never delivered here, so a revocation
        // can only have come from the independent collector.
        val gatedFeed = MutableStateFlow<String?>("DUAL_RUNNING")
        // Every POINT read — the grant's authoritative read and the revocation's.
        val pointReadState = MutableStateFlow<String?>("CUT_OVER")
        val pointReads = java.util.concurrent.atomic.AtomicInteger(0)
        val parkNextPointRead = java.util.concurrent.atomic.AtomicBoolean(false)
        val grantReadEntered = CompletableDeferred<Unit>()
        val grantReadHold = CompletableDeferred<String?>()
        val routed = RoutedCutoverConfig(
            routes = mapOf(
                CutoverSubscriber.DEACTIVATION to { gateFeed },
                CutoverSubscriber.POINT_READ to {
                    pointReads.incrementAndGet()
                    if (parkNextPointRead.compareAndSet(true, false)) {
                        kotlinx.coroutines.flow.flow {
                            grantReadEntered.complete(Unit)
                            emit(grantReadHold.await())
                        }
                    } else {
                        pointReadState
                    }
                }
            ),
            // The ownership feed and the gated pipeline collector.
            fallback = { gatedFeed }
        )
        val source = FakeSource(balanceDuffs = MutableStateFlow(123_456L))
        val service = buildService(source, routed.config, backgroundScope)
        service.start()
        runCurrent()
        routed.assertWired()
        assertFalse("precondition: dashj owns the chain and nothing is granted", service.isCutoverActive())
        assertNull("precondition: nothing is bound or cached", service.sdkReceiveAddressOrNull())
        assertEquals(
            "precondition: the three feed subscriptions are the only reads so far, and a `false` " +
                "with nothing applied owes no authoritative read",
            0,
            pointReads.get()
        )
        val boundBaseline = source.boundCalls

        // (1) The grant begins and is preempted between its authoritative read
        //     and the flag publication, holding [ownershipDecisionMutex] there.
        parkNextPointRead.set(true)
        gatedFeed.value = "CUT_OVER"
        assertTrue(
            "the grant must be held inside its authoritative read",
            pumpUntil { grantReadEntered.isCompleted }
        )
        assertFalse("precondition: the grant has not published ownership yet", service.isCutoverActive())
        assertEquals("precondition: no pipeline has started", boundBaseline, source.boundCalls)

        // (2) The rollback COMMITS, and the independent collector observes it in
        //     exactly that window — with ownership not yet applied.
        pointReadState.value = "DUAL_RUNNING"
        rollbackObserved.complete(Unit)
        // Deterministic: the flow's `emit` runs the collector body in its own
        // coroutine, so when this returns the collector has either taken the
        // ownership mutex (and is waiting behind the grant) or has already
        // decided to discard the emission. Nothing is left pending.
        runCurrent()

        // (3) The grant resumes on the state it had already read, publishes
        //     ownership and starts its pipeline.
        grantReadHold.complete("CUT_OVER")
        assertTrue(
            "the grant must have published ownership and started its pipeline",
            pumpUntil { source.boundCalls > boundBaseline }
        )

        // (4) ...and the rollback that was observed mid-grant must still be
        //     applied, eagerly, by the collector that waited for it.
        assertTrue(
            "a rollback observed while the grant was mid-decision must still revoke ownership",
            pumpUntil(5_000) { !service.isCutoverActive() && service.sdkReceiveAddressOrNull() == null }
        )
        // Deliberately NOT asserted through `sdkReceiveAddressLiveOrNull` here:
        // the gated collector's feed still says CUT_OVER, so the live accessor
        // would spend its whole binding wait before answering null, and what it
        // would then be measuring is that wait, not the revocation.
    }

    @Test
    fun repeatedDashjEmissionsDoNotReReadTheCutoverState() = runTest {
        // Replacing the Boolean dedupe with an applied-ownership guard must not
        // turn every repeated `false` into an authoritative DataStore read under
        // the ownership mutex — and repeats are the normal case, because the
        // preferences feed re-delivers the mapped value on ANY write to the
        // file. While ownership is already revoked there is nothing to revoke,
        // so no reread is owed; that is what the dedupe used to buy, kept here
        // without the state that could diverge from the applied decision.
        //
        // RENDEZVOUS, not conflated: `send` returns only once the collector has
        // taken the value, so "the emission was delivered" needs no timing
        // guess (a test that silently dropped them would prove nothing).
        val persisted = MutableStateFlow<String?>("DUAL_RUNNING")
        val gateFeed = kotlinx.coroutines.channels.Channel<String?>(
            kotlinx.coroutines.channels.Channel.RENDEZVOUS
        )
        val authoritativeReads = java.util.concurrent.atomic.AtomicInteger(0)
        val routed = RoutedCutoverConfig(
            routes = mapOf(
                CutoverSubscriber.DEACTIVATION to { gateFeed.consumeAsFlow() },
                // The authoritative rereads: POINT reads, not the long-lived feeds.
                CutoverSubscriber.POINT_READ to {
                    authoritativeReads.incrementAndGet()
                    persisted
                }
            ),
            fallback = { persisted }
        )
        val service = buildService(FakeSource(), routed.config, backgroundScope)
        service.start()
        runCurrent()
        routed.assertWired()
        assertFalse("precondition: dashj owns the chain, nothing is granted", service.isCutoverActive())

        val baseline = authoritativeReads.get()
        repeat(3) {
            gateFeed.send("DUAL_RUNNING")
            runCurrent()
        }

        assertEquals(
            "a repeated dashj emission must not re-read the persisted state",
            baseline,
            authoritativeReads.get()
        )
    }

    @Test
    fun anOlderReadCannotOverwriteANewerPublishedAddress() = runTest {
        // Generation separates BINDINGS, not reads within one binding. An older
        // read can take address A, be held up on its way to PUBLISHING it, a
        // live read can publish the engine's newer B, and the released older
        // read would then put the ALREADY-USED A back on the Receive screen.
        //
        // Held at the publish barrier rather than inside the FFI, for the reason
        // `anOlderReadCannotPublishAfterANewerReadCompletedEmpty` spells out: the
        // engine reads are serialized, so the surviving out-of-order window is
        // the one between a read and its publication.
        val source = FakeSource(balanceDuffs = MutableStateFlow(123_456L))
        val service = buildService(source, configWithState("CUT_OVER"), backgroundScope)
        service.start()
        runCurrent()

        // Start an OLDER read and hold it holding A.
        val readThreadName = "sr03-older-read"
        source.nextReceiveAddress = "yENGINEaddressA"
        val publishGate = java.util.concurrent.CountDownLatch(1)
        val olderHeld = java.util.concurrent.atomic.AtomicBoolean(false)
        service.liveReceivePublishBarrier = {
            if (Thread.currentThread().name == readThreadName) {
                olderHeld.set(true)
                check(publishGate.await(10, java.util.concurrent.TimeUnit.SECONDS)) {
                    "publish barrier never released"
                }
            }
        }
        val older = java.util.concurrent.Executors.newSingleThreadExecutor { r ->
            Thread(r, readThreadName)
        }
        val olderResult = older.submit<String?> { service.sdkReceiveAddressLiveBlockingOrNull() }
        assertTrue("the older read never reached the publish barrier", waitFor { olderHeld.get() })

        // A NEWER read publishes B while the older one is still held.
        source.nextReceiveAddress = "yENGINEaddressB"
        assertEquals("yENGINEaddressB", service.sdkReceiveAddressLiveBlockingOrNull())
        assertEquals("yENGINEaddressB", service.sdkReceiveAddressOrNull())

        // Release the older read: it must neither put A back in the cache NOR
        // hand A to its own caller. The second half matters just as much —
        // WalletApplication returns a non-null live result unchanged, so an
        // older caller answered with A would advertise an already-used address
        // even though the cache is correct.
        publishGate.countDown()
        val olderAnswer = olderResult.get()
        older.shutdown()

        assertEquals(
            "an older read must not overwrite a newer published address",
            "yENGINEaddressB",
            service.sdkReceiveAddressOrNull()
        )
        assertEquals(
            "the older caller must also be answered with the newer address",
            "yENGINEaddressB",
            olderAnswer
        )
    }

    @Test
    fun aQueuedReadCannotTakeTheNewerSnapshotUnderTheOlderTicket() = runTest {
        // ORDERING AT THE SNAPSHOT, not at the ticket. The fence throws away a
        // read whose ticket is older than the last published one, which is only
        // sound if a newer ticket means a newer ENGINE SNAPSHOT. Taking the
        // ticket before the read was dispatched did not establish that:
        //   the refresh took ticket 1 and suspended at withContext(IO)
        //   a live read took ticket 2, read address A and published it
        //   the engine advanced to B
        //   the queued refresh finally reached the engine and got the NEWER B —
        //   under the OLDER ticket, which its own fence then rejected
        // leaving the already-used A in the cache AND handing A back to the
        // refresh's own caller: SR-03's reused address, served by the machinery
        // built to prevent it. Plain thread scheduling between the ticket and
        // either FFI call inverts them the same way.
        //
        // Staged with the first read held BEFORE it takes its snapshot
        // (`captureAnswerAfterGate`) — the state a ticket must never be allowed
        // to run ahead of.
        val source = FakeSource(balanceDuffs = MutableStateFlow(123_456L))
        source.nextReceiveAddress = "yENGINEaddressA"
        val service = buildService(source, configWithState("CUT_OVER"), backgroundScope)
        service.start()
        assertTrue(
            "the pipeline's own read must have published before the race is staged",
            pumpUntil { service.sdkReceiveAddressOrNull() == "yENGINEaddressA" }
        )

        // The read that is FIRST in line, held before it has taken its snapshot.
        val firstThreadName = "sr03-ordering-first"
        source.captureAnswerAfterGate = true
        source.gatedReadThreadName = firstThreadName
        source.receiveAddressReadParked = false
        val first = java.util.concurrent.Executors.newSingleThreadExecutor { r ->
            Thread(r, firstThreadName)
        }
        val firstResult = first.submit<String?> { service.sdkReceiveAddressLiveBlockingOrNull() }
        assertTrue("the first read never reached the engine", waitFor { source.receiveAddressReadParked })

        // A SECOND read starts while the first is still inside the engine. It
        // must not be able to take a snapshot — and therefore its ticket —
        // before the read already in there has taken its own.
        val second = java.util.concurrent.Executors.newSingleThreadExecutor { r ->
            Thread(r, "sr03-ordering-second")
        }
        val secondResult = second.submit<String?> { service.sdkReceiveAddressLiveBlockingOrNull() }
        try {
            secondResult.get(500, java.util.concurrent.TimeUnit.MILLISECONDS)
            fail("a read overtook one already in flight: ticket order is not snapshot order")
        } catch (expected: java.util.concurrent.TimeoutException) {
            // Queued behind the first read, which is the point.
        }

        // The engine advances while the first read is still in there, so the
        // snapshot that read is about to take is the NEWER one.
        source.nextReceiveAddress = "yENGINEaddressB"
        source.receiveAddressGate.countDown()

        val firstAnswer = firstResult.get(10, java.util.concurrent.TimeUnit.SECONDS)
        val secondAnswer = secondResult.get(10, java.util.concurrent.TimeUnit.SECONDS)
        first.shutdown()
        second.shutdown()

        assertEquals(
            "the newer snapshot must be published, not rejected for carrying an older ticket",
            "yENGINEaddressB",
            service.sdkReceiveAddressOrNull()
        )
        assertEquals(
            "the read that took the newer snapshot must not be answered with the older address",
            "yENGINEaddressB",
            firstAnswer
        )
        assertEquals("yENGINEaddressB", secondAnswer)
    }

    @Test
    fun inFlightReadCannotRepublishAWipedWalletsAddress() = runTest {
        // WALLET ISOLATION. Reset Wallet clears the cutover state IN-PROCESS
        // (WalletApplicationExt.clearDatabasesInner → resetForWalletWipe; the
        // code says in as many words that it does not restart the process), so
        // this service outlives the wallet it was reading for.
        //
        // The race: wallet A's live read captures A's id, blocks in the FFI,
        // and the wipe lands while it is parked there. If the read republished
        // on the way out, the cache would hold A's address — and the sync
        // overlay would then hand it to wallet B, whose own engine read is not
        // answering yet. WalletApplication validates the address's NETWORK, not
        // which seed owns it, so nothing downstream catches it: B's Receive
        // screen advertises an address only the ERASED wallet can spend.
        val state = MutableStateFlow<String?>("CUT_OVER")
        val source = FakeSource(balanceDuffs = MutableStateFlow(123_456L))
        source.nextReceiveAddress = "yWALLETaEngineAddress"
        val service = buildService(source, configWithMutableState(state), backgroundScope)
        service.start()
        // The pipeline's own first read hops onto a REAL dispatcher
        // (refreshNativeSplit wraps the engine read in withContext(IO)), so a
        // single runCurrent() may return before it has published — this
        // precondition flaked on exactly that. Same expectation, drained properly.
        assertTrue(
            pumpUntil { service.sdkReceiveAddressOrNull() == "yWALLETaEngineAddress" }
        )

        // Park a live read for wallet A inside the FFI, and wait until it really
        // is parked before wiping — otherwise the test could wipe first and
        // prove nothing.
        val readThreadName = "sr03-parked-live-read"
        source.gatedReadThreadName = readThreadName
        val parked = java.util.concurrent.Executors.newSingleThreadExecutor { r ->
            Thread(r, readThreadName)
        }
        val inFlight = parked.submit<String?> { service.sdkReceiveAddressLiveBlockingOrNull() }
        val deadline = System.nanoTime() + 10_000_000_000L
        while (!source.receiveAddressReadParked && System.nanoTime() < deadline) Thread.sleep(5)
        assertTrue("the live read never reached the FFI", source.receiveAddressReadParked)

        // The wipe happens while it is parked.
        state.value = "DUAL_RUNNING"
        assertTrue(
            "the wipe must empty the cache",
            pumpUntil { service.sdkReceiveAddressOrNull() == null }
        )

        // Release the parked read: it returns A's address from the engine.
        source.receiveAddressGate.countDown()
        assertNull("a read whose binding is gone must answer nothing", inFlight.get())
        parked.shutdown()

        // Wallet B activates, and its OWN engine read is unavailable — the only
        // way A's leftover could surface.
        source.nextReceiveAddress = null
        state.value = "CUT_OVER"
        pumpUntil(2_000) { false }

        assertNull(
            "wallet B must never be served the wiped wallet's address",
            service.sdkReceiveAddressOrNull()
        )
        assertNull(service.sdkReceiveAddressLiveOrNull())
    }

    @Test
    fun postCutover_liveReceiveAddressBypassesTheCache() = runTest {
        // The Receive screen reads live: it must see a pointer move that no tx
        // event or ticker has published into the cache yet.
        val source = FakeSource(balanceDuffs = MutableStateFlow(123_456L))
        val service = buildService(source, configWithState("CUT_OVER"), backgroundScope)
        service.start()
        runCurrent()

        source.nextReceiveAddress = "yENGINEliveAddress"

        assertEquals("yENGINEliveAddress", service.sdkReceiveAddressLiveOrNull())
        // …and publishes what it read, so the synchronous overlay follows.
        assertEquals("yENGINEliveAddress", service.sdkReceiveAddressOrNull())
    }

    @Test
    fun postCutover_sdkOnlyReceiveInsertedAndNotified() = runTest {
        val incoming = record(firstByte = 7, net = 1_000_000, context = 1, direction = 0)
        val source = FakeSource(records = MutableStateFlow(listOf(incoming)))
        val displayDao = mockk<TxDisplayCacheDao>(relaxed = true)
        coEvery { displayDao.getEntriesByIds(any()) } returns emptyList()
        val groupDao = mockk<TxGroupCacheDao>(relaxed = true)
        coEvery { groupDao.getGroupsForTxIds(any()) } returns emptyList<TxGroupCacheEntry>()
        val notified = mutableListOf<Long>()

        val service = buildService(
            source, configWithState("CUT_OVER"), backgroundScope,
            displayDao = displayDao, groupDao = groupDao, notify = { notified += it }
        )
        service.start()
        runCurrent()

        val inserted = slot<List<TxDisplayCacheEntry>>()
        coVerify { displayDao.insertAll(capture(inserted)) }
        assertEquals(1, inserted.captured.size)
        assertEquals(displayHex(7), inserted.captured.first().rowId)
        assertEquals(resolve(R.string.transaction_row_status_received), inserted.captured.first().title)
        assertEquals(listOf(1_000_000L), notified)
    }

    @Test
    fun postCutover_insertJoinsMetadataPresentAtBuildTime() = runTest {
        // Restored-device ordering: platform metadata synced BEFORE the L1 scan
        // reached this tx, so the metadata store already holds the memo when the
        // row is planned. The inserted row must be born with it.
        val incoming = record(firstByte = 7, net = 1_000_000, context = 1, direction = 0)
        val source = FakeSource(records = MutableStateFlow(listOf(incoming)))
        val displayDao = mockk<TxDisplayCacheDao>(relaxed = true)
        coEvery { displayDao.getEntriesByIds(any()) } returns emptyList()
        val groupDao = mockk<TxGroupCacheDao>(relaxed = true)
        coEvery { groupDao.getGroupsForTxIds(any()) } returns emptyList<TxGroupCacheEntry>()

        val service = buildService(
            source, configWithState("CUT_OVER"), backgroundScope,
            displayDao = displayDao, groupDao = groupDao,
            metadata = mapOf(
                displayHex(7) to PresentableTxMetadata(
                    txId = TxId.wrap(displayHex(7)),
                    memo = "curry night"
                )
            )
        )
        service.start()
        runCurrent()

        val inserted = slot<List<TxDisplayCacheEntry>>()
        coVerify { displayDao.insertAll(capture(inserted)) }
        assertEquals("curry night", inserted.captured.single().comment)
    }

    @Test
    fun postCutover_knownRowsProduceNoWrites() = runTest {
        val sent = record(firstByte = 9, net = -1_000_146, fee = 146, context = 1, direction = 1)
        val existing = cacheEntry(
            rowId = displayHex(9),
            title = resolve(R.string.transaction_row_status_sent)
        )
        val source = FakeSource(records = MutableStateFlow(listOf(sent)))
        val displayDao = mockk<TxDisplayCacheDao>(relaxed = true)
        coEvery { displayDao.getEntriesByIds(any()) } returns listOf(existing)
        val groupDao = mockk<TxGroupCacheDao>(relaxed = true)
        coEvery { groupDao.getGroupsForTxIds(any()) } returns emptyList<TxGroupCacheEntry>()

        val service = buildService(
            source, configWithState("CUT_OVER"), backgroundScope,
            displayDao = displayDao, groupDao = groupDao
        )
        service.start()
        runCurrent()

        coVerify(exactly = 0) { displayDao.insertAll(any()) }
    }

    // ── The paged reconcile lane (the O(wallet)-per-second fix) ───────

    @Test
    fun reconcile_firstFullWalkWaitsOutTheStartupGrace() = runTest {
        val source = FakeSource(records = MutableStateFlow(emptyList()))
        val service = buildService(source, configWithState("CUT_OVER"), backgroundScope)
        service.start()
        runCurrent()
        // Launch window: the bounded change feed runs; NO whole-wallet walk.
        assertEquals(0, source.reconcileWalks)

        testScheduler.advanceTimeBy(CutoverUiDataService.RECONCILE_INITIAL_DELAY_MS + 1)
        runCurrent()
        assertEquals(1, source.reconcileWalks)
    }

    @Test
    fun reconcile_multiPageWalkSyncsEveryPage() = runTest {
        // A large wallet's reconcile arrives as BOUNDED pages; every page
        // must converge into the display cache without the pipeline ever
        // holding the whole set.
        val pageA = listOf(record(firstByte = 1, net = 100, context = 3, direction = 0))
        val pageB = listOf(record(firstByte = 2, net = 200, context = 3, direction = 0))
        val pageC = listOf(record(firstByte = 3, net = -300, fee = 100, context = 3, direction = 1))
        val store = mutableMapOf<String, TxDisplayCacheEntry>()
        val displayDao = statefulDisplayDao(store)
        val groupDao = mockk<TxGroupCacheDao>(relaxed = true)
        coEvery { groupDao.getGroupsForTxIds(any()) } returns emptyList<TxGroupCacheEntry>()
        val source = FakeSource(records = MutableStateFlow(emptyList()))
            .apply { reconcilePagesOverride = listOf(pageA, pageB, pageC) }

        val service = buildService(
            source, configWithState("CUT_OVER"), backgroundScope,
            displayDao = displayDao, groupDao = groupDao
        )
        service.start()
        testScheduler.advanceTimeBy(CutoverUiDataService.RECONCILE_INITIAL_DELAY_MS + 1)
        runCurrent()

        assertEquals(setOf(displayHex(1), displayHex(2), displayHex(3)), store.keys)
        assertEquals(resolve(R.string.transaction_row_status_sent), store.getValue(displayHex(3)).title)
    }

    // A full-reconcile request made while no pipeline collects (Review on
    // #1579): the MO-1054 rescan asks for one from the teardown and from the
    // restart's dashj reset event, both of which can land before the wallet
    // binds. It must stay pending and run once the pipeline collects —
    // not wait for the first ticker tick.

    @Test
    fun reconcile_requestBeforeThePipelineCollects_walksAsSoonAsItDoes() = runTest {
        val source = FakeSource(boundWalletId = null, records = MutableStateFlow(emptyList()))
        val service = buildService(source, configWithState("CUT_OVER"), backgroundScope)
        service.start()
        runCurrent()

        service.requestFullReconcile()
        runCurrent()
        assertEquals("nothing collects while unbound", 0, source.reconcileWalks)

        // The bind lands on the next poll — well inside the ticker's startup
        // grace, so only the pending request can explain a walk here.
        source.boundWalletId = "cd".repeat(32)
        testScheduler.advanceTimeBy(CutoverUiDataService.WALLET_BIND_RETRY_MS + 1)
        runCurrent()
        assertEquals("the pending request walks on subscription", 1, source.reconcileWalks)

        // Consumed: nothing re-delivers it; the next walk is the ticker's.
        testScheduler.advanceTimeBy(CutoverUiDataService.WALLET_BIND_RETRY_MS)
        runCurrent()
        assertEquals(1, source.reconcileWalks)
        testScheduler.advanceTimeBy(CutoverUiDataService.RECONCILE_INITIAL_DELAY_MS)
        runCurrent()
        assertEquals("then the ticker's first walk", 2, source.reconcileWalks)
    }

    @Test
    fun reconcile_requestWithAnActiveCollector_walksOnceImmediately() = runTest {
        val source = FakeSource(records = MutableStateFlow(emptyList()))
        val service = buildService(source, configWithState("CUT_OVER"), backgroundScope)
        service.start()
        runCurrent()
        assertEquals("startup grace: no walk yet", 0, source.reconcileWalks)

        service.requestFullReconcile()
        runCurrent()
        assertEquals(1, source.reconcileWalks)
        service.requestFullReconcile()
        runCurrent()
        assertEquals("each request is one walk, never replayed", 2, source.reconcileWalks)
    }

    // The reconcile ticker on a large wallet (12.0.2 report: 38,440 records,
    // 35-292 s per walk): it walks only while the app is on screen, and a tick
    // landing mid-walk does not queue a walk right behind it.

    @Test
    fun reconcile_tickerWalksOnlyWhileTheAppIsInTheForeground() = runTest {
        val foreground = MutableStateFlow(false)
        val source = FakeSource(records = MutableStateFlow(emptyList()))
        val service = buildService(source, configWithState("CUT_OVER"), backgroundScope, appInForeground = foreground)
        service.start()
        testScheduler.advanceTimeBy(
            CutoverUiDataService.RECONCILE_INITIAL_DELAY_MS + 5 * CutoverUiDataService.REFRESH_INTERVAL_MS
        )
        runCurrent()
        assertEquals("no ticker walk while the app is in the background", 0, source.reconcileWalks)

        foreground.value = true
        runCurrent()
        assertEquals("the app returns: the waiting tick walks at once", 1, source.reconcileWalks)
        testScheduler.advanceTimeBy(CutoverUiDataService.REFRESH_INTERVAL_MS + 1)
        runCurrent()
        assertEquals("then once per interval", 2, source.reconcileWalks)

        foreground.value = false
        testScheduler.advanceTimeBy(5 * CutoverUiDataService.REFRESH_INTERVAL_MS)
        runCurrent()
        assertEquals("paused again in the background", 2, source.reconcileWalks)
    }

    @Test
    fun reconcile_aRequestedWalkRunsInTheBackground() = runTest {
        val source = FakeSource(records = MutableStateFlow(emptyList()))
        val service = buildService(
            source, configWithState("CUT_OVER"), backgroundScope, appInForeground = MutableStateFlow(false)
        )
        service.start()
        runCurrent()

        service.requestFullReconcile()
        runCurrent()
        assertEquals(1, source.reconcileWalks)
    }

    @Test
    fun reconcile_aTickQueuedBehindBusyFeedIsDroppedOnceTheAppIsBackgrounded() = runTest {
        // The tick is produced while the app is visible, but the feed is busy
        // (a snapshot write is held), so it waits in the merged stream. The app
        // goes to the background before the tick is handled: no walk.
        val foreground = MutableStateFlow(true)
        val writeGate = CompletableDeferred<Unit>()
        val displayDao = mockk<TxDisplayCacheDao>(relaxed = true)
        coEvery { displayDao.getEntriesByIds(any()) } coAnswers {
            writeGate.await()
            emptyList()
        }
        val source = FakeSource(
            records = MutableStateFlow(listOf(record(firstByte = 1, net = 100, context = 3, direction = 0)))
        )
        val service = buildService(
            source, configWithState("CUT_OVER"), backgroundScope,
            displayDao = displayDao, appInForeground = foreground
        )
        service.start()
        runCurrent()
        assertFalse("the snapshot write holds the feed", writeGate.isCompleted)

        testScheduler.advanceTimeBy(CutoverUiDataService.RECONCILE_INITIAL_DELAY_MS + 1)
        runCurrent()
        foreground.value = false
        writeGate.complete(Unit)
        runCurrent()
        assertEquals("the queued tick does not walk in the background", 0, source.reconcileWalks)

        // A request still walks in the background.
        service.requestFullReconcile()
        runCurrent()
        assertEquals(1, source.reconcileWalks)
    }

    @Test
    fun reconcile_aTickerTickMidWalkDoesNotQueueAnotherWalk_aRequestStillDoes() = runTest {
        val page = listOf(record(firstByte = 1, net = 100, context = 3, direction = 0))
        val releaseWalk = MutableStateFlow(0) // the walk number allowed past its first page
        val source = FakeSource(records = MutableStateFlow(emptyList())).apply {
            reconcilePagesOverride = listOf(page)
            beforePage = { walk, _ -> releaseWalk.first { it >= walk } }
        }
        val service = buildService(source, configWithState("CUT_OVER"), backgroundScope)
        service.start()
        testScheduler.advanceTimeBy(CutoverUiDataService.RECONCILE_INITIAL_DELAY_MS + 1)
        runCurrent()
        assertEquals("the first ticker walk is running (held)", 1, source.reconcileWalks)

        // Three ticks land while it runs: none of them queues a walk.
        testScheduler.advanceTimeBy(3 * CutoverUiDataService.REFRESH_INTERVAL_MS)
        runCurrent()
        releaseWalk.value = 1
        runCurrent()
        assertEquals("no walk queued behind it by the ticks", 1, source.reconcileWalks)

        // The next tick walks again (held), and a request mid-walk queues one more.
        testScheduler.advanceTimeBy(CutoverUiDataService.REFRESH_INTERVAL_MS)
        runCurrent()
        assertEquals(2, source.reconcileWalks)
        service.requestFullReconcile()
        runCurrent()
        releaseWalk.value = 3
        runCurrent()
        assertEquals("the request still gets its own full walk", 3, source.reconcileWalks)
    }

    @Test
    fun reconcile_pendingRequestDoesNotSurviveADeactivation() = runTest {
        // The wipe path resets the cutover state, which stops the pipelines;
        // a request the wiped wallet left pending must not walk the next one.
        val state = MutableStateFlow<String?>("CUT_OVER")
        val config = mockk<DashPayConfig> {
            every { observePreservingErrors(DashPayConfig.CUTOVER_STATE) } returns state
        }
        val source = FakeSource(boundWalletId = null, records = MutableStateFlow(emptyList()))
        val service = buildService(source, config, backgroundScope)
        service.start()
        runCurrent()
        service.requestFullReconcile()
        runCurrent()

        state.value = "DUAL_RUNNING"
        runCurrent()
        state.value = "CUT_OVER"
        source.boundWalletId = "cd".repeat(32)
        runCurrent()
        testScheduler.advanceTimeBy(CutoverUiDataService.WALLET_BIND_RETRY_MS + 1)
        runCurrent()
        assertEquals("the pending request was dropped with the deactivation", 0, source.reconcileWalks)
    }

    // ── The wallet-wipe stop ──────────────────────────────────────────

    /**
     * WHICH of [CutoverUiDataService]'s subscriptions to the one
     * [DashPayConfig.CUTOVER_STATE] key is asking.
     *
     * [CutoverUiDataService.start] opens three long-lived ones, and everything
     * else that consults the state is a one-shot point read. They need
     * different feeds in different tests — a deactivation that arrives late, a
     * pipeline gate that never sees a reset — so a fixture has to tell them
     * apart.
     *
     * NOT by subscription order. Routing on "the first `observePreservingErrors`
     * call" is a silent dependency on the order of the `scope.launch` blocks in
     * `start()`: when the independent deactivation collector was added in FRONT
     * of the gated one, every fixture that meant "the pipeline gate" quietly
     * started staging the deactivation collector instead, and the tests went on
     * passing while covering nothing (measured: see the mutation note on
     * [stopForWalletWipe_conflatedReset_restartsForNextWallet_withoutTheWipedWalletsPendingWalk]).
     *
     * So route by the CALLER instead. Production names its three long-lived
     * subscriptions (`cutoverDeactivationFeed`, `cutoverPipelineGateFeed`,
     * `cutoverOwnershipFeed`), and those frames are on the stack at the moment
     * the subscription is created — the flow is built eagerly, inside the
     * caller, so this is not a guess about scheduling. Reordering the launches
     * cannot re-point a fixture any more; renaming or removing one of those
     * seams makes [RoutedCutoverConfig.assertWired] fail loudly instead.
     */
    private enum class CutoverSubscriber { DEACTIVATION, PIPELINE_GATE, OWNERSHIP_FEED, POINT_READ }

    /**
     * A [DashPayConfig] whose cutover-state feed depends on WHO subscribes.
     *
     * [assertWired] is the loud half: it fails the test if any of the three
     * long-lived subscriptions did not arrive as its own kind — which is what a
     * renamed seam, a collector that stopped subscribing, or a fourth
     * subscription would look like. Without it a mis-routed fixture is exactly
     * the silent pass this class is here to prevent.
     */
    private class RoutedCutoverConfig(
        private val routes: Map<CutoverSubscriber, () -> Flow<String?>>,
        private val fallback: () -> Flow<String?>
    ) {
        private val seen = java.util.concurrent.ConcurrentHashMap<CutoverSubscriber, Int>()

        private fun seenCount(subscriber: CutoverSubscriber): Int = seen[subscriber] ?: 0

        val config: DashPayConfig = mockk {
            every { observePreservingErrors(DashPayConfig.CUTOVER_STATE) } answers {
                val who = classify()
                seen.merge(who, 1) { a, b -> a + b }
                (routes[who] ?: fallback)()
            }
        }

        /** Call after `start()` has run: every long-lived collector must be wired as itself. */
        fun assertWired() {
            assertEquals(
                "the independent deactivation collector must have subscribed exactly once — " +
                    "if this is 0 the fixture is routing its feed somewhere else",
                1,
                seenCount(CutoverSubscriber.DEACTIVATION)
            )
            assertEquals(
                "the gated pipeline collector must have subscribed exactly once — " +
                    "if this is 0 the fixture is routing its feed somewhere else",
                1,
                seenCount(CutoverSubscriber.PIPELINE_GATE)
            )
            assertEquals(
                "the ownership feed must have subscribed exactly once",
                1,
                seenCount(CutoverSubscriber.OWNERSHIP_FEED)
            )
        }

        private companion object {
            /**
             * Which subscription is being created, from the production frames
             * below the mock.
             *
             * Each of [CutoverUiDataService.start]'s three long-lived
             * subscriptions is created through a seam named after it; every
             * other caller — the grant's authoritative read, the revocation's
             * reread, `cutoverOwnershipCommittedBlocking`, the gate's
             * wait-for-the-next-commit read — is a one-shot POINT read. The
             * flow is built eagerly inside the caller, so these frames are
             * genuinely on the stack at subscription time.
             */
            fun classify(): CutoverSubscriber {
                val frames = Throwable().stackTrace.map { it.methodName }
                return when {
                    frames.contains("cutoverDeactivationFeed") -> CutoverSubscriber.DEACTIVATION
                    frames.contains("cutoverPipelineGateFeed") -> CutoverSubscriber.PIPELINE_GATE
                    frames.contains("cutoverOwnershipFeed") -> CutoverSubscriber.OWNERSHIP_FEED
                    else -> CutoverSubscriber.POINT_READ
                }
            }
        }
    }

    /**
     * Stages a DELAYED DEACTIVATION: only the independent deactivation collector
     * reads [deactivationFeed], so a test chooses when (or whether) a `false`
     * reaches it. The ownership feed, the gated pipeline collector and every
     * point read see [persisted].
     */
    private fun delayedDeactivationConfig(
        deactivationFeed: Flow<String?>,
        persisted: Flow<String?>
    ): RoutedCutoverConfig = RoutedCutoverConfig(
        routes = mapOf(CutoverSubscriber.DEACTIVATION to { deactivationFeed }),
        fallback = { persisted }
    )

    /**
     * Stages a DELAYED PIPELINE GATE: only the gated pipeline collector reads
     * [gateFeed], so a test can withhold the wipe's reset from the gate — the
     * conflated-DataStore case in which only [CutoverUiDataService.stopForWalletWipe]'s
     * generation bump can restart the pipeline. The deactivation collector, the
     * ownership feed and every point read see [persisted], the real state.
     */
    private fun delayedPipelineGateConfig(
        gateFeed: Flow<String?>,
        persisted: Flow<String?>
    ): RoutedCutoverConfig = RoutedCutoverConfig(
        routes = mapOf(CutoverSubscriber.PIPELINE_GATE to { gateFeed }),
        fallback = { persisted }
    )

    @Test
    fun stopForWalletWipe_inFlightWalkCannotWriteAfterStop_andPipelineRestartsForNextWallet() = runTest {
        // Two things at once, both staged against a gate that never sees the
        // wipe's reset: a walk holding the WIPED wallet's second page must not
        // write it after the stop, and the pipeline must still come back for the
        // next wallet — which only the stop's generation bump can arrange here.
        //
        // MEASURED, not asserted: removing `stopGeneration` from the gate's
        // `combine` in `start()` fails this test (it did not before the fixtures
        // were split; see
        // [stopForWalletWipe_conflatedReset_restartsForNextWallet_withoutTheWipedWalletsPendingWalk]).
        val pageA = listOf(record(firstByte = 1, net = 100, context = 3, direction = 0))
        val pageB = listOf(record(firstByte = 2, net = 200, context = 3, direction = 0))
        val store = mutableMapOf<String, TxDisplayCacheEntry>()
        val displayDao = statefulDisplayDao(store)
        val groupDao = mockk<TxGroupCacheDao>(relaxed = true)
        coEvery { groupDao.getGroupsForTxIds(any()) } returns emptyList<TxGroupCacheEntry>()
        val walkHeldBeforePageB = CompletableDeferred<Unit>()
        val source = FakeSource(records = MutableStateFlow(emptyList())).apply {
            reconcilePagesOverride = listOf(pageA, pageB)
            beforePage = { walk, index -> if (walk == 1 && index == 1) walkHeldBeforePageB.await() }
        }
        val persisted = MutableStateFlow("CUT_OVER")
        // The PIPELINE GATE's own feed. It does not see the wipe's reset until
        // this test delivers it, so between the stop and that delivery only
        // [CutoverUiDataService.stopForWalletWipe]'s generation bump can drop
        // the pending walk and re-evaluate the gate.
        val gateFeed = MutableStateFlow("CUT_OVER")
        val routed = delayedPipelineGateConfig(gateFeed, persisted)
        val service = buildService(
            source, routed.config, backgroundScope,
            displayDao = displayDao, groupDao = groupDao
        )
        service.start()
        testScheduler.advanceTimeBy(CutoverUiDataService.RECONCILE_INITIAL_DELAY_MS + 1)
        runCurrent()
        routed.assertWired()
        // Mid-walk: page A written, page B still held by the walker.
        assertEquals(setOf(displayHex(1)), store.keys)

        // The wipe: reset persisted, gate emission NEVER delivered; stop, then
        // clear. [gateFeed] stays CUT_OVER for the rest of the test — the
        // conflated DataStore case — so nothing the gate itself sees can stop or
        // restart the pipeline here. Only the stop's generation bump can.
        persisted.value = "DUAL_RUNNING"
        service.stopForWalletWipe()
        source.boundWalletId = null // the SDK wallet clear succeeded
        store.clear()
        service.resumeAfterWalletWipe()
        walkHeldBeforePageB.complete(Unit)
        testScheduler.advanceTimeBy(CutoverUiDataService.RECONCILE_INITIAL_DELAY_MS * 3)
        runCurrent()
        assertTrue("the wiped wallet's page must not land after the stop", store.isEmpty())
        assertEquals(1, source.reconcileWalks)
        assertFalse(
            "the persisted reset is honoured although the gate never saw it",
            service.isCutoverActive()
        )

        // The next wallet commits its cutover, then binds; the gate's own feed
        // still never changed, so the restart can only be the re-evaluation the
        // stop/resume armed.
        persisted.value = "CUT_OVER"
        runCurrent()
        source.boundWalletId = "cd".repeat(32)
        testScheduler.advanceTimeBy(CutoverUiDataService.WALLET_BIND_RETRY_MS + 1)
        testScheduler.advanceTimeBy(CutoverUiDataService.RECONCILE_INITIAL_DELAY_MS + 1)
        runCurrent()
        assertTrue(
            "the stop's re-evaluation must restart the pipeline — the gate never saw the reset, " +
                "so nothing else can",
            service.isCutoverActive()
        )
        assertEquals(2, source.reconcileWalks)
        assertEquals(setOf(displayHex(1), displayHex(2)), store.keys)
    }

    @Test
    fun stopForWalletWipe_cancelsTheWipedWalletsDeferredCoinsReceivedNotify() = runTest {
        val txid = displayHex(7)
        val store = mutableMapOf<String, TxDisplayCacheEntry>()
        val displayDao = statefulDisplayDao(store)
        val groupDao = mockk<TxGroupCacheDao>(relaxed = true)
        coEvery { groupDao.getGroupsForTxIds(any()) } returns emptyList<TxGroupCacheEntry>()
        val notified = mutableListOf<Long>()
        val events = kotlinx.coroutines.flow.MutableSharedFlow<L1TxEvent>(extraBufferCapacity = 8)
        val source = FakeSource(records = MutableStateFlow(emptyList()))
        val service = buildService(
            source, configWithState("CUT_OVER"), backgroundScope,
            displayDao = displayDao, groupDao = groupDao,
            notify = { notified += it }, txEvents = events
        )
        service.start()
        runCurrent()

        // A mempool receive: the row renders, the push waits out the grace.
        events.emit(L1TxEvent.Detected(txid, 1_000_000L, null, contextCode = 0, directionCode = 0))
        runCurrent()
        assertTrue(txid in store)
        assertTrue(notified.isEmpty())

        // "Reset Wallet" lands inside the grace.
        service.stopForWalletWipe()
        source.boundWalletId = null
        store.clear()
        service.resumeAfterWalletWipe()
        testScheduler.advanceTimeBy(CutoverUiDataService.SELF_SPEND_NOTIFY_GRACE_MS * 3)
        runCurrent()
        assertTrue("the wiped wallet's receive must not notify after the stop", notified.isEmpty())
    }

    @Test
    fun stopForWalletWipe_waitsForADeferredCoinsReceivedNotifyAlreadyInProgress() = runTest {
        val txid = displayHex(8)
        val store = mutableMapOf<String, TxDisplayCacheEntry>()
        val displayDao = statefulDisplayDao(store)
        val groupDao = mockk<TxGroupCacheDao>(relaxed = true)
        coEvery { groupDao.getGroupsForTxIds(any()) } returns emptyList<TxGroupCacheEntry>()
        val gate = MutableStateFlow<String?>("CUT_OVER")
        val config = mockk<DashPayConfig> {
            every { observePreservingErrors(DashPayConfig.CUTOVER_STATE) } returns gate
        }
        val events = kotlinx.coroutines.flow.MutableSharedFlow<L1TxEvent>(extraBufferCapacity = 8)
        val source = FakeSource(records = MutableStateFlow(emptyList()))
        val stopReturned = CountDownLatch(1)
        var stopThread: Thread? = null
        var stopReturnedDuringCallback: Boolean? = null
        lateinit var service: CutoverUiDataService
        service = buildService(
            source, config, backgroundScope,
            displayDao = displayDao, groupDao = groupDao, txEvents = events,
            notify = {
                // The callback is in progress on the test thread; the wipe's
                // stop runs on another and must not return before this does.
                val stopper = thread(name = "wipe-stop") {
                    runBlocking { service.stopForWalletWipe() }
                    stopReturned.countDown()
                }
                stopThread = stopper
                // Until the stop returned or parked (its only park is the
                // notify-job join) — a progress signal, not a timed sleep.
                val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
                while (stopReturned.count > 0 &&
                    stopper.state != Thread.State.WAITING &&
                    stopper.state != Thread.State.TIMED_WAITING &&
                    System.nanoTime() < deadline
                ) {
                    Thread.yield()
                }
                stopReturnedDuringCallback = stopReturned.count == 0L
            }
        )
        service.start()
        runCurrent()
        events.emit(L1TxEvent.Detected(txid, 1_000_000L, null, contextCode = 0, directionCode = 0))
        runCurrent()
        assertTrue(txid in store)

        // The wipe's reset emission stops the pipeline first (pipelineJob is
        // done), leaving the deferred push armed on the service scope.
        gate.value = "DUAL_RUNNING"
        runCurrent()
        assertFalse(service.isCutoverActive())

        // The grace elapses: the push starts, and the stop lands mid-callback.
        testScheduler.advanceTimeBy(CutoverUiDataService.SELF_SPEND_NOTIFY_GRACE_MS * 2)
        runCurrent()
        assertTrue("the stop must have returned once the callback finished", stopReturned.await(10, TimeUnit.SECONDS))
        stopThread?.join()
        assertEquals(
            "stopForWalletWipe returned while the notification callback was still running",
            false,
            stopReturnedDuringCallback
        )
    }

    @Test
    fun stopForWalletWipe_conflatedReset_restartsForNextWallet_withoutTheWipedWalletsPendingWalk() = runTest {
        // The wipe's DUAL_RUNNING never reaches the GATED PIPELINE collector
        // (DataStore conflated it under the next wallet's CUT_OVER): its feed
        // stays "active" the whole time, so only the stop can drop the old
        // pending request, and only the stop's re-evaluation can restart the
        // pipeline.
        //
        // MEASURED, not asserted: removing `stopGeneration` from the gate's
        // `combine` in `start()` fails this test. It did NOT before the fixtures
        // were split — `laggingGateConfig` had started handing the withheld feed
        // to the independent deactivation collector instead, leaving the gate on
        // `persisted`, which does change, so the restart under test was being
        // driven by the gate rather than by the stop and the mutation passed.
        val persisted = MutableStateFlow("CUT_OVER")
        val gateFeed = MutableStateFlow("CUT_OVER")
        val source = FakeSource(boundWalletId = null, records = MutableStateFlow(emptyList()))
        val routed = delayedPipelineGateConfig(gateFeed, persisted)
        val service = buildService(source, routed.config, backgroundScope)
        service.start()
        runCurrent()
        routed.assertWired()
        service.requestFullReconcile() // pending: the pipeline is still waiting for a bind
        runCurrent()

        persisted.value = "DUAL_RUNNING"
        service.stopForWalletWipe()
        service.resumeAfterWalletWipe()
        runCurrent()
        assertFalse("the persisted reset is honoured before the gate sees it", service.isCutoverActive())

        // The next wallet commits, then binds; the gate still never changed.
        persisted.value = "CUT_OVER"
        runCurrent()
        assertTrue(
            "the stop's re-evaluation must restart the pipeline — the gate never saw the reset, " +
                "so nothing else can",
            service.isCutoverActive()
        )
        source.boundWalletId = "ef".repeat(32)
        testScheduler.advanceTimeBy(CutoverUiDataService.WALLET_BIND_RETRY_MS + 1)
        runCurrent()
        assertEquals("the wiped wallet's pending walk was dropped by the stop", 0, source.reconcileWalks)
        testScheduler.advanceTimeBy(CutoverUiDataService.RECONCILE_INITIAL_DELAY_MS)
        runCurrent()
        assertEquals("the restarted pipeline runs its own ticker walk", 1, source.reconcileWalks)
    }

    @Test
    fun stopForWalletWipe_reconcileRequestedMidWipe_isNotReplayedForTheNextWallet() = runTest {
        // A completeness check that started before the wipe can finish while
        // the caches are being cleared and request a full reconcile. It
        // belongs to the wiped wallet: the next wallet's pipeline must not
        // replay it on subscription (only the ticker's first walk runs).
        val persisted = MutableStateFlow("CUT_OVER")
        val gateFeed = MutableStateFlow("CUT_OVER")
        val source = FakeSource(boundWalletId = null, records = MutableStateFlow(emptyList()))
        val routed = delayedPipelineGateConfig(gateFeed, persisted)
        val service = buildService(source, routed.config, backgroundScope)
        service.start()
        runCurrent()
        routed.assertWired()

        persisted.value = "DUAL_RUNNING"
        service.stopForWalletWipe()
        service.requestFullReconcile() // after the stop's clear, inside the fence
        service.resumeAfterWalletWipe()
        runCurrent()

        persisted.value = "CUT_OVER"
        runCurrent()
        source.boundWalletId = "ef".repeat(32)
        testScheduler.advanceTimeBy(CutoverUiDataService.WALLET_BIND_RETRY_MS + 1)
        runCurrent()
        assertEquals("the mid-wipe request was dropped", 0, source.reconcileWalks)
        testScheduler.advanceTimeBy(CutoverUiDataService.RECONCILE_INITIAL_DELAY_MS)
        runCurrent()
        assertEquals("the next wallet's own ticker walk", 1, source.reconcileWalks)

        // After the wipe, requests latch again as usual.
        service.requestFullReconcile()
        runCurrent()
        assertEquals(2, source.reconcileWalks)
    }

    @Test
    fun stopForWalletWipe_failedReset_staysStoppedUntilResume_thenRestarts() = runTest {
        // resetForWalletWipe failed: CUT_OVER never leaves the store, so no
        // commit will ever change the gate. The stop must still hold through
        // the cache clears, and the resume must restart the pipeline.
        val store = mutableMapOf<String, TxDisplayCacheEntry>()
        val displayDao = statefulDisplayDao(store)
        val groupDao = mockk<TxGroupCacheDao>(relaxed = true)
        coEvery { groupDao.getGroupsForTxIds(any()) } returns emptyList<TxGroupCacheEntry>()
        val source = FakeSource(
            records = MutableStateFlow(listOf(record(firstByte = 1, net = 100, context = 3, direction = 0)))
        )
        val state = MutableStateFlow<String?>("CUT_OVER")
        val config = mockk<DashPayConfig> {
            every { observePreservingErrors(DashPayConfig.CUTOVER_STATE) } returns state
        }
        val service = buildService(source, config, backgroundScope, displayDao = displayDao, groupDao = groupDao)
        service.start()
        runCurrent()
        assertEquals(setOf(displayHex(1)), store.keys)

        service.stopForWalletWipe() // the reset failed: state is still CUT_OVER
        source.boundWalletId = null // ...but the SDK wallet clear succeeded
        store.clear()
        source.records.value = listOf(record(firstByte = 2, net = 200, context = 3, direction = 0))
        testScheduler.advanceTimeBy(CutoverUiDataService.RECONCILE_INITIAL_DELAY_MS * 3)
        runCurrent()
        assertFalse(service.isCutoverActive())
        assertTrue("no relaunch before the wipe resumes the pipeline", store.isEmpty())
        assertEquals(0, source.reconcileWalks)

        service.resumeAfterWalletWipe()
        runCurrent()
        assertTrue(service.isCutoverActive())
        // No bind pass needed: nothing survived the wipe, so the next bind is used as-is.
        source.boundWalletId = "ef".repeat(32)
        testScheduler.advanceTimeBy(CutoverUiDataService.WALLET_BIND_RETRY_MS + 1)
        runCurrent()
        assertEquals(setOf(displayHex(2)), store.keys)
    }

    @Test
    fun stopForWalletWipe_sdkClearAlsoFailed_waitsForTheNextWalletsBind() = runTest {
        // Double failure: CUT_OVER stays AND the wiped SDK wallet stays loaded.
        // Resuming must not read it back into the caches just cleared; only
        // the next app wallet's bind pass may release the pipeline.
        val store = mutableMapOf<String, TxDisplayCacheEntry>()
        val displayDao = statefulDisplayDao(store)
        val groupDao = mockk<TxGroupCacheDao>(relaxed = true)
        coEvery { groupDao.getGroupsForTxIds(any()) } returns emptyList<TxGroupCacheEntry>()
        val wipedRows = listOf(record(firstByte = 1, net = 100, context = 3, direction = 0))
        val source = FakeSource(records = MutableStateFlow(wipedRows))
        val bindPasses = MutableStateFlow(3L)
        var bindRetries = 0
        val state = MutableStateFlow<String?>("CUT_OVER")
        val config = mockk<DashPayConfig> {
            every { observePreservingErrors(DashPayConfig.CUTOVER_STATE) } returns state
        }
        val service = buildService(
            source, config, backgroundScope, displayDao = displayDao, groupDao = groupDao,
            // Throws every time: the hold must survive it (the gate collector is once-per-process).
            retryBind = { bindRetries++; throw IllegalStateException("retry service broke") },
            walletBindConfirmations = bindPasses
        )
        service.start()
        runCurrent()
        assertEquals(setOf(displayHex(1)), store.keys)

        service.stopForWalletWipe()
        store.clear()
        service.resumeAfterWalletWipe()
        testScheduler.advanceTimeBy(CutoverUiDataService.RECONCILE_INITIAL_DELAY_MS * 3)
        runCurrent()
        assertFalse(service.isCutoverActive())
        assertTrue("the wiped wallet's rows must not come back", store.isEmpty())
        assertEquals(0, source.reconcileWalks)
        assertTrue("the hold drives the bind retry", bindRetries > 0)

        // The next wallet (a different seed) binds; its pass prunes the orphan.
        source.boundWalletId = "ef".repeat(32)
        source.records.value = listOf(record(firstByte = 2, net = 200, context = 3, direction = 0))
        bindPasses.value = 4L
        runCurrent()
        assertTrue(service.isCutoverActive())
        assertEquals(setOf(displayHex(2)), store.keys)
    }

    // ── The engine-event (instant receive) feed ───────────────────────

    @Test
    fun eventRecord_mapsDetectedToPendingIncoming() {
        val event = L1TxEvent.Detected(
            txidHex = displayHex(7),
            netAmountDuffs = 1_000_000L,
            feeDuffs = null,
            contextCode = 0,
            directionCode = 0
        )
        val r = l1TxUiRecordFromEvent(event, now)
        assertEquals(displayHex(7), r.txidHex)
        assertEquals(1_000_000L, r.netAmountDuffs)
        assertNull(r.feeDuffs)
        assertEquals(L1TxUiStatus.PENDING, r.status)
        assertEquals(L1TxUiDirection.INCOMING, r.direction)
        // First seen IS now (second precision, like the Room column).
        assertEquals((now / 1000) * 1000, r.timestampMs)
    }

    @Test
    fun isLockPlan_flipsSendingToSentAndClearsProcessing() {
        val sending = cacheEntry(
            rowId = displayHex(3),
            title = resolve(R.string.transaction_row_status_sending),
            statusText = resolve(R.string.transaction_row_status_processing)
        )
        val updated = planL1InstantLockRowUpdate(sending, resolve)!!
        assertEquals(resolve(R.string.transaction_row_status_sent), updated.title)
        assertEquals("", updated.statusText)
        // Everything else (value, time, metadata) is preserved byte-identically.
        assertEquals(sending.valueSatoshis, updated.valueSatoshis)
        assertEquals(sending.time, updated.time)
        assertEquals(sending.comment, updated.comment)
        assertEquals(sending.exchangeRateFiatCode, updated.exchangeRateFiatCode)
    }

    @Test
    fun isLockPlan_clearsConfirmingOnIncomingRow() {
        val receiving = cacheEntry(
            rowId = displayHex(4),
            title = resolve(R.string.transaction_row_status_received),
            statusText = resolve(R.string.transaction_row_status_confirming),
            filterFlags = TxDisplayCacheEntry.FLAG_RECEIVED
        )
        val updated = planL1InstantLockRowUpdate(receiving, resolve)!!
        assertEquals(resolve(R.string.transaction_row_status_received), updated.title)
        assertEquals("", updated.statusText)
    }

    @Test
    fun isLockPlan_settledRowIsNoOp_andRichRowsAreNeverTouched() {
        // Already settled: nothing to change.
        assertNull(
            planL1InstantLockRowUpdate(
                cacheEntry(rowId = displayHex(5), title = resolve(R.string.transaction_row_status_sent)),
                resolve
            )
        )
        // Rows with richer semantics are untouchable even when they LOOK pending.
        val pendingLook = { flags: Int, service: String?, errors: Boolean ->
            cacheEntry(
                rowId = displayHex(6),
                title = resolve(R.string.transaction_row_status_sending),
                statusText = resolve(R.string.transaction_row_status_processing),
                service = service,
                hasErrors = errors,
                filterFlags = flags
            )
        }
        assertNull(planL1InstantLockRowUpdate(pendingLook(TxDisplayCacheEntry.FLAG_SENT, null, true), resolve))
        // A gift-card row takes the status edge only: its title is never re-labelled.
        val giftCard = pendingLook(TxDisplayCacheEntry.FLAG_SENT or TxDisplayCacheEntry.FLAG_GIFT_CARD, null, false)
        assertEquals(giftCard.copy(statusText = ""), planL1InstantLockRowUpdate(giftCard, resolve))
        assertNull(
            planL1InstantLockRowUpdate(
                pendingLook(TxDisplayCacheEntry.FLAG_SENT or TxDisplayCacheEntry.FLAG_COINJOIN, null, false),
                resolve
            )
        )
    }

    @Test
    fun isLockPlan_metadataServicedRowStillSettles() {
        // CodeRabbit #1545 regression, IS-lock edge: a metadata-supplied service
        // classification must not freeze the row — the lock still flips
        // "Sending" → "Sent" and clears "Processing", with the tag preserved.
        val serviced = cacheEntry(
            rowId = displayHex(6),
            title = resolve(R.string.transaction_row_status_sending),
            statusText = resolve(R.string.transaction_row_status_processing),
            service = "crowdnode"
        )
        val updated = planL1InstantLockRowUpdate(serviced, resolve)!!
        assertEquals(resolve(R.string.transaction_row_status_sent), updated.title)
        assertEquals("", updated.statusText)
        assertEquals("crowdnode", updated.service)
        assertEquals(serviced.valueSatoshis, updated.valueSatoshis)
    }

    /** A stateful display-cache fake: inserts land in [store], reads see them. */
    private fun statefulDisplayDao(store: MutableMap<String, TxDisplayCacheEntry>): TxDisplayCacheDao {
        val dao = mockk<TxDisplayCacheDao>(relaxed = true)
        coEvery { dao.getEntriesByIds(any()) } coAnswers {
            firstArg<List<String>>().mapNotNull { store[it] }
        }
        coEvery { dao.insertAll(any()) } coAnswers {
            firstArg<List<TxDisplayCacheEntry>>().forEach { store[it.rowId] = it }
        }
        return dao
    }

    @Test
    fun engineEvent_mempoolReceiveRendersAndNotifiesPreBlock_thenBlockAndIsLockDedup() = runTest {
        val txid = displayHex(7)
        val store = mutableMapOf<String, TxDisplayCacheEntry>()
        val displayDao = statefulDisplayDao(store)
        val groupDao = mockk<TxGroupCacheDao>(relaxed = true)
        coEvery { groupDao.getGroupsForTxIds(any()) } returns emptyList<TxGroupCacheEntry>()
        val notified = mutableListOf<Long>()
        val events = kotlinx.coroutines.flow.MutableSharedFlow<L1TxEvent>(extraBufferCapacity = 8)
        val source = FakeSource(records = MutableStateFlow(emptyList()))

        val service = buildService(
            source, configWithState("CUT_OVER"), backgroundScope,
            displayDao = displayDao, groupDao = groupDao,
            notify = { notified += it }, txEvents = events
        )
        service.start()
        runCurrent()

        // 1) Mempool sighting: the row renders IMMEDIATELY as a pending
        //    receive — no block. The coins-received PUSH waits out the
        //    self-spend sibling grace (the row never does), then fires.
        events.emit(L1TxEvent.Detected(txid, 1_000_000L, null, contextCode = 0, directionCode = 0))
        runCurrent()
        val pending = store.getValue(txid)
        assertEquals(resolve(R.string.transaction_row_status_received), pending.title)
        assertEquals(resolve(R.string.transaction_row_status_processing), pending.statusText)
        assertEquals(1_000_000L, pending.valueSatoshis)
        assertTrue(notified.isEmpty()) // deferred, not dropped…
        testScheduler.advanceTimeBy(CutoverUiDataService.SELF_SPEND_NOTIFY_GRACE_MS + 1)
        runCurrent()
        assertEquals(listOf(1_000_000L), notified) // …fires after the grace

        // 2) A duplicate detection (mempool re-emit)
        //    neither duplicates the row nor re-notifies.
        events.emit(L1TxEvent.Detected(txid, 1_000_000L, null, contextCode = 0, directionCode = 0))
        testScheduler.advanceTimeBy(CutoverUiDataService.SELF_SPEND_NOTIFY_GRACE_MS + 1)
        runCurrent()
        assertEquals(1, store.size)
        assertEquals(1, notified.size)

        // 3) The IS lock flips the SAME row pre-block: "Processing" clears.
        events.emit(L1TxEvent.InstantLocked(txid))
        runCurrent()
        assertEquals("", store.getValue(txid).statusText)
        assertEquals(resolve(R.string.transaction_row_status_received), store.getValue(txid).title)

        // 4) The block eventually lands and the Room snapshot re-emits the
        //    tx — still one row, still one notification.
        source.records.value = listOf(record(firstByte = 7, net = 1_000_000L, context = 2, direction = 0))
        runCurrent()
        assertEquals(1, store.size)
        assertEquals(listOf(1_000_000L), notified)
    }

    @Test
    fun engineEvent_isLockFlipsStuckSendingRow() = runTest {
        val txid = displayHex(9)
        val store = mutableMapOf(
            txid to cacheEntry(rowId = txid, title = resolve(R.string.transaction_row_status_sending))
        )
        val displayDao = statefulDisplayDao(store)
        val groupDao = mockk<TxGroupCacheDao>(relaxed = true)
        coEvery { groupDao.getGroupsForTxIds(any()) } returns emptyList<TxGroupCacheEntry>()
        val events = kotlinx.coroutines.flow.MutableSharedFlow<L1TxEvent>(extraBufferCapacity = 8)

        val service = buildService(
            source = FakeSource(records = MutableStateFlow(emptyList())),
            dashPayConfig = configWithState("CUT_OVER"),
            scope = backgroundScope,
            displayDao = displayDao, groupDao = groupDao, txEvents = events
        )
        service.start()
        runCurrent()

        events.emit(L1TxEvent.InstantLocked(txid))
        runCurrent()
        assertEquals(resolve(R.string.transaction_row_status_sent), store.getValue(txid).title)
    }

    @Test
    fun engineEvent_isLockForUnknownOrGroupedTxIsNoOp() = runTest {
        val txid = displayHex(2)
        val store = mutableMapOf<String, TxDisplayCacheEntry>()
        val displayDao = statefulDisplayDao(store)
        val groupDao = mockk<TxGroupCacheDao>(relaxed = true)
        // The tx lives inside a multi-tx group row: never touched.
        coEvery { groupDao.getGroupsForTxIds(any()) } returns listOf(
            TxGroupCacheEntry(
                groupId = "group-1", txId = txid,
                wrapperType = "crowdnode", groupDate = "", sortOrder = 0
            )
        )
        val events = kotlinx.coroutines.flow.MutableSharedFlow<L1TxEvent>(extraBufferCapacity = 8)

        val service = buildService(
            source = FakeSource(records = MutableStateFlow(emptyList())),
            dashPayConfig = configWithState("CUT_OVER"),
            scope = backgroundScope,
            displayDao = displayDao, groupDao = groupDao, txEvents = events
        )
        service.start()
        runCurrent()

        events.emit(L1TxEvent.InstantLocked(txid))
        runCurrent()
        assertTrue(store.isEmpty())
        coVerify(exactly = 0) { displayDao.insertAll(any()) }
    }

    // ── persisted IS locks (restart-safe lock evidence, Fix: display + preflight readers) ──

    @Test
    fun engineEvent_isLockIsPersisted_evenWhenNoRowExistsYet() = runTest {
        // The lock event may beat the Detected insert (observed live: locked
        // in 3s, row stuck "Processing" ~2.5min). The lock FACT must be
        // persisted unconditionally — before any display early-return — so
        // the preflight and later display passes can read it.
        val txid = displayHex(13)
        val persisted = mutableSetOf<String>()
        val store = mutableMapOf<String, TxDisplayCacheEntry>()
        val displayDao = statefulDisplayDao(store)
        val groupDao = mockk<TxGroupCacheDao>(relaxed = true)
        coEvery { groupDao.getGroupsForTxIds(any()) } returns emptyList<TxGroupCacheEntry>()
        val events = kotlinx.coroutines.flow.MutableSharedFlow<L1TxEvent>(extraBufferCapacity = 8)

        val service = buildService(
            source = FakeSource(records = MutableStateFlow(emptyList())),
            dashPayConfig = configWithState("CUT_OVER"),
            scope = backgroundScope,
            displayDao = displayDao, groupDao = groupDao, txEvents = events,
            persistedIsLocks = persisted
        )
        service.start()
        runCurrent()

        events.emit(L1TxEvent.InstantLocked(txid))
        runCurrent()
        assertEquals(setOf(txid), persisted)
        assertTrue(store.isEmpty()) // no row to flip — yet
    }

    @Test
    fun engineEvent_isLockBeforeDetected_rowIsBornWithoutProcessing() = runTest {
        // Lock event FIRST (row absent, display flip a no-op), Detected
        // second: the insert pass must consult the persisted lock and be
        // born locked — no "Processing" that nothing would ever clear.
        val txid = displayHex(14)
        val persisted = mutableSetOf<String>()
        val store = mutableMapOf<String, TxDisplayCacheEntry>()
        val displayDao = statefulDisplayDao(store)
        val groupDao = mockk<TxGroupCacheDao>(relaxed = true)
        coEvery { groupDao.getGroupsForTxIds(any()) } returns emptyList<TxGroupCacheEntry>()
        val events = kotlinx.coroutines.flow.MutableSharedFlow<L1TxEvent>(extraBufferCapacity = 8)

        val service = buildService(
            source = FakeSource(records = MutableStateFlow(emptyList())),
            dashPayConfig = configWithState("CUT_OVER"),
            scope = backgroundScope,
            displayDao = displayDao, groupDao = groupDao, txEvents = events,
            persistedIsLocks = persisted
        )
        service.start()
        runCurrent()

        events.emit(L1TxEvent.InstantLocked(txid))
        runCurrent()
        events.emit(L1TxEvent.Detected(txid, 1_000_000L, null, contextCode = 0, directionCode = 0))
        runCurrent()

        val row = store.getValue(txid)
        assertEquals(resolve(R.string.transaction_row_status_received), row.title)
        assertEquals("", row.statusText)
    }

    @Test
    fun persistedIsLock_survivesRestart_snapshotPassClearsProcessing() = runTest {
        // Process restart after the lock but before the block: the row was
        // cached "Processing", the engine re-fires no events, and the SDK
        // mirror still reads context=0 (it never records the lock). The
        // snapshot pass must apply the PERSISTED lock — title/status settle
        // without waiting for the block.
        val txid = displayHex(15)
        val persisted = mutableSetOf(txid) // survived from the previous process
        val store = mutableMapOf(
            txid to cacheEntry(
                rowId = txid,
                title = resolve(R.string.transaction_row_status_received),
                statusText = resolve(R.string.transaction_row_status_processing),
                filterFlags = TxDisplayCacheEntry.FLAG_RECEIVED
            ).copy(
                valueSatoshis = 1_000_000L,
                iconType = TxDisplayCacheEntry.ICON_RECEIVED,
                iconBgType = TxDisplayCacheEntry.BG_RECEIVED
            )
        )
        val displayDao = statefulDisplayDao(store)
        val groupDao = mockk<TxGroupCacheDao>(relaxed = true)
        coEvery { groupDao.getGroupsForTxIds(any()) } returns emptyList<TxGroupCacheEntry>()
        val source = FakeSource(records = MutableStateFlow(emptyList()))

        val service = buildService(
            source, configWithState("CUT_OVER"), backgroundScope,
            displayDao = displayDao, groupDao = groupDao,
            persistedIsLocks = persisted
        )
        service.start()
        runCurrent()

        // The mirror's own record still claims PENDING (context=0).
        source.records.value = listOf(record(firstByte = 15, net = 1_000_000L, context = 0, direction = 0))
        runCurrent()
        assertEquals("", store.getValue(txid).statusText)
    }

    @Test
    fun engineEvent_droppedIsLockBlockSnapshotClearsProcessing() = runTest {
        // Detected(mempool) → islock DROPPED → Room snapshot lands the tx
        // at block time with context=InBlock: "Processing" must clear (a
        // block-confirmed tx is never "Processing" in dashj semantics).
        val txid = displayHex(7)
        val store = mutableMapOf<String, TxDisplayCacheEntry>()
        val displayDao = statefulDisplayDao(store)
        val groupDao = mockk<TxGroupCacheDao>(relaxed = true)
        coEvery { groupDao.getGroupsForTxIds(any()) } returns emptyList<TxGroupCacheEntry>()
        val events = kotlinx.coroutines.flow.MutableSharedFlow<L1TxEvent>(extraBufferCapacity = 8)
        val source = FakeSource(records = MutableStateFlow(emptyList()))

        val service = buildService(
            source, configWithState("CUT_OVER"), backgroundScope,
            displayDao = displayDao, groupDao = groupDao, txEvents = events
        )
        service.start()
        runCurrent()

        events.emit(L1TxEvent.Detected(txid, 1_000_000L, null, contextCode = 0, directionCode = 0))
        runCurrent()
        assertEquals(resolve(R.string.transaction_row_status_processing), store.getValue(txid).statusText)

        // No InstantLocked event ever arrives; the block does.
        source.records.value = listOf(record(firstByte = 7, net = 1_000_000L, context = 2, direction = 0))
        runCurrent()
        assertEquals("", store.getValue(txid).statusText)
        assertEquals(resolve(R.string.transaction_row_status_received), store.getValue(txid).title)
    }

    @Test
    fun engineEvent_selfSpendOutgoingFirst_rendersInternalAndNeverNotifies() = runTest {
        // One tx touching two accounts of the same wallet: the engine emits
        // one Detected per account (same txid). Outgoing sibling first →
        // the row is born "Sending"; the Incoming sibling proves the tx is
        // wallet-INTERNAL, so the row corrects to the internal/transfer
        // shape with the COMBINED net (out + in = −fee) and no
        // coins-received notification ever fires.
        val txid = displayHex(11)
        val store = mutableMapOf<String, TxDisplayCacheEntry>()
        val displayDao = statefulDisplayDao(store)
        val groupDao = mockk<TxGroupCacheDao>(relaxed = true)
        coEvery { groupDao.getGroupsForTxIds(any()) } returns emptyList<TxGroupCacheEntry>()
        val notified = mutableListOf<Long>()
        val events = kotlinx.coroutines.flow.MutableSharedFlow<L1TxEvent>(extraBufferCapacity = 8)
        val source = FakeSource(records = MutableStateFlow(emptyList()))

        val service = buildService(
            source, configWithState("CUT_OVER"), backgroundScope,
            displayDao = displayDao, groupDao = groupDao,
            notify = { notified += it }, txEvents = events
        )
        service.start()
        runCurrent()

        events.emit(L1TxEvent.Detected(txid, -900_146L, 146L, contextCode = 0, directionCode = 1))
        runCurrent()
        assertEquals(resolve(R.string.transaction_row_status_sending), store.getValue(txid).title)
        val bornTime = store.getValue(txid).time

        events.emit(L1TxEvent.Detected(txid, 900_000L, null, contextCode = 0, directionCode = 0))
        testScheduler.advanceTimeBy(CutoverUiDataService.SELF_SPEND_NOTIFY_GRACE_MS + 1)
        runCurrent()

        assertEquals(1, store.size)
        val row = store.getValue(txid)
        assertEquals(resolve(R.string.transaction_row_status_sent_internally), row.title)
        assertEquals(TxDisplayCacheEntry.ICON_INTERNAL, row.iconType)
        assertEquals(0, row.filterFlags)
        // Combined net −146, shown without the 146 fee the OUTGOING sibling carried —
        // the same 0 the incoming-first order shows (D-M-01).
        assertEquals(0L, row.valueSatoshis)
        assertEquals(bornTime, row.time) // the tx's own timestamp is kept
        assertTrue(notified.isEmpty())

        // Even a later snapshot re-sighting (row briefly dropped by a cache
        // rebuild) can't notify: the txid's notification slot is claimed.
        store.clear()
        source.records.value = listOf(record(firstByte = 11, net = 900_000L, context = 0, direction = 0))
        runCurrent()
        assertTrue(notified.isEmpty())
    }

    @Test
    fun engineEvent_selfSpendIncomingFirst_correctsRowAndCancelsNotification() = runTest {
        // Incoming sibling first — the previously-documented limitation
        // ("Received +X for money that never left the wallet" + a push for
        // the user's own funds, observed live). The row is born "Received"
        // (instant render), but the PUSH waits out the sibling grace; the
        // Outgoing sibling then classifies the tx INTERNAL, corrects the
        // row and cancels the pending notification.
        val txid = displayHex(12)
        val store = mutableMapOf<String, TxDisplayCacheEntry>()
        val displayDao = statefulDisplayDao(store)
        val groupDao = mockk<TxGroupCacheDao>(relaxed = true)
        coEvery { groupDao.getGroupsForTxIds(any()) } returns emptyList<TxGroupCacheEntry>()
        val notified = mutableListOf<Long>()
        val events = kotlinx.coroutines.flow.MutableSharedFlow<L1TxEvent>(extraBufferCapacity = 8)
        val source = FakeSource(records = MutableStateFlow(emptyList()))

        val service = buildService(
            source, configWithState("CUT_OVER"), backgroundScope,
            displayDao = displayDao, groupDao = groupDao,
            notify = { notified += it }, txEvents = events
        )
        service.start()
        runCurrent()

        events.emit(L1TxEvent.Detected(txid, 900_000L, null, contextCode = 0, directionCode = 0))
        runCurrent()
        assertEquals(resolve(R.string.transaction_row_status_received), store.getValue(txid).title)
        assertTrue(notified.isEmpty()) // push deferred through the grace
        val bornTime = store.getValue(txid).time

        events.emit(L1TxEvent.Detected(txid, -900_146L, 146L, contextCode = 0, directionCode = 1))
        runCurrent()
        testScheduler.advanceTimeBy(CutoverUiDataService.SELF_SPEND_NOTIFY_GRACE_MS + 1)
        runCurrent()

        assertEquals(1, store.size)
        val row = store.getValue(txid)
        assertEquals(resolve(R.string.transaction_row_status_sent_internally), row.title)
        assertEquals(TxDisplayCacheEntry.ICON_INTERNAL, row.iconType)
        assertEquals(TxDisplayCacheEntry.BG_SENT, row.iconBgType)
        assertEquals(0, row.filterFlags)
        // The combined net (−146), not the +0.009 partial — shown without its
        // 146 fee, so the self-transfer reads 0 as dashj renders it (D-M-01).
        assertEquals(0L, row.valueSatoshis)
        assertEquals("", row.statusText)
        assertEquals(bornTime, row.time) // the tx's own timestamp is kept
        assertTrue(notified.isEmpty()) // the pending push was cancelled
    }

    @Test
    fun engineEvent_crossAccountSendToForeignAddress_isASendNotInternal() = runTest {
        // Tester report (2026-12-18, mainnet): an ordinary send of 8.5117 DASH
        // to someone else's address spent one 14.00106521 DASH coin held in the
        // DashpayReceiving{0} account (a contact payment); the 5.48913921
        // change went to Standard BIP44 account 0. Two accounts touched → the
        // engine emitted two Detected events, incoming (change) first, then
        // outgoing (the whole input). Seeing both directions is not proof of a
        // self-transfer: an output pays outside the wallet, so the row is never
        // "Internal", the change never notifies, and the SDK store's wallet-wide
        // record makes it the send it is.
        val txid = displayHex(31)
        val store = mutableMapOf<String, TxDisplayCacheEntry>()
        val displayDao = statefulDisplayDao(store)
        val groupDao = mockk<TxGroupCacheDao>(relaxed = true)
        coEvery { groupDao.getGroupsForTxIds(any()) } returns emptyList<TxGroupCacheEntry>()
        val notified = mutableListOf<Long>()
        val events = kotlinx.coroutines.flow.MutableSharedFlow<L1TxEvent>(extraBufferCapacity = 8)
        val source = FakeSource(records = MutableStateFlow(emptyList()))

        val service = buildService(
            source, configWithState("CUT_OVER"), backgroundScope,
            displayDao = displayDao, groupDao = groupDao,
            notify = { notified += it }, txEvents = events,
            selfTransfer = { false }
        )
        service.start()
        runCurrent()

        events.emit(L1TxEvent.Detected(txid, 548_913_921L, null, contextCode = 0, directionCode = 0))
        runCurrent()
        assertEquals(resolve(R.string.transaction_row_status_received), store.getValue(txid).title)
        events.emit(L1TxEvent.Detected(txid, -1_400_106_521L, null, contextCode = 0, directionCode = 1))
        runCurrent()
        testScheduler.advanceTimeBy(CutoverUiDataService.SELF_SPEND_NOTIFY_GRACE_MS + 1)
        runCurrent()

        assertEquals(1, store.size)
        assertNotEquals(resolve(R.string.transaction_row_status_sent_internally), store.getValue(txid).title)
        assertTrue(notified.isEmpty()) // the change is not a coins-received push

        // The SDK's definitive record re-stamps the row as the send.
        source.records.value = listOf(
            record(firstByte = 31, net = -851_192_600L, fee = 22_600L, context = 1, direction = 1)
        )
        runCurrent()
        val row = store.getValue(txid)
        assertEquals(resolve(R.string.transaction_row_status_sent), row.title)
        assertEquals(TxDisplayCacheEntry.ICON_SENT, row.iconType)
        assertEquals(TxDisplayCacheEntry.FLAG_SENT, row.filterFlags)
        assertEquals(-851_170_000L, row.valueSatoshis)
        assertTrue(notified.isEmpty())
    }

    @Test
    fun engineEvent_crossAccountPairOutgoingFirst_isASendNotInternal() = runTest {
        // The same send with the siblings in the other order.
        val txid = displayHex(33)
        val store = mutableMapOf<String, TxDisplayCacheEntry>()
        val displayDao = statefulDisplayDao(store)
        val groupDao = mockk<TxGroupCacheDao>(relaxed = true)
        coEvery { groupDao.getGroupsForTxIds(any()) } returns emptyList<TxGroupCacheEntry>()
        val events = kotlinx.coroutines.flow.MutableSharedFlow<L1TxEvent>(extraBufferCapacity = 8)
        val source = FakeSource(records = MutableStateFlow(emptyList()))

        val service = buildService(
            source, configWithState("CUT_OVER"), backgroundScope,
            displayDao = displayDao, groupDao = groupDao, txEvents = events,
            selfTransfer = { false }
        )
        service.start()
        runCurrent()

        events.emit(L1TxEvent.Detected(txid, -1_400_106_521L, null, contextCode = 0, directionCode = 1))
        runCurrent()
        events.emit(L1TxEvent.Detected(txid, 548_913_921L, null, contextCode = 0, directionCode = 0))
        runCurrent()

        assertEquals(resolve(R.string.transaction_row_status_sending), store.getValue(txid).title)

        source.records.value = listOf(
            record(firstByte = 33, net = -851_192_600L, fee = 22_600L, context = 1, direction = 1)
        )
        runCurrent()
        assertEquals(resolve(R.string.transaction_row_status_sent), store.getValue(txid).title)
        assertEquals(-851_170_000L, store.getValue(txid).valueSatoshis)
    }

    @Test
    fun engineEvent_unprovableSiblingPair_theWalkersInternalRecordReshapesTheRow() = runTest {
        // A genuine self-transfer whose raw tx is not in the SDK store yet when
        // the pair arrives: the row stays the first sibling's until the store's
        // record lands. The SDK stores it OUTGOING with a net of exactly −fee,
        // which the walker serves as INTERNAL ([feeOnlySendAsInternal]) — no
        // in-memory marker, so a restart in between changes nothing.
        val txid = displayHex(34)
        val store = mutableMapOf<String, TxDisplayCacheEntry>()
        val displayDao = statefulDisplayDao(store)
        val groupDao = mockk<TxGroupCacheDao>(relaxed = true)
        coEvery { groupDao.getGroupsForTxIds(any()) } returns emptyList<TxGroupCacheEntry>()
        val events = kotlinx.coroutines.flow.MutableSharedFlow<L1TxEvent>(extraBufferCapacity = 8)
        val source = FakeSource(records = MutableStateFlow(emptyList()))

        val service = buildService(
            source, configWithState("CUT_OVER"), backgroundScope,
            displayDao = displayDao, groupDao = groupDao, txEvents = events,
            selfTransfer = { null }
        )
        service.start()
        runCurrent()

        events.emit(L1TxEvent.Detected(txid, -900_146L, 146L, contextCode = 0, directionCode = 1))
        runCurrent()
        events.emit(L1TxEvent.Detected(txid, 900_000L, null, contextCode = 0, directionCode = 0))
        testScheduler.advanceTimeBy(CutoverUiDataService.NEGATIVE_EVENT_MIRROR_RETRY_MS + 1)
        runCurrent()
        assertEquals(resolve(R.string.transaction_row_status_sending), store.getValue(txid).title)

        source.records.value = listOf(record(firstByte = 34, net = -146L, fee = 146L, context = 1, direction = 2))
        runCurrent()
        val row = store.getValue(txid)
        assertEquals(resolve(R.string.transaction_row_status_sent_internally), row.title)
        assertEquals(TxDisplayCacheEntry.ICON_INTERNAL, row.iconType)
        assertEquals(0, row.filterFlags)
    }

    @Test
    fun snapshotOutgoingRecord_reStampsAMislabelledInternalRowAsASend() = runTest {
        // Rows the old both-siblings rule already wrote "Internal" are repaired:
        // the definitive OUTGOING record and a proof that an output pays outside
        // the wallet re-stamp the row as the send it is.
        val txid = displayHex(32)
        val store = mutableMapOf(
            txid to cacheEntry(
                rowId = txid,
                title = resolve(R.string.transaction_row_status_sent_internally),
                filterFlags = 0
            ).copy(valueSatoshis = -851_192_600L, iconType = TxDisplayCacheEntry.ICON_INTERNAL)
        )
        val bornTime = store.getValue(txid).time
        val displayDao = statefulDisplayDao(store)
        val groupDao = mockk<TxGroupCacheDao>(relaxed = true)
        coEvery { groupDao.getGroupsForTxIds(any()) } returns emptyList<TxGroupCacheEntry>()
        val source = FakeSource(records = MutableStateFlow(emptyList()))

        val service = buildService(
            source, configWithState("CUT_OVER"), backgroundScope,
            displayDao = displayDao, groupDao = groupDao,
            selfTransfer = { false }
        )
        service.start()
        runCurrent()

        source.records.value = listOf(
            record(firstByte = 32, net = -851_192_600L, fee = 22_600L, context = 2, direction = 1)
        )
        runCurrent()

        val row = store.getValue(txid)
        assertEquals(resolve(R.string.transaction_row_status_sent), row.title)
        assertEquals(TxDisplayCacheEntry.ICON_SENT, row.iconType)
        assertEquals(TxDisplayCacheEntry.FLAG_SENT, row.filterFlags)
        assertEquals(-851_170_000L, row.valueSatoshis)
        assertEquals(bornTime, row.time)
    }

    @Test
    fun snapshotOutgoingRecord_keepsAProvenSelfTransferInternal() = runTest {
        // The SDK can serve a genuine account sweep as OUTGOING with its −fee
        // net: without the proof that an output left, "Internal" stands — and
        // so it does when the proof is unavailable.
        for (proof in listOf(true, null)) {
            val txid = displayHex(35)
            val store = mutableMapOf(
                txid to cacheEntry(
                    rowId = txid,
                    title = resolve(R.string.transaction_row_status_sent_internally),
                    filterFlags = 0
                ).copy(valueSatoshis = -146L, iconType = TxDisplayCacheEntry.ICON_INTERNAL)
            )
            val displayDao = statefulDisplayDao(store)
            val groupDao = mockk<TxGroupCacheDao>(relaxed = true)
            coEvery { groupDao.getGroupsForTxIds(any()) } returns emptyList<TxGroupCacheEntry>()
            val source = FakeSource(records = MutableStateFlow(emptyList()))
            val scope = kotlinx.coroutines.CoroutineScope(backgroundScope.coroutineContext + kotlinx.coroutines.Job())

            val service = buildService(
                source, configWithState("CUT_OVER"), scope,
                displayDao = displayDao, groupDao = groupDao,
                selfTransfer = { proof }
            )
            service.start()
            runCurrent()

            // Fee unknown: the net alone can't prove it, so the probe decides.
            source.records.value = listOf(record(firstByte = 35, net = -146L, context = 2, direction = 1))
            runCurrent()

            assertEquals(
                "proof=$proof",
                resolve(R.string.transaction_row_status_sent_internally),
                store.getValue(txid).title
            )
            scope.coroutineContext[kotlinx.coroutines.Job]?.cancel()
        }
    }

    @Test
    fun snapshotOutgoingRecord_reStampsServiceTaggedMisreadSends() = runTest {
        // A service tag (metadata decoration) says nothing of direction: a send
        // shown as "Internal" (proved to pay outside the wallet) or as "Received"
        // (the change sibling authored it) is re-stamped as a send, tag kept.
        for ((firstByte, title) in listOf(
            36 to resolve(R.string.transaction_row_status_sent_internally),
            37 to resolve(R.string.transaction_row_status_received)
        )) {
            val txid = displayHex(firstByte)
            val store = mutableMapOf(
                txid to cacheEntry(rowId = txid, title = title, service = "CTX", filterFlags = 0)
                    .copy(valueSatoshis = 548_913_921L, iconType = TxDisplayCacheEntry.ICON_INTERNAL)
            )
            val displayDao = statefulDisplayDao(store)
            val groupDao = mockk<TxGroupCacheDao>(relaxed = true)
            coEvery { groupDao.getGroupsForTxIds(any()) } returns emptyList<TxGroupCacheEntry>()
            val source = FakeSource(records = MutableStateFlow(emptyList()))
            val scope = kotlinx.coroutines.CoroutineScope(backgroundScope.coroutineContext + kotlinx.coroutines.Job())

            val service = buildService(
                source, configWithState("CUT_OVER"), scope,
                displayDao = displayDao, groupDao = groupDao,
                selfTransfer = { false }
            )
            service.start()
            runCurrent()

            source.records.value = listOf(
                record(firstByte = firstByte, net = -851_192_600L, fee = 22_600L, context = 2, direction = 1)
            )
            runCurrent()

            val row = store.getValue(txid)
            assertEquals(title, resolve(R.string.transaction_row_status_sent), row.title)
            assertEquals(title, TxDisplayCacheEntry.ICON_SENT, row.iconType)
            assertEquals(title, -851_170_000L, row.valueSatoshis)
            assertEquals(title, "CTX", row.service)
            scope.coroutineContext[kotlinx.coroutines.Job]?.cancel()
        }
    }

    @Test
    fun snapshotOutgoingRecord_givesAServiceTaggedSendTheWalletWideAmount() = runTest {
        // Outgoing-first, the send's row is authored by the spending account's
        // slice (−14.00106521: the whole DashPay-received coin). A merchant tag
        // keeps the row out of the plain re-stamp, but its amount still follows
        // the store's wallet-wide record — once that record knows its fee.
        val txid = displayHex(38)
        val slice = -1_400_083_921L
        val store = mutableMapOf(
            txid to cacheEntry(
                rowId = txid,
                title = resolve(R.string.transaction_row_status_sent),
                service = "CTX",
                filterFlags = TxDisplayCacheEntry.FLAG_SENT
            ).copy(valueSatoshis = slice, iconType = TxDisplayCacheEntry.ICON_SENT)
        )
        val displayDao = statefulDisplayDao(store)
        val groupDao = mockk<TxGroupCacheDao>(relaxed = true)
        coEvery { groupDao.getGroupsForTxIds(any()) } returns emptyList<TxGroupCacheEntry>()
        val source = FakeSource(records = MutableStateFlow(emptyList()))

        val service = buildService(
            source, configWithState("CUT_OVER"), backgroundScope,
            displayDao = displayDao, groupDao = groupDao
        )
        service.start()
        runCurrent()

        // Fee not recovered yet: the row keeps its amount.
        source.records.value = listOf(record(firstByte = 38, net = -851_192_600L, context = 2, direction = 1))
        runCurrent()
        assertEquals(slice, store.getValue(txid).valueSatoshis)

        source.records.value = listOf(
            record(firstByte = 38, net = -851_192_600L, fee = 22_600L, context = 2, direction = 1)
        )
        runCurrent()
        val row = store.getValue(txid)
        assertEquals(-851_170_000L, row.valueSatoshis)
        assertEquals(resolve(R.string.transaction_row_status_sent), row.title)
        assertEquals("CTX", row.service)
    }

    @Test
    fun snapshotInternalRecord_reshapesAServiceTaggedSendRowToInternal() = runTest {
        // A merchant-tagged row the first event wrote as "Sending" for what the
        // walker serves as a fee-only self-transfer (INTERNAL): it must not stay
        // "Sending" — the plan's Internal title never matches the Sending→Sent
        // edge — but take the Internal shape the detail screen and CSV show.
        val txid = displayHex(40)
        val store = mutableMapOf(
            txid to cacheEntry(
                rowId = txid,
                title = resolve(R.string.transaction_row_status_sending),
                service = "CTX",
                filterFlags = TxDisplayCacheEntry.FLAG_SENT
            ).copy(valueSatoshis = -900_000L, iconType = TxDisplayCacheEntry.ICON_SENT)
        )
        val displayDao = statefulDisplayDao(store)
        val groupDao = mockk<TxGroupCacheDao>(relaxed = true)
        coEvery { groupDao.getGroupsForTxIds(any()) } returns emptyList<TxGroupCacheEntry>()
        val source = FakeSource(records = MutableStateFlow(emptyList()))

        val service = buildService(
            source, configWithState("CUT_OVER"), backgroundScope,
            displayDao = displayDao, groupDao = groupDao
        )
        service.start()
        runCurrent()

        source.records.value = listOf(record(firstByte = 40, net = -146L, fee = 146L, context = 2, direction = 2))
        runCurrent()
        val row = store.getValue(txid)
        assertEquals(resolve(R.string.transaction_row_status_sent_internally), row.title)
        assertEquals(TxDisplayCacheEntry.ICON_INTERNAL, row.iconType)
        assertEquals(0, row.filterFlags and TxDisplayCacheEntry.FLAG_SENT)
        assertEquals(0L, row.valueSatoshis)
        assertEquals("CTX", row.service)
    }

    @Test
    fun engineEvent_serviceTaggedSelfTransferFromTwoAccounts_readsInternalThenTakesTheStoreAmount() = runTest {
        // A merchant-tagged row the change sibling wrote as "Received", for a
        // self-transfer that spent from two accounts. The proved pair's combined
        // net is positive (−3.0 + 6.99999854: the second OUTGOING looks like a
        // re-emit), and the row must still read "Internal" at once. Once the row
        // is "Internal", the store's fee-known record sets its amount.
        val txid = displayHex(41)
        val store = mutableMapOf(
            txid to cacheEntry(
                rowId = txid,
                title = resolve(R.string.transaction_row_status_received),
                service = "CTX",
                filterFlags = TxDisplayCacheEntry.FLAG_RECEIVED
            ).copy(valueSatoshis = 699_999_854L, iconType = TxDisplayCacheEntry.ICON_RECEIVED)
        )
        val displayDao = statefulDisplayDao(store)
        val groupDao = mockk<TxGroupCacheDao>(relaxed = true)
        coEvery { groupDao.getGroupsForTxIds(any()) } returns emptyList<TxGroupCacheEntry>()
        val events = kotlinx.coroutines.flow.MutableSharedFlow<L1TxEvent>(extraBufferCapacity = 8)
        val source = FakeSource(records = MutableStateFlow(emptyList()))

        val service = buildService(
            source, configWithState("CUT_OVER"), backgroundScope,
            displayDao = displayDao, groupDao = groupDao, txEvents = events,
            selfTransfer = { true }
        )
        service.start()
        runCurrent()

        events.emit(L1TxEvent.Detected(txid, -300_000_000L, 146L, contextCode = 0, directionCode = 1))
        runCurrent()
        events.emit(L1TxEvent.Detected(txid, -400_000_000L, 146L, contextCode = 0, directionCode = 1))
        runCurrent()
        events.emit(L1TxEvent.Detected(txid, 699_999_854L, null, contextCode = 0, directionCode = 0))
        runCurrent()
        var row = store.getValue(txid)
        assertEquals(resolve(R.string.transaction_row_status_sent_internally), row.title)
        assertEquals(TxDisplayCacheEntry.ICON_INTERNAL, row.iconType)
        assertEquals(0, row.filterFlags and TxDisplayCacheEntry.FLAG_RECEIVED)
        assertEquals("CTX", row.service)
        // The pair's net (+3.99999854) is partial: it never becomes the amount.
        assertEquals(699_999_854L, row.valueSatoshis)

        source.records.value = listOf(record(firstByte = 41, net = -146L, fee = 146L, context = 2, direction = 2))
        runCurrent()
        row = store.getValue(txid)
        assertEquals(resolve(R.string.transaction_row_status_sent_internally), row.title)
        assertEquals(0L, row.valueSatoshis)
        assertEquals("CTX", row.service)
    }

    @Test
    fun engineEvent_serviceTaggedSelfTransferWithoutFee_keepsItsAmountUntilTheFeeIsKnown() = runTest {
        // Neither sibling event carries a fee, so the pair's net (−146) still
        // includes it. The merchant-tagged "Sending" row reads "Internal" at
        // once but keeps its cached amount; the store's fee-known record then
        // sets it.
        val txid = displayHex(42)
        val store = mutableMapOf(
            txid to cacheEntry(
                rowId = txid,
                title = resolve(R.string.transaction_row_status_sending),
                service = "CTX",
                filterFlags = TxDisplayCacheEntry.FLAG_SENT
            ).copy(valueSatoshis = -1_000_000L, iconType = TxDisplayCacheEntry.ICON_SENT)
        )
        val displayDao = statefulDisplayDao(store)
        val groupDao = mockk<TxGroupCacheDao>(relaxed = true)
        coEvery { groupDao.getGroupsForTxIds(any()) } returns emptyList<TxGroupCacheEntry>()
        val events = kotlinx.coroutines.flow.MutableSharedFlow<L1TxEvent>(extraBufferCapacity = 8)
        val source = FakeSource(records = MutableStateFlow(emptyList()))

        val service = buildService(
            source, configWithState("CUT_OVER"), backgroundScope,
            displayDao = displayDao, groupDao = groupDao, txEvents = events,
            selfTransfer = { true }
        )
        service.start()
        runCurrent()

        events.emit(L1TxEvent.Detected(txid, -1_000_146L, null, contextCode = 0, directionCode = 1))
        runCurrent()
        events.emit(L1TxEvent.Detected(txid, 1_000_000L, null, contextCode = 0, directionCode = 0))
        runCurrent()
        var row = store.getValue(txid)
        assertEquals(resolve(R.string.transaction_row_status_sent_internally), row.title)
        assertEquals(TxDisplayCacheEntry.ICON_INTERNAL, row.iconType)
        assertEquals(-1_000_000L, row.valueSatoshis)
        assertEquals("CTX", row.service)

        // The store's record without its fee yet: still the cached amount.
        source.records.value = listOf(record(firstByte = 42, net = -146L, context = 2, direction = 2))
        runCurrent()
        assertEquals(-1_000_000L, store.getValue(txid).valueSatoshis)

        source.records.value = listOf(record(firstByte = 42, net = -146L, fee = 146L, context = 2, direction = 2))
        runCurrent()
        row = store.getValue(txid)
        assertEquals(resolve(R.string.transaction_row_status_sent_internally), row.title)
        assertEquals(0L, row.valueSatoshis)
        assertEquals("CTX", row.service)
    }

    @Test
    fun snapshotOutgoingRecord_serviceTaggedInternalSendKeepsItsAmountUntilTheFeeIsKnown() = runTest {
        // A merchant row the old both-siblings rule labelled "Internal", for a
        // send proved to pay outside the wallet. It becomes "Sent" at once, but
        // the debit it holds stays until the record knows its fee — also on the
        // fee-less passes after it reads "Sent" — and then takes the fee-free
        // amount.
        val txid = displayHex(43)
        val store = mutableMapOf(
            txid to cacheEntry(
                rowId = txid,
                title = resolve(R.string.transaction_row_status_sent_internally),
                service = "CTX",
                filterFlags = 0
            ).copy(valueSatoshis = -900L, iconType = TxDisplayCacheEntry.ICON_INTERNAL)
        )
        val displayDao = statefulDisplayDao(store)
        val groupDao = mockk<TxGroupCacheDao>(relaxed = true)
        coEvery { groupDao.getGroupsForTxIds(any()) } returns emptyList<TxGroupCacheEntry>()
        val source = FakeSource(records = MutableStateFlow(emptyList()))

        val service = buildService(
            source, configWithState("CUT_OVER"), backgroundScope,
            displayDao = displayDao, groupDao = groupDao,
            selfTransfer = { false }
        )
        service.start()
        runCurrent()

        source.records.value = listOf(record(firstByte = 43, net = -1_146L, context = 2, direction = 1))
        runCurrent()
        var row = store.getValue(txid)
        assertEquals(resolve(R.string.transaction_row_status_sent), row.title)
        assertEquals(TxDisplayCacheEntry.ICON_SENT, row.iconType)
        assertEquals(-900L, row.valueSatoshis)

        // A second fee-less pass, now that the row reads "Sent".
        source.records.value = listOf(record(firstByte = 43, net = -1_146L, context = 1, direction = 1))
        runCurrent()
        assertEquals(-900L, store.getValue(txid).valueSatoshis)

        source.records.value = listOf(record(firstByte = 43, net = -1_146L, fee = 146L, context = 2, direction = 1))
        runCurrent()
        row = store.getValue(txid)
        assertEquals(resolve(R.string.transaction_row_status_sent), row.title)
        assertEquals(-1_000L, row.valueSatoshis)
        assertEquals("CTX", row.service)
    }

    @Test
    fun snapshotOutgoingRecord_serviceTaggedInternalRowWithACreditTakesTheSendAmountAtOnce() = runTest {
        // A merchant "Internal" row holding a positive amount (a partial
        // two-account pair net), proved to be a send. A credit is never a send's
        // amount, so with no fee yet the row takes the record's net at once; the
        // fee-known pass then gives it the fee-free amount.
        val txid = displayHex(45)
        val store = mutableMapOf(
            txid to cacheEntry(
                rowId = txid,
                title = resolve(R.string.transaction_row_status_sent_internally),
                service = "CTX",
                filterFlags = 0
            ).copy(valueSatoshis = 399_999_854L, iconType = TxDisplayCacheEntry.ICON_INTERNAL)
        )
        val displayDao = statefulDisplayDao(store)
        val groupDao = mockk<TxGroupCacheDao>(relaxed = true)
        coEvery { groupDao.getGroupsForTxIds(any()) } returns emptyList<TxGroupCacheEntry>()
        val source = FakeSource(records = MutableStateFlow(emptyList()))

        val service = buildService(
            source, configWithState("CUT_OVER"), backgroundScope,
            displayDao = displayDao, groupDao = groupDao,
            selfTransfer = { false }
        )
        service.start()
        runCurrent()

        source.records.value = listOf(record(firstByte = 45, net = -300_000_146L, context = 2, direction = 1))
        runCurrent()
        var row = store.getValue(txid)
        assertEquals(resolve(R.string.transaction_row_status_sent), row.title)
        assertEquals(-300_000_146L, row.valueSatoshis)

        source.records.value = listOf(
            record(firstByte = 45, net = -300_000_146L, fee = 146L, context = 2, direction = 1)
        )
        runCurrent()
        row = store.getValue(txid)
        assertEquals(-300_000_000L, row.valueSatoshis)
        assertEquals("CTX", row.service)
    }

    @Test
    fun snapshotOutgoingRecord_serviceTaggedSendDrawnAsAReceiptTakesTheSendShape() = runTest {
        // A merchant row titled "Sending" that its first event drew with the
        // receive icon and the Received filter. With the fee known, it takes the
        // wallet-wide amount and the send's icon and filter; its title takes
        // only the usual Sending→Sent edge, and the service tag stays.
        val txid = displayHex(44)
        val store = mutableMapOf(
            txid to cacheEntry(
                rowId = txid,
                title = resolve(R.string.transaction_row_status_sending),
                service = "CTX",
                filterFlags = TxDisplayCacheEntry.FLAG_RECEIVED
            ).copy(
                valueSatoshis = -851_170_000L,
                iconType = TxDisplayCacheEntry.ICON_RECEIVED,
                iconBgType = TxDisplayCacheEntry.BG_RECEIVED
            )
        )
        val displayDao = statefulDisplayDao(store)
        val groupDao = mockk<TxGroupCacheDao>(relaxed = true)
        coEvery { groupDao.getGroupsForTxIds(any()) } returns emptyList<TxGroupCacheEntry>()
        val source = FakeSource(records = MutableStateFlow(emptyList()))

        val service = buildService(
            source, configWithState("CUT_OVER"), backgroundScope,
            displayDao = displayDao, groupDao = groupDao
        )
        service.start()
        runCurrent()

        source.records.value = listOf(
            record(firstByte = 44, net = -851_192_600L, fee = 22_600L, context = 1, direction = 1)
        )
        runCurrent()
        val row = store.getValue(txid)
        assertEquals(-851_170_000L, row.valueSatoshis)
        assertEquals(TxDisplayCacheEntry.ICON_SENT, row.iconType)
        assertEquals(TxDisplayCacheEntry.BG_SENT, row.iconBgType)
        assertEquals(TxDisplayCacheEntry.FLAG_SENT, row.filterFlags)
        assertEquals(resolve(R.string.transaction_row_status_sent), row.title)
        assertEquals("CTX", row.service)
    }

    @Test
    fun engineEvent_selfTransferFromTwoAccounts_theStoreRecordCorrectsItsAmount() = runTest {
        // A proved self-transfer that spent from two DashPay receiving accounts
        // into the main account emits two OUTGOING siblings and one INCOMING. The
        // second OUTGOING looks like a re-emit, so the combined net is short
        // (−3.0 + 6.99999854 = +3.99999854). The store's record (−fee) sets the
        // "Internal" row's amount right on the next snapshot pass.
        val txid = displayHex(39)
        val store = mutableMapOf<String, TxDisplayCacheEntry>()
        val displayDao = statefulDisplayDao(store)
        val groupDao = mockk<TxGroupCacheDao>(relaxed = true)
        coEvery { groupDao.getGroupsForTxIds(any()) } returns emptyList<TxGroupCacheEntry>()
        val events = kotlinx.coroutines.flow.MutableSharedFlow<L1TxEvent>(extraBufferCapacity = 8)
        val source = FakeSource(records = MutableStateFlow(emptyList()))

        val service = buildService(
            source, configWithState("CUT_OVER"), backgroundScope,
            displayDao = displayDao, groupDao = groupDao, txEvents = events,
            selfTransfer = { true }
        )
        service.start()
        runCurrent()

        events.emit(L1TxEvent.Detected(txid, -300_000_000L, 146L, contextCode = 0, directionCode = 1))
        runCurrent()
        events.emit(L1TxEvent.Detected(txid, -400_000_000L, 146L, contextCode = 0, directionCode = 1))
        runCurrent()
        events.emit(L1TxEvent.Detected(txid, 699_999_854L, null, contextCode = 0, directionCode = 0))
        runCurrent()
        assertEquals(resolve(R.string.transaction_row_status_sent_internally), store.getValue(txid).title)
        assertNotEquals(0L, store.getValue(txid).valueSatoshis)

        source.records.value = listOf(record(firstByte = 39, net = -146L, fee = 146L, context = 2, direction = 2))
        runCurrent()
        val row = store.getValue(txid)
        assertEquals(resolve(R.string.transaction_row_status_sent_internally), row.title)
        assertEquals(0L, row.valueSatoshis)
    }

    @Test
    fun engineEvent_watchOnlySpendNoise_droppedAndReceiveKeepsShapeAndNotification() = runTest {
        // The receive-side twin of the self-spend pair (verified live, S21
        // testnet 11.10.74): a CONTACT's pooled send both pays this wallet
        // AND spends coins the wallet merely watches on the DIP-15 external
        // friendship account. The engine emits an OUTGOING sibling for the
        // watch-only account — with no account identity on the event. Owned
        // involvement is true (we were paid) but the foreign-excluded store
        // net is POSITIVE, proving the negative sibling is watch-only noise:
        // it must be dropped, the row must stay "Received" with the TRUE
        // amount, and the coins-received notification must still fire (the
        // old code classified self-spend INTERNAL, suppressed the push, and
        // rendered "Sent −0.2" for money that was received).
        val txid = displayHex(13)
        val store = mutableMapOf<String, TxDisplayCacheEntry>()
        val displayDao = statefulDisplayDao(store)
        val groupDao = mockk<TxGroupCacheDao>(relaxed = true)
        coEvery { groupDao.getGroupsForTxIds(any()) } returns emptyList<TxGroupCacheEntry>()
        val notified = mutableListOf<Long>()
        val events = kotlinx.coroutines.flow.MutableSharedFlow<L1TxEvent>(extraBufferCapacity = 8)
        val source = FakeSource(records = MutableStateFlow(emptyList()))

        val service = buildService(
            source, configWithState("CUT_OVER"), backgroundScope,
            displayDao = displayDao, groupDao = groupDao,
            notify = { notified += it }, txEvents = events,
            ownedInvolvement = { true },
            walletNets = { txids -> txids.associateWith { 49_999_660L } }
        )
        service.start()
        runCurrent()

        // Incoming sibling first (the on-device order): row born "Received".
        events.emit(L1TxEvent.Detected(txid, 49_999_660L, null, contextCode = 0, directionCode = 0))
        runCurrent()
        assertEquals(resolve(R.string.transaction_row_status_received), store.getValue(txid).title)

        // Watch-only OUTGOING sibling: contradicted by the positive store
        // net → dropped. No INTERNAL reshape, no notification suppression.
        events.emit(L1TxEvent.Detected(txid, -20_000_000L, null, contextCode = 0, directionCode = 1))
        runCurrent()
        testScheduler.advanceTimeBy(CutoverUiDataService.SELF_SPEND_NOTIFY_GRACE_MS + 1)
        runCurrent()

        assertEquals(1, store.size)
        val row = store.getValue(txid)
        assertEquals(resolve(R.string.transaction_row_status_received), row.title)
        assertEquals(49_999_660L, row.valueSatoshis)
        assertEquals(listOf(49_999_660L), notified) // the genuine receive still announces
    }

    @Test
    fun engineEvent_pureWatchOnlySpend_authorsNoRowAtAll() = runTest {
        // A contact spends coins this wallet only watches, paying someone
        // ELSE entirely: the engine still emits an OUTGOING event to us, but
        // the tx never touched our money (owned involvement definitively
        // false). Unchecked, this authors a phantom "Sent" row; it must be
        // dropped with no row and no notification.
        val txid = displayHex(14)
        val store = mutableMapOf<String, TxDisplayCacheEntry>()
        val displayDao = statefulDisplayDao(store)
        val groupDao = mockk<TxGroupCacheDao>(relaxed = true)
        coEvery { groupDao.getGroupsForTxIds(any()) } returns emptyList<TxGroupCacheEntry>()
        val notified = mutableListOf<Long>()
        val events = kotlinx.coroutines.flow.MutableSharedFlow<L1TxEvent>(extraBufferCapacity = 8)
        val source = FakeSource(records = MutableStateFlow(emptyList()))

        val service = buildService(
            source, configWithState("CUT_OVER"), backgroundScope,
            displayDao = displayDao, groupDao = groupDao,
            notify = { notified += it }, txEvents = events,
            ownedInvolvement = { false }
        )
        service.start()
        runCurrent()

        events.emit(L1TxEvent.Detected(txid, -20_000_000L, null, contextCode = 0, directionCode = 1))
        runCurrent()
        testScheduler.advanceTimeBy(CutoverUiDataService.SELF_SPEND_NOTIFY_GRACE_MS + 1)
        runCurrent()

        assertTrue(store.isEmpty())
        assertTrue(notified.isEmpty())
    }

    @Test
    fun engineEvent_negativeWithUnansweredMirror_retriesOnceThenFailsOpen() = runTest {
        // Mirror can't answer (null) on the first probe: the event waits one
        // bounded retry; a second null fails OPEN to the pre-existing
        // behavior (genuine sends must never be swallowed by a slow mirror).
        val txid = displayHex(15)
        val store = mutableMapOf<String, TxDisplayCacheEntry>()
        val displayDao = statefulDisplayDao(store)
        val groupDao = mockk<TxGroupCacheDao>(relaxed = true)
        coEvery { groupDao.getGroupsForTxIds(any()) } returns emptyList<TxGroupCacheEntry>()
        val probes = mutableListOf<String>()
        val events = kotlinx.coroutines.flow.MutableSharedFlow<L1TxEvent>(extraBufferCapacity = 8)
        val source = FakeSource(records = MutableStateFlow(emptyList()))

        val service = buildService(
            source, configWithState("CUT_OVER"), backgroundScope,
            displayDao = displayDao, groupDao = groupDao, txEvents = events,
            ownedInvolvement = { probes += it; null }
        )
        service.start()
        runCurrent()

        events.emit(L1TxEvent.Detected(txid, -900_146L, 146L, contextCode = 0, directionCode = 1))
        runCurrent()
        assertTrue(store.isEmpty()) // still inside the mirror-retry grace
        testScheduler.advanceTimeBy(CutoverUiDataService.NEGATIVE_EVENT_MIRROR_RETRY_MS + 1)
        runCurrent()

        assertEquals(2, probes.size)
        assertEquals(resolve(R.string.transaction_row_status_sending), store.getValue(txid).title)
    }

    @Test
    fun snapshotInternalRecord_correctsAPlainCachedRow() = runTest {
        // The generic (non-event) closure of the same blind spot: when the
        // SDK's own DEFINITIVE record says INTERNAL but the cached row was
        // authored as a plain receive (events missed — e.g. restart between
        // siblings, or a dashj-era misread), the snapshot pass corrects it.
        val txid = displayHex(21)
        val store = mutableMapOf(
            txid to cacheEntry(
                rowId = txid,
                title = resolve(R.string.transaction_row_status_received),
                filterFlags = TxDisplayCacheEntry.FLAG_RECEIVED
            ).copy(
                valueSatoshis = 500_000L,
                iconType = TxDisplayCacheEntry.ICON_RECEIVED,
                iconBgType = TxDisplayCacheEntry.BG_RECEIVED
            )
        )
        val bornTime = store.getValue(txid).time
        val displayDao = statefulDisplayDao(store)
        val groupDao = mockk<TxGroupCacheDao>(relaxed = true)
        coEvery { groupDao.getGroupsForTxIds(any()) } returns emptyList<TxGroupCacheEntry>()
        val source = FakeSource(records = MutableStateFlow(emptyList()))

        val service = buildService(
            source, configWithState("CUT_OVER"), backgroundScope,
            displayDao = displayDao, groupDao = groupDao
        )
        service.start()
        runCurrent()

        source.records.value = listOf(record(firstByte = 21, net = -200L, context = 3, direction = 2))
        runCurrent()

        val row = store.getValue(txid)
        assertEquals(resolve(R.string.transaction_row_status_sent_internally), row.title)
        assertEquals(TxDisplayCacheEntry.ICON_INTERNAL, row.iconType)
        assertEquals(0, row.filterFlags)
        assertEquals(-200L, row.valueSatoshis)
        assertEquals(bornTime, row.time)
    }

    @Test
    fun txPipeline_recollectsAfterFeedFailure() = runTest {
        // FIX: one upstream exception used to kill the merged feed
        // permanently (single .catch). The pipeline must log, back off and
        // re-collect — then keep processing events.
        val txid = displayHex(8)
        val store = mutableMapOf<String, TxDisplayCacheEntry>()
        val displayDao = statefulDisplayDao(store)
        val groupDao = mockk<TxGroupCacheDao>(relaxed = true)
        coEvery { groupDao.getGroupsForTxIds(any()) } returns emptyList<TxGroupCacheEntry>()
        val live = kotlinx.coroutines.flow.MutableSharedFlow<L1TxEvent>(extraBufferCapacity = 8)
        var failedOnce = false
        val events = kotlinx.coroutines.flow.flow<L1TxEvent> {
            if (!failedOnce) {
                failedOnce = true
                throw IllegalStateException("first tx-feed collection dies")
            }
            live.collect { emit(it) }
        }
        val source = FakeSource(records = MutableStateFlow(emptyList()))

        val service = buildService(
            source, configWithState("CUT_OVER"), backgroundScope,
            displayDao = displayDao, groupDao = groupDao, txEvents = events
        )
        service.start()
        runCurrent()
        assertEquals(1, source.recordSubscriptions) // first collection ran, then died

        // Ride out the retry backoff: the pipeline re-collects both feeds.
        testScheduler.advanceTimeBy(CutoverUiDataService.TX_FEED_RETRY_MS + 1)
        runCurrent()
        assertEquals(2, source.recordSubscriptions)

        // …and events flow again end-to-end.
        live.emit(L1TxEvent.Detected(txid, 500_000L, null, contextCode = 0, directionCode = 0))
        runCurrent()
        assertEquals(resolve(R.string.transaction_row_status_received), store.getValue(txid).title)
    }

    // ── Historical mixing classification + per-day group planning ─────

    @Test
    fun mixing_coinJoinDirectionClassifiesWithoutAccountProbe() {
        // The SDK's Rust classifier affirmatively tagged a mixing round —
        // no CoinJoin-account membership lookup needed.
        assertTrue(isHistoricalMixingRecord(record(net = 0, direction = 3), emptySet()))
    }

    @Test
    fun mixing_internalClassifiesOnlyWhenCoinJoinAccountFunded() {
        val internal = record(firstByte = 5, net = -300, direction = 2)
        // A plain internal move stays an individual "Internal" row…
        assertFalse(isHistoricalMixingRecord(internal, emptySet()))
        // …but a denomination-creation/collateral tx (funded a CoinJoin-account
        // TXO) belongs in the mixing group.
        assertTrue(isHistoricalMixingRecord(internal, setOf(displayHex(5))))
        // Ordinary sends/receives are never mixing, account-funded or not
        // (a spend OF mixed funds keeps its own row — dashj `Send` parity).
        assertFalse(isHistoricalMixingRecord(record(firstByte = 5, direction = 0), setOf(displayHex(5))))
        assertFalse(isHistoricalMixingRecord(record(firstByte = 5, net = -300, direction = 1), setOf(displayHex(5))))
    }

    @Test
    fun mixing_groupIdIsTheDashjWrapperConvention() {
        val utc = java.time.ZoneId.of("UTC")
        // Same id as CoinJoinMixingTxSet ("coinjoin_$groupDate", ISO date) so
        // the SDK writer and a dashj rebuild converge on ONE row per day.
        assertEquals("coinjoin_2025-07-20", mixingGroupIdFor(record(direction = 3), utc, now))
        // A record with no timestamp falls back to nowMs (never epoch-0 grouping).
        assertEquals(
            "coinjoin_2025-07-20",
            mixingGroupIdFor(record(direction = 3, firstSeenSec = 0), utc, now)
        )
    }

    @Test
    fun mixing_freshRecordsCollapsePerLocalDay() {
        val utc = java.time.ZoneId.of("UTC")
        val day1a = record(firstByte = 1, net = 0, direction = 3)
        val day1b = record(firstByte = 2, net = -446, direction = 3, firstSeenSec = now / 1000 + 60)
        val day2 = record(firstByte = 3, net = -300, direction = 3, firstSeenSec = now / 1000 + 86_400)
        val updates = planMixingGroupUpdates(
            listOf(day1b, day1a, day2), emptyMap(), "Mixing Transactions", utc, now
        ).sortedBy { it.groupId }

        assertEquals(2, updates.size)
        val (d1, d2) = updates
        assertEquals("coinjoin_2025-07-20", d1.groupId)
        assertEquals("2025-07-20", d1.groupDateIso)
        // Members oldest-first regardless of input order (group-cache sortOrder).
        assertEquals(listOf(displayHex(1), displayHex(2)), d1.newMemberTxids)
        // The dashj-era CoinJoinMixingTxSet rendering: Σ member nets, group icon
        // on the sent background, the COINJOIN filter bucket (ALL tab only).
        assertEquals(-446L, d1.row.valueSatoshis)
        assertEquals(2, d1.row.transactionAmount)
        assertEquals(TxDisplayCacheEntry.ICON_COINJOIN, d1.row.iconType)
        assertEquals(TxDisplayCacheEntry.BG_SENT, d1.row.iconBgType)
        assertEquals(TxDisplayCacheEntry.FLAG_COINJOIN, d1.row.filterFlags)
        assertEquals("Mixing Transactions", d1.row.title)
        assertEquals((now / 1000 + 60) * 1000, d1.row.time)
        assertEquals("", d1.row.statusText)
        assertFalse(d1.row.hasErrors)
        assertNull(d1.row.service)
        assertNull(d1.row.contactUserId)

        assertEquals("coinjoin_2025-07-21", d2.groupId)
        assertEquals(listOf(displayHex(3)), d2.newMemberTxids)
        assertEquals(1, d2.row.transactionAmount)
        assertEquals(-300L, d2.row.valueSatoshis)
    }

    @Test
    fun mixing_incrementalMergeExtendsExistingGroupRow() {
        // An engine-event pass carries a single record; the existing per-day row
        // (from an earlier pass or a dashj-era rebuild) is EXTENDED, not rebuilt.
        val utc = java.time.ZoneId.of("UTC")
        val groupId = "coinjoin_2025-07-20"
        val existing = TxDisplayCacheEntry(
            rowId = groupId,
            title = "Mixing Transactions",
            valueSatoshis = -1_000L,
            iconType = TxDisplayCacheEntry.ICON_COINJOIN,
            iconBgType = TxDisplayCacheEntry.BG_SENT,
            statusText = "",
            comment = "my memo",
            transactionAmount = 3,
            time = now - 3_600_000,
            hasErrors = false,
            service = null,
            exchangeRateFiatCode = "USD",
            exchangeRateFiatValue = 42L,
            contactUsername = null,
            contactDisplayName = null,
            contactAvatarUrl = null,
            contactUserId = null,
            filterFlags = TxDisplayCacheEntry.FLAG_COINJOIN
        )
        val late = record(firstByte = 9, net = -446, direction = 3)
        val updates = planMixingGroupUpdates(
            listOf(late), mapOf(groupId to existing), "Mixing Transactions", utc, now
        )

        val update = updates.single()
        assertEquals(groupId, update.groupId)
        assertEquals(listOf(displayHex(9)), update.newMemberTxids)
        assertEquals(-1_446L, update.row.valueSatoshis)
        assertEquals(4, update.row.transactionAmount)
        assertEquals(now, update.row.time) // newest member wins
        // The pre-existing row's memo and historical rate survive the merge.
        assertEquals("my memo", update.row.comment)
        assertEquals("USD", update.row.exchangeRateFiatCode)
        assertEquals(42L, update.row.exchangeRateFiatValue)
    }

    @Test
    fun postCutover_historicalMixingCollapsesIntoPerDayGroupRow() = runTest {
        // Two SDK-classified mixing rounds + one CoinJoin-account-funded internal
        // (denomination creation) on the same day, plus one plain internal move.
        val mix1 = record(firstByte = 1, net = 0, context = 3, direction = 3)
        val mix2 = record(firstByte = 2, net = -446, context = 3, direction = 3, firstSeenSec = now / 1000 + 60)
        val denom = record(firstByte = 3, net = -300, context = 3, direction = 2, firstSeenSec = now / 1000 + 120)
        val plainInternal = record(firstByte = 4, net = -200, context = 3, direction = 2)
        val source = FakeSource(records = MutableStateFlow(listOf(mix1, mix2, denom, plainInternal)))
            .apply { coinJoinFunded = setOf(displayHex(3)) }
        val displayDao = mockk<TxDisplayCacheDao>(relaxed = true)
        coEvery { displayDao.getEntriesByIds(any()) } returns emptyList()
        val groupDao = mockk<TxGroupCacheDao>(relaxed = true)
        coEvery { groupDao.getGroupsForTxIds(any()) } returns emptyList<TxGroupCacheEntry>()
        coEvery { groupDao.getGroupEntries(any()) } returns emptyList<TxGroupCacheEntry>()

        val service = buildService(
            source, configWithState("CUT_OVER"), backgroundScope,
            displayDao = displayDao, groupDao = groupDao
        )
        service.start()
        runCurrent()

        // The three mixing txs collapsed into ONE per-day "Mixing" group row…
        val groupRows = slot<List<TxDisplayCacheEntry>>()
        val removedIds = slot<List<String>>()
        // Memberships, group row and removed member rows in ONE transaction.
        val members = slot<List<TxGroupCacheEntry>>()
        coVerify {
            displayDao.upsertGroupRowsWithMemberships(capture(members), capture(groupRows), capture(removedIds))
        }
        val row = groupRows.captured.single()
        assertTrue(row.rowId.startsWith(MIXING_GROUP_ROWID_PREFIX))
        assertEquals(resolve(R.string.coinjoin_mixing_transactions), row.title)
        assertEquals(TxDisplayCacheEntry.ICON_COINJOIN, row.iconType)
        assertEquals(TxDisplayCacheEntry.FLAG_COINJOIN, row.filterFlags)
        assertEquals(3, row.transactionAmount)
        assertEquals(-746L, row.valueSatoshis)
        // …their previously-scattered individual rows are removed…
        assertEquals(setOf(displayHex(1), displayHex(2), displayHex(3)), removedIds.captured.toSet())
        // …their membership is persisted for the group-cache readers
        // (detail-on-tap, later-pass exclusion, dashj-side writers)…
        assertEquals(3, members.captured.size)
        assertTrue(
            members.captured.all {
                it.wrapperType == TxGroupCacheEntry.TYPE_COINJOIN && it.groupId == row.rowId
            }
        )
        // …and the plain internal move keeps its own individual row.
        val inserted = slot<List<TxDisplayCacheEntry>>()
        coVerify { displayDao.insertAll(capture(inserted)) }
        assertEquals(listOf(displayHex(4)), inserted.captured.map { it.rowId })
    }

    @Test
    fun postCutover_alreadyGroupedMixingTxsAreNeverRegrouped() = runTest {
        // A dashj-era rebuild (upgraded install) already grouped this tx: the
        // SDK pass must not double-count it into the group row.
        val mix = record(firstByte = 1, net = -446, context = 3, direction = 3)
        val source = FakeSource(records = MutableStateFlow(listOf(mix)))
        val displayDao = mockk<TxDisplayCacheDao>(relaxed = true)
        coEvery { displayDao.getEntriesByIds(any()) } returns emptyList()
        val groupDao = mockk<TxGroupCacheDao>(relaxed = true)
        coEvery { groupDao.getGroupsForTxIds(any()) } returns listOf(
            TxGroupCacheEntry(
                groupId = "coinjoin_2025-07-20",
                txId = displayHex(1),
                wrapperType = TxGroupCacheEntry.TYPE_COINJOIN,
                groupDate = "2025-07-20",
                sortOrder = 0
            )
        )

        val service = buildService(
            source, configWithState("CUT_OVER"), backgroundScope,
            displayDao = displayDao, groupDao = groupDao
        )
        service.start()
        runCurrent()

        coVerify(exactly = 0) { displayDao.upsertGroupRowsWithMemberships(any(), any(), any()) }
        coVerify(exactly = 0) { displayDao.insertAll(any()) }
        coVerify(exactly = 0) { groupDao.insertAll(any()) }
    }

    // ── Mixing group re-sum (members corrected after they were grouped) ──

    private fun mixingRow(groupId: String, value: Long, count: Int) = TxDisplayCacheEntry(
        rowId = groupId,
        title = "Mixing Transactions",
        valueSatoshis = value,
        iconType = TxDisplayCacheEntry.ICON_COINJOIN,
        iconBgType = TxDisplayCacheEntry.BG_SENT,
        statusText = "",
        comment = "my memo",
        transactionAmount = count,
        time = now - 3_600_000,
        hasErrors = false,
        service = null,
        exchangeRateFiatCode = "USD",
        exchangeRateFiatValue = 42L,
        contactUsername = null,
        contactDisplayName = null,
        contactAvatarUrl = null,
        contactUserId = null,
        filterFlags = TxDisplayCacheEntry.FLAG_COINJOIN
    )

    /** One `tx_group_cache` group as the fake DAO serves it. */
    private data class FakeGroup(val groupId: String, val wrapperType: String, val members: List<String>)

    /** A `tx_group_cache` fake over [groups]: keyset member pages, txid → group lookups. */
    private fun groupDaoOver(groups: List<FakeGroup>): TxGroupCacheDao {
        val dao = mockk<TxGroupCacheDao>(relaxed = true)
        coEvery { dao.getCoinJoinGroupIds() } returns
            groups.filter { it.wrapperType == TxGroupCacheEntry.TYPE_COINJOIN }.map { it.groupId }
        coEvery { dao.getGroupMemberTxIdsAfter(any(), any(), any()) } coAnswers {
            val groupId = firstArg<String>()
            val after = secondArg<String>()
            val limit = thirdArg<Int>()
            groups.firstOrNull { it.groupId == groupId }?.members.orEmpty()
                .sorted().filter { it > after }.take(limit)
        }
        coEvery { dao.countGroupMembers(any()) } coAnswers {
            groups.firstOrNull { it.groupId == firstArg<String>() }?.members.orEmpty().size
        }
        coEvery { dao.getGroupsForTxIds(any()) } coAnswers {
            val ids = firstArg<List<String>>().toSet()
            groups.flatMap { g ->
                g.members.filter { it in ids }.map { txid ->
                    TxGroupCacheEntry(g.groupId, txid, g.wrapperType, g.groupId.substringAfter('_'), 0)
                }
            }
        }
        return dao
    }

    /** [statefulDisplayDao] plus the re-sum's targeted value/count UPDATE. */
    private fun resumDisplayDao(store: MutableMap<String, TxDisplayCacheEntry>): TxDisplayCacheDao {
        val dao = statefulDisplayDao(store)
        coEvery { dao.updateGroupValueAndCount(any(), any(), any()) } coAnswers {
            val rowId = firstArg<String>()
            val row = store[rowId]
            if (row == null) {
                0
            } else {
                store[rowId] = row.copy(valueSatoshis = secondArg(), transactionAmount = thirdArg())
                1
            }
        }
        return dao
    }

    private fun memberHex(n: Int) = "%064x".format(n)

    @Test
    fun mixingResum_plan_onlyStaleCoinJoinRowsWithEveryMemberPresent() {
        val stale = mixingRow("coinjoin_2025-07-20", value = 200_002L, count = 1)
        // The born income-only net was summed at grouping time; the members
        // now net −446 over 2 grouped txs → value AND count corrected.
        val plan = requireNotNull(planMixingGroupResum(stale, memberCount = 2, presentMemberCount = 2, presentNetSumDuffs = -446L))
        assertEquals(MixingGroupResum("coinjoin_2025-07-20", -446L, 2), plan)
        // Already equal → no write.
        assertNull(planMixingGroupResum(mixingRow("coinjoin_2025-07-20", -446L, 2), 2, 2, -446L))
        // Never a non-CoinJoin group row.
        assertNull(planMixingGroupResum(stale.copy(rowId = "crowdnode"), 2, 2, -446L))
        // No member in the store → nothing to re-derive from; left as is.
        assertNull(planMixingGroupResum(stale, memberCount = 2, presentMemberCount = 0, presentNetSumDuffs = 0L))
        // A member the store does not hold has an UNKNOWN net, not a zero one:
        // a complete cached total (−300 = −100 + −200, e.g. a dashj-era group)
        // is never cut to the −100 of the one member the store holds.
        val complete = mixingRow("coinjoin_2025-07-20", value = -300L, count = 2)
        assertNull(planMixingGroupResum(complete, memberCount = 2, presentMemberCount = 1, presentNetSumDuffs = -100L))
        // Even a stale row waits for every member rather than taking a partial sum.
        assertNull(planMixingGroupResum(stale, memberCount = 2, presentMemberCount = 1, presentNetSumDuffs = -100L))
        // Once the missing member arrives the row is re-summed as usual.
        assertEquals(
            MixingGroupResum("coinjoin_2025-07-20", -250L, 2),
            planMixingGroupResum(complete, memberCount = 2, presentMemberCount = 2, presentNetSumDuffs = -250L)
        )
    }

    @Test
    fun mixingResum_fullWalkResumsStaleGroupsOnly_andConverges() = runTest {
        val stale = "coinjoin_2025-07-20"
        val correct = "coinjoin_2025-07-21"
        val partial = "coinjoin_2025-07-22"
        val big = "coinjoin_2025-07-23"
        val bigMembers = (1_000 until 2_203).map { memberHex(it) } // > 2 keyset pages
        val store = mutableMapOf(
            // Grouped while m1 still had its born +200002 net; m1 was later
            // corrected to 0 (#979 / the walker's re-net), m2 nets −446.
            stale to mixingRow(stale, value = 200_002L - 446L, count = 2),
            correct to mixingRow(correct, value = -300L, count = 1),
            // One member (m5) the SDK store does not hold: the complete cached
            // total (−100 + −200) must survive the store's partial history.
            partial to mixingRow(partial, value = -300L, count = 2),
            big to mixingRow(big, value = 0L, count = bigMembers.size),
            "crowdnode" to mixingRow("crowdnode", value = -1_000L, count = 3).copy(filterFlags = 0)
        )
        val displayDao = resumDisplayDao(store)
        val groupDao = groupDaoOver(
            listOf(
                FakeGroup(stale, TxGroupCacheEntry.TYPE_COINJOIN, listOf(memberHex(1), memberHex(2))),
                FakeGroup(correct, TxGroupCacheEntry.TYPE_COINJOIN, listOf(memberHex(3))),
                FakeGroup(partial, TxGroupCacheEntry.TYPE_COINJOIN, listOf(memberHex(4), memberHex(5))),
                FakeGroup(big, TxGroupCacheEntry.TYPE_COINJOIN, bigMembers),
                FakeGroup("crowdnode", "crowdnode", listOf(memberHex(6), memberHex(7), memberHex(8)))
            )
        )
        val source = FakeSource(records = MutableStateFlow(emptyList())).apply {
            storeNets = mapOf(
                memberHex(1) to 0L,
                memberHex(2) to -446L,
                memberHex(3) to -300L,
                memberHex(4) to -100L,
                memberHex(6) to 5L
            ) + bigMembers.associateWith { -1L }
        }

        val service = buildService(
            source, configWithState("CUT_OVER"), backgroundScope,
            displayDao = displayDao, groupDao = groupDao
        )
        service.start()
        runCurrent()
        // Nothing before the first full walk.
        coVerify(exactly = 0) { displayDao.updateGroupValueAndCount(any(), any(), any()) }

        testScheduler.advanceTimeBy(CutoverUiDataService.RECONCILE_INITIAL_DELAY_MS + 1)
        runCurrent()
        assertEquals(1, source.reconcileWalks)

        // The stale group converges to Σ current member nets.
        assertEquals(-446L, store.getValue(stale).valueSatoshis)
        assertEquals(2, store.getValue(stale).transactionAmount)
        // Its memo, rate and title are untouched.
        assertEquals("my memo", store.getValue(stale).comment)
        assertEquals(42L, store.getValue(stale).exchangeRateFiatValue)
        assertEquals("Mixing Transactions", store.getValue(stale).title)
        // A group with a member the store does not hold keeps its cached total.
        assertEquals(-300L, store.getValue(partial).valueSatoshis)
        assertEquals(2, store.getValue(partial).transactionAmount)
        coVerify(exactly = 0) { displayDao.updateGroupValueAndCount(partial, any(), any()) }
        // Multi-page group summed across every keyset page.
        assertEquals(-bigMembers.size.toLong(), store.getValue(big).valueSatoshis)
        // Correct and non-CoinJoin groups are never rewritten.
        coVerify(exactly = 0) { displayDao.updateGroupValueAndCount(correct, any(), any()) }
        coVerify(exactly = 0) { displayDao.updateGroupValueAndCount("crowdnode", any(), any()) }
        assertEquals(-1_000L, store.getValue("crowdnode").valueSatoshis)

        // The next walk finds everything equal: no write loop, and the
        // partial group is still left alone.
        testScheduler.advanceTimeBy(CutoverUiDataService.REFRESH_INTERVAL_MS + 1)
        runCurrent()
        assertEquals(2, source.reconcileWalks)
        coVerify(exactly = 1) { displayDao.updateGroupValueAndCount(stale, any(), any()) }
        coVerify(exactly = 0) { displayDao.updateGroupValueAndCount(partial, any(), any()) }
        coVerify(exactly = 1) { displayDao.updateGroupValueAndCount(big, any(), any()) }
        coVerify(exactly = 2) { displayDao.updateGroupValueAndCount(any(), any(), any()) }
        assertEquals(-300L, store.getValue(partial).valueSatoshis)

        // The missing member's record arrives: the group is re-summed from
        // its complete, current history.
        source.storeNets = source.storeNets + (memberHex(5) to -150L)
        testScheduler.advanceTimeBy(CutoverUiDataService.REFRESH_INTERVAL_MS + 1)
        runCurrent()
        assertEquals(-250L, store.getValue(partial).valueSatoshis)
        assertEquals(2, store.getValue(partial).transactionAmount)
    }

    @Test
    fun mixingResum_memberNets_leaveOutTheStoreStub() {
        val real = minedRecord(1, -100L, twoYearsAgoSec, direction = 3)
        val stub = stubRecord(2)
        // The stub is absent, like a txid the store does not hold — never a zero net.
        assertEquals(mapOf(real.txidHex to -100L), mixingMemberNets(listOf(real, stub)))
        assertTrue(mixingMemberNets(listOf(stub)).isEmpty())
    }

    @Test
    fun mixingResum_storeStubMember_keepsTheCachedTotal_untilItsRealRecordArrives() = runTest {
        val groupId = "coinjoin_2025-07-20"
        val real = minedRecord(1, -100L, twoYearsAgoSec, direction = 3)
        val stub = stubRecord(2)
        // Complete cached total, built while both members were known: −100 + −200.
        val store = mutableMapOf(groupId to mixingRow(groupId, value = -300L, count = 2))
        val displayDao = resumDisplayDao(store)
        val groupDao = groupDaoOver(
            listOf(FakeGroup(groupId, TxGroupCacheEntry.TYPE_COINJOIN, listOf(real.txidHex, stub.txidHex)))
        )
        // The store holds one real member and only a TXO-parent stub for the other.
        val source = FakeSource(records = MutableStateFlow(emptyList())).apply {
            storeRecords = listOf(real, stub)
        }
        val service = buildService(
            source, configWithState("CUT_OVER"), backgroundScope,
            displayDao = displayDao, groupDao = groupDao
        )
        service.start()
        runCurrent()

        testScheduler.advanceTimeBy(CutoverUiDataService.RECONCILE_INITIAL_DELAY_MS + 1)
        runCurrent()
        assertEquals(1, source.reconcileWalks)
        assertTrue("the re-sum read the group's members", source.recordNetsCalls > 0)
        // The stub's zero net is not the member's value: the cached total stands.
        assertEquals(-300L, store.getValue(groupId).valueSatoshis)
        assertEquals(2, store.getValue(groupId).transactionAmount)
        coVerify(exactly = 0) { displayDao.updateGroupValueAndCount(any(), any(), any()) }

        // The stub is replaced by its real transaction: the group is re-summed
        // from its complete, current history.
        source.storeRecords = listOf(real, minedRecord(2, -150L, twoYearsAgoSec, direction = 3))
        testScheduler.advanceTimeBy(CutoverUiDataService.REFRESH_INTERVAL_MS + 1)
        runCurrent()
        assertEquals(2, source.reconcileWalks)
        assertEquals(-250L, store.getValue(groupId).valueSatoshis)
        assertEquals(2, store.getValue(groupId).transactionAmount)
        coVerify(exactly = 1) { displayDao.updateGroupValueAndCount(groupId, -250L, 2) }
    }

    @Test
    fun mixingResum_storeCorrectionResumsTheHoldingGroupImmediately() = runTest {
        val groupId = "coinjoin_2025-07-20"
        val store = mutableMapOf(
            groupId to mixingRow(groupId, value = 200_002L, count = 1),
            "crowdnode" to mixingRow("crowdnode", value = -1_000L, count = 1).copy(filterFlags = 0)
        )
        val displayDao = resumDisplayDao(store)
        val groupDao = groupDaoOver(
            listOf(
                FakeGroup(groupId, TxGroupCacheEntry.TYPE_COINJOIN, listOf(memberHex(1))),
                FakeGroup("crowdnode", "crowdnode", listOf(memberHex(2)))
            )
        )
        val source = FakeSource(records = MutableStateFlow(emptyList())).apply {
            storeNets = mapOf(memberHex(1) to 0L, memberHex(2) to 7L)
        }
        val service = buildService(
            source, configWithState("CUT_OVER"), backgroundScope,
            displayDao = displayDao, groupDao = groupDao
        )
        service.start()
        runCurrent()

        // The walker persists corrections for a grouped member and a
        // non-CoinJoin one — no reconcile walk has run yet.
        source.corrected.emit(setOf(memberHex(1), memberHex(2)))
        runCurrent()
        assertEquals(0, source.reconcileWalks)
        assertEquals(0L, store.getValue(groupId).valueSatoshis)
        assertEquals(1, store.getValue(groupId).transactionAmount)
        coVerify(exactly = 0) { displayDao.updateGroupValueAndCount("crowdnode", any(), any()) }
    }

    @Test
    fun mixingResumQueue_coalescesByGroupId_andRequeuesARunningGroupOnce() = runTest {
        val queue = MixingResumQueue()
        queue.enqueue(listOf("a", "b", "a"))
        queue.enqueue(listOf("b"))
        assertEquals("a", queue.take())
        // "a" is being re-summed: corrections for it queue ONE more pass,
        // however many arrive meanwhile.
        queue.enqueue(listOf("a"))
        queue.enqueue(listOf("a"))
        assertEquals("b", queue.take())
        assertEquals("a", queue.take())
        assertNull(queue.poll())
        // take() waits for the next request.
        val next = backgroundScope.async { queue.take() }
        runCurrent()
        assertFalse(next.isCompleted)
        queue.enqueue(listOf("c"))
        runCurrent()
        assertEquals("c", next.await())
    }

    @Test
    fun mixingResum_largeGroupDoesNotHoldTxEventsBehindIt() = runTest {
        val groupId = "coinjoin_2025-07-20"
        val members = (1_000 until 2_203).map { memberHex(it) } // 3 keyset pages
        val store = mutableMapOf(groupId to mixingRow(groupId, value = 200_002L, count = members.size))
        val displayDao = resumDisplayDao(store)
        val groupDao = groupDaoOver(listOf(FakeGroup(groupId, TxGroupCacheEntry.TYPE_COINJOIN, members)))
        val events = kotlinx.coroutines.flow.MutableSharedFlow<L1TxEvent>(extraBufferCapacity = 8)
        val secondPage = CompletableDeferred<Unit>()
        val source = FakeSource(records = MutableStateFlow(emptyList())).apply {
            storeNets = members.associateWith { -1L }
            beforeRecordNets = { call -> if (call == 2) secondPage.await() }
        }
        val service = buildService(
            source, configWithState("CUT_OVER"), backgroundScope,
            displayDao = displayDao, groupDao = groupDao, txEvents = events
        )
        service.start()
        runCurrent()

        source.corrected.emit(setOf(members.first()))
        runCurrent()
        // The re-sum has read its first page and is held on the second.
        assertEquals(2, source.recordNetsCalls)
        assertEquals(200_002L, store.getValue(groupId).valueSatoshis)

        // A live transaction lands mid-group: it is rendered NOW, between the
        // group's pages, not after the whole group has been read.
        val txid = displayHex(7)
        events.emit(L1TxEvent.Detected(txid, 1_000_000L, null, contextCode = 0, directionCode = 0))
        runCurrent()
        assertEquals(1_000_000L, store.getValue(txid).valueSatoshis)
        assertEquals(2, source.recordNetsCalls)

        // The re-sum then finishes with the same result as before.
        secondPage.complete(Unit)
        runCurrent()
        assertEquals(3, source.recordNetsCalls)
        assertEquals(-members.size.toLong(), store.getValue(groupId).valueSatoshis)
        assertEquals(members.size, store.getValue(groupId).transactionAmount)
    }

    @Test
    fun mixingResum_groupGrownWhileItWasRead_isReadAgainNotOverwritten() = runTest {
        val groupId = "coinjoin_2025-07-20"
        val members = (1_000 until 2_203).mapTo(mutableListOf()) { memberHex(it) } // 3 keyset pages
        val store = mutableMapOf(groupId to mixingRow(groupId, value = 0L, count = members.size))
        val displayDao = resumDisplayDao(store)
        val groupDao = groupDaoOver(listOf(FakeGroup(groupId, TxGroupCacheEntry.TYPE_COINJOIN, members)))
        val secondPage = CompletableDeferred<Unit>()
        val source = FakeSource(records = MutableStateFlow(emptyList())).apply {
            storeNets = members.associateWith { -1L }
            beforeRecordNets = { call -> if (call == 2) secondPage.await() }
        }
        val service = buildService(
            source, configWithState("CUT_OVER"), backgroundScope,
            displayDao = displayDao, groupDao = groupDao
        )
        service.start()
        runCurrent()
        source.corrected.emit(setOf(members.first()))
        runCurrent()
        assertEquals(2, source.recordNetsCalls)

        // While the read is held, a pass groups a new round into the same day
        // (member + row extended, as syncDisplayCache does). Its txid sorts
        // before the read's cursor, so the held read never sees it.
        val newMember = memberHex(1)
        members += newMember
        source.storeNets = source.storeNets + (newMember to -500L)
        store[groupId] = store.getValue(groupId).let {
            it.copy(valueSatoshis = it.valueSatoshis - 500L, transactionAmount = it.transactionAmount + 1)
        }
        secondPage.complete(Unit)
        runCurrent()

        // The held tally (missing the new member) is NOT written; the group is
        // read again and written once, complete.
        assertEquals(6, source.recordNetsCalls)
        assertEquals(-1_203L - 500L, store.getValue(groupId).valueSatoshis)
        assertEquals(1_204, store.getValue(groupId).transactionAmount)
        coVerify(exactly = 1) { displayDao.updateGroupValueAndCount(groupId, any(), any()) }
    }

    @Test
    fun mixingResum_correctionsReportedByItsOwnReads_costAtMostOneMorePass() = runTest {
        val groupId = "coinjoin_2025-07-20"
        val members = (10_000 until 20_000).map { memberHex(it) }
        val pages = members.size / CutoverUiDataService.MIXING_RESUM_PAGE // 20
        val store = mutableMapOf(groupId to mixingRow(groupId, value = 0L, count = members.size))
        val displayDao = resumDisplayDao(store)
        val groupDao = groupDaoOver(listOf(FakeGroup(groupId, TxGroupCacheEntry.TYPE_COINJOIN, members)))
        val source = FakeSource(records = MutableStateFlow(emptyList())).apply {
            storeNets = members.associateWith { -1L }
            // Every page the re-sum reads corrects (and reports) its records.
            reportCorrectionsOnRead = true
        }
        val service = buildService(
            source, configWithState("CUT_OVER"), backgroundScope,
            displayDao = displayDao, groupDao = groupDao
        )
        service.start()
        runCurrent()

        source.corrected.emit(setOf(members.first()))
        runCurrent()

        // The 20 correction batches the first pass reports re-queue the group
        // ONCE (coalesced by group id) — one more pass, not one more full pass
        // per corrected page (20 × 20 further reads).
        assertEquals(2 * pages, source.recordNetsCalls)
        assertEquals(-members.size.toLong(), store.getValue(groupId).valueSatoshis)
        coVerify(exactly = 1) { displayDao.updateGroupValueAndCount(groupId, any(), any()) }
        // And it settles: nothing further is queued.
        testScheduler.advanceTimeBy(1_000)
        runCurrent()
        assertEquals(2 * pages, source.recordNetsCalls)
    }
}
