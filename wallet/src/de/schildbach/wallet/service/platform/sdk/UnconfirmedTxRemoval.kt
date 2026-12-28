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

import androidx.sqlite.db.SimpleSQLiteQuery
import androidx.sqlite.db.SupportSQLiteDatabase

/*
 * "Remove if Not on Network": the store half of removing transactions of this wallet that the
 * network never accepted, so the coins they tried to spend can be spent again and the coins they
 * claimed to pay in are no longer counted.
 *
 * Such transactions come in chains. The case that started this: a shielded withdrawal's Core
 * transaction was never mined and Platform issued it again under a new id; a payment had already
 * spent the first one's output, so that payment can never confirm either, and the dead withdrawal
 * stays in the store as money that does not exist. Removing the payment alone would hand that
 * money back to coin selection. So a removal covers the transaction the user picked, the
 * unconfirmed transactions it depends on that the network does not have either, and everything
 * unconfirmed that spends any of them (`UnconfirmedTxRemovalService.request`).
 *
 * The SDK has no call that removes a transaction. What it has is the load path: at start-up the
 * engine rebuilds its transactions, UTXOs and spent outpoints from the rows of the SDK database
 * (`PlatformWalletManager.loadPersistedWallets`). So the removal is done on those rows, and only
 * at a point where no engine exists to write them back: after the database is opened and before
 * the wallets are loaded, at start-up ([DashSdkServiceImpl]'s bootstrap) or in an in-place
 * reload of the wallet manager. A removal the user asks for is therefore recorded first
 * ([OwedUnconfirmedTxRemoval]), and the blockchain service then reloads the wallets at once; a
 * process death in between leaves it to the next start.
 */

/** The SDK `transactions.context` of a row no block and no InstantSend lock has confirmed. */
internal const val TX_CONTEXT_MEMPOOL = 0

/** The SDK `transactions.direction` of a payment into the wallet. */
internal const val TX_DIRECTION_INCOMING = 0

/** The SDK `transactions.direction` of a payment out of the wallet. */
internal const val TX_DIRECTION_OUTGOING = 1

/** What the SDK store says about a transaction a removal is asked for; null columns are never read. */
internal data class UnconfirmedTxRemovalRow(
    val context: Int,
    val blockHeight: Int,
    val direction: Int,
    val transactionTypeKind: Int,
    /** When the wallet first recorded it, Unix seconds; 0 when the store does not know. */
    val firstSeenSecs: Long,
    /** The shared row's direction, which may differ from the wallet's own [direction]. */
    val sharedDirection: Int = direction
) {
    /** Neither a block nor a lock in the row itself; the app's InstantSend table is asked separately. */
    val unconfirmedInStore: Boolean get() = context == TX_CONTEXT_MEMPOOL && blockHeight <= 0
}

/** Why a transaction can, or cannot, be removed. Only [ELIGIBLE] allows it. */
enum class UnconfirmedTxRemovalEligibility {
    ELIGIBLE,

    /** The SDK store has no row for it. */
    NOT_FOUND,

    /** A block or an InstantSend lock has confirmed it. */
    CONFIRMED,

    /**
     * A kind whose removal needs more than its rows: an asset lock (its recovery bookmark would
     * track and send it again), a CoinJoin step, a coinbase, or a move inside the wallet.
     */
    NOT_A_REMOVABLE_KIND,

    /** It neither spends nor pays any coin of this wallet. */
    NOT_THIS_WALLET
}

/**
 * Whether the transaction behind [row] may be removed. It must be unconfirmed: an InstantSend
 * lock ([instantSendLocked], which the app records in its own table because the SDK never writes
 * that context on Android) or a block makes it final, and a removal would then hide a payment
 * that happened. And it must be a plain payment out of the wallet, or a receive of any kind but
 * the ones [UnconfirmedTxRemovalEligibility.NOT_A_REMOVABLE_KIND] names (so a withdrawal that
 * Platform has since replaced qualifies), and not one whose kind the store has not recorded yet.
 * Pure.
 *
 * @param row the store's row, or null when it has none
 * @param instantSendLocked whether the app has recorded an InstantSend lock for it
 * @param touchesWallet whether a TXO of the active wallet is spent by it or was created by it
 */
internal fun unconfirmedTxRemovalEligibility(
    row: UnconfirmedTxRemovalRow?,
    instantSendLocked: Boolean,
    touchesWallet: Boolean
): UnconfirmedTxRemovalEligibility = when {
    row == null -> UnconfirmedTxRemovalEligibility.NOT_FOUND
    !row.unconfirmedInStore || instantSendLocked -> UnconfirmedTxRemovalEligibility.CONFIRMED
    !isRemovableKind(row) -> UnconfirmedTxRemovalEligibility.NOT_A_REMOVABLE_KIND
    !touchesWallet -> UnconfirmedTxRemovalEligibility.NOT_THIS_WALLET
    else -> UnconfirmedTxRemovalEligibility.ELIGIBLE
}

/** Both directions must allow it: a removal deletes the shared row, so a disagreement keeps it. */
private fun isRemovableKind(row: UnconfirmedTxRemovalRow): Boolean =
    isRemovableKind(row, row.direction) && isRemovableKind(row, row.sharedDirection)

private fun isRemovableKind(row: UnconfirmedTxRemovalRow, direction: Int): Boolean = when (direction) {
    TX_DIRECTION_OUTGOING -> row.transactionTypeKind == TX_TYPE_KIND_STANDARD
    // Not the not-yet-populated sentinel either: it could stand for any special kind, an asset
    // lock included, whose recovery would then track and send it again.
    TX_DIRECTION_INCOMING -> row.transactionTypeKind != TX_TYPE_KIND_ASSET_LOCK &&
        row.transactionTypeKind != TX_TYPE_KIND_COINJOIN &&
        row.transactionTypeKind != TX_TYPE_KIND_COINBASE &&
        row.transactionTypeKind != TX_TYPE_KIND_UNKNOWN
    else -> false
}

/**
 * Reads what [unconfirmedTxRemovalEligibility] needs for [wireTxid]; null when there is no row.
 * [walletId] picks whose direction is read ([walletFigureSql]); a caller that reads no direction
 * leaves it out.
 */
internal fun readUnconfirmedTxRemovalRow(
    db: SupportSQLiteDatabase,
    wireTxid: ByteArray,
    walletId: ByteArray? = null
): UnconfirmedTxRemovalRow? =
    db.query(
        SimpleSQLiteQuery(
            "SELECT tx.context, tx.blockHeight, ${walletFigureSql("direction")}, tx.transactionTypeKind, " +
                "tx.firstSeen, tx.direction FROM transactions tx $WALLET_ACCOUNTING_JOIN_SQL WHERE tx.txid = ?",
            arrayOf<Any?>(walletId, wireTxid)
        )
    ).use { cursor ->
        if (cursor.moveToFirst()) {
            UnconfirmedTxRemovalRow(
                context = cursor.getInt(0),
                blockHeight = cursor.getInt(1),
                direction = cursor.getInt(2),
                transactionTypeKind = cursor.getInt(3),
                firstSeenSecs = cursor.getLong(4).coerceAtLeast(0L),
                sharedDirection = cursor.getInt(5)
            )
        } else {
            null
        }
    }

/** How many TXOs of [walletId] the store has as spent by [wireTxid] or created by it. */
internal fun countWalletCoinsTouchedBy(db: SupportSQLiteDatabase, walletId: ByteArray, wireTxid: ByteArray): Int =
    db.query(
        SimpleSQLiteQuery(
            "SELECT COUNT(*) FROM txos WHERE walletId = ? AND (spendingTxid = ? OR txid = ?)",
            arrayOf<Any?>(walletId, wireTxid, wireTxid)
        )
    ).use { cursor -> if (cursor.moveToFirst()) cursor.getInt(0) else 0 }

/** The transactions that created the TXOs of [walletId] which [wireTxid] spends: its parents in this wallet. */
internal fun walletParentsOf(db: SupportSQLiteDatabase, walletId: ByteArray, wireTxid: ByteArray): List<ByteArray> =
    queryTxids(
        db,
        "SELECT DISTINCT txid FROM txos WHERE walletId = ? AND spendingTxid = ? AND txid IS NOT NULL",
        walletId, wireTxid
    )

/** The transactions the store has as spending a TXO of [walletId] that [wireTxid] created: its children. */
internal fun walletSpendersOf(db: SupportSQLiteDatabase, walletId: ByteArray, wireTxid: ByteArray): List<ByteArray> =
    queryTxids(
        db,
        "SELECT DISTINCT spendingTxid FROM txos WHERE walletId = ? AND txid = ? AND spendingTxid IS NOT NULL",
        walletId, wireTxid
    )

private fun queryTxids(db: SupportSQLiteDatabase, sql: String, vararg args: Any?): List<ByteArray> =
    db.query(SimpleSQLiteQuery(sql, args)).use { cursor ->
        val out = ArrayList<ByteArray>()
        while (cursor.moveToNext()) out += cursor.getBlob(0)
        out
    }

/** What [exciseUnconfirmedTransaction] did. */
internal enum class UnconfirmedTxExcision {
    /** The row is gone, the coins it spent are unspent again and the coins it created are gone. */
    EXCISED,

    /** There was no row: an earlier pass removed it, or the store never had it. */
    ALREADY_GONE,

    /** The store now holds it in a block or as locked: left exactly as it is. */
    KEPT_CONFIRMED,

    /** It touches none of [exciseUnconfirmedTransaction]'s wallet's coins: left exactly as it is. */
    KEPT_NOT_THIS_WALLET,

    /**
     * A transaction still in the store spends one of its outputs. Deleting it would delete the
     * coin that one spends from under it: left exactly as it is.
     */
    KEPT_SPENT_BY_ANOTHER
}

/**
 * Removes the unconfirmed transaction [wireTxid] of [walletId] from the SDK store, in one
 * database transaction: the TXOs it spent become unspent again, its input reservations
 * (`pending_inputs`) are deleted, then its row, which takes its own outputs with it (a foreign
 * key of the SDK schema).
 *
 * The state is read again inside the transaction, so a row that gained a block since the removal
 * was asked for is kept, and so is one whose output another transaction still in the store
 * spends: the transactions of a chain are therefore excised children first
 * ([applyOwedUnconfirmedTxRemovals]). Safe to repeat: a second call finds no row. Must run while
 * no SDK engine is loaded, or the engine writes the row back from memory.
 *
 * @throws Exception when the store cannot be read or written; nothing is changed then
 */
internal fun exciseUnconfirmedTransaction(
    db: SupportSQLiteDatabase,
    walletId: ByteArray,
    wireTxid: ByteArray
): UnconfirmedTxExcision {
    db.beginTransaction()
    try {
        val row = readUnconfirmedTxRemovalRow(db, wireTxid)
        val outcome = when {
            row == null -> UnconfirmedTxExcision.ALREADY_GONE
            !row.unconfirmedInStore -> UnconfirmedTxExcision.KEPT_CONFIRMED
            countWalletCoinsTouchedBy(db, walletId, wireTxid) == 0 -> UnconfirmedTxExcision.KEPT_NOT_THIS_WALLET
            walletSpendersOf(db, walletId, wireTxid).isNotEmpty() -> UnconfirmedTxExcision.KEPT_SPENT_BY_ANOTHER
            else -> {
                db.execSQL(
                    "UPDATE txos SET isSpent = 0, spendingTxid = NULL, spendingInputIndex = NULL " +
                        "WHERE walletId = ? AND spendingTxid = ?",
                    arrayOf<Any?>(walletId, wireTxid)
                )
                // Its input reservations go too, also those whose foreign key the SDK left NULL
                // (the scalar spendingTxid is the one always set): the cascade below misses those.
                db.execSQL(
                    "DELETE FROM pending_inputs WHERE walletId = ? AND spendingTxid = ?",
                    arrayOf<Any?>(walletId, wireTxid)
                )
                db.execSQL("DELETE FROM transactions WHERE txid = ?", arrayOf<Any?>(wireTxid))
                UnconfirmedTxExcision.EXCISED
            }
        }
        db.setTransactionSuccessful()
        return outcome
    } finally {
        db.endTransaction()
    }
}

/** The lower-case display hex of a transaction id stored in wire (reversed) byte order. */
internal fun displayTxidHex(wireTxid: ByteArray): String =
    wireTxid.reversedArray().joinToString("") { "%02x".format(it) }
