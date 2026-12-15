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

package de.schildbach.wallet.service.platform.sdk

import android.content.Context
import androidx.datastore.preferences.core.stringPreferencesKey
import org.dash.wallet.common.WalletDataProvider
import org.dash.wallet.common.data.BaseConfig
import org.dashfoundation.dashsdk.identity.IdentityPubkey
import javax.inject.Inject
import javax.inject.Singleton

/**
 * The own rows an asset-lock identity registration committed to, per wallet
 * and identity slot, so a resume of that lock registers exactly those rows.
 *
 * From SDK 5.2.0-int05 a new identity's keys are Rust's
 * (`IdentityRegistration.newIdentityKeys`), chosen for the protocol version
 * the network proves when they are asked for. A resume may run after an
 * upgrade (or a restart), when asking again could return another set, larger
 * than the lock was funded for. The SDK's tracked lock records only the
 * outpoint and the slot, so the rows themselves are kept here, written before
 * the lock is built.
 */
interface RegistrationKeyCommitments {
    /** Records [ownRows] as the rows the registration at [identityIndex] commits to. Throws on failure. */
    suspend fun record(walletIdHex: String, identityIndex: Int, ownRows: List<IdentityPubkey>)

    /**
     * The rows recorded for [identityIndex], or null when none was ever
     * recorded. Throws when the store cannot be read or the record does not
     * decode: an unreadable record is not an absent one.
     */
    suspend fun committedOrThrow(walletIdHex: String, identityIndex: Int): List<IdentityPubkey>?
}

/** DataStore-backed [RegistrationKeyCommitments]; cleared with every other config on a wallet wipe. */
@Singleton
class RegistrationKeyCommitmentConfig @Inject constructor(
    context: Context,
    walletDataProvider: WalletDataProvider
) : BaseConfig(context, PREFERENCES_NAME, walletDataProvider), RegistrationKeyCommitments {

    override suspend fun record(walletIdHex: String, identityIndex: Int, ownRows: List<IdentityPubkey>) {
        set(key(walletIdHex, identityIndex), encodeCommittedRegistrationRows(ownRows))
    }

    override suspend fun committedOrThrow(walletIdHex: String, identityIndex: Int): List<IdentityPubkey>? =
        getPreservingErrors(key(walletIdHex, identityIndex))?.let { decodeCommittedRegistrationRows(it) }

    private fun key(walletIdHex: String, identityIndex: Int) =
        stringPreferencesKey("committed_rows.${walletIdHex.lowercase()}.$identityIndex")

    companion object {
        const val PREFERENCES_NAME = "identity_registration_keys"
    }
}
