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

import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.dashfoundation.dashsdk.errors.DashSdkError
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * [SdkPlatformStatusQueries] over a fake source: availability is true only for an answered proved
 * read and false for everything else except cancellation.
 */
class SdkPlatformStatusQueriesTest {
    private val source = mockk<SdkPlatformStatusSource>()
    private val queries = SdkPlatformStatusQueries(source)

    private val epochJson = """{"index":92,"first_block_height":494175,"first_core_block_height":2589076}"""

    /**
     * Blocks the abandoned native-style call (no suspension point) until the test releases it in
     * `@After`, so a read cannot finish inside the budget and no thread is left parked.
     */
    private val release = CountDownLatch(1)

    private fun hang() {
        release.await(30, TimeUnit.SECONDS)
    }

    @After
    fun releaseHungReads() {
        release.countDown()
    }

    @Test
    fun anAnsweredProvedEpochReadIsAvailable() = runBlocking {
        coEvery { source.currentEpochJson() } returns epochJson

        assertTrue(queries.isPlatformAvailable())
    }

    @Test
    fun aNetworkWithNoEpochIsNotAvailable() = runBlocking {
        coEvery { source.currentEpochJson() } returns null

        assertFalse(queries.isPlatformAvailable())
    }

    @Test
    fun aFailedReadIsNotAvailableAndDoesNotThrow() = runBlocking {
        coEvery { source.currentEpochJson() } throws DashSdkError.NetworkError("no node answered")
        assertFalse(queries.isPlatformAvailable())

        coEvery { source.currentEpochJson() } throws IllegalStateException("SDK runtime failed to start")
        assertFalse(queries.isPlatformAvailable())
    }

    /** The source reports a native [LinkageError] as this exception; it must not escape as an Error. */
    @Test
    fun aMissingNativeLibraryIsNotAvailableAndDoesNotThrow() = runBlocking {
        coEvery { source.currentEpochJson() } throws
            SdkNativeLibraryUnavailableException(UnsatisfiedLinkError("libdash_sdk"))

        assertFalse(queries.isPlatformAvailable())
    }

    @Test
    fun aReadPastTheBudgetIsNotAvailable() = runBlocking {
        coEvery { source.currentEpochJson() } answers { hang(); epochJson }

        assertFalse(SdkPlatformStatusQueries(source, timeoutMs = 50).isPlatformAvailable())
    }

    /** Cancellation is control flow, not an unavailable Platform: the caller's retry loop must end with its scope. */
    @Test
    fun cancellationPropagatesFromTheAvailabilityCheck() {
        coEvery { source.currentEpochJson() } throws CancellationException("scope cancelled")

        assertThrows(CancellationException::class.java) {
            runBlocking { queries.isPlatformAvailable() }
        }
    }
}
