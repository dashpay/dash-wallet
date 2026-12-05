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

import android.app.Application
import de.schildbach.wallet.ui.dashpay.utils.DashPayConfig
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import org.dash.wallet.common.WalletDataProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * [DashPayConfigShieldRecipientStore] on a real DataStore: the External Send's recipient and
 * in-flight mark land in one write before the lock, the lock txid and the cleared mark in one
 * after, the record survives a restart (a fresh store over the same file), a malformed entry
 * is a failed read rather than an empty record, and a wallet wipe clears it all.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [29], manifest = Config.NONE)
class DashPayConfigShieldRecipientStoreTest {

    private val wipeListeners = mutableListOf<suspend () -> Unit>()
    private val walletDataProvider = mockk<WalletDataProvider>(relaxed = true) {
        every { attachOnWalletWipedListener(any()) } answers { wipeListeners.add(firstArg()) }
    }

    // ONE config per test: DataStore allows a single active store per file.
    private lateinit var cfg: DashPayConfig

    private val recipient = ByteArray(43) { (it + 1).toByte() }
    private val own = ByteArray(43) { 7 }
    private val lockTxid = "ab".repeat(32)

    @Before
    fun setUp() = runBlocking {
        cfg = DashPayConfig(RuntimeEnvironment.getApplication(), walletDataProvider)
        cfg.clearAll()
    }

    @Test
    fun anExternalSend_isRecordedBeforeAndAfter_andSurvivesARestart() = runBlocking {
        val store = DashPayConfigShieldRecipientStore(cfg)

        store.beginExternalSend(recipient)
        val during = store.read()
        assertEquals(setOf(wireHexOf(recipient)), during.externalRecipients)
        assertTrue(during.externalSendInFlight)

        store.endExternalSend(lockTxid.uppercase())
        store.recordOwnAddress(own)

        // What a restart reads: a new store over the same DataStore, no in-memory state.
        val after = DashPayConfigShieldRecipientStore(cfg).read()
        assertEquals(setOf(wireHexOf(recipient)), after.externalRecipients)
        assertEquals(setOf(lockTxid), after.externalLockTxids)
        assertEquals(setOf(wireHexOf(own)), after.ownAddresses)
        assertFalse(after.externalSendInFlight)
        assertEquals(
            AssetLockKind.SHIELD_EXTERNAL,
            classifyShieldLock(lockTxid, recipient, 4, after)
        )
    }

    @Test
    fun aMalformedEntry_isAFailedRead_notAnEmptyRecord() = runBlocking {
        cfg.set(DashPayConfig.EXTERNAL_SHIELD_RECIPIENTS, setOf("not-hex"))
        try {
            DashPayConfigShieldRecipientStore(cfg).read()
            fail("a malformed record must not read as empty")
        } catch (e: IllegalStateException) {
            // expected
        }
    }

    @Test
    fun aWalletWipe_clearsTheRecord() = runBlocking {
        val store = DashPayConfigShieldRecipientStore(cfg)
        store.beginExternalSend(recipient)
        store.endExternalSend(lockTxid)
        store.recordOwnAddress(own)
        store.beginExternalSend(recipient)

        assertTrue("DashPayConfig registers for the wipe", wipeListeners.isNotEmpty())
        wipeListeners.forEach { it() }

        assertEquals(ShieldRecipientRecord(), store.read())
    }
}
