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

package de.schildbach.wallet.ui.more.connections.sign

import android.content.Context
import dagger.hilt.android.qualifiers.ApplicationContext
import de.schildbach.wallet.database.dao.DashPayProfileDao
import de.schildbach.wallet.database.dao.ExchangeRatesDao
import de.schildbach.wallet.database.dao.TxDisplayCacheDao
import de.schildbach.wallet.database.entity.TxDisplayCacheEntry
import de.schildbach.wallet.service.DisplayCacheRefreshBus
import de.schildbach.wallet.service.platform.sdk.CREDITS_PER_DUFF
import de.schildbach.wallet.service.platform.sdk.DashSdkService
import de.schildbach.wallet.service.platform.sdk.OwnIdentityWithdrawals
import de.schildbach.wallet.service.platform.sdk.OwnWithdrawal
import de.schildbach.wallet.service.platform.sdk.PlatformActivityDetail
import de.schildbach.wallet.service.platform.sdk.boundWalletIdOrNull
import de.schildbach.wallet.service.platform.sdk.decodePlatformAddress
import de.schildbach.wallet.service.platform.sdk.sdkIsOwnCoreAddress
import de.schildbach.wallet.service.platform.sdk.shortenForRow
import de.schildbach.wallet.service.platform.sdk.walletIdFromHex
import de.schildbach.wallet_test.R
import kotlinx.coroutines.CancellationException
import org.bitcoinj.core.Base58
import org.dash.wallet.common.data.WalletUIConfig
import org.dash.wallet.common.money.Dash
import org.dash.wallet.common.money.Fiat
import org.dash.wallet.common.payments.parsers.AddressNetwork
import org.dash.wallet.common.util.Constants
import org.dashfoundation.dashsdk.identity.ParsedStateTransition
import org.dashfoundation.dashsdk.identity.StateTransitionParser
import org.slf4j.LoggerFactory
import java.math.BigInteger
import java.util.UUID
import javax.inject.Inject

/** Puts what a request moved into the Home history, as the wallet's own sends are. */
interface SignHistory {
    /**
     * Adds the rows of a confirmed request, unless its wallet was reset meanwhile ([isKept]). Adding the
     * same one again changes nothing.
     */
    suspend fun add(record: SignRecord, isKept: suspend () -> Boolean)

    /** Adds a top-up that has no other trace: one from Core or Shielded gets its row from there. */
    suspend fun addTopUp(walletId: String, amount: Dash)
}

private const val ROW_PREFIX = "signed:"
private const val ROUTE_IDENTITY = "identity"
private const val ROUTE_PLATFORM = "platform"
private const val ROUTE_TOP_UP = "topup"
private const val ROUTE_CORE = "core"
private const val ROUTE_OTHER = "other"

/**
 * `signed:<route>:<id>:<index>:<recipient>`: the recipient is part of the id, which keeps the detail sheet
 * complete.
 */
fun isSignedRowId(rowId: String): Boolean = rowId.startsWith(ROW_PREFIX)

/** Where the credits of one row went. */
internal data class SignedMove(
    val credits: BigInteger,
    /** An identity id or an address in full. */
    val recipient: String,
    val route: String,
    val contact: Contact? = null,
    val username: String? = null
) {
    class Contact(val id: String, val username: String, val displayName: String, val avatarUrl: String)
}

/** Home shows whole duffs; the exact credits were on the approval sheet. */
internal fun signedRow(
    move: SignedMove,
    id: String,
    index: Int,
    time: Long,
    resolve: (Int, String?) -> String
): TxDisplayCacheEntry {
    val isOwn = move.route != ROUTE_OTHER
    val duffs = ceilToDuffs(move.credits)
    val contactName = move.contact?.let { it.displayName.ifEmpty { it.username } }
    return TxDisplayCacheEntry(
        rowId = "$ROW_PREFIX${move.route}:$id:$index:${move.recipient}",
        title = when {
            isOwn -> resolve(R.string.transaction_row_internal_transfer, null)
            contactName != null -> resolve(R.string.transaction_row_sent_to, contactName)
            else -> resolve(R.string.transaction_row_status_sent, null)
        },
        valueSatoshis = -duffs,
        iconType = if (isOwn) TxDisplayCacheEntry.ICON_INTERNAL else TxDisplayCacheEntry.ICON_SENT,
        iconBgType = TxDisplayCacheEntry.BG_SENT,
        statusText = "",
        comment = "",
        transactionAmount = 1,
        time = time,
        hasErrors = false,
        service = null,
        exchangeRateFiatCode = null,
        exchangeRateFiatValue = null,
        contactUsername = move.contact?.username,
        contactDisplayName = move.contact?.displayName,
        contactAvatarUrl = move.contact?.avatarUrl,
        contactUserId = move.contact?.id,
        // A top-up counts as sent, as the ones from Core and Shielded do.
        filterFlags = if (isOwn && move.route != ROUTE_TOP_UP) 0 else TxDisplayCacheEntry.FLAG_SENT,
        source = TxDisplayCacheEntry.SOURCE_SIGNED,
        routeLabel = routeOf(move.route)?.let { resolve(it, null) } ?: move.username ?: shortenForRow(move.recipient),
        signless = isOwn
    )
}

private fun routeOf(route: String): Int? = when (route) {
    ROUTE_IDENTITY -> R.string.transaction_route_identity_to_identity
    ROUTE_PLATFORM -> R.string.transaction_route_identity_to_platform
    ROUTE_TOP_UP -> R.string.transaction_route_platform_to_identity
    else -> null
}

/** What the detail sheet shows for [row], or null when its id is not one [signedRow] writes. */
internal fun signedActivityDetail(row: TxDisplayCacheEntry): PlatformActivityDetail? {
    val parts = row.rowId.removePrefix(ROW_PREFIX).split(':', limit = 4)
    if (!isSignedRowId(row.rowId) || parts.size != 4) return null
    val (route, _, _, recipient) = parts
    val isTopUp = route == ROUTE_TOP_UP
    val isOwn = routeOf(route) != null
    return PlatformActivityDetail(
        titleRes = if (isOwn) R.string.transaction_row_internal_transfer else R.string.transaction_details_amount_sent,
        iconType = row.iconType,
        principalDuffs = -row.valueSatoshis,
        outgoing = true,
        signless = row.signless,
        feeDuffs = null,
        timestampMs = row.time,
        statusRes = R.string.transaction_details_status_confirmed,
        memo = null,
        routeRes = routeOf(route),
        fromBalanceRes = if (isTopUp) {
            R.string.external_send_balance_name_platform
        } else {
            R.string.external_send_balance_name_identity
        },
        toBalanceRes = when (route) {
            ROUTE_PLATFORM -> R.string.external_send_balance_name_platform
            ROUTE_IDENTITY, ROUTE_TOP_UP -> R.string.external_send_balance_name_identity
            else -> null
        },
        toAddress = recipient.takeIf { !isOwn },
        ownAddress = recipient.takeIf { isOwn && it.isNotEmpty() }
    )
}

class HomeSignHistory @Inject constructor(
    private val service: DashSdkService,
    private val rows: TxDisplayCacheDao,
    private val refreshBus: DisplayCacheRefreshBus,
    private val exchangeRates: ExchangeRatesDao,
    private val walletUIConfig: WalletUIConfig,
    private val ownWithdrawals: OwnIdentityWithdrawals,
    private val wallet: SignWallet,
    private val profiles: DashPayProfileDao,
    @ApplicationContext private val context: Context
) : SignHistory {
    private companion object {
        private val log = LoggerFactory.getLogger(HomeSignHistory::class.java)
    }

    internal var clock: () -> Long = System::currentTimeMillis

    override suspend fun add(record: SignRecord, isKept: suspend () -> Boolean) {
        val effects = moneyEffects(StateTransitionParser.parse(record.signedBytes))
        val walletId = record.scope.walletId
        val moves = effects.map { move(it, walletId) }
        // Asked last, because naming the recipients can wait for the network.
        if (!isKept()) return
        // The payout is a Core transaction of this wallet, which gets the row.
        effects.zip(moves).forEach { (effect, move) ->
            if (effect is SignEffect.Withdrawal && move.route == ROUTE_CORE) {
                val duffs = effect.credits.divide(BigInteger.valueOf(CREDITS_PER_DUFF)).longValueExact()
                ownWithdrawals.add(OwnWithdrawal(move.recipient, duffs, effect.maxCoreFee))
            }
        }
        // The time of the confirmation, also when the row is written later.
        write(moves.filter { it.route != ROUTE_CORE }, record.transactionId, record.updatedAt)
    }

    override suspend fun addTopUp(walletId: String, amount: Dash) {
        if (service.boundWalletIdOrNull() != walletId) return
        write(listOf(SignedMove(creditsOf(amount), "", ROUTE_TOP_UP)), UUID.randomUUID().toString(), clock())
    }

    private suspend fun move(effect: SignEffect, walletId: String): SignedMove = when (effect) {
        is SignEffect.CreditTransfer -> {
            val id = effect.recipientId
            if (isOwnIdentity(id, walletId)) {
                SignedMove(effect.credits, id, ROUTE_IDENTITY)
            } else {
                val person = wallet.people(listOf(id))[id]
                val contact = person?.takeIf { it.isContact }?.username?.let { username ->
                    val profile = profiles.loadByUserId(id)
                    SignedMove.Contact(id, username, profile?.displayName.orEmpty(), profile?.avatarUrl.orEmpty())
                }
                SignedMove(effect.credits, id, ROUTE_OTHER, contact, person?.username)
            }
        }
        is SignEffect.ToAddress -> SignedMove(
            effect.credits,
            effect.address,
            if (isOwnPlatformAddress(effect.address, walletId)) ROUTE_PLATFORM else ROUTE_OTHER
        )
        is SignEffect.Withdrawal -> {
            val address = checkNotNull(effect.address)
            val route = if (isOwnCoreAddress(address, walletId)) ROUTE_CORE else ROUTE_OTHER
            SignedMove(effect.credits, address, route)
        }
        else -> throw IllegalArgumentException("Moves no money")
    }

    private suspend fun write(moves: List<SignedMove>, id: String, time: Long) {
        if (moves.isEmpty()) return
        val rate = rateOrNull()
        val entries = moves.mapIndexed { index, move ->
            signedRow(move, id, index, time) { text, argument ->
                if (argument == null) context.getString(text) else context.getString(text, argument)
            }.copy(exchangeRateFiatCode = rate?.currencyCode, exchangeRateFiatValue = rate?.value)
        }
        rows.insertMissing(entries)
        refreshBus.signalChanged()
        log.info("dashpay sign: added {} history row(s)", entries.size)
    }

    /** The row is worth more than the rate it shows. */
    private suspend fun rateOrNull(): Fiat? = try {
        val code = walletUIConfig.getPreservingErrors(WalletUIConfig.SELECTED_CURRENCY)
            ?: Constants.DEFAULT_EXCHANGE_CURRENCY
        exchangeRates.getExchangeRateForCurrency(code)?.fiat
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        log.warn("dashpay sign: no exchange rate for the history: {}", e.javaClass.simpleName)
        null
    }

    private suspend fun database() = checkNotNull(service.databaseOrNull()) { "No SDK database" }

    private fun bytes(walletId: String) = checkNotNull(walletIdFromHex(walletId)) { "Malformed wallet id" }

    private suspend fun isOwnIdentity(id: String, walletId: String): Boolean =
        database().identityDao().getByIdentityId(Base58.decode(id))?.walletId?.contentEquals(bytes(walletId)) == true

    private suspend fun isOwnCoreAddress(address: String, walletId: String): Boolean =
        sdkIsOwnCoreAddress(database(), bytes(walletId), address)

    private suspend fun isOwnPlatformAddress(address: String, walletId: String): Boolean {
        val network = AddressNetwork.fromId(de.schildbach.wallet.Constants.NETWORK_PARAMETERS.id)
        val hash = decodePlatformAddress(address, network)?.hash ?: return false
        return database().platformAddressDao().getByWalletAndAddressHash(bytes(walletId), hash) != null
    }
}

/** The effects that move credits to someone or somewhere; fees, purchases and votes have no row yet. */
internal fun moneyEffects(transition: ParsedStateTransition): List<SignEffect> = try {
    describe(transition).effects.filter {
        it is SignEffect.CreditTransfer || it is SignEffect.ToAddress ||
            it is SignEffect.Withdrawal && it.address != null
    }
} catch (e: IncompleteDescriptionException) {
    // Only a request that disables keys is described with more than its own bytes.
    emptyList()
}
