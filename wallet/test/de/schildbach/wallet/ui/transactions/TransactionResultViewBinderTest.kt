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
import android.widget.TextView
import androidx.constraintlayout.widget.ConstraintLayout
import androidx.fragment.app.FragmentActivity
import de.schildbach.wallet.database.entity.DashPayProfile
import de.schildbach.wallet.service.platform.sdk.L1TxUiDirection
import de.schildbach.wallet.service.platform.sdk.L1TxUiStatus
import de.schildbach.wallet.service.platform.sdk.SdkTxDetail
import de.schildbach.wallet_test.R
import de.schildbach.wallet_test.databinding.TransactionResultContentBinding
import io.mockk.mockk
import org.bitcoinj.core.Address
import org.bitcoinj.core.Coin
import org.bitcoinj.core.Context
import org.bitcoinj.core.Transaction
import org.bitcoinj.core.TransactionConfidence.ConfidenceType
import org.bitcoinj.params.TestNet3Params
import org.bitcoinj.script.ScriptBuilder
import org.bitcoinj.wallet.Wallet
import org.dash.wallet.common.money.MonetaryFormat
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * [TransactionResultViewBinder] is bound a second time on the SAME instance once a
 * withheld OUTGOING recipient's TXO mirror resolves ([TransactionDetailsDialogFragment] /
 * [TransactionResultActivity] re-observe [SdkTxDetail] and call [bindSdkDetail]
 * again). None of [setInputs]/[setOutputs]/[setStringInputs]/[setStringOutputs]
 * cleared their row container first, so every refresh appended a second,
 * duplicate set of address rows under the first.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [29])
class TransactionResultViewBinderTest {

    private val txId = "ab".repeat(32)

    private fun withheldDetail() = SdkTxDetail(
        txIdDisplayHex = txId,
        netAmountDuffs = -70_247L,
        feeDuffs = 247L,
        timestampMs = 1_770_000_000_000L,
        status = L1TxUiStatus.IN_BLOCK,
        direction = L1TxUiDirection.OUTGOING,
        inputAddresses = listOf("ySenderAddressForDW1659TestXXXXX"),
        outputAddresses = emptyList(),
        hasOpReturn = false,
        recipientsPendingMirror = true
    )

    private fun resolvedDetail() = withheldDetail().copy(
        outputAddresses = listOf("yRecipientAddressForDW1659TestXX"),
        recipientsPendingMirror = false
    )

    private fun newBinder(): Pair<TransactionResultViewBinder, TransactionResultContentBinding> {
        val activity = Robolectric.buildActivity(FragmentActivity::class.java).setup().get()
        val parent = ConstraintLayout(activity)
        val contentBinding = TransactionResultContentBinding.inflate(activity.layoutInflater, parent)
        val binder = TransactionResultViewBinder(
            mockk<Wallet>(relaxed = true),
            MonetaryFormat().noCode(),
            contentBinding
        ) { }
        return binder to contentBinding
    }

    @Test
    fun `a second bindSdkDetail does not duplicate address rows`() {
        val (binder, contentBinding) = newBinder()

        binder.bindSdkDetail(withheldDetail())
        assertEquals(1, contentBinding.transactionInputAddressesContainer.childCount)
        assertEquals(0, contentBinding.transactionOutputAddressesContainer.childCount)

        // The mirror write lands: the sheet rebinds the SAME instance with
        // the now-resolved detail, as the ViewModel's refresh does.
        binder.bindSdkDetail(resolvedDetail())

        assertEquals(1, contentBinding.transactionInputAddressesContainer.childCount)
        assertEquals(1, contentBinding.transactionOutputAddressesContainer.childCount)
        val outputRow = contentBinding.transactionOutputAddressesContainer.getChildAt(0) as TextView
        assertEquals("yRecipientAddressForDW1659TestXX", outputRow.text.toString())

        // A third bind (e.g. a later unrelated TXO change) must still not pile up rows.
        binder.bindSdkDetail(resolvedDetail())
        assertEquals(1, contentBinding.transactionInputAddressesContainer.childCount)
        assertEquals(1, contentBinding.transactionOutputAddressesContainer.childCount)
    }

    @Test
    fun `a second bindSdkDetail does not duplicate the OP_RETURN row`() {
        val (binder, contentBinding) = newBinder()

        binder.bindSdkDetail(withheldDetail().copy(hasOpReturn = true))
        assertEquals(1, contentBinding.transactionOutputOpReturnsContainer.childCount)

        binder.bindSdkDetail(resolvedDetail().copy(hasOpReturn = true))
        assertEquals(1, contentBinding.transactionOutputOpReturnsContainer.childCount)
    }

    /**
     * [bindSdkDetail] has the same unconditional title write as [bind]'s
     * [TransactionResultViewBinder.setTransactionDirection], and it is the
     * function [TransactionDetailsDialogFragment] re-invokes on every SDK-only-transaction mirror refresh.
     */
    @Test
    fun `a second bindSdkDetail does not lose a gift-card title`() {
        val (binder, contentBinding) = newBinder()
        val giftCardTitle = "DashDirect gift card"

        binder.bindSdkDetail(withheldDetail())
        binder.setCustomTitle(giftCardTitle)
        assertEquals(giftCardTitle, contentBinding.transactionTitle.text.toString())

        binder.bindSdkDetail(resolvedDetail())
        assertEquals(giftCardTitle, contentBinding.transactionTitle.text.toString())
    }

    @Test
    fun `a refund title survives a rebind, and taking it back restores the plain title`() {
        val (binder, contentBinding) = newBinder()
        val title = contentBinding.transactionTitle
        binder.bindSdkDetail(withheldDetail())
        val plain = title.text.toString()
        val plainColor = title.currentTextColor

        binder.setRefundTitle("Refund · Acme")
        binder.bindSdkDetail(resolvedDetail())
        assertEquals("Refund · Acme", title.text.toString())

        binder.setRefundTitle(null)
        assertEquals(plain, title.text.toString())
        assertEquals(plainColor, title.currentTextColor)
    }

    @Test
    fun `a transaction that is no refund keeps its gift-card title`() {
        val (binder, contentBinding) = newBinder()
        binder.bindSdkDetail(withheldDetail())
        binder.setCustomTitle("Gift card")
        binder.setRefundTitle(null)
        assertEquals("Gift card", contentBinding.transactionTitle.text.toString())
    }

    /** A transaction the dashj wallet serves, failed ([ConfidenceType.DEAD]) or not. */
    private fun dashjTransaction(confidence: ConfidenceType): Transaction {
        Context.propagate(Context(TestNet3Params.get()))
        return Transaction(TestNet3Params.get()).also { it.confidence.confidenceType = confidence }
    }

    @Test
    fun `a failed transaction keeps its failure title when a refund or gift card title arrives`() {
        val (binder, contentBinding) = newBinder()
        val title = contentBinding.transactionTitle
        binder.bind(dashjTransaction(ConfidenceType.DEAD), null)
        val failed = title.context.getString(R.string.transaction_failed_details)
        assertEquals(failed, title.text.toString())

        binder.setRefundTitle("Refund · Acme")
        assertEquals(failed, title.text.toString())
        binder.setCustomTitle("Gift card")
        assertEquals(failed, title.text.toString())
        binder.setRefundTitle(null)
        assertEquals(failed, title.text.toString())
    }

    @Test
    fun `a title held back by a failure is shown once the transaction no longer fails`() {
        val (binder, contentBinding) = newBinder()
        binder.bind(dashjTransaction(ConfidenceType.DEAD), null)
        binder.setRefundTitle("Refund · Acme")

        binder.bind(dashjTransaction(ConfidenceType.PENDING), null)

        assertEquals("Refund · Acme", contentBinding.transactionTitle.text.toString())
    }
}
