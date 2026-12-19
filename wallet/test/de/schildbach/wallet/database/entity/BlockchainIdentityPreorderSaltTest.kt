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

package de.schildbach.wallet.database.entity

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [29], manifest = Config.NONE)
class BlockchainIdentityPreorderSaltTest {
    private fun config() = BlockchainIdentityConfig(
        ApplicationProvider.getApplicationContext(),
        mockk(relaxed = true),
        mockk(relaxed = true)
    ).also { runBlocking { it.clear() } }

    private fun record(salt: ByteArray?, secondarySalt: ByteArray?) = BlockchainIdentityData(
        creationState = IdentityCreationState.PREORDER_REGISTERING,
        creationStateErrorMessage = null,
        username = "alice",
        usernameSecondary = "alice2",
        userId = null,
        restoring = false,
        preorderSalt = salt,
        preorderSaltSecondary = secondarySalt
    )

    @Test
    fun `both preorder salts survive a reload`() = runBlocking {
        val config = config()
        val salt = ByteArray(32) { it.toByte() }
        val secondarySalt = ByteArray(32) { (it + 100).toByte() }

        config.insert(record(salt, secondarySalt))

        val loaded = requireNotNull(config.load())
        assertArrayEquals(salt, loaded.preorderSalt)
        assertArrayEquals(secondarySalt, loaded.preorderSaltSecondary)
    }

    @Test
    fun `a cleared salt is removed from the store`() = runBlocking {
        val config = config()
        config.insert(record(ByteArray(32) { 1 }, ByteArray(32) { 2 }))

        config.insert(record(null, null))

        val loaded = requireNotNull(config.load())
        assertNull(loaded.preorderSalt)
        assertNull(loaded.preorderSaltSecondary)
    }
}
