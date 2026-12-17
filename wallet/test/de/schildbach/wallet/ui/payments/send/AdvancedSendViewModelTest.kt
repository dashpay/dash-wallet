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

package de.schildbach.wallet.ui.payments.send

import de.schildbach.wallet.service.platform.sdk.ExternalSendService
import io.mockk.every
import de.schildbach.wallet.ui.payments.contact.ContactPayChoiceGate
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.dash.wallet.common.data.WalletUIConfig
import org.dash.wallet.common.services.analytics.AnalyticsService
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * A Send-tab scan routes on the stored Advanced mode setting, not on the view model's cached
 * initial value: after Android recreated the page behind the camera, the cache still says Basic.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class AdvancedSendViewModelTest {
    private val dispatcher = UnconfinedTestDispatcher()
    private val stored = MutableSharedFlow<Boolean>()
    private val payAny = MutableStateFlow(false)

    @Before
    fun setUp() {
        Dispatchers.setMain(dispatcher)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    private fun viewModel(): AdvancedSendViewModel {
        val service = mockk<ExternalSendService> {
            every { observeHasIdentity() } returns flowOf(false)
        }
        val walletUIConfig = mockk<WalletUIConfig> {
            every { observeAdvancedMode() } returns stored
        }
        val gate = mockk<ContactPayChoiceGate> { every { observeEnabled() } returns payAny }
        return AdvancedSendViewModel(service, walletUIConfig, mockk<AnalyticsService>(relaxed = true), gate)
    }

    @Test
    fun `a scan waits for the stored setting, not the cached Basic default`() = runTest(dispatcher) {
        val viewModel = viewModel()
        // Not read yet: the cache says Basic mode.
        assertFalse(viewModel.uiState.value.advancedMode)

        val read = async { viewModel.readAdvancedMode() }
        assertFalse(read.isCompleted)
        stored.emit(true)
        assertTrue(read.await())
    }

    @Test
    fun `send to username shows with an identity, or whenever any username can be paid`() {
        assertTrue(AdvancedSendUIState.showsSendToUsername(hasIdentity = true, payAnyUsername = false))
        assertTrue("no identity, but any username can be paid", AdvancedSendUIState.showsSendToUsername(false, true))
        assertTrue(AdvancedSendUIState.showsSendToUsername(null, true))
        assertFalse(AdvancedSendUIState.showsSendToUsername(hasIdentity = false, payAnyUsername = false))
        assertFalse("an unread identity is not one", AdvancedSendUIState.showsSendToUsername(null, false))
    }

    @Test
    fun `send to username appears when the shielded flag turns on after the first read`() = runTest(dispatcher) {
        val vm = viewModel()
        assertFalse(vm.uiState.value.showSendToUsername)

        payAny.value = true

        assertTrue(vm.uiState.value.showSendToUsername)
        assertTrue(vm.uiState.value.payAnyUsername)
    }
}
