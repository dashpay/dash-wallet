package de.schildbach.wallet.service.platform

import android.database.sqlite.SQLiteDatabase
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.stringPreferencesKey
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import java.io.File
import java.util.UUID
import org.json.JSONObject

/** Run with app_process under the stopped or debugger-paused wallet’s UID, without starting WorkManager or loading wallet keys. */
object TxMetadataQueueCheckpoint {
    @JvmStatic
    fun main(args: Array<String>) {
        val (owner, run) = args
        UUID.fromString(run)
        val pending = runBlocking {
            val store = PreferenceDataStoreFactory.create { File("files/datastore/dashpay.preferences_pb").absoluteFile }
            checkNotNull(store.data.first()[stringPreferencesKey("pending_txmetadata_create_$owner")])
        }
        val journal = JSONObject(pending)
        val firstRows = journal.getJSONObject("rows")
        val ids = mutableListOf<String>()
        SQLiteDatabase.openDatabase("databases/dash-wallet-database", null, SQLiteDatabase.OPEN_READONLY).use { db ->
            db.rawQuery("SELECT id, cacheTimestamp, memo, service FROM transaction_metadata_cache ORDER BY id", null).use { c ->
                while (c.moveToNext()) {
                    val i = c.position / 2 + 1
                    val tag = "queue-$run-$i"
                    val id = c.getLong(0).toString()
                    check(c.getString(2) == tag.padEnd(2200, 'x') || c.getString(3) == tag)
                    if (i == 1) {
                        check(firstRows.getLong(id) == c.getLong(1))
                        ids += id
                    }
                }
                check(c.count == 4 && firstRows.length() == 2)
            }
        }
        println("queueRows=4 queueRowIds=${ids.joinToString(",")} queueHash=${journal.getString("ciphertextHash")}")
    }
}
