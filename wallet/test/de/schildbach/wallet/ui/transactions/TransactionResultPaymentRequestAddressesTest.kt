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
package de.schildbach.wallet.ui.transactions

import android.app.Application
import android.view.ContextThemeWrapper
import android.view.LayoutInflater
import android.view.View
import androidx.constraintlayout.widget.ConstraintLayout
import androidx.test.core.app.ApplicationProvider
import de.schildbach.wallet_test.R
import de.schildbach.wallet_test.databinding.TransactionResultContentBinding
import io.mockk.mockk
import org.dash.wallet.common.money.MonetaryFormat
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * A payment request's addresses on the result sheet: hidden behind the payee until the user
 * reveals them. An SDK sheet rebinds the payee on every live update.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [29], manifest = Config.NONE)
class TransactionResultPaymentRequestAddressesTest {

    private fun binderAndBinding(): Pair<TransactionResultViewBinder, TransactionResultContentBinding> {
        val context = ContextThemeWrapper(ApplicationProvider.getApplicationContext(), R.style.My_Theme)
        // The layout is a <merge>: it inflates into its host's ConstraintLayout.
        val binding = TransactionResultContentBinding.inflate(LayoutInflater.from(context), ConstraintLayout(context))
        val binder = TransactionResultViewBinder(mockk(relaxed = true), MonetaryFormat(), binding) { }
        return binder to binding
    }

    @Test
    fun `revealed addresses stay revealed when the sheet is bound again`() {
        val (binder, binding) = binderAndBinding()
        binder.setPaymentMemo("Merchant", "Example CA")
        assertEquals(View.GONE, binding.outputsContainer.visibility)

        binding.paymentMemoContainer.performClick()
        assertEquals(View.VISIBLE, binding.outputsContainer.visibility)

        binder.setPaymentMemo("Merchant", "Example CA") // a live SDK update rebinds the sheet

        assertEquals(View.VISIBLE, binding.outputsContainer.visibility)
        assertEquals(View.VISIBLE, binding.inputsContainer.visibility)

        binding.paymentMemoContainer.performClick()
        assertEquals(View.GONE, binding.outputsContainer.visibility)
    }
}
