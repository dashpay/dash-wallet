package de.schildbach.wallet.service.platform.sdk

import io.mockk.every
import io.mockk.mockk
import org.dashfoundation.dashsdk.errors.DashSdkError
import org.dashfoundation.dashsdk.errors.PaymentDelivery
import org.bitcoinj.core.Base58
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TxMetadataCreateRetryTest {
    private val contract = Base58.encode(ByteArray(32))
    private val preflight = "Invalid identity data: Failed to fetch contract $contract for document create: " +
        "Dapi client error: transport error: grpc error"

    @Test
    fun int05RetriesOnlyTheOuterContractReadForThisCreate() {
        fun eligible(message: String, code: Int = 99) =
            DashSdkError.PlatformWallet.Generic(code, message).isRetryableUnsentCreate(contract)

        assertTrue(eligible(preflight))
        assertFalse(eligible("Invalid identity data: Failed to put document to platform: $preflight"))
        assertFalse(eligible(preflight.replace(contract.toString(), "another-contract")))
        assertFalse(eligible(preflight, 2))
        assertFalse(eligible("tcp connect error"))
    }

    @Test
    fun exhaustedAddressesAreRetryableOnlyDuringTheVerifiedContractRead() {
        val stage = preflight.substringBefore("Dapi client error:")
        val exhausted = "Dapi client error: no available addresses to retry"
        fun retry(message: String, version: String) =
            DashSdkError.PlatformWallet.Generic(99, message).isRetryableUnsentCreate(contract, version)

        for (version in listOf("5.2.0-int05-20261214.014846-1", "5.2.0-int06-20261217.040426-1")) {
            assertTrue(retry(stage + exhausted, version))
            assertTrue(retry(stage + "DeadlineExceeded", version))
            assertFalse(retry(exhausted, version))
            assertFalse(retry("Invalid identity data: Failed to put document to platform: $stage$exhausted", version))
            assertFalse(retry(stage.replace(contract, "other") + exhausted, version))
        }
        assertFalse(retry(stage + exhausted, "unverified"))
    }

    @Test
    fun genericMaybeSentNeedsTheVerifiedInt05PreflightStage() {
        val error = mockk<DashSdkError.PlatformWallet.Generic>()
        every { error.message } returns preflight
        every { error.nativeCode } returns 99
        every { error.delivery } returns PaymentDelivery.MAYBE_SENT
        every { error.isRetryable } returns true
        assertTrue(error.isRetryableUnsentCreate(contract))
        assertFalse(error.isRetryableUnsentCreate(contract, sdkVersion = "newer"))
        every { error.message } returns "Invalid identity data: Failed to put document to platform: $preflight"
        assertFalse(error.isRetryableUnsentCreate(contract))
        every { error.delivery } returns PaymentDelivery.LOCK_HELD
        every { error.message } returns preflight
        assertFalse(error.isRetryableUnsentCreate(contract))
        every { error.delivery } returns PaymentDelivery.NOT_SENT
        assertTrue(error.isRetryableUnsentCreate(contract))
        every { error.isRetryable } returns false
        assertFalse(error.isRetryableUnsentCreate(contract))
    }
}
