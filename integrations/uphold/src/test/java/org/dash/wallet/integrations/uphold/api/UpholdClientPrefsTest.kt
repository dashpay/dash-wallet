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

package org.dash.wallet.integrations.uphold.api

import android.content.Context
import android.content.SharedPreferences
import org.dash.wallet.integrations.uphold.data.UpholdConstants
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock
import org.mockito.kotlin.verifyNoInteractions
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * The encrypted Uphold prefs cost a PBKDF2 key derivation, so [UpholdClient.init],
 * which runs on the main thread at startup, must not build them.
 */
class UpholdClientPrefsTest {
    private val storedPrefs = mock<SharedPreferences> {
        on { getString(UpholdClient.UPHOLD_ACCESS_TOKEN, null) } doReturn "stored-token"
    }

    @Before
    fun setUp() {
        UpholdConstants.CLIENT_ID = "test-client"
        UpholdConstants.initialize(true)
    }

    @Test
    fun `init does not open the encrypted prefs`() {
        val context = mock<Context>()

        UpholdClient.init(context, "key", null)

        verifyNoInteractions(context)
    }

    @Test
    fun `the stored token is loaded on first read and the prefs are built once`() {
        val builds = AtomicInteger()
        val client = UpholdClient("key", null) {
            builds.incrementAndGet()
            storedPrefs
        }
        assertEquals(0, builds.get())

        assertEquals("stored-token", client.accessToken)
        client.warmUpPrefs()

        assertEquals(1, builds.get())
    }

    @Test
    fun `a token set before the first load is not replaced by the stored one`() {
        val client = UpholdClient("key", null) { storedPrefs }

        client.accessToken = "new-token"

        assertEquals("new-token", client.accessToken)
    }

    @Test
    fun `a reader during the warm-up waits for it instead of building the prefs again`() {
        val builds = AtomicInteger()
        val buildEntered = CountDownLatch(1)
        val releaseBuild = CountDownLatch(1)
        val client = UpholdClient("key", null) {
            builds.incrementAndGet()
            buildEntered.countDown()
            releaseBuild.await(10, TimeUnit.SECONDS)
            storedPrefs
        }
        val readerToken = AtomicReference<String?>()
        val warmUp = Thread { client.warmUpPrefs() }
        val reader = Thread { readerToken.set(client.accessToken) }

        try {
            warmUp.start()
            buildEntered.await(10, TimeUnit.SECONDS)
            reader.start()
            // The reader parks on the prefs lock that the warm-up holds.
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
            while (reader.state != Thread.State.BLOCKED && System.nanoTime() < deadline) {
                Thread.onSpinWait()
            }
            assertEquals(Thread.State.BLOCKED, reader.state)
        } finally {
            releaseBuild.countDown()
            warmUp.join(10_000)
            reader.join(10_000)
        }

        assertEquals(1, builds.get())
        assertEquals("stored-token", readerToken.get())
    }
}
