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
import androidx.test.core.app.ApplicationProvider
import de.schildbach.wallet.database.entity.BlockchainIdentityConfig
import de.schildbach.wallet.database.entity.BlockchainIdentityData
import de.schildbach.wallet.database.entity.IdentityCreationState
import io.mockk.mockk
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * [observeOwnRegisteredIdentityId] over the real DataStore-backed [BlockchainIdentityConfig]: a
 * registered identity stays the user's identity however far its creation state is rewound, so its
 * Identity Shielded balance is never left out of a total.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [29], manifest = Config.NONE)
class ObserveOwnRegisteredIdentityIdTest {
    private val identityId = "G2HnoKSdqpTzcfd1HcU1RYk3R7Zmrc7yPYExrS3bXiDf"
    private lateinit var config: BlockchainIdentityConfig

    @Before
    fun setUp() = runBlocking {
        config = BlockchainIdentityConfig(
            ApplicationProvider.getApplicationContext(),
            mockk(relaxed = true),
            mockk(relaxed = true)
        )
        config.clear()
        assertNull(observed())
        config.insert(BlockchainIdentityData(IdentityCreationState.DONE, null, "alice", null, identityId, false))
        assertEquals(identityId, observed())
    }

    private suspend fun observed(): String? = config.observeOwnRegisteredIdentityId().first()

    @Test
    fun aRewoundCreationState_isStillTheIdentity() = runBlocking {
        IdentityCreationState.entries.forEach { state ->
            config.updateCreationState(state, "failed")
            assertEquals("$state", identityId, observed())
        }
    }

    @Test
    fun aReplacementNamesRecord_isStillTheIdentity() = runBlocking {
        // as CreateIdentityService starts one: a new record without an id
        config.insert(BlockchainIdentityData(IdentityCreationState.NONE, null, "alice2", null, null, false))
        assertEquals(identityId, observed())
    }

    @Test
    fun aRecoverysEmptyRecord_isStillTheIdentity() = runBlocking {
        // as RestoreIdentityWorker starts a recovery without requested names
        config.insert(BlockchainIdentityData(IdentityCreationState.NONE, null, null, null, null, true))
        assertEquals(identityId, observed())

        config.updateCreationState(IdentityCreationState.IDENTITY_REGISTERING, null)
        assertEquals(identityId, observed())
    }

    @Test
    fun aFirstRecoveryStoppedBeforeTheRegisteredState_isTheIdentity() = runBlocking {
        config.clear()
        // as RestoreIdentityWorker stores the identity it looked up, one step before IDENTITY_REGISTERED
        config.insert(BlockchainIdentityData(IdentityCreationState.IDENTITY_REGISTERING, null, null, null, identityId, true))
        assertEquals(identityId, observed())
    }

    @Test
    fun aClearedStore_hasNoIdentity() = runBlocking {
        config.clear()
        assertNull(observed())
    }
}
