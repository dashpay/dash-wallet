/*
 * Copyright 2022 Dash Core Group.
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

package org.dash.wallet.common.ui.receive

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Build
import android.util.AttributeSet
import android.view.LayoutInflater
import android.widget.Toast
import androidx.constraintlayout.widget.ConstraintLayout
import androidx.core.view.isVisible
import org.dash.wallet.common.R
import org.dash.wallet.common.money.Coin
import org.dash.wallet.common.money.Dash
import org.dash.wallet.common.payments.parsers.AddressNetwork
import org.dash.wallet.common.payments.parsers.PaymentURI
import org.dash.wallet.common.databinding.ReceiveInfoViewBinding
import org.dash.wallet.common.ui.avatar.ProfilePictureDisplay
import org.dash.wallet.common.util.Qr
import org.dash.wallet.common.util.shareText
import org.slf4j.LoggerFactory

/**
 * What Copy and Share hand out: the payment request when one was asked for ([hasRequest]: an
 * amount via [ReceiveInfoView.setInfo], or a [ReceiveInfoView.setPaymentRequest] request) and it
 * is non-empty, otherwise the bare [address]. One decision for both, so they cannot drift apart.
 */
internal fun shareableReceiveText(address: String, paymentRequestUri: String, hasRequest: Boolean): String =
    if (hasRequest && paymentRequestUri.isNotEmpty()) paymentRequestUri else address

class ReceiveInfoView(context: Context, attrs: AttributeSet?) : ConstraintLayout(context, attrs) {
    private val log = LoggerFactory.getLogger(ReceiveInfoView::class.java)
    private val binding: ReceiveInfoViewBinding
    private var onAddressClicked: (() -> Unit)? = null
    private var onSpecifyAmountClicked: (() -> Unit)? = null
    private var onShareClicked: (() -> Unit)? = null

    private var address: String? = null
    private var amount: Dash? = null
    private var paymentRequestUri: String = ""
    private var username: String? = null

    /** Set by [setPaymentRequest]: the QR content as given, never built by [PaymentURI]. */
    private var presetPaymentRequest: String? = null

    init {
        binding = ReceiveInfoViewBinding.inflate(LayoutInflater.from(context), this)
        val attrsArray = context.obtainStyledAttributes(attrs, R.styleable.ReceiveInfoView)

        try {
            val showAmountAction = attrsArray.getBoolean(R.styleable.ReceiveInfoView_ri_show_amount_action, true)
            binding.specifyAmountButton.isVisible = showAmountAction
            val showShareAction = attrsArray.getBoolean(R.styleable.ReceiveInfoView_ri_show_share_action, true)
            binding.shareButton.isVisible = showShareAction

            val qrPreviewScale = attrsArray.getFloat(R.styleable.ReceiveInfoView_ri_qr_code_scale, 1.0f)
            (binding.qrPreviewBg.layoutParams as LayoutParams).matchConstraintPercentWidth = qrPreviewScale
            (binding.qrDashLogo.layoutParams as LayoutParams).matchConstraintPercentWidth = (qrPreviewScale / 4.8f)
        } finally {
            attrsArray.recycle()
        }

        if (!isInEditMode) {
            binding.addressCopyBtn.setOnClickListener {
                onAddressClicked?.invoke()
                address?.let { handleCopyAddress(it) }
            }
            binding.usernameCopyBtn.setOnClickListener {
                username?.let { handleCopyUsername(it) }
            }
            binding.specifyAmountButton.setOnClickListener {
                onSpecifyAmountClicked?.invoke()
            }
            binding.shareButton.setOnClickListener {
                onShareClicked?.invoke()
                address?.let { handleShare(shareableText(it)) }
            }

            refresh()
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            binding.qrPreviewBg.isForceDarkAllowed = false
        }
    }

    fun setInfo(address: String, amount: Dash?) {
        if (presetPaymentRequest != null) {
            leavePresetPaymentRequest()
        }
        if (this.address != address) {
            this.address = address
            this.amount = amount
            refresh()
        } else if (this.amount != amount) {
            this.amount = amount
            refreshQr()
        }
    }

    /**
     * Stop advertising an address: the address line and the QR code are both
     * emptied. Used when a receive address that was on screen can no longer be
     * vouched for — a stale address is worse than none, because the wallet may
     * already have been paid on it.
     */
    fun clearInfo() {
        if (presetPaymentRequest != null) {
            leavePresetPaymentRequest()
            refresh()
            return
        }
        if (address != null || amount != null) {
            address = null
            amount = null
            refresh()
        }
    }

    /**
     * Show [address] under [addressLabel] with a QR of [paymentRequest] exactly as given. For
     * addresses [PaymentURI] cannot carry (bech32 shielded or Platform addresses, identity IDs):
     * the caller builds the request. Copy and Share both hand out [paymentRequest] (see
     * [shareableReceiveText]). [setInfo] or [clearInfo] go back to the [PaymentURI] request.
     */
    fun setPaymentRequest(addressLabel: String, address: String, paymentRequest: String) {
        presetPaymentRequest = paymentRequest
        this.address = address
        this.amount = null
        binding.addressLabel.text = addressLabel
        refresh()
    }

    /** The [setPaymentRequest] QR: shown as given, kept out of [refreshQr]'s [PaymentURI]. */
    private fun showPresetQr(paymentRequest: String) {
        paymentRequestUri = paymentRequest
        binding.qrPreview.setImageDrawable(Qr.themeAwareDrawable(paymentRequest, resources))
    }

    private fun leavePresetPaymentRequest() {
        presetPaymentRequest = null
        address = null
        amount = null
        binding.addressLabel.setText(R.string.dash_address)
    }

    fun setProfile(username: String?, displayName: String?, avatar: String?, avatarHash: ByteArray?) {
        this.username = username

        if (!username.isNullOrEmpty()) {
            binding.usernamePreviewPane.isVisible = true
            binding.usernamePreview.text = username

            if (!displayName.isNullOrEmpty()) {
                binding.usernameLabel.text = displayName
            } else {
                binding.usernameLabel.text = context.getString(R.string.username)
            }

            if (!avatar.isNullOrEmpty()) {
                ProfilePictureDisplay.display(binding.avatar, avatar, avatarHash, username, false, null)
            }
            refresh()
        } else {
            binding.usernamePreviewPane.isVisible = false
        }
    }

    fun setOnSpecifyAmountClicked(listener: () -> Unit) {
        onSpecifyAmountClicked = listener
    }

    fun setOnAddressClicked(listener: () -> Unit) {
        onAddressClicked = listener
    }

    fun setOnShareClicked(listener: () -> Unit) {
        onShareClicked = listener
    }

    private fun refresh() {
        val address = this.address

        if (address != null) {
            binding.addressPreviewPane.isVisible = true
            binding.addressPreview.text = address
        } else {
            binding.addressPreviewPane.isVisible = false
        }

        val presetPaymentRequest = this.presetPaymentRequest
        if (presetPaymentRequest != null) {
            showPresetQr(presetPaymentRequest)
        } else {
            refreshQr()
        }
    }

    private fun refreshQr() {
        val address = this.address

        if (address != null) {
            paymentRequestUri = PaymentURI.convertToPaymentURI(
                AddressNetwork.fromDashAddress(address),
                address,
                amount?.let { Coin.valueOf(it.duffs) },
                null,
                null,
                username
            )
            val qrCodeBitmap = Qr.themeAwareDrawable(paymentRequestUri, resources)
            binding.qrPreview.setImageDrawable(qrCodeBitmap)
        } else {
            paymentRequestUri = ""
            binding.qrPreview.setImageDrawable(null)
        }
    }

    private fun handleCopyAddress(address: String) {
        val clipboardManager = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager

        val text = shareableText(address)
        val label = if (text == address) "Dash address" else "Dash payment request"
        clipboardManager.setPrimaryClip(ClipData.newPlainText(label, text))

        Toast.makeText(context, R.string.copied, Toast.LENGTH_SHORT).show()
        log.info("address copied to clipboard")
    }

    /** [shareableReceiveText] for this view's current state: what Copy and Share hand out. */
    private fun shareableText(address: String): String =
        shareableReceiveText(address, paymentRequestUri, amount != null || presetPaymentRequest != null)

    private fun handleCopyUsername(username: String) {
        val clipboardManager = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clipboardManager.setPrimaryClip(ClipData.newPlainText("Dash Username", username))
        Toast.makeText(context, R.string.copied, Toast.LENGTH_SHORT).show()
        log.info("username copied to clipboard")
    }

    private fun handleShare(text: String) {
        val title = resources.getString(R.string.request_coins_share_dialog_title)
        context.shareText(text, title)
        log.info("payment request shared via intent")
    }
}
