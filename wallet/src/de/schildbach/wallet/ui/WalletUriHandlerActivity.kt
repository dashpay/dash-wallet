/*
 * Copyright 2024 Dash Core Group.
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

package de.schildbach.wallet.ui

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import androidx.localbroadcastmanager.content.LocalBroadcastManager
import de.schildbach.wallet.Constants
import de.schildbach.wallet.WalletApplication
import de.schildbach.wallet.data.freshReceiveAddressOffMain
import kotlinx.coroutines.launch
import de.schildbach.wallet.integration.android.BitcoinIntegration
import de.schildbach.wallet.ui.main.MainActivity
import de.schildbach.wallet.ui.send.SendCoinsActivity
import de.schildbach.wallet.ui.util.InputParser.WalletUriParser
import de.schildbach.wallet.ui.util.WalletUri
import de.schildbach.wallet_test.R
import org.bitcoinj.wallet.Wallet
import org.dash.wallet.common.data.PaymentIntent
import org.dash.wallet.common.ui.BaseAlertDialogBuilder
import org.dash.wallet.integrations.coinbase.CoinbaseConstants
import org.dash.wallet.integrations.uphold.ui.UpholdPortalFragment
import org.dash.wallet.common.services.ReceiveAddressUnavailableException
import org.dash.wallet.common.afterLaunchWalletLoad
import org.dash.wallet.common.WalletLoadAware

/**
 * The only purpose of this Activity is to handle all so called Wallet Uris
 * providing simple and convenient Inter App Communication.
 * It could not be handled directly by WalletActivity, since it is configured
 * as a singleTask and doesn't support startActivityForResult(...) pattern.
 */
class WalletUriHandlerActivity : AppCompatActivity(), WalletLoadAware {
    companion object {
        private const val REQUEST_CODE_SEND_FROM_WALLET_URI = 1
    }

    private var wallet: Wallet? = null
    private lateinit var walletUriResultLauncher: ActivityResultLauncher<Intent>

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        walletUriResultLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            var resultIntent: Intent? = null
            if (result.resultCode == Activity.RESULT_OK) {
                val data = result.data
                val requestData = intent.data
                val transactionHash = BitcoinIntegration.transactionHashFromResult(data)
                resultIntent = WalletUri.createPaymentResult(requestData, transactionHash)
            }
            setResult(result.resultCode, resultIntent)
            finish()
        }
        // The launch's wallet load may still be running (a link that started
        // the app): this screen skipped the main-thread wait for it
        // (WalletLoadAware) and waits here instead, keeping its caller's result.
        val walletApplication = application as WalletApplication
        afterLaunchWalletLoad(walletApplication) {
            // Degraded first (see LockScreenActivity.onCreate): during a safe-mode
            // retry reading the wallet would wait on the main thread for the
            // retry's parse. A degraded launch has no usable wallet either way.
            wallet = if (walletApplication.isWalletLoadDegraded) null else walletApplication.wallet
            handleIntent(intent)
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        // The first request is handled again, as before the wallet-load wait:
        // the result callbacks read getIntent().data, and a request still in
        // flight (an address being generated) must be answered with its own
        // data, never a later one's. Until the waiter onCreate registered has
        // run (it sets the wallet just before it handles the request: the
        // load is still running, or it waits for this screen to be in front),
        // that waiter handles it, once: handling it here too would open it
        // twice (two send screens for one payment request). A degraded launch
        // has no wallet either, and this screen is finishing then.
        if (wallet == null) return
        handleIntent(getIntent())
    }

    private fun handleIntent(intent: Intent) {
        if (redirectDegradedWallet(application as WalletApplication)) return
        if (wallet == null) {
            setResult(RESULT_CANCELED)
            finish()
            return
        }

        intent.data?.let { intentUri ->
            val action = intent.action
            val scheme = intentUri.scheme

            if (Intent.ACTION_VIEW == action && Constants.WALLET_URI_SCHEME == scheme) {
                if (intentUri.host.equals("brokers", ignoreCase = true)) {
                    val activityIntent = Intent(this, MainActivity::class.java)
                    activityIntent.putExtra("uri", intentUri)
                    activityIntent.addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP)
                    activityIntent.addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP)

                    if (intentUri.path?.contains("uphold") == true) {
                        activityIntent.setAction(UpholdPortalFragment.AUTH_RESULT_ACTION)
                        LocalBroadcastManager.getInstance(this).sendBroadcast(activityIntent)
                    } else if (intentUri.path?.contains("coinbase") == true) {
                        activityIntent.setAction(CoinbaseConstants.AUTH_RESULT_ACTION)
                        LocalBroadcastManager.getInstance(this).sendBroadcast(activityIntent)
                    }
                    finish()
                } else {
                    object : WalletUriParser(intentUri) {
                        override fun handlePaymentIntent(paymentIntent: PaymentIntent, forceInstantSend: Boolean) {
                            val intent = Intent(this@WalletUriHandlerActivity, SendCoinsActivity::class.java)
                            intent.action = SendCoinsActivity.ACTION_SEND_FROM_WALLET_URI
                            intent.putExtra(SendCoinsActivity.INTENT_EXTRA_PAYMENT_INTENT, paymentIntent)
                            walletUriResultLauncher.launch(intent)
                        }

                        override fun handleMasterPublicKeyRequest(sender: String) {
                            val confirmationMessage =
                                getString(R.string.wallet_uri_handler_public_key_request_dialog_msg, sender)
                            showConfirmationDialog(confirmationMessage, positiveBtnClickCreateMasterKey)
                        }

                        override fun handleAddressRequest(sender: String) {
                            val confirmationMessage =
                                getString(R.string.wallet_uri_handler_address_request_dialog_msg, sender)
                            showConfirmationDialog(confirmationMessage, positiveBtnClickCreateAddress)
                        }

                        override fun error(x: Exception, messageResId: Int, vararg messageArgs: Any) {
                            // The handler is transparent: the error must be shown, and the handler
                            // must end however the dialog goes away (button, Back, outside touch).
                            val baseAlertDialogBuilder = BaseAlertDialogBuilder(this@WalletUriHandlerActivity)
                            baseAlertDialogBuilder.message = getString(messageResId, *messageArgs)
                            baseAlertDialogBuilder.neutralText = getString(R.string.button_dismiss)
                            baseAlertDialogBuilder.dismissAction = {
                                setResult(RESULT_CANCELED)
                                finish()
                            }
                            baseAlertDialogBuilder.buildAlertDialog().show()
                        }
                    }.parse()
                }
            }
        }
    }

    private val appName: String
        get() {
            val applicationInfo = applicationInfo
            val stringId = applicationInfo.labelRes
            return if (stringId == 0) applicationInfo.nonLocalizedLabel.toString() else getString(stringId)
        }

    private fun showConfirmationDialog(message: String, onPositiveButtonClickListener: Function0<Unit>) {
        val confirmationAlertDialogBuilder = BaseAlertDialogBuilder(this)
        confirmationAlertDialogBuilder.title = getString(R.string.app_name)
        confirmationAlertDialogBuilder.message = message
        confirmationAlertDialogBuilder.positiveText = getString(R.string.button_ok)
        confirmationAlertDialogBuilder.positiveAction = onPositiveButtonClickListener
        confirmationAlertDialogBuilder.negativeText = getString(R.string.button_cancel)
        confirmationAlertDialogBuilder.negativeAction = negativeButtonClickListener
        confirmationAlertDialogBuilder.buildAlertDialog().show()
    }

    private val negativeButtonClickListener = {
        this@WalletUriHandlerActivity.setResult(RESULT_CANCELED)
        finish()
    }

    private val positiveBtnClickCreateMasterKey = {
        val watchingKey = wallet!!.watchingKey.serializePubB58(wallet!!.networkParameters)
        val requestData = intent.data
        val result = WalletUri.createMasterPublicKeyResult(
            requestData, watchingKey, null,
            appName
        )
        setResult(RESULT_OK, result)
        finish()
    }

    private val positiveBtnClickCreateAddress = {
        // OFF THE MAIN THREAD: this runs from a dialog click on Main, and
        // dashj's freshReceiveAddress() forces a synchronous full-wallet
        // save (measured 1.2s at 215 friend chains) — see
        // freshReceiveAddressOffMain.
        lifecycleScope.launch {
            try {
                val address = (application as WalletApplication).freshReceiveAddressOffMain()
                val requestData = intent.data
                val result = WalletUri.createAddressResult(requestData, address.toString(), appName)
                setResult(RESULT_OK, result)
            } catch (ex: ReceiveAddressUnavailableException) {
                // Handing the calling app the held dashj chain's frozen address
                // would have it advertise an already-paid address on our behalf
                // (SR-03). Decline instead; the caller can ask again.
                setResult(RESULT_CANCELED)
            }
            finish()
        }
        Unit
    }
}
