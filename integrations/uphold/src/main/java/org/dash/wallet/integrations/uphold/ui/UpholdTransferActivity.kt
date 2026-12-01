/*
 * Copyright 2023 Dash Core Group.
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

package org.dash.wallet.integrations.uphold.ui

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.text.SpannableString
import android.text.SpannableStringBuilder
import android.text.style.ImageSpan
import android.view.Gravity
import android.view.MenuItem
import android.widget.TextView
import androidx.activity.viewModels
import androidx.appcompat.widget.Toolbar
import androidx.core.content.res.ResourcesCompat
import androidx.lifecycle.lifecycleScope
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.launch
import org.dash.wallet.common.InteractionAwareActivity
import org.dash.wallet.common.WalletDataProvider
import org.dash.wallet.common.data.ServiceName
import org.dash.wallet.common.freshReceiveAddressStringOffMain
import org.dash.wallet.common.money.Dash
import org.dash.wallet.common.money.MoneyFormat
import org.dash.wallet.common.services.ConfirmTransactionService
import org.dash.wallet.common.services.ReceiveAddressUnavailableException
import org.dash.wallet.common.services.TransactionMetadataProvider
import org.dash.wallet.common.ui.enter_amount.EnterAmountFragment
import org.dash.wallet.common.ui.enter_amount.EnterAmountViewModel
import org.dash.wallet.common.ui.toastIfStillAttached
import org.dash.wallet.common.util.openCustomTab
import org.dash.wallet.integrations.uphold.R
import org.dash.wallet.integrations.uphold.data.RequirementsCheckResult
import org.dash.wallet.integrations.uphold.data.UpholdConstants
import org.dash.wallet.integrations.uphold.data.UpholdTransaction
import org.dash.wallet.integrations.uphold.ui.UpholdWithdrawalHelper.OnTransferListener
import java.math.BigDecimal
import javax.inject.Inject
import org.dash.wallet.common.LaunchWalletLoadWait
import org.dash.wallet.common.WalletLoadAware

@AndroidEntryPoint
class UpholdTransferActivity : InteractionAwareActivity(), WalletLoadAware {

    companion object {

        const val EXTRA_MAX_AMOUNT = "extra_max_amount"
        const val EXTRA_TITLE = "extra_title"
        const val EXTRA_MESSAGE = "extra_message"

        fun createIntent(context: Context, title: String, message: CharSequence, maxAmount: Dash): Intent {
            val intent = Intent(context, UpholdTransferActivity::class.java)
            intent.putExtra(EXTRA_TITLE, title)
            intent.putExtra(EXTRA_MESSAGE, message)
            intent.putExtra(EXTRA_MAX_AMOUNT, maxAmount.duffs)
            return intent
        }
    }

    private val enterAmountViewModel by viewModels<EnterAmountViewModel>()
    @Inject lateinit var walletDataProvider: WalletDataProvider
    @Inject lateinit var transactionMetadataProvider: TransactionMetadataProvider
    @Inject lateinit var confirmTransactionLauncher: ConfirmTransactionService
    private var balance: Dash = Dash.ZERO
    private lateinit var withdrawalDialog: UpholdWithdrawalHelper

    private val launchWalletLoadWait = LaunchWalletLoadWait()

    override fun onCreate(savedInstanceState: Bundle?) {
        // The launch's wallet load may still be running (this screen was
        // restored after the process died): it waits in place and is created
        // again once the wallet has loaded (LaunchWalletLoadWait); the amount
        // screen reads the wallet. Decided before super.onCreate.
        val waiting = launchWalletLoadWait.begin(application, savedInstanceState)
        // Null for a screen first created fresh, even when created again after its wait.
        val state = if (waiting) null else launchWalletLoadWait.stateToRestore(savedInstanceState)
        super.onCreate(state)
        if (waiting) {
            launchWalletLoadWait.hold(this)
            return
        }
        launchWalletLoadWait.restoreDeliveredIntent(this)

        setContentView(R.layout.activity_uphold_tranfser)
        balance = Dash.valueOf(intent.extras?.getLong(EXTRA_MAX_AMOUNT, 0L) ?: 0L)

        if (state == null) {
            val fragment = EnterAmountFragment.newInstanceDash()
            supportFragmentManager.beginTransaction()
                .replace(R.id.container, fragment)
                .commitNow()

            val drawableDash = ResourcesCompat.getDrawable(resources, R.drawable.ic_dash_d_black, null)
            drawableDash!!.setBounds(0, 0, 38, 38)
            val dashSymbol = ImageSpan(drawableDash, ImageSpan.ALIGN_BASELINE)
            val builder = SpannableStringBuilder()
            builder.appendLine(intent.getStringExtra(EXTRA_MESSAGE))
            builder.append("  ")
            builder.setSpan(dashSymbol, builder.length - 2, builder.length - 1, 0)
            val dashFormat = MoneyFormat().noCode().minDecimals(6).optionalDecimals()
            builder.append(dashFormat.format(balance))
            builder.append("  ")
            builder.append(getText(R.string.enter_amount_available))

            fragment.setViewDetails(
                getString(R.string.uphold_transfer),
                TextView(this).apply {
                    text = SpannableString.valueOf(builder)
                    gravity = Gravity.CENTER_VERTICAL or Gravity.CENTER_HORIZONTAL
                }
            )
        }

        val toolbar = findViewById<Toolbar>(R.id.toolbar)
        setSupportActionBar(toolbar)
        val actionBar = supportActionBar
        actionBar?.apply {
            setDisplayHomeAsUpEnabled(true)
            setDisplayShowHomeEnabled(true)
        }

        title = intent.getStringExtra(EXTRA_TITLE)

        enterAmountViewModel.setMaxAmount(balance)
        enterAmountViewModel.onContinueDashEvent.observe(this) {
            UpholdWithdrawalHelper.requirementsSatisfied(this) { result ->
                when (result) {
                    RequirementsCheckResult.Satisfied -> {
                        val dashAmount = it.first
                        showPaymentConfirmation(dashAmount)
                    }
                    RequirementsCheckResult.Resolve -> {
                        this.openCustomTab(UpholdConstants.PROFILE_URL)
                        super.turnOffAutoLogout()
                    }
                    else -> {}
                }
            }
        }
    }

    private fun showPaymentConfirmation(amount: Dash) = lifecycleScope.launch {
        // Off-main: this is reached from a Main-thread observer, and dashj's
        // freshReceiveAddress() forces a synchronous full-wallet save.
        val receiveAddress = try {
            walletDataProvider.freshReceiveAddressStringOffMain()
        } catch (ex: ReceiveAddressUnavailableException) {
            // Withdrawing from Uphold to the held dashj chain's frozen address
            // would send the funds to an already-paid address (SR-03). Abandon
            // the confirmation; the user can retry.
            //
            // An activity context cannot detach, so this never crashed — but the
            // read parks uncancellably, so without the guard a finished activity
            // still toasted over whatever the user moved on to.
            this@UpholdTransferActivity.toastIfStillAttached(
                org.dash.wallet.common.R.string.loading_error
            )
            return@launch
        }

        withdrawalDialog = UpholdWithdrawalHelper(
            BigDecimal(balance.toPlainString()),
            object : OnTransferListener {
                override fun onConfirm(transaction: UpholdTransaction) {
                    val address: String = receiveAddress
                    val amountStr = transaction.origin.base.toPlainString()

                    // if the exchange rate is not available, then show "Not Available"
                    val exchangeRate = enterAmountViewModel.selectedExchangeRate.value

                    val fee = transaction.origin.fee.toPlainString()
                    val total = transaction.origin.amount.toPlainString()
                    lifecycleScope.launch {
                        val toContinue = confirmTransactionLauncher.showTransactionDetailsPreview(
                            this@UpholdTransferActivity,
                            address,
                            amountStr,
                            exchangeRate,
                            fee,
                            total
                        )

                        if (toContinue) {
                            withdrawalDialog.commitTransaction(this@UpholdTransferActivity)
                        }
                    }
                }

                override fun onTransfer() {
                    transactionMetadataProvider.markAddressAsTransferInAsync(
                        receiveAddress,
                        ServiceName.Uphold
                    )
                    finish()
                }
            }
        )
        withdrawalDialog.transfer(
            this@UpholdTransferActivity,
            receiveAddress,
            BigDecimal(amount.toPlainString()),
            false
        )
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        launchWalletLoadWait.onSaveInstanceState(outState)
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        when (item.itemId) {
            android.R.id.home -> {
                onBackPressedDispatcher.onBackPressed()
                return true
            }
        }

        return super.onOptionsItemSelected(item)
    }
}
