package de.schildbach.wallet.service.platform

import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.sun.jna.Library
import com.sun.jna.Memory
import com.sun.jna.Native
import com.sun.jna.Pointer
import com.sun.jna.Structure
import dagger.hilt.android.EntryPointAccessors
import de.schildbach.wallet_test.BuildConfig
import kotlinx.coroutines.runBlocking
import org.bitcoinj.core.Context
import org.bitcoinj.core.Sha256Hash
import org.bitcoinj.crypto.ChildNumber
import org.bitcoinj.params.MainNetParams
import org.bitcoinj.params.TestNet3Params
import org.bitcoinj.wallet.AuthenticationKeyChain
import org.bitcoinj.wallet.DerivationPathFactory
import org.bitcoinj.wallet.DeterministicSeed
import org.dashfoundation.dashsdk.Network
import org.dashfoundation.dashsdk.identity.KeyType
import org.dashfoundation.dashsdk.security.KeySecurityPolicy
import org.dashfoundation.dashsdk.security.WalletStorage
import org.dashj.platform.contracts.wallet.TxMetadataDocument
import org.dashj.platform.wallet.WalletUtils
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
        val slotPath = "m/9'/1'/5'/0'/0'/${identityIndex}'/${keyIndex}'"
        val metadataPath = "$slotPath/32769'/${encryptionIndex}'"
        val unlock = repo.getWalletEncryptionKey()
        val storage = WalletStorage(context, KeySecurityPolicy.DEVICE_BOUND)
        val (slot, _) = manager.deriveIdentityKeyPair(wallet.walletId, KeyType.ECDSA_SECP256K1, identityIndex, keyIndex)
        slot.useAndClear { slotKey ->
            withNativeMnemonic(checkNotNull(storage.retrieveMnemonicUtf8(wallet.walletId))) { mnemonic ->
                withInt05Key(mnemonic, Network.TESTNET, slotPath) { nativeSlot ->
                    assertTrue("SDK slot mismatch", MessageDigest.isEqual(slotKey, nativeSlot))
                }
                withInt05Key(mnemonic, Network.TESTNET, metadataPath) { derived ->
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
        Log.i("TxMetadataKeyParity", "Verified native key and plaintext for document=$DOCUMENT path=$metadataPath")
    }

    @Test
    fun syntheticSeedMatchesLegacyOnBothNetworks() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("txMetadataKeyParity") == "true")
        val seed = DeterministicSeed(ByteArray(16) { 1 }, "", 0L)
        val phrase = checkNotNull(seed.mnemonicCode).joinToString(" ").toByteArray(Charsets.UTF_8)
        withNativeMnemonic(phrase) { mnemonic ->
            for ((network, params) in listOf(Network.MAINNET to MainNetParams.get(), Network.TESTNET to TestNet3Params.get())) {
                val account = DerivationPathFactory.get(params).blockchainIdentityECDSADerivationPath()
                val chain = AuthenticationKeyChain(seed, account, AuthenticationKeyChain.KeyChainType.BLOCKCHAIN_IDENTITY, true)
                val coinType = if (network == Network.MAINNET) 5 else 1
                for ((keyIndex, encryptionIndex) in listOf(0 to 0, 4 to 7, 4 to 8, 1 to 7)) {
                    val children = listOf(ChildNumber(keyIndex, true), TxMetadataDocument.childNumber, ChildNumber(encryptionIndex, true))
                    val path = "m/9'/${coinType}'/5'/0'/0'/0'/${keyIndex}'/32769'/${encryptionIndex}'"
                    chain.getKeyByPath(account + children, true).privKeyBytes.useAndClear { expected ->
                        withInt05Key(mnemonic, network, path) { derived ->
                            assertTrue("Legacy mismatch at $path", MessageDigest.isEqual(expected, derived))
                        }
                    }
                }
            }
        }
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

    private fun withNativeMnemonic(phrase: ByteArray, checkKeys: (Pointer) -> Unit) {
        try {
            withClearedMemory(phrase.size + 1L) { buffer ->
                buffer.write(0, phrase, 0, phrase.size)
                buffer.setByte(phrase.size.toLong(), 0)
                phrase.fill(0)
                checkKeys(buffer)
            }
        } finally {
            phrase.fill(0)
        }
    }

    private fun withInt05Key(mnemonic: Pointer, network: Network, path: String, checkKey: (ByteArray) -> Unit) {
        withClearedMemory(32) { secret ->
            withClearedMemory(32) { chainCode ->
                val result = native.platform_wallet_derive_ext_priv_key_from_mnemonic(
                    mnemonic, null, network.ffiValue, path, secret, chainCode, null
                )
                try {
                    assertEquals("int05 full-path derivation", 0, result.code)
                } finally {
                    native.platform_wallet_ffi_result_free(result.pointer)
                }
                secret.getByteArray(0, 32).useAndClear(checkKey)
            }
        }
    }

    private fun withClearedMemory(size: Long, block: (Memory) -> Unit) {
        Memory(size).use { memory ->
            try {
                block(memory)
            } finally {
                memory.clear()
            }
        }
    }

    private inline fun ByteArray.useAndClear(block: (ByteArray) -> Unit) {
        try {
            block(this)
        } finally {
            fill(0)
        }
    }

    // PlatformWalletFFIResult and its inline OutPointFFI, returned by value in the int05 C ABI.
    @Structure.FieldOrder("code", "message", "consensusCode", "consensusKind", "delivery", "txid", "vout", "retryable")
    class FfiResult : Structure(), Structure.ByValue {
        @JvmField var code = 0
        @JvmField var message: Pointer? = null
        @JvmField var consensusCode = 0
        @JvmField var consensusKind = 0
        @JvmField var delivery = 0
        @JvmField var txid = ByteArray(32)
        @JvmField var vout = 0
        @JvmField var retryable: Byte = 0
    }

    interface Int05Native : Library {
        fun platform_wallet_derive_ext_priv_key_from_mnemonic(
            mnemonic: Pointer, passphrase: Pointer?, network: Int, path: String,
            secret: Pointer, chainCode: Pointer, publicKey: Pointer?
        ): FfiResult
        fun platform_wallet_ffi_result_free(result: Pointer)
    }

    private companion object {
        const val OWNER = "HAJUwRRJhr2DFPD1Z4FhqatzAjJhdRpTVFiwh7GiwxyT"
        const val DOCUMENT = "HfNSs3JmrqZwna9QDoa2EbhmL7jtC7aybsRx8xaLEJ6s"
        val native: Int05Native by lazy {
            // Use this by-value C result layout only with the binary it was verified against.
            assertEquals("5.2.0-int05-20261214.014846-1", BuildConfig.DASH_SDK_VERSION)
            Native.load("dash_sdk_jni", Int05Native::class.java)
        }
    }
}
