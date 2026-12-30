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

package de.schildbach.wallet.data

import android.app.Application
import androidx.core.net.toUri
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Pure parse/serialize + claim-path branch-selection logic for
 * [InvitationLinkData]: the shielded (L2) variant must round-trip, the
 * legacy L1 asset-lock variant must still parse byte-for-byte, and
 * [InvitationLinkData.isShielded] must pick the right claim branch purely
 * from the link contents (`osk` present ⇒ L2, else L1).
 *
 * Robolectric supplies the real `android.net.Uri` these accessors parse.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [29], manifest = Config.NONE)
class InvitationLinkDataTest {

    private companion object {
        // 32-byte one-time Orchard spending key, lowercase hex.
        const val ONE_TIME_KEY_HEX = "0011223344556677889900aabbccddeeff00112233445566778899aabbccddee"
        const val FUNDING_HEIGHT = 123456

        /** 0.3 DASH in Platform credits — the CONTESTED exit denomination. */
        const val CONTESTED_CREDITS = 30_000_000_000L

        /** A representative L1 asset-lock invite link, built by hand (no dashj). */
        fun l1Link() = (
            "dashpay://invite" +
                "?du=alice" +
                "&assetlocktx=abc123" +
                "&pk=cP5WIf9ExampleWifKeyValue0000000000000000000000000000" +
                "&islock=deadbeef" +
                "&display-name=Alice"
            ).toUri()
    }

    // ── Shielded (L2) round-trip ──────────────────────────────────────

    @Test
    fun `shielded create then parse round-trips the one-time key and height`() {
        val data = InvitationLinkData.createShielded(
            username = "bob",
            displayName = "Bob",
            avatarUrl = "https://example.com/a.png",
            oneTimeKeyHex = ONE_TIME_KEY_HEX,
            fundingHeight = FUNDING_HEIGHT
        )

        assertTrue(InvitationLinkData.isValid(data.link))
        assertTrue(data.isShielded)
        assertEquals("bob", data.user)
        assertEquals("Bob", data.displayName)
        assertEquals("https://example.com/a.png", data.avatarUrl)
        assertEquals(ONE_TIME_KEY_HEX, data.oneTimeKey)
        assertEquals(FUNDING_HEIGHT, data.fundingHeight)
    }

    @Test
    fun `shielded link drops the L1 asset-lock params`() {
        val link = InvitationLinkData.createShielded(
            "bob", "", "", ONE_TIME_KEY_HEX, FUNDING_HEIGHT
        ).link
        assertFalse(link.queryParameterNames.contains("assetlocktx"))
        assertFalse(link.queryParameterNames.contains("pk"))
        assertFalse(link.queryParameterNames.contains("islock"))
    }

    @Test
    fun `shielded link with no funding height parses height as null but stays valid`() {
        val link = (
            "dashpay://invite?du=bob&osk=$ONE_TIME_KEY_HEX"
            ).toUri()
        val data = InvitationLinkData(link)
        assertTrue(InvitationLinkData.isValid(link))
        assertTrue(data.isShielded)
        assertNull(data.fundingHeight)
    }

    @Test
    fun `shielded link without a one-time key is invalid`() {
        val link = "dashpay://invite?du=bob&bh=10".toUri()
        assertFalse(InvitationLinkData.isValid(link))
    }

    // ── Funding amount (the invite's TIER hint) ───────────────────────
    //
    // A shielded invite has no on-chain asset lock to read its amount off,
    // so the link is the only channel for it. Without it the claim screen
    // reported EVERY shielded invite as non-contested — including ones whose
    // creator had paid the 0.3 DASH contested fee.

    @Test
    fun `shielded create round-trips the funding note value in credits`() {
        val data = InvitationLinkData.createShielded(
            username = "bob",
            displayName = "",
            avatarUrl = "",
            oneTimeKeyHex = ONE_TIME_KEY_HEX,
            fundingHeight = FUNDING_HEIGHT,
            fundingCredits = CONTESTED_CREDITS
        )
        assertTrue(InvitationLinkData.isValid(data.link))
        assertEquals(CONTESTED_CREDITS, data.shieldedFundingCredits)
    }

    @Test
    fun `a shielded link minted without the amount reads as unknown, not zero`() {
        val data = InvitationLinkData(
            "dashpay://invite?du=bob&osk=$ONE_TIME_KEY_HEX&bh=0".toUri()
        )
        assertTrue(data.isShielded)
        // Null — "we cannot tell" — never a number the UI could compare
        // against the contested fee and silently conclude "non-contested".
        assertNull(data.shieldedFundingCredits)
    }

    @Test
    fun `a null or non-positive funding amount is left out of the link`() {
        val omitted = InvitationLinkData.createShielded(
            "bob", "", "", ONE_TIME_KEY_HEX, FUNDING_HEIGHT, fundingCredits = null
        )
        assertFalse(omitted.link.queryParameterNames.contains("amt"))
        assertNull(omitted.shieldedFundingCredits)

        val zero = InvitationLinkData.createShielded(
            "bob", "", "", ONE_TIME_KEY_HEX, FUNDING_HEIGHT, fundingCredits = 0L
        )
        assertFalse(zero.link.queryParameterNames.contains("amt"))
        assertNull(zero.shieldedFundingCredits)
    }

    @Test
    fun `a garbage funding amount reads as unknown rather than throwing`() {
        val data = InvitationLinkData(
            "dashpay://invite?du=bob&osk=$ONE_TIME_KEY_HEX&amt=not-a-number".toUri()
        )
        assertNull(data.shieldedFundingCredits)
    }

    // ── L1 variant unchanged ──────────────────────────────────────────

    @Test
    fun `legacy L1 link still parses and is not shielded`() {
        val data = InvitationLinkData(l1Link())
        assertTrue(InvitationLinkData.isValid(data.link))
        assertFalse(data.isShielded)
        assertEquals("alice", data.user)
        assertEquals("abc123", data.assetLockTx)
        assertEquals("deadbeef", data.instantSendLock)
    }

    @Test
    fun `L1 link missing the instant-send lock is invalid`() {
        val link = "dashpay://invite?du=alice&assetlocktx=abc123&pk=cP5W".toUri()
        assertFalse(InvitationLinkData.isValid(link))
    }

    // ── Branch selection (claim path picks L1 vs L2 by contents) ───────

    @Test
    fun `isShielded selects L2 for osk links and L1 for asset-lock links`() {
        assertTrue(InvitationLinkData(InvitationLinkData.createShielded(
            "bob", "", "", ONE_TIME_KEY_HEX, FUNDING_HEIGHT
        ).link).isShielded)
        assertFalse(InvitationLinkData(l1Link()).isShielded)
    }

    // ── avatar-url encoding (cross-platform: iOS decodes once) ─────────

    private val avatarBase = "dashpay://invite?du=alice&assetlocktx=a0963d1b&pk=cNihCPEQ&islock=0101b1" +
        "&display-name=Test%20Wallet%20(CoinJoin)"

    @Test
    fun `single-encoded avatar url is read as is`() {
        val link = "$avatarBase&avatar-url=https%3A%2F%2Fi.imgur.com%2FJgGDEQB.jpeg".toUri()
        assertTrue(InvitationLinkData.isValid(link))
        assertEquals("https://i.imgur.com/JgGDEQB.jpeg", InvitationLinkData(link).avatarUrl)
    }

    @Test
    fun `single-encoded avatar url keeps its own percent escapes`() {
        val link = "$avatarBase&avatar-url=https%3A%2F%2Fexample.com%2Fmy%2520avatar.png".toUri()
        assertEquals("https://example.com/my%20avatar.png", InvitationLinkData(link).avatarUrl)
    }

    @Test
    fun `double-encoded avatar url from older wallets is still decoded`() {
        val link = "$avatarBase&avatar-url=https%253A%252F%252Fi.imgur.com%252FJgGDEQB.jpeg".toUri()
        assertEquals("https://i.imgur.com/JgGDEQB.jpeg", InvitationLinkData(link).avatarUrl)
    }

    @Test
    fun `missing avatar url is empty`() {
        val data = InvitationLinkData(avatarBase.toUri())
        assertEquals("", data.avatarUrl)
        assertEquals("Test Wallet (CoinJoin)", data.displayName)
    }

    // ── Logging never carries the key ─────────────────────────────────

    @Test
    fun `toString never prints the shielded one-time key`() {
        val data = InvitationLinkData.createShielded("bob", "Bob", "", ONE_TIME_KEY_HEX, FUNDING_HEIGHT)

        val text = data.toString()

        assertFalse(text, text.contains(ONE_TIME_KEY_HEX))
        assertFalse(text, text.contains("osk"))
        assertTrue(text, text.contains("shielded=true"))
    }

    @Test
    fun `toString never prints the L1 private key`() {
        val data = InvitationLinkData(l1Link())

        val text = data.toString()

        assertFalse(text, text.contains("cP5WIf9ExampleWifKeyValue"))
        assertTrue(text, text.contains("dashpay://invite"))
    }

    @Test
    fun `describeForLog keeps only scheme and host`() {
        assertEquals("dashpay://invite", InvitationLinkData.describeForLog(l1Link()))
        val wrapped = "https://dashpay.onelink.me/abc?af_dp=dashpay%3A%2F%2Finvite%3Fosk%3D$ONE_TIME_KEY_HEX".toUri()
        assertEquals("https://dashpay.onelink.me", InvitationLinkData.describeForLog(wrapped))
        // A short OneLink's path resolves to the full link.
        val short = "https://dashpay.onelink.me/tmpl/short-secret".toUri()
        assertEquals("https://dashpay.onelink.me", InvitationLinkData.describeForLog(short))
        assertEquals("null", InvitationLinkData.describeForLog(null))
    }

    @Test
    fun `toString of an opaque stored link does not throw`() {
        val data = InvitationLinkData("dashpay:opaque-osk-value".toUri())

        val text = data.toString()

        assertTrue(text, text.contains("shielded=n/a"))
        assertFalse(text, text.contains("opaque-osk-value"))
    }
}
