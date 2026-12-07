package de.schildbach.wallet.service.platform.sdk

import androidx.annotation.VisibleForTesting
import org.dashfoundation.dashsdk.wallet.WithdrawalFees

/** Size of an asset-unlock transaction in bytes (dashcore `ASSET_UNLOCK_TX_SIZE`). */
internal const val ASSET_UNLOCK_TX_SIZE_BYTES = 190L

/**
 * The Core fee rate, in duffs/byte, of every credit withdrawal the wallet makes (Platform
 * address, Shielded and Identity → Core): the SDK's `WithdrawalFees.defaultCoreFeePerByte`
 * (platform#6571; 144 on 5.2.0-int04), read from Rust. Identity withdrawals take no rate and
 * always pay it; the wallet passes it to the Platform-address and shielded withdrawals and to
 * the withdrawal preflight, and sizes every Core-fee figure ([withdrawalCoreFeeDuffs]) at it, so
 * what the wallet shows and checks is what the withdrawal pays.
 *
 * The SDK is the only source: there is no wallet copy of the rate. The first successful read is
 * cached (the rate is fixed in the native build). A read that fails (the native library cannot
 * be loaded) or returns a rate DPP cannot accept (not positive) throws [IllegalStateException]
 * and caches nothing: the rate is unknown, never guessed. Send paths read it with
 * [duffsPerByteOrNull] before anything is selected or signed, so an unknown rate refuses the
 * withdrawal as not sent; after that read every later one in the process returns the cached
 * value without touching native code.
 */
internal object WithdrawalCoreFeeRate {
    @Volatile
    private var cached: Int? = null

    /** The rate; throws [IllegalStateException] when it cannot be read (see the class KDoc). */
    fun duffsPerByte(): Int {
        cached?.let { return it }
        val rate = try {
            WithdrawalFees.defaultCoreFeePerByte
        } catch (e: Exception) {
            throw IllegalStateException("the SDK's withdrawal Core fee rate is unreadable", e)
        } catch (e: LinkageError) {
            // UnsatisfiedLinkError / NoClassDefFoundError from NativeLoader: an Error, which
            // the callers' `catch (e: Exception)` would not see.
            throw IllegalStateException("the SDK's withdrawal Core fee rate is unreadable", e)
        }
        check(rate > 0) { "the SDK's withdrawal Core fee rate is not positive: $rate" }
        cached = rate
        return rate
    }

    /** [duffsPerByte], or null when it cannot be read. */
    fun duffsPerByteOrNull(): Int? = try {
        duffsPerByte()
    } catch (e: IllegalStateException) {
        null
    }

    /**
     * JVM unit tests cannot load the native library that reports the rate: they install the
     * rate the SDK reports here instead (the test sources' `useSdkWithdrawalCoreFeeRate`).
     */
    @VisibleForTesting
    fun setForTests(rate: Int) {
        require(rate > 0) { "rate must be positive, got $rate" }
        cached = rate
    }

    /** Forgets the rate, so the next read goes to the SDK again (in a JVM unit test: fails). */
    @VisibleForTesting
    fun clearForTests() {
        cached = null
    }
}

/**
 * The Core fee of a withdrawal's asset unlock, in duffs, at [WithdrawalCoreFeeRate] (the rate
 * every withdrawal here uses): [ASSET_UNLOCK_TX_SIZE_BYTES] × the rate (27 360 duffs at 144
 * duffs/byte). From protocol version 14 DPP carves it OUT of the withdrawn amount (rs-dpp
 * `core_fee_in_credits`) for Platform-address, identity and shielded withdrawals alike, so
 * [ExternalSendService.send] withdraws the confirmed amount PLUS this fee and the recipient
 * receives exactly the confirmed amount (a Shielded → Core Max withdraws the amount itself, and
 * the recipient receives it minus this fee). Throws [IllegalStateException] when the rate is
 * unreadable.
 */
internal fun withdrawalCoreFeeDuffs(): Long = ASSET_UNLOCK_TX_SIZE_BYTES * WithdrawalCoreFeeRate.duffsPerByte()

/** [withdrawalCoreFeeDuffs] in credits. Throws [IllegalStateException] when the rate is unreadable. */
internal fun withdrawalCoreFeeCredits(): Long = withdrawalCoreFeeDuffs() * CREDITS_PER_DUFF
