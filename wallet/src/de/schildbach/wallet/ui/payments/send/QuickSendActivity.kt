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

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.WindowManager
import androidx.core.os.bundleOf
import androidx.navigation.fragment.NavHostFragment
import dagger.hilt.android.AndroidEntryPoint
import de.schildbach.wallet.ui.ShortcutComponentActivity
import de.schildbach.wallet_test.R

/**
 * The external send flow ([ExternalSendFragment]) for a Core or Shielded destination the quick
 * scan (`SendCoinsQrActivity`: the lock screen's Scan to Send, the launcher shortcut, the widget)
 * read, while the wallet may be locked ([opensInQuickSend]). Like
 * [de.schildbach.wallet.ui.payments.QuickReceiveActivity] it shows no lock screen, so
 * `nav_quick_send` sets [ExternalSendViewModel.ARG_QUICK_SEND]: Basic mode's sources, the
 * balances hidden until the user authenticates, and the PIN or biometric asked on confirm. Not
 * exported, so only this app opens it.
 */
@AndroidEntryPoint
class QuickSendActivity : ShortcutComponentActivity() {

    companion object {
        private const val EXTRA_PREFILL = "prefill"

        fun createIntent(context: Context, prefill: String): Intent =
            Intent(context, QuickSendActivity::class.java).putExtra(EXTRA_PREFILL, prefill)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (finishIfNotInitialized()) {
            return
        }
        // The quick scan opens no lock screen or main screen, the two that start the service
        // (and with it the L1 engine) on a cold start; the older Send screen here started it too.
        walletApplication.startBlockchainService(false)
        setContentView(R.layout.activity_quick_send)
        val navHost = supportFragmentManager.findFragmentById(R.id.nav_host_fragment) as NavHostFragment
        // Set on every creation: a recreated controller restores its back stack from the saved
        // state (the arguments only start a fresh one), and the screen's own state keeps the edits.
        navHost.navController.setGraph(
            R.navigation.nav_quick_send,
            bundleOf(ExternalSendViewModel.ARG_PREFILL to intent.getStringExtra(EXTRA_PREFILL))
        )
    }

    // As the other send screens (SecureActivity): Recents keeps no preview of the destination,
    // the amount or a revealed balance.
    override fun onPause() {
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        super.onPause()
    }

    override fun onResume() {
        window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
        super.onResume()
    }
}
