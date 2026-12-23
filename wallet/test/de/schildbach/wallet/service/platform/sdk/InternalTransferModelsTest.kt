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

import de.schildbach.wallet.service.platform.sdk.SendBalance.CORE
import de.schildbach.wallet.service.platform.sdk.SendBalance.IDENTITY
import de.schildbach.wallet.service.platform.sdk.SendBalance.IDENTITY_SHIELDED
import de.schildbach.wallet.service.platform.sdk.SendBalance.PLATFORM
import de.schildbach.wallet.service.platform.sdk.SendBalance.SHIELDED
import org.dashfoundation.dashsdk.wallet.ShieldedSpendKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class InternalTransferModelsTest {

    @Test
    fun `the full 5x5 matrix - every pair of two different balances is supported`() {
        for (from in SendBalance.entries) {
            for (to in SendBalance.entries) {
                val expected = if (from == to) InternalTransferSupport.SAME_BALANCE else InternalTransferSupport.SUPPORTED
                assertEquals("$from → $to", expected, internalTransferSupport(from, to, true, true))
            }
        }
        assertEquals(InternalTransferSupport.SUPPORTED, internalTransferSupport(IDENTITY, SHIELDED, true, true))
    }

    @Test
    fun `shielded off disables every shielded pair, unknown identity every identity pair`() {
        assertEquals(InternalTransferSupport.SHIELDED_OFF, internalTransferSupport(CORE, SHIELDED, false, true))
        assertEquals(InternalTransferSupport.SHIELDED_OFF, internalTransferSupport(SHIELDED, IDENTITY, false, true))
        assertEquals(InternalTransferSupport.NO_IDENTITY, internalTransferSupport(CORE, IDENTITY, true, false))
        assertEquals(InternalTransferSupport.NO_IDENTITY, internalTransferSupport(IDENTITY, PLATFORM, true, false))
        assertEquals(InternalTransferSupport.SUPPORTED, internalTransferSupport(IDENTITY, CORE, false, true))
        // Identity → Shielded needs both.
        assertEquals(InternalTransferSupport.SHIELDED_OFF, internalTransferSupport(IDENTITY, SHIELDED, false, true))
        assertEquals(InternalTransferSupport.NO_IDENTITY, internalTransferSupport(IDENTITY, SHIELDED, true, false))
        // Platform → Core and Core → Platform need neither the shielded feature nor an identity.
        assertEquals(InternalTransferSupport.SUPPORTED, internalTransferSupport(CORE, PLATFORM, false, false))
        assertEquals(InternalTransferSupport.SUPPORTED, internalTransferSupport(PLATFORM, CORE, false, false))
    }

    @Test
    fun `identity is listed only for a user known to have one`() {
        assertEquals(listOf(CORE, SHIELDED, PLATFORM, IDENTITY), pickerBalances(true, advancedMode = true))
        assertEquals(listOf(CORE, SHIELDED, PLATFORM), pickerBalances(false, advancedMode = true))
        assertEquals(listOf(CORE, SHIELDED, PLATFORM), pickerBalances(null, advancedMode = true))
    }

    @Test
    fun `Basic mode lists Core and Shielded only, identity or not`() {
        for (hasIdentity in listOf(true, false, null)) {
            assertEquals(listOf(CORE, SHIELDED), pickerBalances(hasIdentity, advancedMode = false))
        }
    }

    @Test
    fun `Basic mode allows Core and the shielded balances, Advanced mode every balance`() {
        assertEquals(
            listOf(CORE, SHIELDED, IDENTITY_SHIELDED),
            SendBalance.entries.filter { balanceAllowedInMode(it, advancedMode = false) }
        )
        assertEquals(SendBalance.entries, SendBalance.entries.filter { balanceAllowedInMode(it, advancedMode = true) })
    }

    @Test
    fun `the default source is the destination's own kind when it is funded`() {
        val all = listOf(CORE, SHIELDED, PLATFORM, IDENTITY)
        for (kind in all) {
            assertEquals(kind, defaultSendSource(all, kind, ownKindFunded = true) { true })
        }
    }

    @Test
    fun `an unfunded or unknown own kind falls back to the first supported source`() {
        val all = listOf(CORE, SHIELDED, PLATFORM, IDENTITY)
        // A Shielded address with no (or an unread) Shielded balance: Core pays it.
        assertEquals(CORE, defaultSendSource(all, SHIELDED, ownKindFunded = false) { true })
        assertEquals(CORE, defaultSendSource(all, PLATFORM, ownKindFunded = false) { true })
    }

    @Test
    fun `the default source falls back to the first supported, then the first listed`() {
        val all = listOf(CORE, SHIELDED, PLATFORM, IDENTITY)
        // Platform cannot pay: the first supported in order.
        assertEquals(SHIELDED, defaultSendSource(all, PLATFORM, ownKindFunded = true) { it == SHIELDED || it == IDENTITY })
        // Not listed (Basic mode): the first supported.
        assertEquals(CORE, defaultSendSource(listOf(CORE, SHIELDED), PLATFORM, ownKindFunded = true) { true })
        // Nothing supported: the first listed.
        assertEquals(CORE, defaultSendSource(all, SHIELDED, ownKindFunded = true) { false })
    }

    @Test
    fun `swap exchanges From and To (AC3)`() {
        assertEquals(InternalTransferPair(SHIELDED, CORE), InternalTransferPair(CORE, SHIELDED).swapped())
        // The default with no shielded feature and no identity swaps to the one supported pair left.
        val swapped = defaultInternalTransferPair(false, false, advancedMode = true).swapped()
        assertEquals(InternalTransferPair(PLATFORM, CORE), swapped)
        assertEquals(InternalTransferSupport.SUPPORTED, internalTransferSupport(swapped.from, swapped.to, false, false))
    }

    @Test
    fun `picking the other side's balance swaps (AC4)`() {
        val pair = InternalTransferPair(CORE, SHIELDED)
        assertEquals(InternalTransferPair(SHIELDED, CORE), pair.withFrom(SHIELDED))
        assertEquals(InternalTransferPair(SHIELDED, CORE), pair.withTo(CORE))
        assertEquals(InternalTransferPair(PLATFORM, SHIELDED), pair.withFrom(PLATFORM))
        assertEquals(InternalTransferPair(CORE, IDENTITY), pair.withTo(IDENTITY))
        assertEquals(pair, pair.withFrom(CORE))
        assertEquals(pair, pair.withTo(SHIELDED))
    }

    @Test(expected = IllegalArgumentException::class)
    fun `From and To are never the same`() {
        InternalTransferPair(CORE, CORE)
    }

    @Test
    fun `default pair`() {
        assertEquals(InternalTransferPair(CORE, SHIELDED), defaultInternalTransferPair(true, true, advancedMode = true))
        assertEquals(InternalTransferPair(CORE, IDENTITY), defaultInternalTransferPair(false, true, advancedMode = true))
        assertEquals(InternalTransferPair(CORE, PLATFORM), defaultInternalTransferPair(false, false, advancedMode = true))
    }

    @Test
    fun `Basic mode's default pair is always Core to Shielded`() {
        for (shielded in listOf(true, false)) {
            for (identity in listOf(true, false)) {
                assertEquals(
                    InternalTransferPair(CORE, SHIELDED),
                    defaultInternalTransferPair(shielded, identity, advancedMode = false)
                )
            }
        }
    }

    @Test
    fun `shielded leg`() {
        assertTrue(hasShieldedLeg(SHIELDED, CORE))
        assertTrue(hasShieldedLeg(PLATFORM, SHIELDED))
        assertFalse(hasShieldedLeg(IDENTITY, PLATFORM))
        assertTrue(hasShieldedLeg(IDENTITY_SHIELDED, CORE))
        assertTrue(hasShieldedLeg(PLATFORM, IDENTITY_SHIELDED))
    }

    // ── Identity Shielded (MO-1269) ──────────────────────────────────────────

    @Test
    fun `Identity Shielded pairs need both the shielded feature and an identity`() {
        for (other in listOf(CORE, SHIELDED, PLATFORM, IDENTITY)) {
            for ((from, to) in listOf(IDENTITY_SHIELDED to other, other to IDENTITY_SHIELDED)) {
                assertEquals("$from → $to", InternalTransferSupport.SUPPORTED, internalTransferSupport(from, to, true, true))
                assertEquals("$from → $to", InternalTransferSupport.SHIELDED_OFF, internalTransferSupport(from, to, false, true))
                assertEquals("$from → $to", InternalTransferSupport.NO_IDENTITY, internalTransferSupport(from, to, true, false))
            }
        }
        assertEquals(
            InternalTransferSupport.SAME_BALANCE,
            internalTransferSupport(IDENTITY_SHIELDED, IDENTITY_SHIELDED, true, true)
        )
    }

    @Test
    fun `Identity Shielded is listed by the internal transfer only, for a user known to have an identity`() {
        assertEquals(
            listOf(CORE, SHIELDED, PLATFORM, IDENTITY, IDENTITY_SHIELDED),
            pickerBalances(true, advancedMode = true, includeIdentityShielded = true)
        )
        assertEquals(listOf(CORE, SHIELDED, IDENTITY_SHIELDED), pickerBalances(true, advancedMode = false, includeIdentityShielded = true))
        for (hasIdentity in listOf(false, null)) {
            assertEquals(listOf(CORE, SHIELDED, PLATFORM), pickerBalances(hasIdentity, true, includeIdentityShielded = true))
            assertEquals(listOf(CORE, SHIELDED), pickerBalances(hasIdentity, false, includeIdentityShielded = true))
        }
        // The External Send never lists it.
        assertEquals(listOf(CORE, SHIELDED, PLATFORM, IDENTITY), pickerBalances(true, advancedMode = true))
        assertEquals(listOf(CORE, SHIELDED), pickerBalances(true, advancedMode = false))
    }

    @Test
    fun `picking Identity Shielded swaps like any balance, and the default pair never opens with it`() {
        val pair = InternalTransferPair(IDENTITY_SHIELDED, SHIELDED)
        assertEquals(InternalTransferPair(SHIELDED, IDENTITY_SHIELDED), pair.swapped())
        assertEquals(InternalTransferPair(SHIELDED, IDENTITY_SHIELDED), pair.withFrom(SHIELDED))
        assertEquals(InternalTransferPair(SHIELDED, IDENTITY_SHIELDED), pair.withTo(IDENTITY_SHIELDED))
        assertEquals(InternalTransferPair(IDENTITY_SHIELDED, CORE), pair.withTo(CORE))
        assertEquals(InternalTransferPair(CORE, IDENTITY_SHIELDED), InternalTransferPair(CORE, SHIELDED).withTo(IDENTITY_SHIELDED))
        for (shielded in listOf(true, false)) {
            for (identity in listOf(true, false)) {
                for (advanced in listOf(true, false)) {
                    val default = defaultInternalTransferPair(shielded, identity, advanced)
                    assertFalse(IDENTITY_SHIELDED == default.from || IDENTITY_SHIELDED == default.to)
                }
            }
        }
    }

    @Test
    fun `Identity Shielded has the Shielded source's minimums and fee kinds`() {
        useSdkWithdrawalCoreFeeRate()
        for (to in listOf(CORE, PLATFORM, IDENTITY, SHIELDED)) {
            assertEquals("IS → $to", minimumSendAmount(SHIELDED, to), minimumSendAmount(IDENTITY_SHIELDED, to))
        }
        for (from in listOf(CORE, PLATFORM, IDENTITY, SHIELDED)) {
            assertEquals("$from → IS", minimumSendAmount(from, SHIELDED), minimumSendAmount(from, IDENTITY_SHIELDED))
        }
        assertEquals(SHIELDED, asShieldedKind(IDENTITY_SHIELDED))
        assertEquals(CORE, asShieldedKind(CORE))
        assertEquals(ShieldedFeeKind.TRANSFER, shieldedFeeKindFor(IDENTITY_SHIELDED))
    }

    @Test
    fun `out of a shielded balance the plan is of the source's account and the destination's kind of spend`() {
        assertEquals(ShieldedPaySource.SHIELDED, shieldedPaySourceOf(SHIELDED))
        assertEquals(ShieldedPaySource.IDENTITY_SHIELDED, shieldedPaySourceOf(IDENTITY_SHIELDED))
        for (from in listOf(CORE, PLATFORM, IDENTITY)) assertNull(shieldedPaySourceOf(from))
        assertEquals(
            mapOf(
                CORE to ShieldedSpendKind.Withdrawal,
                SHIELDED to ShieldedSpendKind.Transfer,
                IDENTITY_SHIELDED to ShieldedSpendKind.Transfer,
                PLATFORM to ShieldedSpendKind.Unshield,
                IDENTITY to ShieldedSpendKind.IdentityTopUp
            ),
            SendBalance.entries.associateWith(::shieldedSpendKindFor)
        )
    }
}
