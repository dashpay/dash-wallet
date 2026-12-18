/*
 * Copyright 2021 Dash Core Group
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

package de.schildbach.wallet.database

import android.content.ContentValues
import android.database.sqlite.SQLiteDatabase
import androidx.room.Room
import androidx.room.migration.AutoMigrationSpec
import androidx.room.testing.MigrationTestHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.bitcoinj.core.Coin
import org.bitcoinj.core.Sha256Hash
import org.dash.wallet.common.data.ServiceName
import org.dash.wallet.common.data.TaxCategory
import org.dash.wallet.common.data.entity.TransactionMetadata
import org.dash.wallet.common.transactions.TransactionCategory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.IOException


@RunWith(AndroidJUnit4::class)
open class DatabaseMigrationTest {
    companion object {
        private const val TEST_DB_NAME = "test_database"
        private const val BLOCKCHAIN_HEIGHT = 587680
        private const val EXCHANGE_RATE = "31438.8212"

        private val txMetadata = TransactionMetadata(
            Sha256Hash.ZERO_HASH,
            System.currentTimeMillis() / 1000,
            Coin.CENT,
            TransactionCategory.Sent,
            TaxCategory.TransferOut,
            "USD",
            "45.99",
            "Pizza for Bob's party",
            ""
        )
        private const val address = "yNo1YJcNBoveEHWB7eYmxFZBVEAYQo46Yb"
        private const val service = ServiceName.CTXSpend
    }

    private val migrations = arrayOf(
        AppDatabaseMigrations.migration11To12,
        AppDatabaseMigrations.migration12To13,
        AppDatabaseMigrations.migration13to14,
        AppDatabaseMigrations.migration14to15,
        AppDatabaseMigrations.migration15to16,
        AppDatabaseMigrations.migration16to17,
        AppDatabaseMigrations.migration17to18,
        AppDatabaseMigrations.migration18to19,
        AppDatabaseMigrations.migration19to20,
        AppDatabaseMigrations.migration20to21,
        AppDatabaseMigrations.migration21to22,
        AppDatabaseMigrations.migration22to23,
        AppDatabaseMigrations.migration23to24,
        AppDatabaseMigrations.migration24to25,
        AppDatabaseMigrations.migration25to26
    )

    @Rule
    @JvmField
    val testHelper: MigrationTestHelper = MigrationTestHelper(
        InstrumentationRegistry.getInstrumentation(),
        AppDatabase::class.java,
        emptyList<AutoMigrationSpec>(),
        FrameworkSQLiteOpenHelperFactory()
    )

    @Test
    @Throws(IOException::class)
    fun migrateAll() {
        // Create db and fill with data
        testHelper.createDatabase(TEST_DB_NAME, 1).apply {
            val values = ContentValues()
            values.put("currencyCode", "ARS")
            values.put("rate", EXCHANGE_RATE)
            this.insert("exchange_rates", SQLiteDatabase.CONFLICT_REPLACE, values)

            close()
        }

        // Run migrations
        val db = Room.databaseBuilder(
            InstrumentationRegistry.getInstrumentation().targetContext,
            AppDatabase::class.java, TEST_DB_NAME
        ).addMigrations(*migrations)
            .fallbackToDestructiveMigrationFrom(1, 2, 3, 4, 5, 6, 7, 8 , 9, 10)
            .build()

        // Check that data is valid
        runBlocking {
            val savedRate = db.exchangeRatesDao().getRateSync("ARS")
            assertNull(savedRate)
        }

        db.close()
    }

    @Test
    @Throws(IOException::class)
    fun migrate11AndUp() {
        // Create db and fill with data
        testHelper.createDatabase(TEST_DB_NAME, 11).apply {
            var values = ContentValues()
            values.put("id", 1)
            values.put("bestChainDate", 1633356847000)
            values.put("bestChainHeight", BLOCKCHAIN_HEIGHT)
            values.put("replaying", 0)
            values.put("impediments", "")
            values.put("chainlockHeight", 0)
            values.put("mnlistHeight", 587091)
            values.put("percentageSync", 100)
            this.insert("blockchain_state", SQLiteDatabase.CONFLICT_REPLACE, values)

            values = ContentValues()
            values.put("currencyCode", "ARS")
            values.put("rate", EXCHANGE_RATE)
            this.insert("exchange_rates", SQLiteDatabase.CONFLICT_REPLACE, values)

            values = ContentValues()
            values.put("txId", txMetadata.txId.bytes)
            values.put("timestamp", txMetadata.timestamp)
            values.put("type", txMetadata.type.toString())
            values.put("taxCategory", txMetadata.taxCategory!!.toString())
            values.put("value", txMetadata.value.longValue())
            values.put("rate", txMetadata.rate)
            values.put("currencyCode", txMetadata.currencyCode)
            values.put("memo", txMetadata.memo)
            values.put("service", txMetadata.service)
            this.insert("transaction_metadata", SQLiteDatabase.CONFLICT_REPLACE, values)

            values = ContentValues()
            values.put("address", address)
            values.put("isInput", false)
            values.put("taxCategory", TaxCategory.TransferIn.toString())
            values.put("service", service)
            this.insert("address_metadata", SQLiteDatabase.CONFLICT_REPLACE, values)

            close()
        }

        // Run migrations
        val db = Room.databaseBuilder(
            InstrumentationRegistry.getInstrumentation().targetContext,
            AppDatabase::class.java, TEST_DB_NAME
        ).addMigrations(*migrations).build()

        // Check that data is valid
        runBlocking {
            val savedBlockchainState = db.blockchainStateDao().getState()
            assertEquals(BLOCKCHAIN_HEIGHT, savedBlockchainState!!.bestChainHeight)

            val savedRate = db.exchangeRatesDao().getRateSync("ARS")
            assertEquals(EXCHANGE_RATE, savedRate?.rate)

            val savedAddressMetadata = db.addressMetadataDao().loadRecipient(address)
            assertEquals(address, savedAddressMetadata?.address)
            assertEquals(service, savedAddressMetadata?.service)

            val savedTxMetadata = db.transactionMetadataDao().load(txMetadata.txId)!!
            assertEquals(txMetadata, savedTxMetadata)
        }

        db.close()
    }

    /**
     * 22 → 23 adds `tx_display_cache.source` (0 = L1, 1 = shielded activity). An existing
     * row must survive as an L1 row and the migrated schema must match the exported 23.json.
     */
    @Test
    @Throws(IOException::class)
    fun migrate22to23() {
        testHelper.createDatabase(TEST_DB_NAME, 22).apply {
            val values = ContentValues()
            values.put("rowId", "ab".repeat(32))
            values.put("title", "Received")
            values.put("valueSatoshis", 100L)
            values.put("iconType", 0)
            values.put("iconBgType", 0)
            values.put("statusText", "")
            values.put("comment", "")
            values.put("transactionAmount", 1)
            values.put("time", 500L)
            values.put("hasErrors", 0)
            values.put("filterFlags", 2)
            insert("tx_display_cache", SQLiteDatabase.CONFLICT_REPLACE, values)
            close()
        }

        val db = testHelper.runMigrationsAndValidate(TEST_DB_NAME, 23, true, AppDatabaseMigrations.migration22to23)
        db.query("SELECT source FROM tx_display_cache").use { cursor ->
            assert(cursor.moveToFirst())
            assert(cursor.getInt(0) == 0)
        }
        db.close()
    }

    /**
     * 23 → 24 adds `tx_display_cache.routeLabel` (null) and `signless` (0). An existing
     * row must survive with no route and signed, and the migrated schema must match the
     * exported 24.json.
     */
    @Test
    @Throws(IOException::class)
    fun migrate23to24() {
        testHelper.createDatabase(TEST_DB_NAME, 23).apply {
            val values = ContentValues()
            values.put("rowId", "ab".repeat(32))
            values.put("title", "Received")
            values.put("valueSatoshis", 100L)
            values.put("iconType", 0)
            values.put("iconBgType", 0)
            values.put("statusText", "")
            values.put("comment", "")
            values.put("transactionAmount", 1)
            values.put("time", 500L)
            values.put("hasErrors", 0)
            values.put("filterFlags", 2)
            values.put("source", 0)
            insert("tx_display_cache", SQLiteDatabase.CONFLICT_REPLACE, values)
            close()
        }

        val db = testHelper.runMigrationsAndValidate(TEST_DB_NAME, 24, true, AppDatabaseMigrations.migration23to24)
        db.query("SELECT routeLabel, signless FROM tx_display_cache").use { cursor ->
            assert(cursor.moveToFirst())
            assert(cursor.isNull(0))
            assert(cursor.getInt(1) == 0)
        }
        db.close()
    }

    @Test
    @Throws(IOException::class)
    fun openingDatabaseClearsCacheWithCrowdNodeRows() {
        val db = openCacheDatabase(withCrowdNode = true)

        runBlocking {
            assertTrue(db.txGroupCacheDao().getAll().isEmpty())
            assertTrue(db.txDisplayCacheDao().getAll().isEmpty())
        }

        db.close()
    }

    @Test
    @Throws(IOException::class)
    fun openingDatabaseKeepsCacheWithoutCrowdNodeRows() {
        val db = openCacheDatabase(withCrowdNode = false)

        runBlocking {
            assertEquals(listOf("coinjoin_2025-03-16"), db.txGroupCacheDao().getAll().map { it.groupId })
            assertEquals(listOf("coinjoin_2025-03-16"), db.txDisplayCacheDao().getAll().map { it.rowId })
        }

        db.close()
    }

    private fun openCacheDatabase(withCrowdNode: Boolean): AppDatabase {
        testHelper.createDatabase(TEST_DB_NAME, 21).apply {
            val groups = mutableListOf(Triple("coinjoin_2025-03-16", "cc", "coinjoin"))
            val rowIds = mutableListOf("coinjoin_2025-03-16")
            if (withCrowdNode) {
                groups.add(Triple("crowdnode", "aa", "crowdnode"))
                groups.add(Triple("crowdnode", "bb", "crowdnode"))
                rowIds.add("crowdnode")
            }
            groups.forEachIndexed { index, (groupId, txId, type) ->
                execSQL(
                    "INSERT INTO tx_group_cache (groupId, txId, wrapperType, groupDate, sortOrder) " +
                        "VALUES ('$groupId', '$txId', '$type', '2025-03-16', $index)"
                )
            }
            rowIds.forEach { rowId ->
                execSQL(
                    "INSERT INTO tx_display_cache (rowId, title, valueSatoshis, iconType, iconBgType, " +
                        "statusText, comment, transactionAmount, time, hasErrors, filterFlags) " +
                        "VALUES ('$rowId', 'title', 0, 0, 0, '', '', 2, 0, 0, 0)"
                )
            }
            close()
        }

        return Room.databaseBuilder(
            InstrumentationRegistry.getInstrumentation().targetContext,
            AppDatabase::class.java, TEST_DB_NAME
        ).addMigrations(*migrations)
            .addCallback(AppDatabaseMigrations.removeCrowdNodeCacheRows)
            .build()
    }
}
