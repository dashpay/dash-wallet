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

import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

class AppDatabaseMigrations {
    companion object {
        val migration11To12 =
            object : Migration(11, 12) {
                // Migrations for the CTX gift cards integration.
                // We save gift cards and merchant icons into the database.
                override fun migrate(database: SupportSQLiteDatabase) {
                    database.execSQL(
                        "ALTER TABLE transaction_metadata ADD COLUMN customIconId BLOB"
                    )
                    database.execSQL(
                        "CREATE TABLE IF NOT EXISTS icon_bitmaps (id BLOB NOT NULL PRIMARY KEY, " +
                            "imageData BLOB NOT NULL, originalUrl TEXT NOT NULL, " +
                            "height INTEGER NOT NULL, width INTEGER NOT NULL)"
                    )
                    database.execSQL(
                        "CREATE TABLE IF NOT EXISTS gift_cards (txId BLOB NOT NULL PRIMARY KEY, " +
                            "merchantName TEXT NOT NULL, price REAL NOT NULL, number TEXT, pin TEXT, " +
                            "barcodeValue TEXT, barcodeFormat TEXT, merchantUrl TEXT, note TEXT)"
                    )
                }
            }

        // This will handle the migration from Dash Wallet (db v12) to DashPay (db v17)
        val migration12To13 = object : Migration(12, 13) {
            override fun migrate(database: SupportSQLiteDatabase) {
                database.execSQL("CREATE TABLE `invitation_table` (`userId` TEXT NOT NULL, `txid` BLOB NOT NULL, `createdAt` INTEGER NOT NULL, `memo` TEXT NOT NULL, `sentAt` INTEGER NOT NULL, `acceptedAt` INTEGER NOT NULL, `shortDynamicLink` TEXT, `dynamicLink` TEXT, PRIMARY KEY(`userId`))")
                database.execSQL("CREATE TABLE `user_alerts` (`stringResId` INTEGER NOT NULL, `iconResId` INTEGER NOT NULL, `dismissed` INTEGER NOT NULL, `createdAt` INTEGER NOT NULL, PRIMARY KEY(`stringResId`))")
                database.execSQL("CREATE TABLE `dashpay_contact_request` (`userId` TEXT NOT NULL, `toUserId` TEXT NOT NULL, `accountReference` INTEGER NOT NULL, `encryptedPublicKey` BLOB NOT NULL, `senderKeyIndex` INTEGER NOT NULL, `recipientKeyIndex` INTEGER NOT NULL, `timestamp` INTEGER NOT NULL, `encryptedAccountLabel` BLOB, `autoAcceptProof` BLOB, PRIMARY KEY(`userId`, `toUserId`, `accountReference`))")
                database.execSQL("CREATE TABLE `dashpay_profile` (`userId` TEXT NOT NULL, `username` TEXT NOT NULL, `displayName` TEXT NOT NULL, `publicMessage` TEXT NOT NULL, `avatarUrl` TEXT NOT NULL, `avatarHash` BLOB, `avatarFingerprint` BLOB, `createdAt` INTEGER NOT NULL, `updatedAt` INTEGER NOT NULL, PRIMARY KEY(`userId`))")
                //database.execSQL("CREATE TABLE `blockchain_identity` (`creationState` INTEGER NOT NULL, `creationStateErrorMessage` TEXT, `username` TEXT, `userId` TEXT, `restoring` INTEGER NOT NULL, `identity` BLOB, `creditFundingTxId` BLOB, `usingInvite` INTEGER NOT NULL, `invite` TEXT, `preorderSalt` BLOB, `registrationStatus` INTEGER, `usernameStatus` INTEGER, `creditBalance` INTEGER, `activeKeyCount` INTEGER, `totalKeyCount` INTEGER, `keysCreated` INTEGER, `currentMainKeyIndex` INTEGER, `currentMainKeyType` INTEGER, `id` INTEGER NOT NULL, PRIMARY KEY(`id`))")
                // database.execSQL("CREATE TABLE `transaction_metadata` (`txId` BLOB NOT NULL, `timestamp` INTEGER NOT NULL, `value` INTEGER NOT NULL, `type` TEXT NOT NULL, `taxCategory` TEXT, `currencyCode` TEXT, `rate` TEXT, `memo` TEXT NOT NULL, `service` TEXT, `customIconId` BLOB, PRIMARY KEY(`txId`))")
                //database.execSQL("CREATE TABLE `address_metadata` (`address` TEXT NOT NULL, `isInput` INTEGER NOT NULL, `taxCategory` TEXT NOT NULL, `service` TEXT NOT NULL, PRIMARY KEY(`address`, `isInput`))")
                database.execSQL(
                    "CREATE TABLE IF NOT EXISTS `transaction_metadata_cache` (`cacheTimestamp` INTEGER NOT NULL, " +
                        "`txId` BLOB NOT NULL, `sentTimestamp` INTEGER, `taxCategory` TEXT, `currencyCode` TEXT, " +
                        "`rate` TEXT, `memo` TEXT, `service` TEXT, `customIconUrl` TEXT, " +
                        "`giftCardNumber` TEXT, `giftCardPin` TEXT, `merchantName` TEXT, `originalPrice` REAL, " +
                        "`barcodeValue` TEXT, `barcodeFormat` TEXT, `merchantUrl` TEXT, " +
                        "`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL)"
                )
                database.execSQL(
                    "CREATE TABLE IF NOT EXISTS `transaction_metadata_platform` (`id` TEXT NOT NULL, " +
                        "`timestamp` INTEGER NOT NULL, `txId` BLOB NOT NULL, `sentTimestamp` INTEGER, " +
                        "`taxCategory` TEXT, `currencyCode` TEXT, `rate` REAL, `memo` TEXT, `service` TEXT, " +
                        "`customIconUrl` TEXT, `giftCardNumber` TEXT, `giftCardPin` TEXT, `merchantName` TEXT, " +
                        "`originalPrice` REAL, `barcodeValue` TEXT, `barcodeFormat` TEXT, `merchantUrl` TEXT, " +
                        "PRIMARY KEY(`id`, `txId`))"
                )
                database.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS username_requests (`requestId` TEXT NOT NULL PRIMARY KEY,
                        `username` TEXT NOT NULL, `normalizedLabel` TEXT NOT NULL, `createdAt` INTEGER NOT NULL, `identity` TEXT NOT NULL,
                        `link` TEXT, `votes` INTEGER NOT NULL, `lockVotes` INTEGER NOT NULL, `isApproved` INTEGER NOT NULL);
                    """
                )
            }
        }

        val migration13to14 = object : Migration(13, 14) {
            override fun migrate(database: SupportSQLiteDatabase) {
                database.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `imported_masternode_keys` (
                        `proTxHash` BLOB NOT NULL, 
                        `address` TEXT NOT NULL, 
                        `votingPrivateKey` BLOB NOT NULL, 
                        `votingPublicKey` BLOB NOT NULL, 
                        `votingPubKeyHash` BLOB NOT NULL, 
                        PRIMARY KEY(`proTxHash`)
                    );
                    """
                )
                database.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `username_votes` (
                        `id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, 
                        `username` TEXT NOT NULL, 
                        `identity` TEXT NOT NULL, 
                        `type` TEXT NOT NULL, 
                        `timestamp` INTEGER NOT NULL
                    )
                    """
                )
            }

        }

        val migration14to15 = object : Migration(14, 15) {
            override fun migrate(database: SupportSQLiteDatabase) {
                database.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `topup_table` (
                        `txId` BLOB NOT NULL, 
                        `toUserId` TEXT NOT NULL, 
                        `workId` TEXT NOT NULL, 
                        `creditedAt` INTEGER NOT NULL, 
                        PRIMARY KEY(`txId`)
                    )
                    """
                )
            }
        }

        val migration16to17 = object : Migration(16, 17) {
            override fun migrate(database: SupportSQLiteDatabase) {
                database.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `tx_display_cache` (
                        `rowId` TEXT NOT NULL,
                        `title` TEXT NOT NULL,
                        `valueSatoshis` INTEGER NOT NULL,
                        `iconType` INTEGER NOT NULL,
                        `iconBgType` INTEGER NOT NULL,
                        `statusText` TEXT NOT NULL,
                        `comment` TEXT NOT NULL,
                        `transactionAmount` INTEGER NOT NULL,
                        `time` INTEGER NOT NULL,
                        `hasErrors` INTEGER NOT NULL,
                        `service` TEXT,
                        `exchangeRateFiatCode` TEXT,
                        `exchangeRateFiatValue` INTEGER,
                        `contactUsername` TEXT,
                        `contactDisplayName` TEXT,
                        `contactAvatarUrl` TEXT,
                        `contactUserId` TEXT,
                        `filterFlags` INTEGER NOT NULL,
                        PRIMARY KEY(`rowId`)
                    )
                    """
                )
                database.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `tx_group_cache` (
                        `groupId` TEXT NOT NULL,
                        `txId` TEXT NOT NULL,
                        `wrapperType` TEXT NOT NULL,
                        `groupDate` TEXT NOT NULL,
                        `sortOrder` INTEGER NOT NULL,
                        PRIMARY KEY(`groupId`, `txId`)
                    )
                    """
                )
                database.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_tx_group_cache_txId` ON `tx_group_cache`(`txId`)"
                )
            }
        }

        val migration17to18 = object : Migration(17, 18) {
            override fun migrate(database: SupportSQLiteDatabase) {
                // gift_cards changed its primary key from txId alone to (txId, index),
                // and gained an `index` column. SQLite can't alter primary keys in-place,
                // so recreate the table and copy existing rows with index defaulting to 0.
                database.execSQL(
                    "CREATE TABLE IF NOT EXISTS `gift_cards_new` (`txId` BLOB NOT NULL, " +
                        "`merchantName` TEXT NOT NULL, `price` REAL NOT NULL, `number` TEXT, `pin` TEXT, " +
                        "`barcodeValue` TEXT, `barcodeFormat` TEXT, `merchantUrl` TEXT, `note` TEXT, " +
                        "`index` INTEGER NOT NULL, PRIMARY KEY(`txId`, `index`))"
                )
                database.execSQL(
                    "INSERT INTO `gift_cards_new` SELECT `txId`, `merchantName`, `price`, `number`, `pin`, " +
                        "`barcodeValue`, `barcodeFormat`, `merchantUrl`, `note`, 0 FROM `gift_cards`"
                )
                database.execSQL("DROP TABLE `gift_cards`")
                database.execSQL("ALTER TABLE `gift_cards_new` RENAME TO `gift_cards`")
            }
        }

        val migration18to19 = object : Migration(18, 19) {
            override fun migrate(database: SupportSQLiteDatabase) {
                // Collapsed CTX redeem-URL / gift card backup migration. None of the
                // intermediate versions (19, 20, 21) ever shipped past master (v18), so
                // the column additions are merged into a single 18 -> 19 step:
                //  - gift_cards gains `redeemUrlChallenge` (CTX redeem-URL challenge).
                //  - the transaction metadata backup tables gain `order` (PiggyCards
                //    order ID), `giftCardChallenge` (CTX redeem-URL challenge), and
                //    `index` (which gift card the metadata refers to when a single
                //    transaction has multiple gift cards).
                // `order` and `index` are SQL keywords, so they must be quoted.
                database.execSQL(
                    "ALTER TABLE `gift_cards` ADD COLUMN `redeemUrlChallenge` TEXT"
                )
                database.execSQL(
                    "ALTER TABLE `transaction_metadata_cache` ADD COLUMN `order` TEXT"
                )
                database.execSQL(
                    "ALTER TABLE `transaction_metadata_cache` ADD COLUMN `giftCardChallenge` TEXT"
                )
                database.execSQL(
                    "ALTER TABLE `transaction_metadata_cache` ADD COLUMN `index` INTEGER"
                )
                database.execSQL(
                    "ALTER TABLE `transaction_metadata_platform` ADD COLUMN `order` TEXT"
                )
                database.execSQL(
                    "ALTER TABLE `transaction_metadata_platform` ADD COLUMN `giftCardChallenge` TEXT"
                )
                database.execSQL(
                    "ALTER TABLE `transaction_metadata_platform` ADD COLUMN `index` INTEGER"
                )
            }
        }

        val migration19to20 = object : Migration(19, 20) {
            override fun migrate(database: SupportSQLiteDatabase) {
                // tx_display_cache gains `customIconId` — the hex id of the merchant/service
                // icon bitmap in `icon_bitmaps`. Used to re-load the gift card merchant logo
                // at display time (the bitmap itself is not cached in this table). Existing
                // rows default to NULL and show the static icon until the cache is rebuilt or
                // the transaction's metadata is next observed.
                database.execSQL(
                    "ALTER TABLE `tx_display_cache` ADD COLUMN `customIconId` TEXT"
                )
            }
        }

        val migration20to21 = object : Migration(20, 21) {
            override fun migrate(database: SupportSQLiteDatabase) {
                // Tracking of DEX sell swaps (Maya / SwapKit / NEAR Intents) by the DASH tx
                // that funded them. `depositAddress` is the inbound address the DASH was sent
                // to; NEAR Intents swaps are tracked by it when the hash lookup fails.
                database.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `swap_orders` (
                        `txId` BLOB NOT NULL,
                        `service` TEXT NOT NULL,
                        `provider` TEXT,
                        `fromAsset` TEXT NOT NULL,
                        `toAsset` TEXT NOT NULL,
                        `toAddress` TEXT NOT NULL,
                        `depositAddress` TEXT,
                        `expectedToAmount` TEXT,
                        `actualToAmount` TEXT,
                        `status` TEXT NOT NULL,
                        `outboundTxHash` TEXT,
                        `timestamp` INTEGER NOT NULL,
                        `finalisedAt` INTEGER,
                        `lastChecked` INTEGER NOT NULL,
                        PRIMARY KEY(`txId`)
                    )
                    """
                )
                database.execSQL("ALTER TABLE `tx_display_cache` ADD COLUMN `swapStatus` TEXT")
            }
        }

        val migration21to22 = object : Migration(21, 22) {
            override fun migrate(database: SupportSQLiteDatabase) {
                // App-owned persistence of engine-reported InstantSend locks. The SDK's
                // own mirror never records them (txos.isInstantLocked is a dead flag and
                // transactions.context goes 0 -> 3 without passing 1), so without this
                // table the lock evaporates with the in-process event: the asset-lock
                // funding preflight cannot count IS-locked coins as final, and a display
                // row whose lock event raced its insert stays "Processing" until a block.
                database.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `instant_send_locks` (
                        `txId` TEXT NOT NULL,
                        `lockedAtMs` INTEGER NOT NULL,
                        PRIMARY KEY(`txId`)
                    )
                    """
                )
            }
        }

        /**
         * The `tx_display_cache.source` discriminator: 0 = an L1 (Core) row, 1 = a shielded
         * pool activity row written by `ShieldedHistoryRowSync`. Every existing row is an L1
         * row, hence the default. Kept as a constant so the unit test checks the exact SQL.
         */
        internal const val SQL_22_TO_23_ADD_SOURCE =
            "ALTER TABLE `tx_display_cache` ADD COLUMN `source` INTEGER NOT NULL DEFAULT 0"

        val migration22to23 = object : Migration(22, 23) {
            override fun migrate(database: SupportSQLiteDatabase) {
                database.execSQL(SQL_22_TO_23_ADD_SOURCE)
            }
        }

        /**
         * `tx_display_cache.routeLabel`: the route/context text a row shows in a pill next to
         * its time ("Platform → Shielded", a memo, a shortened recipient), null for none.
         * Every existing row has none. Kept as a constant so the unit test checks the exact SQL.
         */
        internal const val SQL_23_TO_24_ADD_ROUTE_LABEL =
            "ALTER TABLE `tx_display_cache` ADD COLUMN `routeLabel` TEXT DEFAULT NULL"

        /**
         * `tx_display_cache.signless`: 1 for a move between the wallet's own balances, whose
         * amount renders without a +/− sign (its `valueSatoshis` keeps its sign for every
         * consumer). Every existing row is signed.
         */
        internal const val SQL_23_TO_24_ADD_SIGNLESS =
            "ALTER TABLE `tx_display_cache` ADD COLUMN `signless` INTEGER NOT NULL DEFAULT 0"

        val migration23to24 = object : Migration(23, 24) {
            override fun migrate(database: SupportSQLiteDatabase) {
                database.execSQL(SQL_23_TO_24_ADD_ROUTE_LABEL)
                database.execSQL(SQL_23_TO_24_ADD_SIGNLESS)
            }
        }

        /**
         * Schema 25 backfill of the Home filter's shielded categories on SHIELDED rows
         * (`source = 1`): their old SENT (1) becomes SHIELDED_SENT (64) and their old
         * RECEIVED (2) becomes SHIELDED_RECEIVED (128), and the plain bits go (dashwallet-ios
         * maps a shielded entry only to the shielded categories). The stored bits prove
         * this: the shielded planner set SENT exactly for an outgoing entry and RECEIVED for
         * any other. Its own next pass ([de.schildbach.wallet.service.platform.sdk.ShieldedHistoryRowSync],
         * which re-plans every shielded row on start) refines an INTERNAL entry to both bits.
         */
        internal const val SQL_24_TO_25_SHIELDED_ROWS =
            "UPDATE `tx_display_cache` SET `filterFlags` = (`filterFlags` & ~3) | " +
                "(CASE WHEN (`filterFlags` & 1) != 0 THEN 64 ELSE 0 END) | " +
                "(CASE WHEN (`filterFlags` & 2) != 0 THEN 128 ELSE 0 END) " +
                "WHERE `source` = 1"

        /**
         * Schema 25 backfill on the L1 own-pool moves: an L1 row is `signless` only when the
         * SDK row planner authored it as this wallet's own Core → Shielded shield (SENT) or
         * its own Shielded → Core unshield payout (RECEIVED) (`AssetLockKind.isPoolTransfer`;
         * no other L1 writer sets it). They become SHIELDED_SENT / SHIELDED_RECEIVED and lose
         * the plain bit, as `l1CategoryFlags` plans them now (dashwallet-ios: an own shield is
         * `.moved`, so not Sent; an own withdrawal receipt is not Received).
         */
        internal const val SQL_24_TO_25_L1_POOL_MOVES =
            "UPDATE `tx_display_cache` SET `filterFlags` = (`filterFlags` & ~3) | " +
                "(CASE WHEN (`filterFlags` & 1) != 0 THEN 64 ELSE 0 END) | " +
                "(CASE WHEN (`filterFlags` & 2) != 0 THEN 128 ELSE 0 END) " +
                "WHERE `source` = 0 AND `signless` = 1"

        /**
         * Schema 24 → 25: the Home filter's new category bits (Rewards 16, Masternode 32,
         * Shielded sent 64, Shielded received 128). No column changes; data only.
         *
         * Only what the stored columns PROVE is rewritten here ([SQL_24_TO_25_SHIELDED_ROWS],
         * [SQL_24_TO_25_L1_POOL_MOVES]). A coinbase, a masternode special tx or a Core → someone
         * else's Shielded payment cannot be told from its row (titles are localized text, the
         * route pill too), so those rows keep their flags and are re-flagged from their
         * source data after the upgrade, flags only and fail closed (a source that cannot be
         * read leaves the row as it is and is retried):
         * - after the cutover by the SDK display pass (`planL1DisplaySync`, which applies
         *   `l1CategoryFlags` to every existing row it walks; its full reconcile walk runs
         *   ~10 s after start and then every 60 s while in the foreground);
         * - before it by `TxDisplayCacheService`'s per-wallet-load legacy re-flag of the
         *   dashj coinbase / provider transactions (`planLegacyCategoryReflag`).
         */
        val migration24to25 = object : Migration(24, 25) {
            override fun migrate(database: SupportSQLiteDatabase) {
                database.execSQL(SQL_24_TO_25_SHIELDED_ROWS)
                database.execSQL(SQL_24_TO_25_L1_POOL_MOVES)
            }
        }

        /** Schema 26: whom a private payment to a username paid, by the shielded address it went to (MO-1248). */
        internal const val SQL_25_TO_26_TIP_RECIPIENTS =
            "CREATE TABLE IF NOT EXISTS `shielded_tip_recipients` (`addressHex` TEXT NOT NULL, " +
                "`identityId` TEXT NOT NULL, `username` TEXT NOT NULL, `displayName` TEXT, " +
                "`updatedAtMs` INTEGER NOT NULL, `firstRecordedAtMs` INTEGER NOT NULL, PRIMARY KEY(`addressHex`, `identityId`))"

        /** Schema 26: when a shielded note was first seen, the date of an undated receipt (MO-1248). */
        internal const val SQL_25_TO_26_NOTE_FIRST_SEEN =
            "CREATE TABLE IF NOT EXISTS `shielded_note_first_seen` (`cmxHex` TEXT NOT NULL, " +
                "`firstSeenMs` INTEGER NOT NULL, PRIMARY KEY(`cmxHex`))"

        /** Schema 26: where a wallet's first-seen dating began (MO-1248). */
        internal const val SQL_25_TO_26_HISTORY_BASELINE =
            "CREATE TABLE IF NOT EXISTS `shielded_history_baseline` (`walletIdHex` TEXT NOT NULL, " +
                "`maxNotePosition` INTEGER NOT NULL, `establishedAtMs` INTEGER NOT NULL, PRIMARY KEY(`walletIdHex`))"

        /**
         * Schema 25 → 26: three new, empty tables of app-side shielded history metadata
         * ([de.schildbach.wallet.database.entity.ShieldedTipRecipient],
         * [de.schildbach.wallet.database.entity.ShieldedNoteFirstSeen],
         * [de.schildbach.wallet.database.entity.ShieldedHistoryBaseline]). No existing table
         * changes. An upgraded wallet has no baseline yet: its first shielded sync after the
         * upgrade sets one, so the receipts it already had stay undated, as before.
         */
        val migration25to26 = object : Migration(25, 26) {
            override fun migrate(database: SupportSQLiteDatabase) {
                database.execSQL(SQL_25_TO_26_TIP_RECIPIENTS)
                database.execSQL(SQL_25_TO_26_NOTE_FIRST_SEEN)
                database.execSQL(SQL_25_TO_26_HISTORY_BASELINE)
            }
        }

        /**
         * CrowdNode was removed, so its transactions are no longer grouped. If the cache still
         * holds a "crowdnode" group, clear both caches when the database opens, before any query
         * runs. TxDisplayCacheService then rebuilds history from the wallet as soon as it loads,
         * showing those transactions individually without waiting for sync to finish.
         * This is a data-only cleanup, so it does not need a schema version bump.
         */
        val removeCrowdNodeCacheRows = object : RoomDatabase.Callback() {
            override fun onOpen(db: SupportSQLiteDatabase) {
                val hasCrowdNodeRows = db.query(
                    "SELECT 1 FROM `tx_group_cache` WHERE `groupId` = 'crowdnode' " +
                        "UNION ALL SELECT 1 FROM `tx_display_cache` WHERE `rowId` = 'crowdnode' LIMIT 1"
                ).use { it.moveToFirst() }
                if (hasCrowdNodeRows) {
                    db.execSQL("DELETE FROM `tx_group_cache`")
                    db.execSQL("DELETE FROM `tx_display_cache`")
                }
            }
        }

        val migration15to16 = object : Migration(15, 16) {
            override fun migrate(database: SupportSQLiteDatabase) {
                // previous versions have no data in invitations table, so do this
                // we are changing the primary key
                database.execSQL("DROP TABLE invitation_table")
                database.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `invitation_table` (
                        `fundingAddress` TEXT NOT NULL,
                        `userId` TEXT NOT NULL, 
                        `txid` BLOB, 
                        `createdAt` INTEGER NOT NULL, 
                        `memo` TEXT NOT NULL, 
                        `sentAt` INTEGER NOT NULL, 
                        `acceptedAt` INTEGER NOT NULL, 
                        `shortDynamicLink` TEXT, 
                        `dynamicLink` TEXT, 
                        PRIMARY KEY(`fundingAddress`)
                    )
                    """
                )
            }
        }
    }
}
