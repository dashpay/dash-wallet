/*
 * Copyright 2013-2015 the original author or authors.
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

package de.schildbach.wallet.ui.send

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.os.Bundle
import androidx.core.os.bundleOf
import androidx.lifecycle.lifecycleScope
import dagger.hilt.android.AndroidEntryPoint
import de.schildbach.wallet.Constants
import de.schildbach.wallet.WalletApplication
import de.schildbach.wallet.service.platform.sdk.coreUriUsername
import de.schildbach.wallet.ui.LockScreenActivity
import de.schildbach.wallet.ui.ShortcutComponentActivity
import de.schildbach.wallet.ui.main.MainActivity
import de.schildbach.wallet.ui.more.connections.protocol.DashConnectUri
import de.schildbach.wallet.ui.payments.SweepWalletActivity
import de.schildbach.wallet.ui.payments.send.ExternalSendViewModel
import de.schildbach.wallet.ui.payments.send.QuickSendActivity
import de.schildbach.wallet.ui.payments.send.ScanRoute
import de.schildbach.wallet.ui.payments.send.openContactPayment
import de.schildbach.wallet.ui.payments.send.opensInQuickSend
import de.schildbach.wallet.ui.payments.send.awaitAdvancedMode
import de.schildbach.wallet.ui.payments.send.scanRoute
import de.schildbach.wallet.ui.util.InputParser.StringInputParser
import de.schildbach.wallet_test.R
import kotlinx.coroutines.launch
import org.bitcoinj.core.PrefixedChecksummedBytes
import org.bitcoinj.core.Transaction
import org.bitcoinj.core.VerificationException
import org.dash.wallet.common.data.PaymentIntent
import org.dash.wallet.common.data.WalletUIConfig
import org.dash.wallet.common.payments.parsers.AddressNetwork
import org.dash.wallet.common.ui.dialogs.AdaptiveDialog
import org.dash.wallet.common.ui.scan.ScanActivity
import javax.inject.Inject

/**
 * The quick scan: the lock screen's Scan to Send, the launcher shortcut and the home-screen
 * widget. It opens the scanner straight away and routes the result as the Home "Scan QR" does
 * ([scanRoute]), while the wallet may still be locked:
 * - a Core or Shielded destination opens the external send flow in [QuickSendActivity], kept
 *   unlocked as the older Send screen was here: Basic mode's sources, the balances hidden until
 *   the user authenticates, and the PIN or biometric asked on confirm;
 * - a Platform address or identity (Advanced mode) opens the external send flow in
 *   [MainActivity], which is not kept unlocked, so the lock screen asks for the PIN first;
 * - a DashConnect code opens Connections in [MainActivity], which is not kept unlocked, so the
 *   lock screen asks for the PIN first;
 * - in Basic mode an identity ID opens the contact payment flow, which asks for the PIN first;
 * - a `dash:` link naming a DashPay user ([coreUriUsername]) keeps the legacy handling, as
 *   before this scanner opened the external send: whether the user is a contact is decided
 *   there, so the screen that opens says nothing about the wallet's contacts before the PIN;
 * - everything else keeps the legacy handling ([StringInputParser]).
 */
@AndroidEntryPoint
class SendCoinsQrActivity : ShortcutComponentActivity() {

    @Inject
    lateinit var walletUIConfig: WalletUIConfig

    companion object {
        private const val EXTRA_QUICK_SCAN = "extra_quick_scan"
        private const val REQUEST_CODE_SCAN = 0

        @JvmStatic
        fun createIntent(context: Context, immediateScan: Boolean): Intent =
            Intent(context, SendCoinsQrActivity::class.java).putExtra(EXTRA_QUICK_SCAN, immediateScan)
    }

    private val isQuickScan: Boolean
        get() = intent.getBooleanExtra(EXTRA_QUICK_SCAN, false)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (finishIfNotInitialized()) {
            return
        }
        intent.putExtra(LockScreenActivity.INTENT_EXTRA_KEEP_UNLOCKED, true)
        // Not savedInstanceState: a screen first created fresh, then created
        // again after waiting for the wallet load, still starts its scan.
        if (restoredState == null && isQuickScan) {
            ScanActivity.startForResult(this, null, REQUEST_CODE_SCAN)
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        @Suppress("DEPRECATION")
        super.onActivityResult(requestCode, resultCode, data)
        // Waiting for the wallet load: the base kept it for the screen created again.
        if (waitingForWalletLoad) {
            return
        }
        val input = data?.getStringExtra(ScanActivity.INTENT_EXTRA_RESULT)
        if (requestCode == REQUEST_CODE_SCAN && resultCode == Activity.RESULT_OK && input != null) {
            handleScan(input)
        } else if (isQuickScan) {
            finish()
        }
    }

    private fun handleScan(input: String) {
        lifecycleScope.launch {
            // The stored setting: nothing here has read it yet. An unreadable setting is Basic
            // mode (observeAdvancedMode emits false on a failed read), and so is one that has
            // not landed within awaitAdvancedMode's timeout.
            val advancedMode = awaitAdvancedMode(walletUIConfig.observeAdvancedMode(), fallback = { false })
            if (!isFinishing && !isDestroyed) {
                // A link naming a user goes to the older Send screen (which hides the balance
                // until the PIN here too) on the link alone, not on a contact lookup: which
                // screen opens must not tell a locked user whether that user is a contact.
                val network = AddressNetwork.fromId(Constants.NETWORK_PARAMETERS.id)
                if (coreUriUsername(input, network) != null) parseLegacy(input) else route(input, advancedMode)
            }
        }
    }

    private fun route(input: String, advancedMode: Boolean) {
        val network = AddressNetwork.fromId(Constants.NETWORK_PARAMETERS.id)
        val route = scanRoute(input, advancedMode, network, Constants.SUPPORTS_CONNECT, DashConnectUri::isConnectUri)
        when (route) {
            is ScanRoute.ExternalSend -> {
                startActivity(
                    if (opensInQuickSend(route.input, network)) {
                        QuickSendActivity.createIntent(this, route.input)
                    } else {
                        // Not kept unlocked: the lock screen asks for the PIN first.
                        MainActivity.createIntent(
                            this,
                            R.id.externalSendFragment,
                            bundleOf(ExternalSendViewModel.ARG_PREFILL to route.input)
                        )
                    }
                )
                finishIfQuickScan()
            }
            is ScanRoute.DashConnect -> {
                startActivity(MainActivity.createDashConnectIntent(this, route.input))
                finishIfQuickScan()
            }
            is ScanRoute.PayToUser -> {
                // Not kept unlocked: the contact's payment screen asks for the PIN first.
                openContactPayment(this, route.userId, source = "")
                finishIfQuickScan()
            }
            ScanRoute.WrongNetwork -> showError(getString(R.string.external_send_wrong_network))
            ScanRoute.Legacy -> parseLegacy(input)
        }
    }

    private fun finishIfQuickScan() {
        if (isQuickScan) {
            finish()
        }
    }

    private fun showError(message: String) {
        AdaptiveDialog.simple(message, getString(R.string.button_dismiss), null).show(this) {
            finishIfQuickScan()
        }
    }

    private fun parseLegacy(input: String) {
        object : StringInputParser(input, true) {
            override fun handlePaymentIntent(paymentIntent: PaymentIntent) {
                // A quick scan keeps the send screen unlocked: its PIN is asked on confirm.
                SendCoinsActivity.start(
                    this@SendCoinsQrActivity,
                    intent.action,
                    paymentIntent,
                    isQuickScan,
                    isQuickScan
                )
                finishIfQuickScan()
            }

            override fun handlePrivateKey(key: PrefixedChecksummedBytes) {
                SweepWalletActivity.start(this@SendCoinsQrActivity, key, false)
                finishIfQuickScan()
            }

            @Throws(VerificationException::class)
            override fun handleDirectTransaction(transaction: Transaction) {
                (application as WalletApplication).processDirectTransaction(transaction)
                finishIfQuickScan()
            }

            override fun error(x: Exception?, messageResId: Int, vararg messageArgs: Any) {
                showError(getString(messageResId, *messageArgs))
            }
        }.parse()
    }
}
