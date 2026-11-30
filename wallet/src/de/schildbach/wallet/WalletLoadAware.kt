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

package de.schildbach.wallet

/**
 * An activity that is created without waiting for the launch's wallet load.
 *
 * Every launch parses the wallet off the main thread, and WalletApplication
 * makes each new activity wait for that parse in onActivityPreCreated, on the
 * main thread. On a large wallet that wait lasts seconds, and a Back press
 * during it is an input-dispatch ANR (12.0.2 report, 2026-11-28).
 *
 * An activity marked with this interface skips that wait. Before anything that
 * reads the wallet (its own code, a base class's, a view model's) it checks
 * [WalletApplication.isLaunchWalletLoadInProgress] and, while the load runs,
 * either waits for it without blocking the main thread
 * ([WalletApplication.whenLaunchWalletLoadFinishes]) or hands over to
 * OnboardingActivity, which does.
 */
interface WalletLoadAware
