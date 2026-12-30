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

import org.dashfoundation.dashsdk.identity.KeyPurpose
import org.dashfoundation.dashsdk.identity.KeyType
import org.dashfoundation.dashsdk.identity.SecurityLevel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.math.BigInteger

class SignRiskTest {
    private val ten = BigInteger.TEN

    private fun key(
        purpose: KeyPurpose = KeyPurpose.AUTHENTICATION,
        level: SecurityLevel = SecurityLevel.HIGH,
        bounds: KeyBounds? = null,
        budget: BigInteger? = null,
        expiresAt: Long? = null
    ) = KeyDetails(5, purpose, level, KeyType.ECDSA_SECP256K1, "", bounds, budget, expiresAt, false)

    private fun document(action: String) = SignEffect.Document(action, "domain", "", "", null, null)

    private fun token(action: String) = SignEffect.Token(action, "", "", null, null, null)

    private fun assertRisk(risk: SignRisk?, vararg effects: SignEffect) =
        effects.forEach { assertEquals(it.toString(), risk, riskOf(it)) }

    @Test
    fun `keys that can take over or spend are critical`() {
        assertRisk(SignRisk.ADDS_MASTER_KEY, SignEffect.KeyAdded(key(level = SecurityLevel.MASTER)))
        assertRisk(
            SignRisk.ADDS_UNLIMITED_KEY,
            SignEffect.KeyAdded(key(level = SecurityLevel.CRITICAL)),
            SignEffect.KeyAdded(key(KeyPurpose.TRANSFER, SecurityLevel.CRITICAL)),
            // Until it expires it can do as much as any other.
            SignEffect.KeyAdded(key(level = SecurityLevel.CRITICAL, expiresAt = 5)),
            // A budget counts no tokens, and one this high limits nothing at all.
            SignEffect.KeyAdded(key(KeyPurpose.TRANSFER, SecurityLevel.CRITICAL, budget = ten)),
            SignEffect.KeyAdded(key(level = SecurityLevel.CRITICAL, budget = BigInteger.TWO.pow(64) - BigInteger.ONE))
        )
        assertRisk(
            null,
            SignEffect.KeyAdded(key()),
            SignEffect.KeyAdded(key(level = SecurityLevel.CRITICAL, bounds = KeyBounds.Contract(""))),
            SignEffect.KeyDisabled(key(level = SecurityLevel.CRITICAL)),
            SignEffect.KeyLimits(5, key(), ten, null)
        )
        assertRisk(SignRisk.DISABLES_MASTER_KEY, SignEffect.KeyDisabled(key(level = SecurityLevel.MASTER)))
    }

    @Test
    fun `giving something away and issuing tokens are high`() {
        assertRisk(SignRisk.GIVES_AWAY, document("Transfer"))
        assertRisk(SignRisk.PUTS_UP_FOR_SALE, document("UpdatePrice"))
        assertRisk(
            SignRisk.ISSUES_TOKENS,
            token("Mint"), token("Burn"), token("Freeze"), token("Unfreeze"), token("DestroyFrozenFunds"),
            token("EmergencyAction"), token("ConfigUpdate"), token("SetPriceForDirectPurchase")
        )
        assertRisk(SignRisk.UPDATES_CONTRACT, SignEffect.Contract(false, "", emptyList()))
        assertRisk(SignRisk.SHIELDS_TO_UNKNOWN, SignEffect.Shield(ten))
        assertRisk(SignRisk.UNKNOWN_ACTION, document("New"), token("New"), SignEffect.Other("New"))
    }

    @Test
    fun `everything else gets the normal sheet`() = assertRisk(
        null,
        SignEffect.CreditTransfer(ten, OTHER_IDENTITY),
        SignEffect.Withdrawal(ten, null, false),
        SignEffect.ToAddress(ten, ""),
        document("Create"), document("Replace"), document("Delete"), document("Purchase"),
        token("Transfer"), token("DirectPurchase"), token("Claim"),
        SignEffect.Contract(true, "", emptyList()),
        SignEffect.Other("MasternodeVote")
    )

    @Test
    fun `the level is that of the worst risk`() {
        assertEquals(SignRiskLevel.NORMAL, emptyList<SignRisk>().level)
        assertEquals(SignRiskLevel.HIGH, listOf(SignRisk.ISSUES_TOKENS).level)
        assertEquals(SignRiskLevel.CRITICAL, listOf(SignRisk.ISSUES_TOKENS, SignRisk.ADDS_MASTER_KEY).level)
    }

    @Test
    fun `what a request spends is its amounts, not what it asks for or limits`() {
        fun spent(vararg effects: SignEffect) = signCost(effects.toList(), 100, 0).spent.toLong()
        val moves = arrayOf(SignEffect.CreditTransfer(ten, ""), SignEffect.ToAddress(ten, ""), SignEffect.Shield(ten))
        assertEquals(30L, spent(*moves))
        assertEquals(10L, spent(document("Purchase").copy(credits = ten)))
        assertEquals("an asking price", 0L, spent(document("UpdatePrice").copy(credits = ten)))
        assertEquals("a contested name", 10L, spent(document("Create").copy(votingCredits = ten)))
        assertEquals(10L, spent(token("DirectPurchase").copy(credits = ten)))
        assertEquals(0L, spent(SignEffect.KeyAdded(key(budget = ten))))
    }

    @Test
    fun `the fee grows with the app's increase, but not its storage`() {
        val transfer = listOf(SignEffect.CreditTransfer(ten, ""))
        val fee = signCost(transfer, 100, 0).fee
        assertEquals(fee.multiply(BigInteger.valueOf(3)).divide(BigInteger.valueOf(2)), signCost(transfer, 100, 50).fee)
        val note = listOf(document("Create"))
        assertTrue(signCost(note, 1_000, 0).fee > signCost(note, 100, 0).fee)
        assertTrue(signCost(note, 100, 100).fee < signCost(note, 100, 0).fee.multiply(BigInteger.valueOf(2)))
        val contract = listOf(SignEffect.Contract(true, "", listOf("a", "b")))
        assertTrue("0.14 DASH to register", signCost(contract, 100, 0).fee >= BigInteger.valueOf(14_000_000_000))
    }
}
