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
import de.schildbach.wallet.database.entity.TxDisplayCacheEntry
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/**
 * Schema 23 → 24 (`tx_display_cache.routeLabel` / `signless`). Builds a REAL
 * version-23 database from the exported `schemas/…/23.json`, puts an existing L1
 * row and a shielded row in it, then opens it with Room at the current version
 * and only [AppDatabaseMigrations.migration23to24] registered: Room validates the
 * migrated schema against the entities (a mismatch throws on open), and both rows
 * survive with no route and signed. Instrumented coverage of the same step lives
 * in `androidTest/.../DatabaseMigrationTest.migrate23to24`.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = android.app.Application::class, sdk = [29], manifest = Config.NONE)
class AppDatabaseMigration23to24Test {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val dbName = "migration-23-24-test.db"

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

    private fun createVersion23() {
        val schema = schemaJson(23).getJSONObject("database")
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
            db.execSQL(
                "INSERT INTO tx_display_cache (rowId, title, valueSatoshis, iconType, iconBgType, statusText, " +
                    "comment, transactionAmount, time, hasErrors, filterFlags, source) " +
                    "VALUES ('${"ab".repeat(32)}', 'Received', 100, 0, 0, '', '', 1, 500, 0, 2, 0)"
            )
            db.execSQL(
                "INSERT INTO tx_display_cache (rowId, title, valueSatoshis, iconType, iconBgType, statusText, " +
                    "comment, transactionAmount, time, hasErrors, filterFlags, source) " +
                    "VALUES ('shielded:0:${"cd".repeat(32)}', 'Shielded', -5, 2, 1, '', '', 1, 600, 0, 1, 1)"
            )
            db.version = 23
        } finally {
            db.close()
        }
    }

    @Test
    fun migration_isTheTwoAddColumnStatements() {
        assertEquals(23, AppDatabaseMigrations.migration23to24.startVersion)
        assertEquals(24, AppDatabaseMigrations.migration23to24.endVersion)
        assertEquals(
            "ALTER TABLE `tx_display_cache` ADD COLUMN `routeLabel` TEXT DEFAULT NULL",
            AppDatabaseMigrations.SQL_23_TO_24_ADD_ROUTE_LABEL
        )
        assertEquals(
            "ALTER TABLE `tx_display_cache` ADD COLUMN `signless` INTEGER NOT NULL DEFAULT 0",
            AppDatabaseMigrations.SQL_23_TO_24_ADD_SIGNLESS
        )
        // The exported v24 schema declares the same columns, so a fresh install and
        // a migrated install end up identical.
        val txCache = schemaJson(24).getJSONObject("database").getJSONArray("entities").let { entities ->
            (0 until entities.length()).map { entities.getJSONObject(it) }
                .single { it.getString("tableName") == "tx_display_cache" }
        }
        assertTrue(txCache.getString("createSql").contains("`routeLabel` TEXT DEFAULT NULL"))
        assertTrue(txCache.getString("createSql").contains("`signless` INTEGER NOT NULL DEFAULT 0"))
    }

    @Test
    fun migrate23to24_roomValidatesTheSchema_andKeepsExistingRowsSignedWithNoRoute() = runBlocking {
        createVersion23()
        val db = Room.databaseBuilder(context, AppDatabase::class.java, dbName)
            .addMigrations(
                AppDatabaseMigrations.migration23to24,
                AppDatabaseMigrations.migration24to25,
                AppDatabaseMigrations.migration25to26
            )
            .allowMainThreadQueries()
            .build()
        try {
            val rows = db.txDisplayCacheDao().getAll().associateBy { it.source }
            assertEquals(2, rows.size)
            for (row in rows.values) {
                assertEquals(null, row.routeLabel)
                assertEquals(false, row.signless)
            }
            assertEquals(-5L, rows.getValue(TxDisplayCacheEntry.SOURCE_SHIELDED).valueSatoshis)
            assertEquals(26, db.openHelper.readableDatabase.version)
        } finally {
            db.close()
        }
    }
}
