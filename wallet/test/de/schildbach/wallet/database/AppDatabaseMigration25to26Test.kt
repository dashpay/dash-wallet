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
import kotlinx.coroutines.runBlocking
import org.dash.wallet.common.data.TxId
import org.dash.wallet.common.data.entity.GiftCardRefund
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/**
 * Schema 25 → 26 (`gift_card_refunds`): a real version-25 database, built from the exported 25.json, is opened by
 * Room with only [AppDatabaseMigrations.migration25to26] registered. Room validates the migrated schema against
 * the entities, and an existing gift card survives with no refund record.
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
                "INSERT INTO gift_cards (txId, merchantName, price, `index`) " +
                    "VALUES (x'${"ab".repeat(32)}', 'Acme', 25.0, 0)"
            )
            db.version = 25
        } finally {
            db.close()
        }
    }

    @Test
    fun migrate25to26_keepsGiftCards_andStoresRefunds() = runBlocking {
        createVersion25()
        val db = Room.databaseBuilder(context, AppDatabase::class.java, dbName)
            .addMigrations(AppDatabaseMigrations.migration25to26)
            .allowMainThreadQueries()
            .build()
        try {
            val dao = db.giftCardDao()
            val paymentTxId = TxId.wrap("ab".repeat(32))
            assertEquals("Acme", dao.getCardForTransaction(paymentTxId.bytes).single().merchantName)
            assertNull(dao.getRefund(paymentTxId))

            val refund = GiftCardRefund(paymentTxId, TxId.wrap("cd".repeat(32)))
            dao.insertRefund(refund)
            assertEquals(refund, dao.getRefund(paymentTxId))
            assertEquals(26, db.openHelper.readableDatabase.version)
        } finally {
            db.close()
        }
    }
}
