package de.schildbach.wallet.service.platform.sdk

/**
 * The Core fee rate, in duffs/byte, the SDK's `WithdrawalFees.defaultCoreFeePerByte` reports on
 * 5.2.0-int04 (platform#6571; the SDK's own `FfiSmokeTest` asserts it). JVM unit tests cannot
 * load the native library that reports it, so tests that size withdrawals install it with
 * [useSdkWithdrawalCoreFeeRate]. Production reads only the SDK ([WithdrawalCoreFeeRate]).
 */
internal const val SDK_WITHDRAWAL_CORE_FEE_PER_BYTE = 144

/** Installs [SDK_WITHDRAWAL_CORE_FEE_PER_BYTE] as [WithdrawalCoreFeeRate]; call it in each test class's setup. */
internal fun useSdkWithdrawalCoreFeeRate() = WithdrawalCoreFeeRate.setForTests(SDK_WITHDRAWAL_CORE_FEE_PER_BYTE)
