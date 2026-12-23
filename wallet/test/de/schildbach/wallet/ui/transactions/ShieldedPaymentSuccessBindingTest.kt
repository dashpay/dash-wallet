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
import android.os.Bundle
import android.view.View
import android.widget.TextView
import androidx.core.view.isVisible
import androidx.fragment.app.FragmentActivity
import de.schildbach.wallet.database.entity.TxDisplayCacheEntry
import de.schildbach.wallet.service.platform.sdk.PlatformActivityDetail
import de.schildbach.wallet.service.platform.sdk.ShieldedPaySource
import de.schildbach.wallet.ui.payments.username.ShieldedPaymentSuccess
import de.schildbach.wallet_test.R
import de.schildbach.wallet_test.databinding.ActivitySuccessfulTransactionBinding
import de.schildbach.wallet_test.databinding.TransactionResultContentBinding
import io.mockk.mockk
import org.bitcoinj.wallet.Wallet
import org.dash.wallet.common.money.MonetaryFormat
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * MO-1248: the success screen of a private payment to a username binds from the completed
 * operation alone. It has no Core transaction, so nothing may read one (the binder's
 * transaction is never set on this path).
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [29], manifest = Config.NONE)
class ShieldedPaymentSuccessBindingTest {

    class HostActivity : FragmentActivity() {
        override fun onCreate(savedInstanceState: Bundle?) {
            setTheme(R.style.LockScreenActivity_Child_Theme)
            super.onCreate(savedInstanceState)
        }
    }

    private val success = ShieldedPaymentSuccess(
        amountDuffs = 5_000_000L,
        feeDuffs = 1_235L,
        source = ShieldedPaySource.IDENTITY_SHIELDED,
        username = "bob",
        displayName = "Bob B",
        recipientIdentityId = "BobId",
        rateFiatCode = "USD",
        rateFiatValue = 3_000_000L,
        completedAtMs = 1_700_000_000_000L
    )

    private fun texts(container: android.view.ViewGroup): List<String> =
        (0 until container.childCount).mapNotNull { (container.getChildAt(it) as? TextView)?.text?.toString() }

    @Test
    fun aShieldedSuccess_bindsWithoutACoreTransaction_andShowsTheOperation() {
        val activity = Robolectric.buildActivity(HostActivity::class.java).setup().get()
        val binding = ActivitySuccessfulTransactionBinding.inflate(activity.layoutInflater)
        activity.setContentView(binding.root)
        val content = TransactionResultContentBinding.bind(binding.container)
        val binder = TransactionResultViewBinder(mockk<Wallet>(), MonetaryFormat.BTC.noCode(), content) { }

        // Before the fix this crashed: the icon was chosen from the (unset) Core transaction.
        binder.bindShieldedPaymentSuccess(success)
        binder.setTransactionIcon(R.drawable.check_animated)

        assertEquals(activity.getString(R.string.transaction_details_amount_sent), content.transactionTitle.text.toString())
        assertEquals(listOf(activity.getString(R.string.username_pay_source_identity_shielded)), texts(content.transactionInputAddressesContainer))
        assertEquals(listOf("Bob B", "bob"), texts(content.transactionOutputAddressesContainer))
        assertTrue(content.feeContainer.isVisible)
        assertTrue(content.dateContainer.isVisible)
        assertTrue(content.fiatValue.isVisible)
        assertFalse(content.openExplorerCard.isVisible)
        assertFalse(content.reportIssueCard.isVisible)
        assertEquals(View.GONE, content.openTaxCategoryCard.visibility)
        // The shield, shown at once: not a Core send's (animated, revealed later) check mark.
        assertEquals(R.drawable.ic_shielded_balance, shadowOf(content.checkIcon.drawable).createdFromResId)
        assertEquals(View.VISIBLE, content.checkIcon.visibility)
        assertFalse(content.secondaryIcon.isVisible)
    }

    @Test
    fun anOverflowingFiatValue_hidesTheFiatLine_insteadOfCrashing() {
        val activity = Robolectric.buildActivity(HostActivity::class.java).setup().get()
        val binding = ActivitySuccessfulTransactionBinding.inflate(activity.layoutInflater)
        activity.setContentView(binding.root)
        val content = TransactionResultContentBinding.bind(binding.container)
        val binder = TransactionResultViewBinder(mockk<Wallet>(), MonetaryFormat.BTC.noCode(), content) { }

        // 10,000,000 DASH at 100,000,000 USD/DASH: 10^19 fiat units (4 decimals), more than a Long holds.
        val huge = success.copy(amountDuffs = 10_000_000L * 100_000_000L, rateFiatValue = 100_000_000L * 10_000L)
        binder.bindShieldedPaymentSuccess(huge)

        assertFalse(content.fiatValue.isVisible)
        assertTrue(content.dateContainer.isVisible)
    }

    @Test
    fun theDetailSheet_hidesAnOverflowingFiatValue_andShowsOneThatFits() {
        val activity = Robolectric.buildActivity(HostActivity::class.java).setup().get()
        val binding = ActivitySuccessfulTransactionBinding.inflate(activity.layoutInflater)
        activity.setContentView(binding.root)
        val content = TransactionResultContentBinding.bind(binding.container)
        val binder = TransactionResultViewBinder(mockk<Wallet>(), MonetaryFormat.BTC.noCode(), content) { }
        fun rate(value: Long) = org.bitcoinj.utils.ExchangeRate(
            org.bitcoinj.core.Coin.COIN,
            org.bitcoinj.utils.Fiat.valueOf("USD", value)
        )
        // 10,000,000 DASH received.
        val detail = PlatformActivityDetail(
            titleRes = R.string.transaction_details_amount_received,
            iconType = TxDisplayCacheEntry.ICON_RECEIVED,
            principalDuffs = 10_000_000L * 100_000_000L,
            outgoing = false,
            signless = false,
            feeDuffs = null,
            timestampMs = 1_700_000_000_000L,
            statusRes = R.string.transaction_details_status_confirmed,
            memo = null,
            routeRes = null,
            fromBalanceRes = null,
            toBalanceRes = null
        )
        binder.bindPlatformActivityDetail(detail)

        binder.setPlatformActivityRate(rate(30L * 10_000L))
        assertTrue(content.fiatValue.isVisible)
        assertTrue(content.fiatValue.text.isNotEmpty())
        binder.setPlatformActivityRate(rate(100_000_000L * 10_000L))
        assertFalse(content.fiatValue.isVisible)
    }
}
