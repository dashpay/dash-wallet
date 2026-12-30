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

package de.schildbach.wallet.di

import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import de.schildbach.wallet.service.platform.sdk.AppRequests
import de.schildbach.wallet.service.platform.sdk.MissingKeys
import de.schildbach.wallet.service.platform.sdk.OwnIdentityWithdrawals
import de.schildbach.wallet.service.platform.sdk.SdkDashPayKeyProvisioning
import de.schildbach.wallet.ui.more.connections.WalletDashConnectLinks
import de.schildbach.wallet.ui.more.connections.sign.ActiveSignerStore
import de.schildbach.wallet.ui.more.connections.sign.AppTransitionSigner
import de.schildbach.wallet.ui.more.connections.sign.AwaitedTopUps
import de.schildbach.wallet.ui.more.connections.sign.DashPaySignConfig
import de.schildbach.wallet.ui.more.connections.sign.HomeSignHistory
import de.schildbach.wallet.ui.more.connections.sign.SdkAppTransitionSigner
import de.schildbach.wallet.ui.more.connections.sign.SdkSignWallet
import de.schildbach.wallet.ui.more.connections.sign.SignHistory
import de.schildbach.wallet.ui.more.connections.sign.SignRecordStore
import de.schildbach.wallet.ui.more.connections.sign.SignTopUp
import de.schildbach.wallet.ui.more.connections.sign.SignWallet
import de.schildbach.wallet.ui.more.connections.sign.SignedAppRequests
import de.schildbach.wallet.ui.more.connections.sign.WalletSignTopUp
import org.dash.wallet.common.services.DashConnectLinks
import javax.inject.Singleton

/** Bindings for `dashpay://sign` requests. */
@Module
@InstallIn(SingletonComponent::class)
abstract class DashPaySignModule {
    @Singleton
    @Binds
    abstract fun bindAppTransitionSigner(signer: SdkAppTransitionSigner): AppTransitionSigner

    @Binds
    abstract fun bindSignRecordStore(store: DashPaySignConfig): SignRecordStore

    @Binds
    abstract fun bindActiveSignerStore(store: DashPaySignConfig): ActiveSignerStore

    @Binds
    abstract fun bindOwnIdentityWithdrawals(store: DashPaySignConfig): OwnIdentityWithdrawals

    @Binds
    abstract fun bindAwaitedTopUps(store: DashPaySignConfig): AwaitedTopUps

    @Binds
    abstract fun bindAppRequests(requests: SignedAppRequests): AppRequests

    @Binds
    abstract fun bindSignWallet(wallet: SdkSignWallet): SignWallet

    @Binds
    abstract fun bindSignTopUp(topUp: WalletSignTopUp): SignTopUp

    @Binds
    abstract fun bindSignHistory(history: HomeSignHistory): SignHistory

    @Binds
    abstract fun bindDashConnectLinks(links: WalletDashConnectLinks): DashConnectLinks

    @Binds
    abstract fun bindMissingKeys(keys: SdkDashPayKeyProvisioning): MissingKeys
}
