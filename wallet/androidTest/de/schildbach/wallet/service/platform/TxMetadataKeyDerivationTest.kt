package de.schildbach.wallet.service.platform

import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.google.common.collect.ImmutableList
import dagger.hilt.android.EntryPointAccessors
import de.schildbach.wallet.service.platform.sdk.SdkTxMetadataKeys
import kotlinx.coroutines.runBlocking
import org.bitcoinj.core.Context
import org.bitcoinj.core.Sha256Hash
import org.bitcoinj.core.Utils
import org.bitcoinj.crypto.ChildNumber
import org.bitcoinj.params.MainNetParams
import org.bitcoinj.params.TestNet3Params
import org.bitcoinj.wallet.AuthenticationKeyChain
import org.bitcoinj.wallet.DerivationPathFactory
import org.bitcoinj.wallet.DeterministicSeed
import org.dashfoundation.dashsdk.Network
import org.dashfoundation.dashsdk.ffi.NativeMnemonicBridge
import org.dashfoundation.dashsdk.identity.KeyType
import org.dashfoundation.dashsdk.security.KeySecurityPolicy
import org.dashfoundation.dashsdk.security.MnemonicResolverAndPersister
import org.dashfoundation.dashsdk.security.WalletStorage
import org.dashj.platform.contracts.wallet.TxMetadataDocument
import org.dashj.platform.wallet.WalletUtils
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.security.MessageDigest
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec
import org.dashj.platform.sdk.KeyType as LegacyKeyType

@RunWith(AndroidJUnit4::class)
class TxMetadataKeyDerivationTest {
    @Test
    fun int05KeyDecryptsConfirmedTestnetDocument(): Unit = runBlocking {
        assumeTrue(InstrumentationRegistry.getArguments().getString("txMetadataKeyParity") == "true")
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val app = EntryPointAccessors.fromApplication(context, TxMetadataTestEntryPoint::class.java)
        val repo = app.platformRepo()
        val params = repo.platform.params
        assertEquals(TestNet3Params.get().id, params.id)
        Context.propagate(Context.getOrCreate(params))
        val identities = app.identityRepository()
        if (identities.blockchainIdentity == null) identities.init()
        val identity = checkNotNull(identities.blockchainIdentity)
        assertEquals(OWNER, identity.uniqueIdentifier.toString())
        val service = app.sdkService()
        service.ensureStarted()
        val manager = checkNotNull(service.walletManagerOrNull())
        assertEquals(Network.TESTNET, manager.network)
        val wallet = manager.wallets.value.values.single()
        check(wallet.dashpay.syncState(identity.uniqueIdentifier.toBuffer()) != null)
        val contractId = checkNotNull(SystemContractIds(params).contractId(SystemContractIds.WALLET_UTILS))
        val doc = manager.sdk.contracts.fetch(contractId.toString()).use { contract ->
            JSONObject(checkNotNull(manager.sdk.documents.fetch(contract, "txMetadata", DOCUMENT)))
        }
        assertEquals(DOCUMENT, doc.getString("\$id"))
        assertEquals(OWNER, doc.getString("\$ownerId"))
        val keyIndex = doc.getInt("keyIndex")
        val encryptionIndex = doc.getInt("encryptionKeyIndex")
        require(keyIndex >= 0 && encryptionIndex >= 0)
        val ciphertext = Base64.getDecoder().decode(doc.getString("encryptedMetadata"))
        val identityIndex = identity.index
        val unlock = repo.getWalletEncryptionKey()
        val storage = WalletStorage(context, KeySecurityPolicy.DEVICE_BOUND)
        val (slot, _) = manager.deriveIdentityKeyPair(wallet.walletId, KeyType.ECDSA_SECP256K1, identityIndex, keyIndex)
        slot.useAndClear { slotKey ->
            val chain = checkNotNull(identity.authenticationGroup)
                .getKeyChain(AuthenticationKeyChain.KeyChainType.BLOCKCHAIN_IDENTITY)
            val unlockedChain = if (unlock != null) chain.toDecrypted(unlock) else chain
            unlockedChain.getKeyByPath(chain.accountPath + ChildNumber(keyIndex, true), true).privKeyBytes.useAndClear {
                assertTrue("SDK slot mismatch", MessageDigest.isEqual(slotKey, it))
            }
            MnemonicResolverAndPersister(storage).use { resolver ->
                SdkTxMetadataKeys.withKey(
                    resolver, wallet.walletId, manager.network, identityIndex, keyIndex, encryptionIndex
                ) { derived ->
                    val legacy = checkNotNull(identity.privateKeyAtPath(
                        keyIndex, TxMetadataDocument.childNumber, encryptionIndex, LegacyKeyType.ECDSA_SECP256K1, unlock
                    ))
                    legacy.privKeyBytes.useAndClear { expected ->
                        assertFalse("Slot equals metadata key", MessageDigest.isEqual(slotKey, expected))
                        assertTrue("Metadata key mismatch", MessageDigest.isEqual(expected, derived))
                    }
                    verifyPlaintext(derived, ciphertext)
                }
            }
        }
        Log.i("TxMetadataKeyParity", "Verified Key Wallet helper and plaintext for document=$DOCUMENT")
    }

    @Test
    fun syntheticSeedMatchesLegacyOnBothNetworks() {
        val seed = DeterministicSeed(ByteArray(16), "", 0L)
        val phrase = checkNotNull(seed.mnemonicCode).joinToString(" ").toByteArray(Charsets.UTF_8)
        phrase.useAndClear {
            val resolver = object : NativeMnemonicBridge() {
                override fun resolveMnemonicInto(walletId: ByteArray, out: ByteArray): Int {
                    phrase.copyInto(out)
                    return phrase.size
                }
            }
            for ((network, params) in listOf(Network.MAINNET to MainNetParams.get(), Network.TESTNET to TestNet3Params.get())) {
                // Swift NonEnglishMnemonicTests.testWalletIdMatchesPinnedVectors, English zero-entropy seed.
                val fixtureWalletId = Utils.HEX.decode(if (network == Network.MAINNET) {
                    "0b91f36de2613a410303e8309b4f92a150738ae018695d2030b33e64ccea7b2e"
                } else {
                    "0c9776ef403f2da80ef4cb3884a96d591805934effc0e014eadd2bb98a94ea6c"
                })
                val identityParent = ImmutableList.copyOf(
                    DerivationPathFactory.get(params).blockchainIdentityECDSADerivationPath().dropLast(1)
                )
                val chain = AuthenticationKeyChain(
                    seed, identityParent, AuthenticationKeyChain.KeyChainType.BLOCKCHAIN_IDENTITY, true
                )
                val indices = listOf(Triple(0, 0, 0), Triple(0, 4, 7), Triple(0, 4, 8), Triple(0, 1, 7), Triple(3, 4, 7))
                for ((identityIndex, keyIndex, encryptionIndex) in indices) {
                    val path = identityParent + listOf(
                        ChildNumber(identityIndex, true), ChildNumber(keyIndex, true),
                        TxMetadataDocument.childNumber, ChildNumber(encryptionIndex, true)
                    )
                    chain.getKeyByPath(path, true).privKeyBytes.useAndClear { expected ->
                        val cleared = SdkTxMetadataKeys.withKey(
                            resolver, fixtureWalletId, network, identityIndex, keyIndex, encryptionIndex
                        ) { derived ->
                            assertTrue("Legacy mismatch at $path", MessageDigest.isEqual(expected, derived))
                            derived
                        }
                        assertArrayEquals(ByteArray(32), cleared)
                    }
                }
            }
            val mismatch = assertThrows(IllegalStateException::class.java) {
                SdkTxMetadataKeys.withKey(resolver, ByteArray(32), Network.TESTNET, 0, 4, 7) {
                    throw AssertionError("Consumer received a key for a different wallet")
                }
            }
            assertEquals("Resolved mnemonic belongs to a different wallet", mismatch.message)
        }
    }

    @Test
    fun resolverFailureClearsItsBufferAndSkipsTheConsumer() {
        val failure = IllegalStateException("resolver failed")
        lateinit var retained: ByteArray
        val resolver = object : NativeMnemonicBridge() {
            override fun resolveMnemonicInto(walletId: ByteArray, out: ByteArray): Int {
                retained = out
                out.fill(1)
                throw failure
            }
        }
        val thrown = assertThrows(IllegalStateException::class.java) {
            SdkTxMetadataKeys.withKey(resolver, ByteArray(32), Network.TESTNET, 0, 0, 0) {
                throw AssertionError("Consumer received a key after resolver failure")
            }
        }
        assertSame(failure, thrown)
        assertTrue("Resolver buffer still contains bytes", retained.all { it == 0.toByte() })
    }

    private fun verifyPlaintext(nativeKey: ByteArray, ciphertext: ByteArray) {
        assertEquals(TxMetadataDocument.VERSION_PROTOBUF, ciphertext.first().toInt())
        val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(nativeKey, "AES"), IvParameterSpec(ciphertext, 1, 16))
        cipher.doFinal(ciphertext, 17, ciphertext.size - 17).useAndClear { plaintext ->
            val item = WalletUtils.TxMetadataBatch.parseFrom(plaintext).itemsList.single()
            val memo = "int05 generic txMetadata testnet round trip"
            assertEquals(memo, item.memo)
            assertArrayEquals(Sha256Hash.hash(memo.toByteArray(Charsets.UTF_8)), item.txId.toByteArray())
        }
    }

    private inline fun ByteArray.useAndClear(block: (ByteArray) -> Unit) {
        try {
            block(this)
        } finally {
            fill(0)
        }
    }

    private companion object {
        const val OWNER = "HAJUwRRJhr2DFPD1Z4FhqatzAjJhdRpTVFiwh7GiwxyT"
        const val DOCUMENT = "HfNSs3JmrqZwna9QDoa2EbhmL7jtC7aybsRx8xaLEJ6s"
    }
}
