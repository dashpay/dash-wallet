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
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.verify
import org.mockito.kotlin.verifyNoInteractions
import org.mockito.kotlin.whenever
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
        on { contains(UpholdClient.UPHOLD_ACCESS_TOKEN) } doReturn true
    }
    private val rawPrefs = mock<SharedPreferences> {
        on { contains(HASHED_TOKEN_KEY) } doReturn true
    }

    private fun client(prefsFactory: () -> SharedPreferences) =
        UpholdClient("key", null, { prefsFactory() }, { rawPrefs }, { HASHED_TOKEN_KEY })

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
        val client = client {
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
        val client = client { storedPrefs }

        client.accessToken = "new-token"

        assertEquals("new-token", client.accessToken)
    }

    @Test
    fun `a reader during the warm-up waits for it instead of building the prefs again`() {
        val builds = AtomicInteger()
        val buildEntered = CountDownLatch(1)
        val releaseBuild = CountDownLatch(1)
        val client = client {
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

    @Test
    fun `the logged-in check does not build the encrypted prefs`() {
        val builds = AtomicInteger()
        val client = client {
            builds.incrementAndGet()
            storedPrefs
        }

        assertTrue(client.isAuthenticated)
        whenever(rawPrefs.contains(HASHED_TOKEN_KEY)).thenReturn(false)
        assertFalse(client.isAuthenticated)

        assertEquals(0, builds.get())
    }

    @Test
    fun `a stored token that cannot be decrypted is removed when the prefs load`() {
        val editor = mock<SharedPreferences.Editor>()
        whenever(editor.remove(UpholdClient.UPHOLD_ACCESS_TOKEN)).thenReturn(editor)
        val undecryptable = mock<SharedPreferences> {
            on { getString(UpholdClient.UPHOLD_ACCESS_TOKEN, null) } doReturn null
            on { contains(UpholdClient.UPHOLD_ACCESS_TOKEN) } doReturn true
            on { edit() } doReturn editor
        }
        val client = client { undecryptable }

        client.warmUpPrefs()

        assertNull(client.accessToken)
        verify(editor).remove(UpholdClient.UPHOLD_ACCESS_TOKEN)
        verify(editor).apply()
    }

    @Test
    fun `a decryptable stored token is kept when the prefs load`() {
        val client = client { storedPrefs }

        client.warmUpPrefs()

        verify(storedPrefs, never()).edit()
    }

    private companion object {
        const val HASHED_TOKEN_KEY = "hashed-access-token"
    }
}
