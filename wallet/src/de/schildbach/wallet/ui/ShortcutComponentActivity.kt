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
import android.content.Intent
import android.os.Bundle
import androidx.appcompat.app.AppCompatActivity
import dagger.hilt.android.AndroidEntryPoint
import de.schildbach.wallet.WalletApplication
import de.schildbach.wallet_test.R
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.FlowPreview
import javax.inject.Inject
import org.dash.wallet.common.WalletLoadAware
import org.dash.wallet.common.LaunchWalletLoadWait

@SuppressLint("Registered")
@AndroidEntryPoint
open class ShortcutComponentActivity : AppCompatActivity(), WalletLoadAware {
    @Inject lateinit var walletApplication: WalletApplication


    private val launchWalletLoadWait = LaunchWalletLoadWait()

    override fun onCreate(savedInstanceState: Bundle?) {
        // This screen skipped the main-thread wait for the launch's wallet
        // load (WalletLoadAware). While it runs the screen waits in place and
        // is created again afterwards (LaunchWalletLoadWait). Decided before
        // super.onCreate, which restores saved fragments
        // (QuickReceiveActivity's navigation host) that read the wallet: the
        // waiting screen restores none and keeps that state for the screen
        // created again. The injected fields are not set yet here.
        val waiting = launchWalletLoadWait.begin(application, savedInstanceState)
        super.onCreate(if (waiting) null else launchWalletLoadWait.stateToRestore(savedInstanceState))
        if (waiting) {
            launchWalletLoadWait.hold(this, R.drawable.splash_background)
        } else {
            launchWalletLoadWait.restoreDeliveredIntent(this)
        }
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        launchWalletLoadWait.onNewIntent(this, intent)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        launchWalletLoadWait.onSaveInstanceState(outState)
    }

    /**
     * True when the subclass must stop its onCreate: the screen is waiting for
     * the launch's wallet load (it is created again afterwards), or it was
     * finished for want of a usable wallet.
     */
    open fun finishIfNotInitialized(): Boolean {
        if (launchWalletLoadWait.waiting) return true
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
