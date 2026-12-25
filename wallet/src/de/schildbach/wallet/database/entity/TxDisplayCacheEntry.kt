/*
 * Copyright 2024 Dash Core Group.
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

package de.schildbach.wallet.database.entity

import android.content.Context
import android.graphics.Bitmap
import android.text.format.DateUtils
import androidx.annotation.DrawableRes
import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.PrimaryKey
import de.schildbach.wallet.ui.transactions.TransactionRowView
import de.schildbach.wallet_test.R
import org.bitcoinj.core.Coin
import org.bitcoinj.utils.ExchangeRate
import org.bitcoinj.utils.Fiat
import org.dash.wallet.common.data.entity.SwapOrderStatus
import org.dash.wallet.common.util.ResourceString

/**
 * Caches fully-rendered display data for each transaction row so the home screen can
 * show transactions immediately on startup without accessing the wallet.
 *
 * No Android resource IDs are stored — icon and background are stored as stable enum
 * constants ([ICON_*], [BG_*]) that survive app upgrades; title and status are stored
 * as resolved strings.
 *
 * The table is kept up-to-date by reactive observers:
 *  - full rebuild after [wrapAllTransactions] completes
 *  - targeted upserts when transaction metadata or contacts change
 *
 * Room's built-in [PagingSource] reads from this table directly, sorted newest-first
 * by [time].  Room auto-invalidates the pager when any row changes.
 */
@Entity(tableName = "tx_display_cache")
data class TxDisplayCacheEntry(
    /** Unique row id: txId (hex) for individual transactions, groupId for CoinJoin. */
    @PrimaryKey val rowId: String,
    /** Resolved display title (e.g. "Received", "CoinJoin mixing"). Never a resource ID. */
    val title: String,
    /** Transaction value in satoshis (negative = sent). */
    val valueSatoshis: Long,
    /** Stable icon type constant — see [ICON_*] companions. Converted to drawable at display time. */
    val iconType: Int,
    /** Stable background type constant — see [BG_*] companions. Converted to style at display time. */
    val iconBgType: Int,
    /** Resolved confirmation/status text (e.g. "Processing…"). Empty string if none. */
    val statusText: String,
    /** User memo / payment comment. */
    val comment: String,
    /** Number of underlying transactions (> 1 for CoinJoin groups). */
    val transactionAmount: Int,
    /** Epoch-millis of the primary transaction's update time. Used for ORDER BY in paging query. */
    val time: Long,
    val hasErrors: Boolean,
    /** Service name (e.g. "uphold") or null for plain sends/receives. */
    val service: String?,
    /** [SwapOrderStatus] name of the DEX swap this tx funded, or null if it isn't a swap. */
    val swapStatus: String? = null,
    /** Currency code of the historical exchange rate (e.g. "USD"), or null if unknown. */
    val exchangeRateFiatCode: String?,
    /** Fiat value of the historical exchange rate in smallest fiat unit, or null if unknown. */
    val exchangeRateFiatValue: Long?,
    /** DashPay contact username, or null for non-contact transactions. */
    val contactUsername: String?,
    /** DashPay contact display name, or null for non-contact transactions. */
    val contactDisplayName: String?,
    /** DashPay contact avatar URL, or null for non-contact transactions. */
    val contactAvatarUrl: String?,
    /** DashPay contact identity/user ID (Base58 identifier), or null for non-contact transactions.
     *  Persisted so that the reconstructed [DashPayProfile] in [toTransactionRowView] carries the
     *  correct userId instead of accidentally re-using [rowId] (which is a transaction hex). */
    val contactUserId: String?,
    /**
     * Bitmask used for SQL-side filtering: the Home filter categories the row belongs to
     * ([FLAG_SENT], [FLAG_RECEIVED], [FLAG_REWARDS], [FLAG_MASTERNODE], [FLAG_GIFT_CARD],
     * [FLAG_SHIELDED_SENT], [FLAG_SHIELDED_RECEIVED]) plus [FLAG_COINJOIN]. A row with no
     * category bit shows only when every offered category is selected.
     */
    val filterFlags: Int = 0,
    /** Hex id of the merchant/service icon bitmap in the `icon_bitmaps` table, or null if none.
     *  The bitmap itself is not cached here — it is re-loaded at display time from the
     *  [TransactionMetadataProvider] so the row stays small. See [toTransactionRowView]. */
    val customIconId: String? = null,
    /**
     * Which history the row belongs to: [SOURCE_L1] (a Core transaction, `rowId` = txid
     * hex or a CoinJoin/CrowdNode group id) or [SOURCE_SHIELDED] (an SDK shielded-pool
     * activity entry, `rowId` = `shielded:<accountIndex>:<entryIdHex>`, see
     * [de.schildbach.wallet.service.platform.sdk.shieldedHistoryRowId]). The two writers
     * own disjoint row sets: the L1 writers never delete or count [SOURCE_SHIELDED] rows
     * (their row ids cannot collide either, thanks to the prefix), and the shielded sync
     * only ever replaces [SOURCE_SHIELDED] rows. Added in schema version 23.
     */
    @ColumnInfo(defaultValue = "0")
    val source: Int = SOURCE_L1,
    /**
     * Route/context text shown in a pill next to the row's time — e.g. "Platform →
     * Shielded", a shielded memo, or a shortened recipient address — or null for none.
     * Resolved text, never a resource id. Added in schema version 24.
     */
    @ColumnInfo(defaultValue = "NULL")
    val routeLabel: String? = null,
    /**
     * True for a move between the wallet's own balances (an internal transfer): the
     * amount renders WITHOUT a +/− sign. Display only — [valueSatoshis] keeps its sign
     * (and every consumer of it its meaning). Added in schema version 24.
     */
    @ColumnInfo(defaultValue = "0")
    val signless: Boolean = false
) {
    companion object {
        // ── Row source constants (stable, persisted) ─────────────────────────────────
        const val SOURCE_L1 = 0
        const val SOURCE_SHIELDED = 1

        /**
         * Credits a signed app request moved ([de.schildbach.wallet.ui.more.connections.sign.SignHistory]),
         * `rowId` = `signed:…`. Neither the L1 writers nor the shielded sync touch these rows.
         */
        const val SOURCE_SIGNED = 2

        // ── Icon type constants (stable across app versions) ────────────────────────
        const val ICON_RECEIVED  = 0
        const val ICON_SENT      = 1
        const val ICON_INTERNAL  = 2
        const val ICON_ERROR     = 3
        const val ICON_GIFT_CARD = 4
        const val ICON_COINJOIN  = 5
        // 6 was ICON_CROWDNODE; do not reuse
        const val ICON_CONVERT   = 7

        // ── Filter flag bitmask constants ────────────────────────────────────────────
        const val FLAG_SENT      = 1
        const val FLAG_RECEIVED  = 2
        const val FLAG_GIFT_CARD = 4
        const val FLAG_COINJOIN = 8

        /** A coinbase payout (mining or masternode reward): never [FLAG_RECEIVED] too. Schema 25. */
        const val FLAG_REWARDS = 16

        /** A masternode special tx (ProRegTx, ProUpServTx, ProUpRegTx, ProUpRevTx), and nothing else. Schema 25. */
        const val FLAG_MASTERNODE = 32

        /**
         * Value leaving the shielded pool, or a Core asset lock paying into Shielded
         * (dashwallet-ios `TransactionFilterCategory.shieldedSent`). Schema 25.
         */
        const val FLAG_SHIELDED_SENT = 64

        /**
         * Value arriving in the shielded pool, or this wallet's own withdrawal from Shielded
         * paid out on Core (dashwallet-ios `.shieldedReceived`; never [FLAG_RECEIVED] too). Schema 25.
         */
        const val FLAG_SHIELDED_RECEIVED = 128

        /**
         * The category bits whose meaning is "what kind of movement this is": every flag
         * except [FLAG_GIFT_CARD] and [FLAG_COINJOIN], which decorate a row independently.
         * [withExclusiveCategories] replaces exactly these.
         */
        const val MOVEMENT_CATEGORY_FLAGS = FLAG_SENT or FLAG_RECEIVED or FLAG_REWARDS or FLAG_MASTERNODE or
            FLAG_SHIELDED_SENT or FLAG_SHIELDED_RECEIVED

        /**
         * [flags] with its movement categories ([MOVEMENT_CATEGORY_FLAGS]) replaced by
         * [categories]; the gift-card and CoinJoin bits are kept. Pure.
         */
        fun withExclusiveCategories(flags: Int, categories: Int): Int =
            (flags and MOVEMENT_CATEGORY_FLAGS.inv()) or (categories and MOVEMENT_CATEGORY_FLAGS)

        // ── Background type constants ────────────────────────────────────────────────
        const val BG_RECEIVED = 0
        const val BG_SENT     = 1
        const val BG_ERROR    = 2
        const val BG_ORANGE   = 3
        const val BG_NONE     = 4

        /** Cached date/time format — same as [TxResourceMapper.dateTimeFormat] but avoids instantiation. */
        private const val DATE_TIME_FORMAT = DateUtils.FORMAT_SHOW_TIME

        /** The drawable for a stable [iconType] constant ([ICON_*]); unknown types render as received. */
        @DrawableRes
        fun iconResFor(iconType: Int): Int = when (iconType) {
            ICON_SENT      -> R.drawable.ic_transaction_sent
            ICON_INTERNAL  -> R.drawable.ic_internal
            ICON_ERROR     -> R.drawable.ic_transaction_failed
            ICON_GIFT_CARD -> R.drawable.ic_gift_card_tx
            ICON_COINJOIN  -> R.drawable.ic_coinjoin_mixing_group
            ICON_CONVERT   -> R.drawable.ic_convert_circle
            else           -> R.drawable.ic_transaction_received
        }

        /** Convert a [TransactionRowView] (which uses current resource IDs) to a cache entry. */
        fun fromTransactionRowView(
            row: TransactionRowView,
            context: Context,
            filterFlags: Int = 0,
            customIconId: String? = null
        ): TxDisplayCacheEntry {
            val iconType = when (row.icon) {
                R.drawable.ic_transaction_sent        -> ICON_SENT
                R.drawable.ic_internal                -> ICON_INTERNAL
                R.drawable.ic_transaction_failed      -> ICON_ERROR
                R.drawable.ic_gift_card_tx            -> ICON_GIFT_CARD
                R.drawable.ic_coinjoin_mixing_group   -> ICON_COINJOIN
                R.drawable.ic_convert_circle          -> ICON_CONVERT
                else                                  -> ICON_RECEIVED
            }
            val iconBgType = when (row.iconBackground) {
                R.style.TxSentBackground     -> BG_SENT
                R.style.TxErrorBackground    -> BG_ERROR
                R.style.TxOrangeBackground   -> BG_ORANGE
                R.style.TxNoBackground       -> BG_NONE
                else                         -> BG_RECEIVED
            }
            val title = row.title?.format(context.resources) ?: ""
            val statusText = if (row.statusRes > 0) context.getString(row.statusRes) else ""
            return TxDisplayCacheEntry(
                rowId                  = row.id,
                title                  = title,
                valueSatoshis          = row.value.value,
                iconType               = iconType,
                iconBgType             = iconBgType,
                statusText             = statusText,
                comment                = row.comment,
                transactionAmount      = row.transactionAmount,
                time                   = row.time,
                hasErrors              = row.hasErrors,
                service                = row.service,
                swapStatus             = row.swapStatus?.name,
                exchangeRateFiatCode   = row.exchangeRate?.fiat?.currencyCode,
                exchangeRateFiatValue  = row.exchangeRate?.fiat?.value,
                contactUsername        = row.contact?.username,
                contactDisplayName     = row.contact?.displayName,
                contactAvatarUrl       = row.contact?.avatarUrl,
                contactUserId          = row.contact?.userId,
                filterFlags            = filterFlags,
                customIconId           = customIconId,
                routeLabel             = row.routeLabel,
                signless               = row.signless
            )
        }
    }

    /**
     * The row's stored fiat rate (DASH → [exchangeRateFiatCode]), or null when it has
     * none or the stored pair is unusable. The Home row and the shielded detail sheet
     * render it the same way.
     */
    fun exchangeRateOrNull(): ExchangeRate? {
        val code = exchangeRateFiatCode ?: return null
        val value = exchangeRateFiatValue ?: return null
        return try {
            ExchangeRate(Coin.COIN, Fiat.valueOf(code, value))
        } catch (_: IllegalArgumentException) {
            null
        }
    }

    /**
     * Convert back to [TransactionRowView] for the adapter, optionally injecting [contact]
     * and the merchant/service [iconBitmap] (re-loaded from metadata, since it isn't cached
     * in this table). When [iconBitmap] is non-null the adapter renders it as the primary
     * icon — e.g. the gift card merchant logo — instead of the static [iconType] drawable.
     */
    fun toTransactionRowView(
        contact: DashPayProfile? = null,
        iconBitmap: Bitmap? = null
    ): TransactionRowView {
        val iconRes = iconResFor(iconType)
        val bgRes = when (iconBgType) {
            BG_SENT    -> R.style.TxSentBackground
            BG_ERROR   -> R.style.TxErrorBackground
            BG_ORANGE  -> R.style.TxOrangeBackground
            BG_NONE    -> R.style.TxNoBackground
            else       -> R.style.TxReceivedBackground
        }
        val rate = exchangeRateOrNull()
        // A row with a persisted contactUsername ALWAYS reconstructs a contact, even if
        // contactUserId is somehow missing (userId falls back to "" — the adapter renders
        // the avatar treatment either way and only enables the profile click when the
        // userId is real). Requiring BOTH fields made such a row fall through to the bare
        // direction drawable despite carrying contact attribution in the DB.
        val resolvedContact = contact ?: if (!contactUsername.isNullOrEmpty()) {
            DashPayProfile(
                userId        = contactUserId ?: "",
                username      = contactUsername,
                displayName   = contactDisplayName ?: "",
                avatarUrl     = contactAvatarUrl ?: ""
            )
        } else null
        return TransactionRowView(
            title             = if (title.isNotEmpty()) ResourceString(resolvedText = title) else null,
            id                = rowId,
            value             = Coin.valueOf(valueSatoshis),
            exchangeRate      = rate,
            contact           = resolvedContact,
            icon              = iconRes,
            iconBitmap        = iconBitmap,    // merchant/service logo re-injected from metadata
            iconBackground    = bgRes,
            statusRes         = -1,      // use statusText field instead for cached rows
            comment           = comment,
            transactionAmount = transactionAmount,
            time              = time,
            timeFormat        = DATE_TIME_FORMAT,
            hasErrors         = hasErrors,
            service           = service,
            txWrapper         = null,
            statusText        = statusText.ifEmpty { null },
            swapStatus        = swapStatus?.let { name ->
                SwapOrderStatus.entries.firstOrNull { it.name == name }
            },
            routeLabel        = routeLabel?.ifEmpty { null },
            signless          = signless
        )
    }
}