/*
 * Copyright 2019 Dash Core Group.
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

import android.annotation.SuppressLint
import android.graphics.Bitmap
import android.graphics.drawable.Animatable
import android.text.format.DateUtils
import android.view.LayoutInflater
import android.view.View
import android.widget.TextView
import androidx.annotation.DrawableRes
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.ui.platform.ViewCompositionStrategy
import androidx.compose.ui.unit.dp
import androidx.constraintlayout.widget.ConstraintLayout
import androidx.core.content.ContextCompat
import androidx.core.view.isVisible
import coil.load
import coil.transform.RoundedCornersTransformation
import org.dash.wallet.common.ui.components.MerchantNameIcon
import de.schildbach.wallet.Constants
import de.schildbach.wallet.database.entity.DashPayProfile
import de.schildbach.wallet.service.platform.sdk.AssetLockKind
import de.schildbach.wallet.database.entity.TxDisplayCacheEntry
import de.schildbach.wallet.service.platform.sdk.L1TxUiStatus
import de.schildbach.wallet.service.platform.sdk.PlatformActivityDetail
import de.schildbach.wallet.service.platform.sdk.platformActivityTypeText
import de.schildbach.wallet.service.platform.sdk.shortenForDetail
import de.schildbach.wallet_test.databinding.TransactionDetailInfoRowBinding
import org.dash.wallet.common.util.copy
import de.schildbach.wallet.service.platform.sdk.SdkTxDetail
import de.schildbach.wallet.service.platform.sdk.assetLockTitleRes
import de.schildbach.wallet.service.platform.sdk.shieldSendSheet
import de.schildbach.wallet.ui.DashPayUserActivity
import de.schildbach.wallet.ui.payments.username.ShieldedPaymentSuccess
import de.schildbach.wallet.ui.payments.username.recipientLabelOf
import de.schildbach.wallet.ui.payments.username.shieldedPaySourceNameRes
import de.schildbach.wallet_test.R
import de.schildbach.wallet_test.databinding.TransactionResultContentBinding
import org.bitcoinj.core.Address
import org.bitcoinj.core.Coin
import org.bitcoinj.core.Transaction
import org.bitcoinj.core.TransactionConfidence
import org.dash.wallet.common.money.MonetaryFormat
import org.bitcoinj.wallet.Wallet
import org.dash.wallet.common.data.ServiceName
import org.dash.wallet.common.data.TaxCategory
import org.dash.wallet.common.data.entity.TransactionMetadata
import de.schildbach.wallet.transactions.TransactionUtils
import de.schildbach.wallet.transactions.TransactionUtils.allOutputAddresses
import de.schildbach.wallet.transactions.TransactionUtils.isEntirelySelf
import org.dash.wallet.common.util.currencySymbol
import org.dash.wallet.common.util.makeLinks
import de.schildbach.wallet.util.format
import de.schildbach.wallet.util.setAmount
import de.schildbach.wallet.util.setFiatAmount
import de.schildbach.wallet.util.toDashjFiat
import de.schildbach.wallet.util.toDashjCoin
import de.schildbach.wallet.util.toNeutralCoin
import de.schildbach.wallet.util.toNeutralFiat
import de.schildbach.wallet.util.toTxId
import de.schildbach.wallet.util.toSha256Hash

/**
 * @author Samuel Barbosa
 */
class TransactionResultViewBinder(
    private val wallet: Wallet,
    private val dashFormat: MonetaryFormat,
    private val binding: TransactionResultContentBinding,
    private val openProfile: (DashPayProfile) -> Unit
): TransactionConfidence.Listener {
    private val iconSize = binding.root.context.resources.getDimensionPixelSize(R.dimen.transaction_details_icon_size)
    private val context by lazy { binding.root.context }
    private val resourceMapper = TxResourceMapper()
    private val taxCategoryNames = mapOf(
        TaxCategory.Income to R.string.tax_category_income,
        TaxCategory.Expense to R.string.tax_category_expense,
        TaxCategory.TransferIn to R.string.tax_category_transfer_in,
        TaxCategory.TransferOut to R.string.tax_category_transfer_out
    )
    private var onRescanTriggered: (() -> Unit)? = null

    private lateinit var transaction: Transaction
    private var sdkDetail: SdkTxDetail? = null

    /** Non-null after [bindPlatformActivityDetail]: a shielded-pool entry with no Core tx. */
    private var platformDetail: PlatformActivityDetail? = null

    /** Non-null after [bindShieldedPaymentSuccess]: a private payment to a username, no Core tx. */
    private var shieldedSuccess: ShieldedPaymentSuccess? = null

    /** The fiat rate of the shielded-activity row ([setPlatformActivityRate]); null = none recorded. */
    private var platformRate: org.bitcoinj.utils.ExchangeRate? = null

    private var isError = false
    private var iconBitmap: Bitmap? = null
    @DrawableRes
    private var iconRes: Int? = null
    private var customTitle: String? = null
    private var merchantName: String? = null
    private var dashPayProfile: DashPayProfile? = null

    /** Pending delayed reveal of the animated checkIcon; cancelled when the icon state changes. */
    private var pendingIconReveal: Runnable? = null

    /** Icon size expressed in dp, for the generated Compose fallback icon. */
    private val iconSizeDp = (iconSize / context.resources.displayMetrics.density).dp

    init {
        binding.iconCompose.setViewCompositionStrategy(
            ViewCompositionStrategy.DisposeOnViewTreeLifecycleDestroyed
        )
    }
    // Address List
    private var inputAddresses: List<Address> = listOf()
    private var outputAddresses: List<Address> = listOf()
    private var outputAssetLocks = listOf<String>()
    /** Non-null after [bindSdkDetail] of a Platform-funding asset lock. */
    private var sdkAssetLockKind: AssetLockKind? = null
    /** The last (error, completed) [setSdkTopUpState] showed, re-applied by a rebind. */
    private var sdkTopUpState: Pair<Boolean, Boolean>? = null

    fun bind(
        tx: Transaction,
        profile: DashPayProfile?,
        payeeName: String? = null,
        payeeSecuredBy: String? = null
    ) {
        this.transaction = tx
        this.dashPayProfile = profile
        val value = tx.getValue(wallet)
        val isSent = value.signum() < 0

        setPaymentMemo(payeeName, payeeSecuredBy)

        updateStatus()

        if (isSent) {
            inputAddresses = TransactionUtils.getFromAddressOfSent(tx)
            outputAddresses = if (tx.isEntirelySelf(wallet)) {
                binding.inputAddressesLabel.setText(R.string.transaction_details_moved_from)
                binding.outputAddressesLabel.setText(R.string.transaction_details_moved_internally_to)
                tx.allOutputAddresses
            } else {
                binding.outputAddressesLabel.setText(R.string.transaction_details_sent_to)
                TransactionUtils.getToAddressOfSent(tx, wallet)
            }
            outputAssetLocks = TransactionUtils.getOpReturnsOfSent(tx, wallet)
        } else {
            inputAddresses = arrayListOf()
            outputAddresses = TransactionUtils.getToAddressOfReceived(tx, wallet)
            outputAssetLocks = TransactionUtils.getOpReturnsOfSent(tx, wallet)
            binding.outputAddressesLabel.setText(R.string.transaction_details_received_at)
        }

        val inflater = LayoutInflater.from(context)
        binding.dashAmount.setFormat(dashFormat)

        if (profile != null && !transaction.isEntirelySelf(wallet)) {
            binding.outputsContainer.isVisible = true

            val userNameView = inflater.inflate(R.layout.transaction_result_address_row,
                binding.outputsContainer, false) as TextView
            userNameView.text = profile.username

            if (isSent) {
                setInputs(inputAddresses, inflater)
                binding.outputsContainer.addView(userNameView)
                binding.outputsContainer.setOnClickListener { openProfile(profile) }
            } else {
                binding.inputsContainer.addView(userNameView)
                binding.inputsContainer.setOnClickListener { openProfile(profile) }
                setOutputs(outputAddresses, outputAssetLocks, inflater)
            }

            if (profile.displayName.isNotEmpty()) {
                val displayNameView = inflater.inflate(R.layout.transaction_result_address_row,
                    binding.outputsContainer, false) as TextView
                displayNameView.text = profile.displayName
                (userNameView.layoutParams as ConstraintLayout.LayoutParams).apply {
                    topToBottom = displayNameView.id
                }
                userNameView.setTextColor(context.getColor(R.color.content_secondary))

                if (isSent) {
                    binding.outputsContainer.addView(displayNameView)
                } else {
                    binding.inputsContainer.addView(displayNameView)
                }
            }

            binding.checkIcon.setOnClickListener { openProfile(profile) }
        } else {
            setInputs(inputAddresses, inflater)
            setOutputs(outputAddresses, outputAssetLocks, inflater)
            setReturns(
                tx.versionShort,
                tx.type,
                outputAddresses,
                outputAssetLocks,
                inflater,
                error = false,
                completed = true
            )
        }

        // For displaying purposes only
        if (value.isNegative) {
            binding.dashAmount.setAmount(value.negate())
        } else {
            binding.dashAmount.setAmount(value)
        }

        val fee = tx.fee
        if (isFeeAvailable(fee)) {
            binding.transactionFee.setFormat(dashFormat)
            binding.transactionFee.setAmount(fee)
        }

        binding.transactionDateAndTime.text = DateUtils.formatDateTime(
            context,
            tx.updateTime.time,
            DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_SHOW_TIME
        )

        val exchangeRate = tx.exchangeRate
        if (exchangeRate != null) {
            // False when the value overflows a Long of fiat units: no fiat line, never a crash.
            val shown = binding.fiatValue.setFiatAmount(
                value,
                exchangeRate,
                Constants.LOCAL_FORMAT,
                exchangeRate.fiat?.toNeutralFiat()?.currencySymbol
            )
            if (!shown) binding.fiatValue.isVisible = false
        } else {
            binding.fiatValue.isVisible = false
        }
        // The addresses drawn above set their own visibility: a payment request keeps them as
        // the user left them.
        applyPaymentAddressVisibility()
    }

    /**
     * A payment request's payee and who verified it, shown in place of the addresses (tapping
     * it shows them). Nothing changes when [payeeName] is null.
     */
    /**
     * Whether the user has revealed a payment request's addresses ([setPaymentMemo]): an SDK
     * sheet rebinds on every live update, and the reveal survives it.
     */
    private var paymentAddressesShown = false

    /** Whether this sheet shows a payment request's payee ([setPaymentMemo]) over its addresses. */
    private var paymentRequestShown = false

    fun setPaymentMemo(payeeName: String?, payeeSecuredBy: String?) {
        if (payeeName == null) return
        paymentRequestShown = true
        binding.paymentMemo.text = payeeName
        binding.paymentMemoContainer.visibility = View.VISIBLE
        binding.payeeSecuredBy.text = payeeSecuredBy
        // No issuer: an unsecured request, so no padlock and no dangling "Secured by".
        binding.payeeVerifiedByContainer.isVisible = !payeeSecuredBy.isNullOrBlank()
        applyPaymentAddressVisibility()
        binding.paymentMemoContainer.setOnClickListener {
            paymentAddressesShown = !paymentAddressesShown
            applyPaymentAddressVisibility()
        }
    }

    /**
     * A payment request's addresses as the user left them, revealed or not. Applied again after
     * anything that draws the addresses, which sets their visibility from their content.
     */
    private fun applyPaymentAddressVisibility() {
        if (!paymentRequestShown) return
        binding.outputsContainer.isVisible = paymentAddressesShown
        binding.inputsContainer.isVisible = paymentAddressesShown
    }

    /**
     * Bind a transaction served from the SDK store (via the `transaction_decode` binding).
     * Renders only honestly-derivable fields: direction/title, net amount, its fiat value at
     * [exchangeRate] (the rate the transaction's display row records; hidden without one), fee
     * (when the SDK recorded it or Σin−Σout was computable), date, addresses and OP_RETURN
     * presence, and the DashPay [profile] in place of the counterparty's addresses, as [bind]
     * shows it. dashj-only affordances (confidence/peer state, error states) stay absent — no
     * fabrication.
     *
     * Safe to call again with a newer detail, rate or contact: the sheet is rebuilt in place,
     * keeping a custom title and the last Platform-credits state ([setSdkTopUpState]).
     */
    fun bindSdkDetail(
        detail: SdkTxDetail,
        profile: DashPayProfile? = null,
        exchangeRate: org.bitcoinj.utils.ExchangeRate? = null
    ) {
        val previous = sdkDetail
        // Only a change the icon shows redraws it: redrawing restarts an animated icon.
        val iconChanged = previous == null || previous.isSent != detail.isSent ||
            previous.isInternal != detail.isInternal || dashPayProfile != profile
        this.sdkDetail = detail
        this.dashPayProfile = profile
        val isSent = detail.isSent

        // A Core → Shielded payment to an address not provably the wallet's own
        // (dashwallet-ios parity): "Amount locked" — the lock, the shielded pool fee
        // included, not what the recipient received — and the recipient as To.
        val shieldSend = detail.shieldSendSheet()
        val title = if (isSent) {
            // A Platform-funding asset lock (upgrade / top-up / invite) surfaces
            // its "…Fee" title instead of the generic "Amount Sent".
            sdkAssetLockKind = detail.assetLockKind
            if (shieldSend != null) {
                context.getText(shieldSend.headingRes)
            } else {
                detail.assetLockKind
                    ?.let { context.getText(assetLockTitleRes(it)) }
                    ?: context.getText(R.string.transaction_details_amount_sent)
            }
        } else {
            context.getText(R.string.transaction_details_amount_received)
        }
        val amountDuffs = shieldSend?.amountDuffs ?: kotlin.math.abs(detail.netAmountDuffs)
        bindHeader(
            outgoing = isSent,
            title = title,
            amountDuffs = amountDuffs,
            feeDuffs = detail.feeDuffs,
            timestampMs = detail.timestampMs,
            refreshIcon = iconChanged
        )
        customTitle?.let { setCustomTitle(it) }
        if (exchangeRate != null && amountDuffs != 0L) {
            bindFiatValue(amountDuffs, exchangeRate)
        }

        binding.transactionInputAddressesContainer.removeAllViews()
        binding.transactionOutputAddressesContainer.removeAllViews()
        binding.transactionOutputOpReturnsContainer.removeAllViews()
        binding.inputsContainer.setOnClickListener(null)
        binding.outputsContainer.setOnClickListener(null)
        binding.checkIcon.setOnClickListener(null)

        val inflater = LayoutInflater.from(context)
        val shieldRecipient = shieldSend?.toAddress
        if (profile != null && !detail.isInternal && shieldRecipient == null) {
            bindSdkContact(profile, isSent, detail, inflater)
        } else {
            bindSdkAddresses(detail, isSent, shieldRecipient, inflater)
        }
        sdkTopUpState?.let { (error, completed) -> setSdkTopUpState(error, completed) }
        applyPaymentAddressVisibility()
    }

    private fun bindSdkAddresses(
        detail: SdkTxDetail,
        isSent: Boolean,
        shieldRecipient: String?,
        inflater: LayoutInflater
    ) {
        when {
            detail.isInternal -> {
                binding.inputAddressesLabel.setText(R.string.transaction_details_moved_from)
                binding.outputAddressesLabel.setText(R.string.transaction_details_moved_internally_to)
            }
            shieldRecipient != null -> binding.outputAddressesLabel.setText(R.string.external_send_to)
            isSent -> binding.outputAddressesLabel.setText(R.string.transaction_details_sent_to)
            else -> binding.outputAddressesLabel.setText(R.string.transaction_details_received_at)
        }
        setStringInputs(detail.inputAddresses, inflater)
        if (shieldRecipient != null) {
            // The full recipient address: the lock's own Core outputs pay no one.
            setStringOutputs(listOf(shieldRecipient), false, inflater)
        } else {
            setStringOutputs(detail.outputAddresses, detail.hasOpReturn, inflater)
        }
    }

    /**
     * The contact in place of the counterparty's addresses, as [bind] shows it: the recipient of
     * a send, the sender of a receive, with the wallet's own side as addresses. Tapping the
     * contact or the avatar opens the profile.
     */
    private fun bindSdkContact(
        profile: DashPayProfile,
        isSent: Boolean,
        detail: SdkTxDetail,
        inflater: LayoutInflater
    ) {
        val names = listOfNotNull(profile.displayName.takeIf { it.isNotEmpty() }, profile.username)
        if (isSent) {
            binding.inputAddressesLabel.setText(R.string.transaction_details_sent_from)
            binding.outputAddressesLabel.setText(R.string.transaction_details_sent_to)
            setStringInputs(detail.inputAddresses, inflater)
            setStringOutputs(names, detail.hasOpReturn, inflater)
            binding.outputsContainer.setOnClickListener { openProfile(profile) }
        } else {
            binding.inputAddressesLabel.setText(R.string.transaction_details_sent_from)
            binding.outputAddressesLabel.setText(R.string.transaction_details_received_at)
            setStringInputs(names, inflater)
            setStringOutputs(detail.outputAddresses, detail.hasOpReturn, inflater)
            binding.inputsContainer.setOnClickListener { openProfile(profile) }
        }
        if (profile.displayName.isNotEmpty()) {
            // The display name leads; the username under it is secondary, as in [bind].
            val container = if (isSent) binding.transactionOutputAddressesContainer else binding.transactionInputAddressesContainer
            (container.getChildAt(1) as? TextView)?.setTextColor(context.getColor(R.color.content_secondary))
        }
        binding.checkIcon.setOnClickListener { openProfile(profile) }
    }

    /**
     * Bind a shielded-pool activity entry (no Core transaction) — dashwallet-ios
     * `ShieldedActivityDetailsView` parity: kind title, the principal (signless for
     * an internal move), its fiat value at the row's stored rate
     * ([setPlatformActivityRate]; hidden while it has none), then Type (memo or
     * route), From / To (a copyable To address for a counterparty), a copyable
     * Address (own destination), Status, Block, Network fee (only when known and
     * positive), a copyable Identity ID, Date ("Date unknown" for a restored entry)
     * and, for a restored ShieldedSpend, the restore note. Copyable rows show the
     * first and last eight characters and copy the full value. Everything
     * txid-keyed — block explorer, tax category, private memo, report issue — is
     * hidden.
     */
    fun bindPlatformActivityDetail(detail: PlatformActivityDetail) {
        this.platformDetail = detail

        bindHeader(
            outgoing = detail.outgoing,
            title = context.getText(detail.titleRes),
            amountDuffs = detail.principalDuffs,
            feeDuffs = detail.feeDuffs,
            timestampMs = detail.timestampMs,
            signless = detail.signless
        )
        bindPlatformActivityFiat()

        // An undated (restored / scan-derived) entry says so rather than hiding the date.
        if (detail.timestampMs <= 0) {
            binding.dateContainer.isVisible = true
            binding.transactionDateAndTime.setText(R.string.transaction_date_unknown)
        }

        val inflater = LayoutInflater.from(context)
        binding.platformRowsTop.removeAllViews()
        binding.platformRowsMiddle.removeAllViews()
        binding.platformRowsBottom.removeAllViews()

        addPlatformInfoRow(binding.platformRowsTop, R.string.type, platformActivityTypeText(detail, context::getString), inflater)

        // From / To: balance names, except a counterparty address, which is a copyable To.
        binding.transactionInputAddressesContainer.removeAllViews()
        binding.transactionOutputAddressesContainer.removeAllViews()
        binding.transactionOutputOpReturnsContainer.removeAllViews()
        binding.inputAddressesLabel.setText(R.string.external_send_from)
        binding.outputAddressesLabel.setText(R.string.external_send_to)
        setStringInputs(listOfNotNull(detail.fromBalanceRes?.let(context::getString)), inflater)
        // A private payment to a username names its recipient in To; its address keeps a row.
        val toRows = platformToRowsOf(detail, context::getString)
        setStringOutputs(toRows.toLines, false, inflater)

        toRows.copyableTo?.let { addPlatformCopyableRow(binding.platformRowsMiddle, R.string.external_send_to, it, inflater) }
        toRows.copyableAddresses.forEach {
            addPlatformCopyableRow(binding.platformRowsMiddle, R.string.external_send_address_title, it, inflater)
        }
        addPlatformInfoRow(binding.platformRowsMiddle, R.string.transaction_details_status, context.getString(detail.statusRes), inflater)
        detail.blockHeight?.let { addPlatformInfoRow(binding.platformRowsMiddle, R.string.block, it.toString(), inflater) }
        detail.identityId?.let {
            addPlatformCopyableRow(binding.platformRowsBottom, R.string.receive_identity_id_label, it, inflater)
        }
        binding.platformRowsTop.isVisible = binding.platformRowsTop.childCount > 0
        binding.platformRowsMiddle.isVisible = binding.platformRowsMiddle.childCount > 0
        binding.platformRowsBottom.isVisible = binding.platformRowsBottom.childCount > 0
        binding.platformRestoreNote.isVisible = detail.restoredSpend

        // The memo is the Type row's text: no separate memo row.
        binding.paymentMemoContainer.isVisible = false

        binding.errorContainer.isVisible = false
        binding.openTaxCategoryCard.isVisible = false
        binding.privateMemo.isVisible = false
        binding.openExplorerCard.isVisible = false
        binding.openProviderExplorerCard.isVisible = false
        binding.reportIssueCard.isVisible = false
    }

    /**
     * Bind the success of a private payment to a username (MO-1248) on the screen a Core
     * payment ends on: "Amount Sent", the amount the recipient receives and its fiat value at
     * the rate the user confirmed, From (the balance paid from), To (the recipient's display
     * name and username), the plan's exact fee and the time the SDK confirmed it. All of it from
     * the completed operation ([success]), never a balance delta. Everything txid-keyed (block
     * explorer, tax category, private memo, report issue) is hidden: there is no Core
     * transaction. The icon is the shield ([resultIconOverrideRes]), never a Core send's check mark.
     */
    fun bindShieldedPaymentSuccess(success: ShieldedPaymentSuccess) {
        this.shieldedSuccess = success
        bindHeader(
            outgoing = true,
            title = context.getText(R.string.transaction_details_amount_sent),
            amountDuffs = success.amountDuffs,
            feeDuffs = success.feeDuffs,
            timestampMs = success.completedAtMs
        )
        val code = success.rateFiatCode
        val value = success.rateFiatValue
        if (code != null && value != null && value > 0) {
            val rate = org.bitcoinj.utils.ExchangeRate(Coin.COIN, org.bitcoinj.utils.Fiat.valueOf(code, value))
            bindFiatValue(success.amountDuffs, rate)
        }

        val inflater = LayoutInflater.from(context)
        binding.transactionInputAddressesContainer.removeAllViews()
        binding.transactionOutputAddressesContainer.removeAllViews()
        binding.transactionOutputOpReturnsContainer.removeAllViews()
        binding.inputAddressesLabel.setText(R.string.external_send_from)
        binding.outputAddressesLabel.setText(R.string.transaction_details_sent_to)
        setStringInputs(listOf(context.getString(shieldedPaySourceNameRes(success.source))), inflater)
        setStringOutputs(listOfNotNull(success.displayName, success.username), false, inflater)

        binding.platformRowsTop.isVisible = false
        binding.platformRowsMiddle.isVisible = false
        binding.platformRowsBottom.isVisible = false
        binding.platformRestoreNote.isVisible = false
        binding.paymentMemoContainer.isVisible = false
        binding.errorContainer.isVisible = false
        binding.openTaxCategoryCard.isVisible = false
        binding.privateMemo.isVisible = false
        binding.openExplorerCard.isVisible = false
        binding.openProviderExplorerCard.isVisible = false
        binding.reportIssueCard.isVisible = false
    }

    private fun addPlatformInfoRow(
        container: android.view.ViewGroup,
        @androidx.annotation.StringRes labelRes: Int,
        value: String,
        inflater: LayoutInflater
    ): TransactionDetailInfoRowBinding {
        val row = TransactionDetailInfoRowBinding.inflate(inflater, container, false)
        row.label.setText(labelRes)
        row.value.text = value
        container.addView(row.root)
        return row
    }

    /**
     * A row showing [value] shortened ([shortenForDetail]) in a monospaced face, whose
     * tap copies the FULL value with the app's copy toast. Address data: never logged.
     */
    private fun addPlatformCopyableRow(
        container: android.view.ViewGroup,
        @androidx.annotation.StringRes labelRes: Int,
        value: String,
        inflater: LayoutInflater
    ) {
        val row = addPlatformInfoRow(container, labelRes, shortenForDetail(value), inflater)
        row.value.typeface = android.graphics.Typeface.MONOSPACE
        row.copyIcon.isVisible = true
        val label = context.getString(labelRes)
        row.root.contentDescription = context.getString(R.string.transaction_details_copy_value, label)
        row.root.setOnClickListener {
            val activity = context.findFragmentActivity()
            if (activity != null) {
                value.copy(activity, label)
            }
        }
    }

    /**
     * Set the fiat rate stored on the shielded-activity row (the rate its Home row
     * shows), or null when it has none, and re-render the fiat value.
     */
    fun setPlatformActivityRate(rate: org.bitcoinj.utils.ExchangeRate?) {
        platformRate = rate
        if (platformDetail != null) bindPlatformActivityFiat()
    }

    /** The principal in fiat at [platformRate], as the L1 sheet renders its amount; hidden without a rate. */
    private fun bindPlatformActivityFiat() {
        val detail = platformDetail ?: return
        val rate = platformRate
        if (rate == null || detail.principalDuffs == 0L) {
            binding.fiatValue.isVisible = false
            return
        }
        bindFiatValue(detail.principalDuffs, rate)
    }

    /**
     * Show [duffs] in fiat at [rate], or hide the fiat line when that value is more than a `Long`
     * of fiat units holds ([org.dash.wallet.common.ui.CurrencyTextView.setFiatAmount] reports it).
     */
    private fun bindFiatValue(duffs: Long, rate: org.bitcoinj.utils.ExchangeRate) {
        binding.fiatValue.isVisible = binding.fiatValue.setFiatAmount(
            Coin.valueOf(duffs),
            rate,
            Constants.LOCAL_FORMAT,
            rate.fiat?.toNeutralFiat()?.currencySymbol
        )
    }

    /**
     * The header shared by [bindSdkDetail] and [bindPlatformActivityDetail]: title
     * (blue for [outgoing], green otherwise) with its sign, the icon, the amount
     * without fiat (hidden here; [bindPlatformActivityDetail] adds it when its row
     * has a rate), the fee when positive, and the date when known.
     */
    private fun bindHeader(
        outgoing: Boolean,
        title: CharSequence,
        amountDuffs: Long,
        feeDuffs: Long?,
        timestampMs: Long,
        signless: Boolean = false,
        refreshIcon: Boolean = true
    ) {
        // An internal move (own balances on both sides) carries no direction: neutral
        // title colour and no sign.
        binding.transactionTitle.setTextColor(
            ContextCompat.getColor(
                context,
                when {
                    signless -> R.color.content_primary
                    outgoing -> R.color.dash_blue
                    else -> R.color.system_green
                }
            )
        )
        binding.transactionTitle.text = title
        binding.transactionAmountSignal.text = if (outgoing) "-" else "+"
        binding.transactionAmountSignal.isVisible = !signless
        if (refreshIcon) updateIcon()

        binding.dashAmount.setFormat(dashFormat)
        binding.dashAmount.setAmount(Coin.valueOf(amountDuffs))
        binding.fiatValue.isVisible = false

        val fee = feeDuffs?.let { Coin.valueOf(it) }
        binding.feeContainer.isVisible = isFeeAvailable(fee)
        if (fee != null && isFeeAvailable(fee)) {
            binding.transactionFee.setFormat(dashFormat)
            binding.transactionFee.setAmount(fee)
        }

        binding.dateContainer.isVisible = timestampMs > 0
        if (timestampMs > 0) {
            binding.transactionDateAndTime.text = DateUtils.formatDateTime(
                context,
                timestampMs,
                DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_SHOW_TIME
            )
        }
    }

    private fun setStringInputs(addresses: List<String>, inflater: LayoutInflater) {
        binding.inputsContainer.isVisible = addresses.isNotEmpty()
        addresses.forEach {
            val addressView = inflater.inflate(
                R.layout.transaction_result_address_row,
                binding.transactionInputAddressesContainer,
                false
            ) as TextView
            addressView.text = it
            binding.transactionInputAddressesContainer.addView(addressView)
        }
    }

    private fun setStringOutputs(addresses: List<String>, hasOpReturn: Boolean, inflater: LayoutInflater) {
        binding.outputsContainer.isVisible = addresses.isNotEmpty() || hasOpReturn
        binding.transactionOutputAddressesContainer.isVisible = addresses.isNotEmpty()
        addresses.forEach {
            val addressView = inflater.inflate(
                R.layout.transaction_result_address_row,
                binding.transactionOutputAddressesContainer,
                false
            ) as TextView
            addressView.text = it
            binding.transactionOutputAddressesContainer.addView(addressView)
        }
        binding.transactionOutputOpReturnsContainer.isVisible = hasOpReturn
        if (hasOpReturn) {
            val opReturnView = inflater.inflate(
                R.layout.transaction_result_address_row,
                binding.transactionOutputOpReturnsContainer,
                false
            ) as TextView
            // An SDK-era top-up's OP_RETURN is the Platform-credits burn —
            // label it like the dashj path does, not as a raw script. The
            // credited state is refreshed by [setSdkTopUpState].
            opReturnView.text = if (sdkAssetLockKind == AssetLockKind.TOPUP) {
                context.getString(R.string.platform_credits_not_transferred)
            } else {
                "OP RETURN"
            }
            binding.transactionOutputOpReturnsContainer.addView(opReturnView)
        }
    }

    override fun onConfidenceChanged(
        confidence: TransactionConfidence?,
        reason: TransactionConfidence.Listener.ChangeReason?
    ) {
        binding.root.post {
            org.bitcoinj.core.Context.propagate(wallet.context)
            updateStatus(true)
        }
    }

    private fun updateStatus(fromConfidence: Boolean = false) {
        if (!fromConfidence || isError) {
            // If it's a confidence update, not need to set the send/receive icons again.
            // Some hosts are replacing those with custom animated ones.
            updateIcon()
        }

        setTransactionDirection(transaction, wallet)
    }

    fun setTransactionMetadata(transactionMetadata: TransactionMetadata) {
        val strResource = if (transactionMetadata.taxCategory != null) {
            taxCategoryNames[transactionMetadata.taxCategory!!]
        } else {
            taxCategoryNames[transactionMetadata.defaultTaxCategory]
        }

        binding.privateMemoText.text = transactionMetadata.memo

        if (transactionMetadata.memo.isNotEmpty()) {
            binding.privateMemoText.isVisible = true
            binding.addPrivateMemoBtn.setText(R.string.edit_note)
        } else {
            binding.privateMemoText.isVisible = false
            binding.addPrivateMemoBtn.setText(R.string.add_note)
        }

        binding.taxCategory.text = context.getString(strResource!!)

        if (ServiceName.isDashSpend(transactionMetadata.service)) {
            iconRes = R.drawable.ic_gift_card_tx
        }

        updateIcon()
    }

    fun setTransactionIcon(bitmap: Bitmap) {
        iconBitmap = bitmap
        updateIcon()
    }

    fun setTransactionIcon(@DrawableRes drawableRes: Int) {
        iconRes = drawableRes
        updateIcon()
    }

    fun setCustomTitle(title: String) {
        customTitle = title
        binding.transactionTitle.text = customTitle
        binding.transactionTitle.setTextColor(ContextCompat.getColor(context, R.color.content_primary))
    }

    /** Raw merchant name for gift card transactions, used to generate a fallback icon. */
    fun setMerchantName(name: String) {
        merchantName = name
        updateIcon()
    }

    private fun updateIcon() {
        val sdkDetail = this.sdkDetail
        val platformDetail = this.platformDetail
        if (!::transaction.isInitialized && sdkDetail == null && platformDetail == null && shieldedSuccess == null) {
            return
        }

        // Cancel any pending animated-icon reveal so a stale callback can't force checkIcon
        // visible over a newly selected icon branch (e.g. the generated merchant-name icon).
        pendingIconReveal?.let { binding.checkIcon.removeCallbacks(it) }
        pendingIconReveal = null

        val iconRes = resultIconOverrideRes(isError, shieldedSuccess != null, this.iconRes) ?: if (platformDetail != null) {
            platformDetailIconRes(platformDetail)
        } else if (sdkDetail != null) {
            when {
                !sdkDetail.isSent -> R.drawable.ic_transaction_received
                sdkDetail.isInternal -> R.drawable.ic_internal
                else -> R.drawable.ic_transaction_sent
            }
        } else if (transaction.getValue(wallet).signum() >= 0) {
            R.drawable.ic_transaction_received
        } else if (transaction.isEntirelySelf(wallet)) {
            R.drawable.ic_internal
        } else {
            R.drawable.ic_transaction_sent
        }

        // Gift card with no merchant logo → generated full-name icon (like the merchant list).
        val useGeneratedIcon = dashPayProfile == null &&
            iconBitmap == null &&
            iconRes == R.drawable.ic_gift_card_tx &&
            !merchantName.isNullOrBlank()

        if (dashPayProfile != null) {
            binding.iconCompose.isVisible = false
            binding.checkIcon.visibility = View.VISIBLE
            binding.checkIcon.load(dashPayProfile!!.avatarUrl) {
                transformations(RoundedCornersTransformation(iconSize * 2.toFloat()))
                placeholder(R.drawable.ic_avatar)
                error(R.drawable.ic_avatar)
            }
            binding.secondaryIcon.isVisible = true
            binding.secondaryIcon.setImageResource(iconRes)
        } else if (useGeneratedIcon) {
            // Keep checkIcon INVISIBLE (not GONE) so secondaryIcon, anchored to it, stays put.
            binding.checkIcon.visibility = View.INVISIBLE
            binding.iconCompose.isVisible = true
            binding.iconCompose.setContent {
                MerchantNameIcon(
                    merchantName = merchantName ?: "",
                    size = iconSizeDp,
                    shape = CircleShape
                )
            }
            binding.secondaryIcon.isVisible = true
            binding.secondaryIcon.setImageResource(iconRes)
        } else if (iconBitmap == null) {
            binding.iconCompose.isVisible = false
            binding.checkIcon.visibility = View.VISIBLE
            binding.checkIcon.setImageResource(iconRes)
            binding.secondaryIcon.isVisible = false

            if (binding.checkIcon.drawable is Animatable) {
                binding.checkIcon.isVisible = false
                val reveal = Runnable {
                    binding.checkIcon.isVisible = true
                    (binding.checkIcon.drawable as? Animatable)?.start()
                }
                pendingIconReveal = reveal
                binding.checkIcon.postDelayed(reveal, 300)
            }
        } else {
            binding.iconCompose.isVisible = false
            binding.checkIcon.visibility = View.VISIBLE
            binding.checkIcon.load(iconBitmap) {
                transformations(RoundedCornersTransformation(iconSize * 2.toFloat()))
            }
            binding.secondaryIcon.isVisible = true
            binding.secondaryIcon.setImageResource(iconRes)
        }
    }

    @SuppressLint("SetTextI18n")
    private fun setTransactionDirection(tx: Transaction, wallet: Wallet) {
        // #1/#6 residual: when an SDK detail is present the lock/confirmation status is
        // authoritative from the engine-derived L1TxUiStatus — PENDING / INSTANT_LOCKED /
        // IN_BLOCK / CHAINLOCKED — none of which encode a failure. So an SDK-detailed tx is never
        // rendered from the frozen dashj confidence's error/failed state; dashj tx.confidence is
        // consulted only in the dashj-only case, preserving the existing error handling there.
        val sdkStatus: L1TxUiStatus? = sdkDetail?.status
        val hasError = if (sdkStatus != null) false else tx.confidence.hasErrors()
        if (hasError) {
            val errorStatus = TxError.fromTransaction(tx)
            val showReportIssue = errorStatus == TxError.DoubleSpend || errorStatus == TxError.Duplicate ||
                errorStatus == TxError.Unknown || errorStatus == TxError.InConflict
            val shouldSuggestRescan = errorStatus == TxError.DoubleSpend || errorStatus == TxError.Duplicate ||
                errorStatus == TxError.Unknown

            binding.errorContainer.isVisible = true
            binding.reportIssueCard.isVisible = showReportIssue
            binding.outputsContainer.isVisible = false
            binding.inputsContainer.isVisible = false
            binding.feeContainer.isVisible = false
            binding.dateContainer.isVisible = false
            binding.openExplorerCard.isVisible = false
            binding.openProviderExplorerCard.isVisible = false
            binding.openTaxCategoryCard.isVisible = false
            binding.dashAmount.setStrikeThru(true)
            binding.fiatValue.setStrikeThru(true)
            binding.transactionTitle.text = context.getText(R.string.transaction_failed_details)

            var rescanText = ""
            val additionalInfo = if (shouldSuggestRescan) {
                rescanText = context.getString(R.string.transaction_failed_rescan)
                "・${context.getString(R.string.transaction_failed_resolve)} $rescanText"
            } else if (errorStatus == TxError.InConflict) {
                "・${context.getString(R.string.transaction_failed_in_conflict)}"
            } else {
                ""
            }
            binding.errorDescription.text = context.getString(resourceMapper.getErrorName(errorStatus)) + additionalInfo

            if (shouldSuggestRescan) {
                binding.errorDescription.makeLinks(
                    Pair(
                        rescanText,
                        View.OnClickListener { onRescanTriggered?.invoke() }
                    ),
                    linkColor = R.color.dash_blue
                )
            }
        } else {
            val isSent = tx.getValue(wallet).signum() < 0
            if (isSent) {
                binding.transactionTitle.setTextColor(ContextCompat.getColor(context, R.color.dash_blue))
                binding.transactionTitle.text = context.getText(R.string.transaction_details_amount_sent)
                binding.transactionAmountSignal.text = "-"
                binding.transactionAmountSignal.isVisible = true
            } else {
                binding.transactionTitle.setTextColor(ContextCompat.getColor(context, R.color.system_green))
                binding.transactionTitle.text = context.getText(R.string.transaction_details_amount_received)
                binding.transactionAmountSignal.isVisible = true
                binding.transactionAmountSignal.text = "+"
            }
            binding.feeContainer.isVisible = isFeeAvailable(tx.fee)
        }
    }

    fun setOnRescanTriggered(listener: () -> Unit) {
        onRescanTriggered = listener
    }

    private fun isFeeAvailable(transactionFee: Coin?): Boolean {
        return transactionFee != null && transactionFee.isPositive
    }

    private fun setInputs(inputAddresses: List<Address>, inflater: LayoutInflater) {
        binding.inputsContainer.isVisible = inputAddresses.isNotEmpty()
        inputAddresses.forEach {
            val addressView = inflater.inflate(
                R.layout.transaction_result_address_row,
                binding.transactionInputAddressesContainer,
                false
            ) as TextView
            addressView.text = it.toBase58()
            binding.transactionInputAddressesContainer.addView(addressView)
        }
    }

    private fun setOutputs(outputAddresses: List<Address>, outputOpReturns: List<String>, inflater: LayoutInflater) {
        binding.outputsContainer.isVisible = (outputOpReturns.isNotEmpty() && outputOpReturns.contains("OP RETURN")) || outputAddresses.isNotEmpty()
        binding.transactionOutputAddressesContainer.isVisible = outputAddresses.isNotEmpty()
        outputAddresses.forEach {
            val addressView = inflater.inflate(
                R.layout.transaction_result_address_row,
                binding.transactionOutputAddressesContainer,
                false
            ) as TextView
            addressView.text = it.toBase58()
            binding.transactionOutputAddressesContainer.addView(addressView)
        }
    }

    private fun setReturns(
        transactionVersion: Int,
        transactionType: Transaction.Type,
        transoutputAddresses: List<Address>,
        outputOpReturns: List<String>,
        inflater: LayoutInflater,
        error: Boolean,
        completed: Boolean
    ) {
        binding.outputsContainer.isVisible = (outputOpReturns.isNotEmpty() && outputOpReturns.contains("OP RETURN")) || outputAddresses.isNotEmpty()
        binding.transactionOutputOpReturnsContainer.isVisible = (outputOpReturns.isNotEmpty() && outputOpReturns.contains("OP RETURN"))
        outputOpReturns.forEach {
            when (transactionVersion) {
                Transaction.SPECIAL_VERSION -> {
                    if (transactionType == Transaction.Type.TRANSACTION_ASSET_LOCK) {
                        val addressView = inflater.inflate(
                            R.layout.transaction_result_address_row,
                            binding.transactionOutputOpReturnsContainer,
                            false
                        ) as TextView
                        addressView.text = when (it) {
                            "OP RETURN" -> when {
                                error -> context.getString(R.string.platform_credits_error)
                                completed -> context.getString(R.string.platform_credits)
                                else -> context.getString(R.string.platform_credits_not_transferred)
                            }

                            else -> ""
                        }
                        if (addressView.text.isNotEmpty()) {
                            binding.transactionOutputOpReturnsContainer.addView(addressView)
                        }
                    }
                }
                Transaction.TIMELOCK_VERSION, 1 -> {
                    val addressView = inflater.inflate(
                        R.layout.transaction_result_address_row,
                        binding.transactionOutputOpReturnsContainer,
                        false
                    ) as TextView
                    addressView.text = "OP RETURN"
                    binding.transactionOutputOpReturnsContainer.addView(addressView)

                }
            }
        }
    }

    /**
     * Refresh the Platform-credits row of a top-up bound via [bindSdkDetail]
     * once its credited state is known (a legacy top-up's `topups` row, else
     * its lock gone from the SDK's recovery queue = credited). Remembered and
     * applied by the next [bindSdkDetail]; no-op for non-top-up details.
     */
    fun setSdkTopUpState(error: Boolean, completed: Boolean) {
        // Kept even before the detail is bound: [bindSdkDetail] applies it then.
        sdkTopUpState = error to completed
        if (sdkAssetLockKind != AssetLockKind.TOPUP) return
        binding.transactionOutputOpReturnsContainer.removeAllViews()
        binding.transactionOutputOpReturnsContainer.isVisible = true
        val opReturnView = LayoutInflater.from(context).inflate(
            R.layout.transaction_result_address_row,
            binding.transactionOutputOpReturnsContainer,
            false
        ) as TextView
        opReturnView.text = when {
            error -> context.getString(R.string.platform_credits_error)
            completed -> context.getString(R.string.platform_credits)
            else -> context.getString(R.string.platform_credits_not_transferred)
        }
        binding.transactionOutputOpReturnsContainer.addView(opReturnView)
    }

    fun setSentToReturn(
        transactionVersion: Int,
        transactionType: Transaction.Type,
        error: Boolean,
        completed: Boolean
    ) {
        binding.transactionOutputOpReturnsContainer.removeAllViews()
        setReturns(transactionVersion, transactionType, outputAddresses, outputAssetLocks, LayoutInflater.from(context), error, completed)
        applyPaymentAddressVisibility()
    }
}

/**
 * The result icon chosen before the transaction's own direction: a failure's, then a private
 * (shielded) payment's shield, then the host's [explicitIconRes] (a Core send's animated check
 * mark, a gift card, ...); null when none applies. The check mark is for a Core transaction
 * only: a shielded transfer always shows the shield, whatever its host asked for. Pure.
 */
@DrawableRes
internal fun resultIconOverrideRes(isError: Boolean, shieldedSuccess: Boolean, explicitIconRes: Int?): Int? = when {
    isError -> R.drawable.ic_transaction_failed
    shieldedSuccess -> R.drawable.ic_shielded_balance
    else -> explicitIconRes
}

/**
 * The shielded-activity sheet's top icon: the shield for a payment within the pool
 * ([PlatformActivityDetail.shieldedTransfer], a shielded send or receipt), else the kind's
 * own icon (an internal move's, or the arrow of a kind that leaves the pool for a transparent
 * balance: an unshield or withdrawal to someone else, an identity funding).
 * The History row keeps the arrow ([PlatformActivityDetail.iconType]); a failure's icon comes
 * first ([resultIconOverrideRes]). Pure.
 */
@DrawableRes
internal fun platformDetailIconRes(detail: PlatformActivityDetail): Int =
    if (detail.shieldedTransfer && detail.iconType != TxDisplayCacheEntry.ICON_INTERNAL) {
        R.drawable.ic_shielded_balance
    } else {
        TxDisplayCacheEntry.iconResFor(detail.iconType)
    }

/**
 * The To side of the shielded-activity sheet.
 *
 * @property toLines the plain lines of the To row.
 * @property copyableTo a full address (or identity id) shown as a copyable "To" row, or null.
 * @property copyableAddresses full addresses shown as copyable "Address" rows.
 */
internal data class PlatformToRows(
    val toLines: List<String>,
    val copyableTo: String?,
    val copyableAddresses: List<String>
) {
    /** Recipient data: never logged. */
    override fun toString(): String = "PlatformToRows(<redacted>)"
}

/**
 * The To side of [detail]: with a recorded recipient ([PlatformActivityDetail.toRecipient], a
 * private payment to a username) the To row names them as the payment's success screen did
 * (display name, then username) and the address they were paid at gets its own copyable
 * "Address" row. Otherwise as before: the balance name, or a copyable To address when there is
 * a counterparty. The wallet's own destination ([PlatformActivityDetail.ownAddress]) is an
 * "Address" row in both. Pure.
 */
internal fun platformToRowsOf(detail: PlatformActivityDetail, resolveString: (Int) -> String): PlatformToRows {
    val recipient = detail.toRecipient
    if (recipient != null) {
        val label = recipientLabelOf(recipient.displayName, recipient.username)
        return PlatformToRows(
            toLines = listOfNotNull(label.displayName, label.username),
            copyableTo = null,
            copyableAddresses = listOfNotNull(detail.toAddress, detail.ownAddress)
        )
    }
    val toBalance = detail.toBalanceRes?.takeIf { detail.toAddress == null }?.let(resolveString)
    return PlatformToRows(
        toLines = listOfNotNull(toBalance),
        copyableTo = detail.toAddress,
        copyableAddresses = listOfNotNull(detail.ownAddress)
    )
}

/** The [androidx.fragment.app.FragmentActivity] behind this (possibly wrapped) context, or null. */
private fun android.content.Context.findFragmentActivity(): androidx.fragment.app.FragmentActivity? {
    var current: android.content.Context? = this
    while (current is android.content.ContextWrapper) {
        if (current is androidx.fragment.app.FragmentActivity) return current
        current = current.baseContext
    }
    return null
}
