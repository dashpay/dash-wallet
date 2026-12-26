package de.schildbach.wallet.service.platform.sdk

import androidx.annotation.Keep
import androidx.annotation.WorkerThread
import de.schildbach.wallet_test.BuildConfig
import org.dashfoundation.dashsdk.Network
import org.dashfoundation.dashsdk.ffi.NativeLoader
import org.dashfoundation.dashsdk.ffi.NativeMnemonicBridge

/** Uses the same Platform identity path helper as Swift and the legacy txMetadata hardened children. */
@Keep
internal object SdkTxMetadataKeys {
    init {
        check(BuildConfig.DASH_SDK_VERSION == "5.2.0-int05-20261214.014846-1") {
            "Verify the PlatformWalletFFIResult ABI before changing the txMetadata SDK pin"
        }
        NativeLoader.ensureLoaded()
        System.loadLibrary("tx_metadata_key")
    }

    /** Supply the bound wallet's SDK mnemonic resolver. The key is valid only during [useKey]. */
    @WorkerThread
    fun <T> withKey(
        resolver: NativeMnemonicBridge,
        walletId: ByteArray,
        network: Network,
        identityIndex: Int,
        keyIndex: Int,
        encryptionKeyIndex: Int,
        useKey: (ByteArray) -> T
    ): T {
        require(walletId.size == 32)
        require(identityIndex >= 0 && keyIndex >= 0 && encryptionKeyIndex >= 0)
        val key = ByteArray(32)
        try {
            derive(resolver, walletId, network.ffiValue, identityIndex, keyIndex, encryptionKeyIndex, key)
            return useKey(key)
        } finally {
            key.fill(0)
        }
    }

    private external fun derive(
        resolver: NativeMnemonicBridge, walletId: ByteArray, network: Int, identityIndex: Int,
        keyIndex: Int, encryptionKeyIndex: Int, outKey: ByteArray
    )
}
