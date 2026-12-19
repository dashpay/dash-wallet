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
package de.schildbach.wallet.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.annotation.WorkerThread
import dagger.hilt.android.AndroidEntryPoint
import de.schildbach.wallet.Constants
import de.schildbach.wallet.WalletApplication
import de.schildbach.wallet.data.WalletData
import org.bitcoinj.script.Script
import org.bitcoinj.utils.ContextPropagatingThreadFactory
import org.bitcoinj.wallet.Wallet
import org.bitcoinj.wallet.authentication.AuthenticationGroupExtension
import org.dash.wallet.common.Configuration
import org.dash.wallet.common.data.WalletUIConfig
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import javax.inject.Inject

/**
 * Handles `MY_PACKAGE_REPLACED` (an app update): upgrades the wallet, and may show the
 * inactivity reminder. It does not start syncing; that resumes when the app is opened.
 *
 * This is deliberately a separate receiver from [BootstrapReceiver], which handles
 * `BOOT_COMPLETED`, so that the update-time wallet work stays out of the boot receiver.
 * Apps targeting Android 15+ must not start a `dataSync` foreground service (the type
 * [BlockchainServiceImpl] declares) from a `BOOT_COMPLETED` receiver, and Play checks
 * this per receiver class.
 */
@AndroidEntryPoint
class PackageReplacedReceiver : BroadcastReceiver() {
    @Inject
    lateinit var application: WalletApplication

    @Inject
    lateinit var config: Configuration

    @Inject
    lateinit var walletData: WalletData

    @Inject
    lateinit var walletUIConfig: WalletUIConfig

    override fun onReceive(context: Context, intent: Intent) {
        log.info("got broadcast: {}", intent)
        if (intent.action != Intent.ACTION_MY_PACKAGE_REPLACED) {
            log.warn("ignoring unexpected action {}", intent.action)
            return
        }
        val result = goAsync()
        executor.execute {
            try {
                org.bitcoinj.core.Context.propagate(Constants.CONTEXT)
                onAsyncReceive(context)
            } finally {
                result.finish()
            }
        }
    }

    @WorkerThread
    private fun onAsyncReceive(context: Context) {
        // An app update cold-starts the process in the background, so the wallet may
        // still be loading off the main thread; the upgrade mutates it, so wait for the
        // load to finish outright.
        application.awaitWalletReadyForMutation()
        maybeUpgradeWallet(walletData.wallet)

        // DELIBERATELY DOES NOT START SYNCING. An update's foreground-service start
        // allowance is short (about 20 s) and the wallet load and maintenance above can use it
        // up, and a plain alarm gets no allowance of its own, so a start here could not be made
        // reliable. Syncing resumes when the user opens the app, as after a reboot
        // (see BootstrapReceiver).
        log.info("sync not started after the app update: syncing resumes when the app is opened")

        // if the app hasn't been used for a while and contains coins, maybe show reminder
        BootstrapReceiver.maybeShowInactivityNotification(application, config, walletData, walletUIConfig)
        application.myPackageReplaced = true

        // reset the notification explainer flag
        config.setShowNotificationsExplainer(true)
    }

    @WorkerThread
    private fun maybeUpgradeWallet(wallet: Wallet?) {
        log.info("maybe upgrading wallet")

        if (wallet == null) {
            // with version 7.0 and above it is possible to have the app installed without a wallet
            log.info("wallet does not exist, not upgrading the wallet file")
            return
        }

        // Maybe upgrade wallet from basic to deterministic, and maybe upgrade to the latest script type
        if (wallet.isDeterministicUpgradeRequired(Script.ScriptType.P2PKH) && !wallet.isEncrypted) {
            // upgrade from v1 wallet to v4 wallet
            wallet.upgradeToDeterministic(Script.ScriptType.P2PKH, null)
        }

        // for upgrades from version 9.0.0 to 9.0.3, there is a bug that requires rescanning
        // the transactions for protx related items
        val extension = wallet.extensions[AuthenticationGroupExtension.EXTENSION_ID]
        if (extension is AuthenticationGroupExtension) {
            // reset will rescan existing transactions and rebuild the authentication usage info
            extension.rescanWallet()
        }

        // Maybe upgrade wallet to secure chain
        try {
            wallet.doMaintenance(null, false)
        } catch (x: Exception) {
            log.error("failed doing wallet maintenance", x)
        }
    }

    companion object {
        private val log: Logger = LoggerFactory.getLogger(PackageReplacedReceiver::class.java)
        private val executor: Executor =
            Executors.newSingleThreadExecutor(ContextPropagatingThreadFactory("package-replaced"))
    }
}
