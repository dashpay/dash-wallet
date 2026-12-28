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

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pins the wallet-owned DPNS rules to fixed values, so they keep meaning what Platform means by
 * them once the legacy `org.dashj.platform` helpers they were ported from are gone.
 */
class DpnsNamesTest {

    @Test
    fun `normalizing lowercases and folds o, i and l`() {
        val expected = mapOf(
            "Oxford" to "0xf0rd",
            "ALICE" to "a11ce",
            "lilo" to "1110",
            "brian-s21" to "br1an-s21",
            "briantest63a" to "br1antest63a",
            "0123456789" to "0123456789",
            "a-b" to "a-b",
            "" to ""
        )
        expected.forEach { (label, normalized) ->
            assertEquals(label, normalized, DpnsNames.normalizeLabel(label))
        }
    }

    @Test
    fun `normalizing an already normalized label changes nothing`() {
        listOf("0xf0rd", "a11ce", "1110", "br1an-s21").forEach {
            assertEquals(it, DpnsNames.normalizeLabel(it))
        }
    }

    @Test
    fun `a label of 3 to 19 letters, zeros, ones and hyphens is contestable`() {
        listOf("abc", "ABC", "a-b", "a11ce", "0xf0rd", "al1ce-01", "a".repeat(19)).forEach {
            assertTrue(it, DpnsNames.isUsernameContestable(it))
        }
    }

    @Test
    fun `a label outside the contested pattern is not contestable`() {
        val notContestable = listOf(
            "", // empty
            "ab", // too short
            "a".repeat(20), // too long
            "abc2", // a digit other than 0 and 1
            "brian-s21",
            "a_b", // not in the alphabet
            "abc.dash", // a full name, not a label
            "abc ", // trailing space
            "abc\n", // trailing line break
            "ábc" // non-ASCII letter
        )
        notContestable.forEach {
            assertFalse("\"$it\"", DpnsNames.isUsernameContestable(it))
        }
    }

    @Test
    fun `normalizing never changes whether a valid label is contestable`() {
        listOf("Oxford", "ALICE", "lilo", "abc", "brian-s21", "abc2", "ab", "a".repeat(20)).forEach {
            assertEquals(
                it,
                DpnsNames.isUsernameContestable(it),
                DpnsNames.isUsernameContestable(DpnsNames.normalizeLabel(it))
            )
        }
    }

    @Test
    fun `the DPNS constants match the contract`() {
        assertEquals("dash", DpnsNames.DEFAULT_PARENT_DOMAIN)
        assertEquals("dpns.domain", DpnsNames.DOMAIN_DOCUMENT)
    }
}
