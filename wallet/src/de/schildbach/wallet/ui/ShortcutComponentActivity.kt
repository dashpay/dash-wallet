/*
 * Copyright 2019 Dash Core Group
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *    http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package de.schildbach.wallet.ui

import android.annotation.SuppressLint
import android.os.Bundle
import androidx.appcompat.app.AppCompatActivity
import dagger.hilt.android.AndroidEntryPoint
import de.schildbach.wallet.WalletApplication
import de.schildbach.wallet.WalletLoadAware
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.FlowPreview
import javax.inject.Inject

@SuppressLint("Registered")
@AndroidEntryPoint
open class ShortcutComponentActivity : AppCompatActivity(), WalletLoadAware {
    @Inject lateinit var walletApplication: WalletApplication


    /** Set when [onCreate] handed this screen over to the loading screen. */
    private var handedOverWhileWalletLoads = false

    override fun onCreate(savedInstanceState: Bundle?) {
        // This screen skipped the main-thread wait for the launch's wallet
        // load (WalletLoadAware). Decided before super.onCreate, which restores
        // saved fragments (QuickReceiveActivity's navigation host) that read
        // the wallet: a screen that hands over restores none, and its intent
        // is opened again after the load. A restored screen waits in place
        // with its saved state (see LockScreenActivity.onCreate). The injected
        // fields are not set yet here.
        val handOver = handsOverWhileWalletLoads(
            application as? WalletApplication,
            restoring = savedInstanceState != null
        )
        super.onCreate(if (handOver) null else savedInstanceState)
        if (handOver) {
            handedOverWhileWalletLoads = redirectWhileWalletLoads(walletApplication)
        }
    }

    open fun finishIfNotInitialized(): Boolean {
        if (handedOverWhileWalletLoads) return true
        // Degraded first (see LockScreenActivity.onCreate): a widget or
        // shortcut can open this during a safe-mode retry, when reading the
        // wallet would wait on the main thread for the retry's parse.
        if (redirectDegradedWallet(walletApplication)) return true
        if (walletApplication.wallet == null) {
            startActivity(OnboardingActivity.createIntent(this))
            finish()
            return true
        }
        return false
    }
}
