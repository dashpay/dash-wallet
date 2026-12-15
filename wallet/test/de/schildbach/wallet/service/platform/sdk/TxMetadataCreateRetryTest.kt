package de.schildbach.wallet.service.platform.sdk

import io.mockk.every
import io.mockk.mockk
import org.dashfoundation.dashsdk.errors.DashSdkError
import org.dashfoundation.dashsdk.errors.PaymentDelivery
import org.dashj.platform.dpp.identifier.Identifier
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TxMetadataCreateRetryTest {
    private val contract = Identifier.from(ByteArray(32))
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
