/*
 * Copyright 2023 Dash Core Group.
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

package de.schildbach.wallet.database

import android.net.Uri
import androidx.room.TypeConverter
import de.schildbach.wallet.data.InvitationLinkData
import de.schildbach.wallet.database.entity.IdentityCreationState
import de.schildbach.wallet.database.entity.IdentityStatus
import de.schildbach.wallet.database.entity.UsernameStatus
import org.dashj.platform.dpp.identity.Identity
import org.dash.wallet.common.data.entity.BlockchainState
import org.bitcoinj.core.Coin
import org.bitcoinj.core.Sha256Hash
import org.dash.wallet.common.data.TxId
import org.dashj.platform.sdk.KeyType
import java.util.*
import kotlin.collections.ArrayList

class BlockchainStateRoomConverters {

    @TypeConverter
    fun fromImpedimentsEnumSet(value: String?): MutableSet<BlockchainState.Impediment> {
        val impedimentSet = EnumSet.noneOf(BlockchainState.Impediment::class.java)
        if (value == null || value.isEmpty()) {
            return impedimentSet
        }

        for (v in value.split(",")) {
            impedimentSet.add(BlockchainState.Impediment.values()[v.toInt()])
        }
        return impedimentSet
    }

    @TypeConverter
    fun toImpedimentsString(impediments: MutableSet<BlockchainState.Impediment>): String {
        val sb = StringBuilder()
        impediments.forEach {
            if (sb.isNotEmpty()) {
                sb.append(",")
            }
            sb.append(it.ordinal)
        }
        return sb.toString()
    }

    @TypeConverter
    fun toIdentityCreationState(value: Int): IdentityCreationState {
        return IdentityCreationState.values()[value]
    }

    @TypeConverter
    fun fromIdentityCreationState(identityCreationState: IdentityCreationState): Int {
        return identityCreationState.ordinal
    }

    @TypeConverter
    fun fromSha256Hash(hash: Sha256Hash?): ByteArray? {
        return hash?.bytes
    }

    @TypeConverter
    fun toSha256Hash(bytes: ByteArray?): Sha256Hash? {
        return bytes?.let { Sha256Hash.wrap(it) }
    }

    @TypeConverter
    fun fromTxId(hash: TxId?): ByteArray? {
        return hash?.bytes
    }

    @TypeConverter
    fun toTxId(bytes: ByteArray?): TxId? {
        return bytes?.let { TxId.wrap(it) }
    }

    @TypeConverter
    fun toNeutralCoin(value: Long): org.dash.wallet.common.money.Coin =
        org.dash.wallet.common.money.Coin.valueOf(value)

    @TypeConverter
    fun fromNeutralCoin(coin: org.dash.wallet.common.money.Coin?): Long = coin?.value ?: 0L

    @TypeConverter
    fun toUsernameStatus(value: Int): UsernameStatus {
        return UsernameStatus.values()[value]
    }

    @TypeConverter
    fun fromUsernameStatus(usernameStatus: UsernameStatus?): Int {
        return usernameStatus?.value ?: UsernameStatus.NOT_PRESENT.value
    }

    @TypeConverter
    fun toRegistrationStatus(value: Int): IdentityStatus? {
        return if (value > -1) IdentityStatus.values()[value] else null
    }

    @TypeConverter
    fun fromRegistrationStatus(registrationStatus: IdentityStatus?): Int {
        return registrationStatus?.ordinal ?: -1
    }

    @TypeConverter
    fun toCurrentMainKeyType(value: Int): KeyType? {
        return if (value > -1) KeyType.entries[value] else null
    }

    @TypeConverter
    fun fromCurrentMainKeyType(currentMainKeyType: KeyType?): Int {
        return currentMainKeyType?.ordinal ?: -1
    }

    @TypeConverter
    fun toArrayList(data: String?): ArrayList<String>? {
        return data?.run { ArrayList(data.split(",")) }
    }

    @TypeConverter
    fun fromArrayList(data: ArrayList<String>?): String? {
        return data?.joinToString(",")
    }

    @TypeConverter
    fun fromIdentity(identity: Identity?): ByteArray? {
        return identity?.toBuffer()
    }

    @Deprecated("this is not available")
    @TypeConverter
    fun toIdentity(data: ByteArray?): Identity? {
        return data?.run {
            return try {
                null
                //PlatformRepo.getInstance().platform.dpp.identity.createFromBuffer(data)
            } catch (e: Exception) {
                null
            }
        }
    }

    @TypeConverter
    fun fromInvitationLinkData(invite: InvitationLinkData?): String? {
        return invite?.link?.toString()
    }

    @TypeConverter
    fun toInvitationLinkData(data: String?): InvitationLinkData? {
        return data?.run {
            InvitationLinkData(Uri.parse(data), false)
        }
    }

    @TypeConverter
    fun toCoin(value: Long): Coin = Coin.valueOf(value)

    @TypeConverter
    fun fromCoin(coin: Coin?) = coin?.value ?: 0L
}