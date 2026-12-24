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
import de.schildbach.wallet.database.entity.ShieldedHistoryBaseline
import de.schildbach.wallet.database.entity.ShieldedNoteFirstSeen
import de.schildbach.wallet.database.entity.ShieldedTipRecipient
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/**
 * Schema 25 → 26 (MO-1248): three new, empty tables of app-side shielded history metadata.
 * Builds a REAL version-25 database from the exported `schemas/…/25.json` with a history row,
 * opens it with Room at the current version (Room validates the new tables against the
 * exported 26 schema), and checks the existing rows are untouched, the new tables work, and
 * the wipe's clear empties them with the history.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = android.app.Application::class, sdk = [29], manifest = Config.NONE)
class AppDatabaseMigration25to26Test {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val dbName = "migration-25-26-test.db"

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

    private fun createVersion25() {
        val schema = schemaJson(25).getJSONObject("database")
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
                    "comment, transactionAmount, time, hasErrors, filterFlags, source, signless) " +
                    "VALUES ('shielded:0:01', 'Sent', -1, 1, 1, '', '', 1, 1000, 0, 64, 1, 0)"
            )
            db.version = 25
        } finally {
            db.close()
        }
    }

    @Test
    fun migrate25to26_addsTheMetadataTables_andKeepsTheHistory() = runBlocking {
        assertEquals(25, AppDatabaseMigrations.migration25to26.startVersion)
        assertEquals(26, AppDatabaseMigrations.migration25to26.endVersion)
        createVersion25()
        val db = Room.databaseBuilder(context, AppDatabase::class.java, dbName)
            .addMigrations(AppDatabaseMigrations.migration25to26)
            .allowMainThreadQueries()
            .build()
        try {
            assertEquals(listOf("shielded:0:01"), db.txDisplayCacheDao().getAll().map { it.rowId })
            val meta = db.shieldedHistoryMetaDao()
            assertTrue(meta.getTipRecipients().isEmpty())
            assertNull(meta.getBaseline("aa"))

            // Created; recording it again before another payment leaves it as it was.
            val first = ShieldedTipRecipient("07".repeat(43), "id", "alice", null, 1L)
            val renamed = ShieldedTipRecipient("07".repeat(43), "id", "alice", "Alice", 2L)
            assertTrue(meta.recordTipRecipient(first))
            assertFalse(meta.recordTipRecipient(renamed))
            assertEquals(first, meta.getTipRecipients().single())
            // Refreshed once that payment was sent: the latest snapshot wins.
            meta.refreshTipRecipient(renamed)
            assertEquals("Alice", meta.getTipRecipients().single().displayName)
            // A refresh keeps when the record was first written: it names no older send.
            assertEquals(1L, meta.getTipRecipients().single().firstRecordedAtMs)
            assertEquals(2L, meta.getTipRecipients().single().updatedAtMs)
            // Another identity at the same address is its own record, never an overwrite.
            assertTrue(meta.recordTipRecipient(ShieldedTipRecipient("07".repeat(43), "other", "bob", null, 3L)))
            assertEquals(setOf("id", "other"), meta.getTipRecipients().map { it.identityId }.toSet())
            meta.deleteTipRecipient("07".repeat(43), "other")
            assertEquals(listOf("id"), meta.getTipRecipients().map { it.identityId })
            meta.insertFirstSeen(listOf(ShieldedNoteFirstSeen("cc", 5L)))
            // A note is first seen once.
            meta.insertFirstSeen(listOf(ShieldedNoteFirstSeen("cc", 9L)))
            assertEquals(5L, meta.getFirstSeen(listOf("cc")).single().firstSeenMs)
            meta.insertBaseline(ShieldedHistoryBaseline("aa", 10L, 1L))
            meta.insertBaseline(ShieldedHistoryBaseline("aa", 99L, 2L))
            assertEquals(10L, meta.getBaseline("aa")?.maxNotePosition)
            assertEquals(26, db.openHelper.readableDatabase.version)

            // Reset Wallet: the history and its metadata go together.
            db.txDisplayCacheDao().clearAllWithMemberships()
            assertTrue(db.txDisplayCacheDao().getAll().isEmpty())
            assertTrue(meta.getTipRecipients().isEmpty())
            assertTrue(meta.getFirstSeen(listOf("cc")).isEmpty())
            assertNull(meta.getBaseline("aa"))
        } finally {
            db.close()
        }
    }

    @Test
    fun aRescansClear_keepsTheMetadata() = runBlocking {
        createVersion25()
        val db = Room.databaseBuilder(context, AppDatabase::class.java, dbName)
            .addMigrations(AppDatabaseMigrations.migration25to26)
            .allowMainThreadQueries()
            .build()
        try {
            val meta = db.shieldedHistoryMetaDao()
            meta.upsertTipRecipient(ShieldedTipRecipient("07".repeat(43), "id", "alice", null, 1L))
            // The L1-only clear a rescan uses: the SDK keeps its shielded activity.
            db.txDisplayCacheDao().replaceAllWithMemberships(emptyList(), emptyList())
            assertEquals(1, meta.getTipRecipients().size)
            assertEquals(listOf("shielded:0:01"), db.txDisplayCacheDao().getAll().map { it.rowId })
        } finally {
            db.close()
        }
    }
}
