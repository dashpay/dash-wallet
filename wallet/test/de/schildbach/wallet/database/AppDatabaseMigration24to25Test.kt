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

package de.schildbach.wallet.database

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import de.schildbach.wallet.database.entity.TxDisplayCacheEntry.Companion.FLAG_COINJOIN
import de.schildbach.wallet.database.entity.TxDisplayCacheEntry.Companion.FLAG_GIFT_CARD
import de.schildbach.wallet.database.entity.TxDisplayCacheEntry.Companion.FLAG_RECEIVED
import de.schildbach.wallet.database.entity.TxDisplayCacheEntry.Companion.FLAG_SENT
import de.schildbach.wallet.database.entity.TxDisplayCacheEntry.Companion.FLAG_SHIELDED_RECEIVED
import de.schildbach.wallet.database.entity.TxDisplayCacheEntry.Companion.FLAG_SHIELDED_SENT
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/**
 * Schema 24 → 25 (the Home filter's category flags). Builds a REAL version-24 database
 * from the exported `schemas/…/24.json`, fills `tx_display_cache` with every row shape
 * whose flags the migration may or may not touch, then opens it with Room at the current
 * version: Room validates the (unchanged) schema, and only the rows the stored columns
 * prove are re-flagged — the shielded rows and the L1 own-pool moves (`signless`).
 * Everything else (a coinbase cached as Received included: its row cannot show it) is
 * left for the re-flag from source data.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = android.app.Application::class, sdk = [29], manifest = Config.NONE)
class AppDatabaseMigration24to25Test {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val dbName = "migration-24-25-test.db"

    @Before
    fun setUp() {
        context.deleteDatabase(dbName)
    }

    @After
    fun tearDown() {
        context.deleteDatabase(dbName)
    }

    private fun schemaJson(version: Int): JSONObject {
        val relative = "schemas/de.schildbach.wallet.database.AppDatabase/$version.json"
        val file = listOf(File(relative), File("wallet/$relative")).firstOrNull { it.isFile }
            ?: error("exported Room schema $version.json not found")
        return JSONObject(file.readText())
    }

    /** rowId to (filterFlags, source, signless) before the migration. */
    private val before = mapOf(
        "l1-sent" to Triple(FLAG_SENT, 0, 0),
        "l1-received" to Triple(FLAG_RECEIVED, 0, 0),
        "l1-giftcard" to Triple(FLAG_GIFT_CARD or FLAG_SENT, 0, 0),
        "l1-internal" to Triple(0, 0, 0),
        "l1-mixing" to Triple(FLAG_COINJOIN, 0, 0),
        "l1-own-shield" to Triple(FLAG_SENT, 0, 1),
        "l1-own-unshield" to Triple(FLAG_RECEIVED, 0, 1),
        "shielded:0:01" to Triple(FLAG_SENT, 1, 0),
        "shielded:0:02" to Triple(FLAG_RECEIVED, 1, 1),
        "shielded:0:03" to Triple(FLAG_SENT, 1, 1)
    )

    private val expected = mapOf(
        "l1-sent" to FLAG_SENT,
        "l1-received" to FLAG_RECEIVED,
        "l1-giftcard" to (FLAG_GIFT_CARD or FLAG_SENT),
        "l1-internal" to 0,
        "l1-mixing" to FLAG_COINJOIN,
        "l1-own-shield" to FLAG_SHIELDED_SENT,
        "l1-own-unshield" to FLAG_SHIELDED_RECEIVED,
        "shielded:0:01" to FLAG_SHIELDED_SENT,
        "shielded:0:02" to FLAG_SHIELDED_RECEIVED,
        "shielded:0:03" to FLAG_SHIELDED_SENT
    )

    private fun createVersion24() {
        val schema = schemaJson(24).getJSONObject("database")
        val db = SQLiteDatabase.openOrCreateDatabase(context.getDatabasePath(dbName).also { it.parentFile?.mkdirs() }, null)
        try {
            val entities = schema.getJSONArray("entities")
            for (i in 0 until entities.length()) {
                val entity = entities.getJSONObject(i)
                val table = entity.getString("tableName")
                db.execSQL(entity.getString("createSql").replace("\${TABLE_NAME}", table))
                val indices = entity.optJSONArray("indices") ?: continue
                for (j in 0 until indices.length()) {
                    db.execSQL(indices.getJSONObject(j).getString("createSql").replace("\${TABLE_NAME}", table))
                }
            }
            val setup = schema.getJSONArray("setupQueries")
            for (i in 0 until setup.length()) db.execSQL(setup.getString(i))
            var time = 1_000
            for ((rowId, values) in before) {
                val (flags, source, signless) = values
                db.execSQL(
                    "INSERT INTO tx_display_cache (rowId, title, valueSatoshis, iconType, iconBgType, statusText, " +
                        "comment, transactionAmount, time, hasErrors, filterFlags, source, signless) " +
                        "VALUES ('$rowId', 'title', 1, 0, 0, '', '', 1, ${time++}, 0, $flags, $source, $signless)"
                )
            }
            db.version = 24
        } finally {
            db.close()
        }
    }

    @Test
    fun migration_isDataOnly_andTheV25SchemaMatchesV24() {
        assertEquals(24, AppDatabaseMigrations.migration24to25.startVersion)
        assertEquals(25, AppDatabaseMigrations.migration24to25.endVersion)
        // No column changes: a fresh install and a migrated install are identical.
        assertEquals(
            schemaJson(24).getJSONObject("database").getString("identityHash"),
            schemaJson(25).getJSONObject("database").getString("identityHash")
        )
    }

    @Test
    fun migrate24to25_backfillsWhatTheColumnsProve_andLeavesEverythingElse() = runBlocking {
        createVersion24()
        val db = Room.databaseBuilder(context, AppDatabase::class.java, dbName)
            .addMigrations(AppDatabaseMigrations.migration24to25, AppDatabaseMigrations.migration25to26)
            .allowMainThreadQueries()
            .build()
        try {
            val flags = db.txDisplayCacheDao().getAll().associate { it.rowId to it.filterFlags }
            assertEquals(expected, flags)
            assertEquals(26, db.openHelper.readableDatabase.version)
        } finally {
            db.close()
        }
    }
}
