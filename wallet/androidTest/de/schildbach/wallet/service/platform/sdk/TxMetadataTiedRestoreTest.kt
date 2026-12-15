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

import androidx.test.ext.junit.runners.AndroidJUnit4
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import de.schildbach.wallet.service.platform.SystemContractIds
import kotlinx.coroutines.runBlocking
import org.bitcoinj.core.Context
import org.bitcoinj.crypto.KeyCrypterAESCBC
import org.bitcoinj.params.TestNet3Params
import org.bitcoinj.script.Script
import org.bitcoinj.wallet.AuthenticationKeyChain
import org.bitcoinj.wallet.DeterministicSeed
import org.bitcoinj.wallet.WalletEx
import org.bitcoinj.wallet.authentication.AuthenticationGroupExtension
import org.dashj.platform.contracts.wallet.TxMetadataDocument
import org.dashj.platform.dashpay.BlockchainIdentity
import org.dashj.platform.dpp.identifier.Identifier
import org.dashj.platform.sdk.KeyType
import org.dashj.platform.sdk.platform.Platform
import org.dashj.platform.wallet.TxMetadata
import org.dashj.platform.wallet.TxMetadataItem
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import java.util.Base64
import java.util.EnumSet

@RunWith(AndroidJUnit4::class)
class TxMetadataTiedRestoreTest {
    private val network = TestNet3Params.get()
    private val owner = Identifier.from(ByteArray(32) { 42 })
    private val contractId = checkNotNull(SystemContractIds(network).contractId(SystemContractIds.WALLET_UTILS))
    private val where = """[{"field":"${'$'}ownerId","operator":"=","value":"$owner"},{"field":"${'$'}updatedAt","operator":">=","value":$TIME}]"""
    private val order = """[{"field":"${'$'}updatedAt","ascending":true}]"""

    private fun id(index: Int) = Identifier.from(ByteArray(32).apply { this[lastIndex] = index.toByte() })

    private fun page(docs: List<JsonObject>): String = JsonObject().apply {
        add("documents", JsonArray().also { array -> docs.forEach { array.add(it) } })
        addProperty("total_count", docs.size)
    }.toString()

    private fun document(index: Int, ciphertext: ByteArray) = JsonObject().apply {
        addProperty("\$id", id(index).toString())
        addProperty("\$ownerId", owner.toString())
        addProperty("\$updatedAt", TIME)
        addProperty("keyIndex", 4)
        addProperty("encryptionKeyIndex", 7)
        addProperty("encryptedMetadata", Base64.getEncoder().encodeToString(ciphertext))
    }

    @Test
    fun restores101EncryptedDocumentsWithTheSameTimestamp() = runBlocking {
        Context.propagate(Context.getOrCreate(network))
        val seed = DeterministicSeed(ByteArray(16) { 1 }, "", 0L)
        val wallet = WalletEx.fromSeed(network, seed, Script.ScriptType.P2PKH)
        val auth = AuthenticationGroupExtension(wallet)
        wallet.addExtension(auth)
        auth.addKeyChains(network, seed, EnumSet.of(AuthenticationKeyChain.KeyChainType.BLOCKCHAIN_IDENTITY))
        val platform = Platform(network)
        val identity = BlockchainIdentity(platform, 0, wallet, auth).also { it.uniqueIdentifier = owner }
        val cipher = KeyCrypterAESCBC()
        val key = cipher.deriveKey(
            identity.privateKeyAtPath(4, TxMetadataDocument.childNumber, 7, KeyType.ECDSA_SECP256K1, null)
        )
        val codec = TxMetadata(platform)
        val docs = (1..101).map { index ->
            val payload = codec.getBuffer(TxMetadataDocument.VERSION_PROTOBUF, listOf(
                TxMetadataItem(id(index).toBuffer(), memo = "memo $index")
            ))
            val encrypted = cipher.encrypt(payload, key)
            document(index, byteArrayOf(1) + encrypted.initialisationVector + encrypted.encryptedBytes)
        }
        val cursors = mutableListOf<String?>()
        // Serve the fixed documents in index order at the SDK search boundary.
        val documents = readTxMetadataPages(contractId, owner, TIME) { filter, sort, limit, startAfter ->
            assertEquals(where, filter)
            assertEquals(order, sort)
            assertEquals(100, limit)
            cursors.add(startAfter)
            val offset = startAfter?.let { cursor ->
                val index = docs.indexOfFirst { it.get("\$id").asString == cursor }
                check(index >= 0) { "Unknown cursor $cursor" }
                index + 1
            } ?: 0
            page(docs.drop(offset).take(limit))
        }
        val restored = documents.decryptTxMetadata(identity, null)
        assertEquals(listOf(null, id(100).toString()), cursors)
        assertEquals((1..101).map { id(it).toString() }, restored.keys.map { it.id })
        assertEquals(setOf(TIME), restored.keys.map { it.updatedAt }.toSet())
        assertEquals((1..101).map { "memo $it" }, restored.values.map { it.single().memo })
    }

    private companion object {
        const val TIME = 1780000000000L
    }
}
