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

import org.bitcoinj.params.TestNet3Params
import org.dashfoundation.dashsdk.identity.ParsedStateTransition
import org.dashfoundation.dashsdk.identity.ParsedStateTransitionKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.math.BigInteger

/** Every transition here was built with `@dashevo/evo-sdk`, so another encoder than the wallet's reader. */
class TransitionFieldsTest {
    private val owner = "2GbdAouQuca93htg2Vd1baGfTvD5rrHYH9grazrk1s65"
    private val ownerHex = "12da8c5025bda98d7aa169fcabdc07236bc7686346f76dd1008137fc7a5a1d3e"

    private val toP2pkh = "0501${ownerHex}fc3b9aca000100011976a914${"11".repeat(20)}88ac050a0000"
    private val toP2sh = "0501${ownerHex}fc0002e630fb012c000117a914${"22".repeat(20)}87fb012c000000"
    private val toMasternodeAddress = "0501${ownerHex}fc3b9aca0001000005000000"
    private val toAddresses = "0900${ownerHex}0200${"33".repeat(20)}fc004c4b4001${"44".repeat(20)}" +
        "fd000000174876e80007000000"
    private val keyLimits = "1700${ownerHex}09fb012c01fd00000004a817c80001fd000001a2ce8bd400000000"
    private val keyExpiry = "1700${ownerHex}09040001fd000001a2ce8bd400000000"
    private val all = listOf(toP2pkh, toP2sh, toMasternodeAddress, toAddresses, keyLimits, keyExpiry)

    private fun bytes(hex: String) = hex.chunked(2).map { it.toInt(16).toByte() }.toByteArray()

    private inline fun <reified T : TransitionFields> read(hex: String): T {
        val fields = transitionFields(bytes(hex))
        assertEquals(owner, fields!!.identityId)
        return fields as T
    }

    private fun effects(hex: String, kindName: String) = describe(
        ParsedStateTransition(
            kindName, bytes(ownerHex), false, 0, false, bytes(hex), "the rest", ParsedStateTransitionKind.Other
        ),
        network = TestNet3Params.get()
    ).effects

    @Test
    fun `withdrawals say how much goes where`() {
        val p2pkh = read<TransitionFields.Withdrawal>(toP2pkh)
        assertEquals(BigInteger.valueOf(1_000_000_000), p2pkh.credits)
        assertEquals(25, p2pkh.outputScript!!.size)
        val p2sh = read<TransitionFields.Withdrawal>(toP2sh)
        assertEquals(BigInteger.valueOf(190_000), p2sh.credits)
        assertEquals("190 bytes at 1 and 300 duffs", 190L to 57_000L, p2pkh.maxCoreFee to p2sh.maxCoreFee)
        assertNull(read<TransitionFields.Withdrawal>(toMasternodeAddress).outputScript)

        val shown = effects(toP2pkh, "IdentityCreditWithdrawal").single() as SignEffect.Withdrawal
        assertEquals("yMsgnH1xKGa85n4bq2imrZbG2KgrmGttAV", shown.address)
        val registered = effects(toMasternodeAddress, "IdentityCreditWithdrawal").single() as SignEffect.Withdrawal
        assertNull(registered.address)
        assertEquals(false, registered.hasScript)
    }

    @Test
    fun `transfers to addresses list every output`() {
        val outputs = read<TransitionFields.ToAddresses>(toAddresses).outputs
        assertEquals(listOf(5_000_000L, 100_000_000_000L), outputs.map { it.credits.toLong() })
        assertEquals(listOf(false, true), outputs.map { it.isScriptHash })
        val shown = effects(toAddresses, "IdentityCreditTransferToAddresses").map { it as SignEffect.ToAddress }
        assertTrue(shown.all { it.address.startsWith("tdash1") })
        assertEquals(2, shown.map { it.address }.toSet().size)
    }

    @Test
    fun `new limits of a key tell a change from what stays`() {
        val limits = read<TransitionFields.KeyLimits>(keyLimits)
        assertEquals(300L, limits.keyId)
        assertEquals(BigInteger.valueOf(20_000_000_000), limits.budgetCredits)
        assertEquals(BigInteger.valueOf(1_798_761_600_000), limits.expiresAt)
        assertNull(read<TransitionFields.KeyLimits>(keyExpiry).budgetCredits)
        val shown = effects(keyLimits, "IdentityKeyLimitsUpdate").single() as SignEffect.KeyLimits
        assertEquals(300, shown.keyId)
        assertNull("the wallet does not know this key", shown.key)
    }

    @Test
    fun `a shield says only how much leaves, whatever follows`() {
        val shield = read<TransitionFields.Shield>("1500${ownerHex}fc3b9aca00" + "ab".repeat(500))
        assertEquals(BigInteger.valueOf(1_000_000_000), shield.credits)
    }

    @Test
    fun `the signed bytes of a request read the same`() {
        (all - keyLimits - keyExpiry).forEach { unsigned ->
            assertNotNull(transitionFields(bytes(unsigned.dropLast(4) + "0341" + "ab".repeat(65))))
        }
    }

    @Test
    fun `anything that is not exactly the known layout is not read`() {
        all.forEach { hex ->
            assertNotNull(transitionFields(bytes(hex)))
            assertNull("bytes left over", transitionFields(bytes(hex + "00")))
            for (length in 0 until hex.length step 2) {
                assertNull("cut off at ${length / 2}", transitionFields(bytes(hex.take(length))))
            }
        }
        assertNull("a later version", transitionFields(bytes(toP2pkh.replaceRange(2, 4, "02"))))
        assertNull("another kind", transitionFields(bytes(toP2pkh.replaceRange(0, 2, "06"))))
    }

    @Test
    fun `bytes that name another identity than the SDK are not shown`() {
        val other = describe(
            ParsedStateTransition(
                "IdentityCreditWithdrawal", ByteArray(32) { 5 }, false, 0, false, bytes(toP2pkh), "the rest",
                ParsedStateTransitionKind.Other
            ),
            network = TestNet3Params.get()
        )
        assertEquals(listOf(SignEffect.Other("IdentityCreditWithdrawal")), other.effects)
        assertEquals(listOf(SignRisk.UNKNOWN_ACTION), other.risks)
    }
}
