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

package de.schildbach.wallet.ui.dashpay

import de.schildbach.wallet.WalletApplication
import de.schildbach.wallet.database.AppDatabase
import de.schildbach.wallet.service.platform.PlatformService
import de.schildbach.wallet.service.platform.sdk.SdkIdentityQueries
import de.schildbach.wallet.service.platform.sdk.SdkProfileQueries
import de.schildbach.wallet.service.platform.sdk.SdkUsernameQueries
import de.schildbach.wallet.service.platform.sdk.SdkVotingQueries
import io.mockk.mockk

/** A real [PlatformRepo] whose collaborators are all relaxed mocks; stub [walletApplication] as needed. */
fun testPlatformRepo(
    walletApplication: WalletApplication = mockk(relaxed = true),
    sdkIdentityQueries: SdkIdentityQueries = mockk(relaxed = true),
    sdkUsernameQueries: SdkUsernameQueries = mockk(relaxed = true),
    sdkVotingQueries: SdkVotingQueries = mockk(relaxed = true),
    sdkProfileQueries: SdkProfileQueries = mockk(relaxed = true),
    appDatabase: AppDatabase = mockk(relaxed = true),
    platform: PlatformService = mockk(relaxed = true)
) = PlatformRepo(
    walletApplication = walletApplication,
    appDatabase = appDatabase,
    platform = platform,
    dashPayConfig = mockk(relaxed = true),
    sdkUsernameQueries = sdkUsernameQueries,
    sdkVotingQueries = sdkVotingQueries,
    sdkProfileQueries = sdkProfileQueries,
    identityCreationStatus = mockk(relaxed = true),
    sdkIdentityQueries = sdkIdentityQueries
)
