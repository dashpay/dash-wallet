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
package de.schildbach.wallet.ui.send

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [isSendBlocked], the enter-amount screen's Send decision. The testnet report: a contact send
 * (balance behind the PIN) whose amount plus fee exceeded the balance left Send disabled with
 * no message — the shortfall was hidden until the PIN, yet still disabled Send.
 */
class SendBlockedDecisionTest {

    private fun blocked(
        errorShown: Boolean = false,
        paymentPlausible: Boolean = true,
        dryRunConfirmable: Boolean = true,
        shortfallHiddenBehindPin: Boolean = false,
        replaying: Boolean = false
    ) = isSendBlocked(errorShown, paymentPlausible, dryRunConfirmable, shortfallHiddenBehindPin, replaying)

    @Test
    fun aCheckedPayment_isNotBlocked() {
        assertFalse(blocked())
    }

    @Test
    fun aShortfallHiddenBehindThePin_doesNotDisableSend_soItsTapAsksForThePin() {
        assertFalse(blocked(dryRunConfirmable = false, shortfallHiddenBehindPin = true))
    }

    @Test
    fun aShownShortfall_blocks() {
        assertTrue(blocked(errorShown = true, dryRunConfirmable = false))
    }

    @Test
    fun aDryRunNotDoneYet_blocks() {
        assertTrue(blocked(dryRunConfirmable = false))
    }

    @Test
    fun aHiddenShortfall_stillBlocks_whenThePaymentIsNotPlausible_orTheChainReplays() {
        assertTrue(blocked(dryRunConfirmable = false, shortfallHiddenBehindPin = true, paymentPlausible = false))
        assertTrue(blocked(dryRunConfirmable = false, shortfallHiddenBehindPin = true, replaying = true))
    }

    // isShortfallShown: whether "Insufficient funds" waits for the PIN.

    @Test
    fun aShortfall_isShownRightAway_onAScreenThatDoesNotHideTheBalance() {
        assertTrue(isShortfallShown(balanceBehindPin = false, reachedWhileLocked = true, authorized = false))
        assertTrue(isShortfallShown(balanceBehindPin = false, reachedWhileLocked = false, authorized = false))
    }

    @Test
    fun aContactSendFromTheUnlockedApp_showsTheShortfallBeforeThePin_andSendIsBlockedWithIt() {
        val shown = isShortfallShown(balanceBehindPin = true, reachedWhileLocked = false, authorized = false)
        assertTrue(shown)
        // The message is shown, so the shortfall is not "hidden behind the PIN": Send is disabled with a reason.
        assertTrue(blocked(errorShown = shown, dryRunConfirmable = false, shortfallHiddenBehindPin = !shown))
    }

    @Test
    fun aQuickScanFromTheLockScreen_hidesTheShortfallUntilThePin() {
        val shown = isShortfallShown(balanceBehindPin = true, reachedWhileLocked = true, authorized = false)
        assertFalse(shown)
        assertFalse(blocked(errorShown = shown, dryRunConfirmable = false, shortfallHiddenBehindPin = !shown))
        assertTrue(isShortfallShown(balanceBehindPin = true, reachedWhileLocked = true, authorized = true))
    }

    // isLockedForShortfall: which lock state the shortfall gate uses.

    @Test
    fun aQuickScan_countsAsLocked_evenWhenTheSuspendedTimerReadsUnlocked() {
        assertTrue(isLockedForShortfall(quickScan = true, walletLockedNow = false))
        val shown = isShortfallShown(
            balanceBehindPin = true,
            reachedWhileLocked = isLockedForShortfall(quickScan = true, walletLockedNow = false),
            authorized = false
        )
        assertFalse(shown)
    }

    @Test
    fun anInAppSend_followsTheSessionLockState() {
        assertFalse(isLockedForShortfall(quickScan = false, walletLockedNow = false))
        assertTrue(isLockedForShortfall(quickScan = false, walletLockedNow = true))
    }

    @Test
    fun aSessionThatLocksAfterTheScreenOpened_hidesTheShortfallAgain_untilThePin() {
        // Opened unlocked: shown before the PIN.
        assertTrue(isShortfallShown(balanceBehindPin = true, reachedWhileLocked = false, authorized = false))
        // Resumed after auto-logout: the screen's lock state turns on, so the message is hidden.
        val lockedAfterResume = isLockedForShortfall(quickScan = false, walletLockedNow = true)
        assertFalse(isShortfallShown(balanceBehindPin = true, reachedWhileLocked = lockedAfterResume, authorized = false))
        assertTrue(isShortfallShown(balanceBehindPin = true, reachedWhileLocked = lockedAfterResume, authorized = true))
    }

    // isNewSessionLock: when a PIN entered on the screen stops counting.

    @Test
    fun aSessionThatLocksWhileTheScreenExists_revokesTheScreensPin() {
        assertTrue(isNewSessionLock(lockedAtLastCheck = false, lockedNow = true))
    }

    @Test
    fun aPinEnteredAfterTheLock_isNotRevokedAgain_whileTheSessionStillReadsLocked() {
        // The screen's own PIN leaves shouldLogout() true: every later read is locked, never new.
        assertFalse(isNewSessionLock(lockedAtLastCheck = true, lockedNow = true))
        // So the shortfall stays shown with that PIN.
        assertTrue(isShortfallShown(balanceBehindPin = true, reachedWhileLocked = true, authorized = true))
    }

    @Test
    fun anUnlockThroughTheLockScreen_thenAnotherLock_revokesAgain() {
        assertFalse(isNewSessionLock(lockedAtLastCheck = true, lockedNow = false))
        assertTrue(isNewSessionLock(lockedAtLastCheck = false, lockedNow = true))
    }

    @Test
    fun anUnlockedSession_neverRevokes() {
        assertFalse(isNewSessionLock(lockedAtLastCheck = false, lockedNow = false))
    }
}
