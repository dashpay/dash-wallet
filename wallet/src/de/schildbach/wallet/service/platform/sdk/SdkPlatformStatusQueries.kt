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

import kotlinx.coroutines.CancellationException
import org.slf4j.LoggerFactory
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Wall-clock ceiling for the Platform status round trip in [SdkPlatformStatusQueries].
 *
 * The status read has no legacy fallback, so [SDK_PLATFORM_QUERY_TIMEOUT_MS] (6 s, a routing
 * bound) does not apply. 15 s covers one SDK attempt at a node that silently drops packets (at
 * most 10 s, see [SDK_PLATFORM_QUERY_TIMEOUT_MS]) and the retry at the next node, which a healthy
 * node answers in under a second. It stays below [SDK_IDENTITY_READ_TIMEOUT_MS] (the SDK's whole
 * retry cycle) because the caller can wait for less: the availability check is repeated.
 */
internal const val SDK_PLATFORM_STATUS_TIMEOUT_MS = 15_000L

/**
 * Seam over the Kotlin SDK's Platform status read, so [SdkPlatformStatusQueries] is host-JVM
 * unit-testable without `libdash_sdk`. The call returns what the SDK returned; failures propagate
 * unchanged.
 */
interface SdkPlatformStatusSource {
    /**
     * `system.currentEpoch()`: the current epoch as JSON, read with proofs, or null when Platform
     * has no epoch yet. Throws when the read fails.
     */
    suspend fun currentEpochJson(): String?
}

/**
 * Production [SdkPlatformStatusSource]: boots the SDK on demand. A [LinkageError] from booting or
 * calling the SDK becomes [SdkNativeLibraryUnavailableException], as in [DashSdkIdentityReadSource];
 * every other failure propagates unchanged.
 */
internal class DashSdkPlatformStatusSource(
    private val service: DashSdkService
) : SdkPlatformStatusSource {
    override suspend fun currentEpochJson(): String? = nativeRead {
        service.startedSdk().system.currentEpoch()
    }

    private inline fun <T> nativeRead(read: () -> T): T = try {
        read()
    } catch (e: LinkageError) {
        throw SdkNativeLibraryUnavailableException(e)
    }
}

/**
 * Platform status through the Dash Platform Kotlin SDK: whether Platform answers. It does not
 * touch the legacy `Platform` client, so it does not load `libsdklib`. There is no legacy
 * fallback on any network.
 *
 * The SDK round trip runs under [boundedSdkPlatformQuery] with [timeoutMs]. On devnet the SDK
 * verifies the read only with quorum keys its own SPV sync supplied, so Platform reads as
 * unavailable until that sync has them, and for as long as the devnet configuration (quorum
 * URL, Core peers) is missing or unreachable.
 */
@Singleton
class SdkPlatformStatusQueries internal constructor(
    private val source: SdkPlatformStatusSource,
    private val timeoutMs: Long = SDK_PLATFORM_STATUS_TIMEOUT_MS
) {
    @Inject
    constructor(sdkService: DashSdkService) : this(DashSdkPlatformStatusSource(sdkService))

    /**
     * Whether Platform answered one proved read (the current epoch) within [timeoutMs].
     *
     * False is "not shown to be available": a network with no epoch yet, a timeout, the SDK
     * runtime failing to start, its native library failing to load and every other failure all
     * read as false. Callers repeat the check; nothing may treat false as a lasting verdict. Only
     * cancellation is rethrown.
     */
    suspend fun isPlatformAvailable(): Boolean = try {
        val epoch = boundedSdkPlatformQuery("system.currentEpoch", timeoutMs) { source.currentEpochJson() }
        when {
            epoch == null -> false // budget expired; boundedSdkPlatformQuery logged it
            epoch.isPresent -> true
            else -> {
                log.info("platform availability: Platform has no epoch yet")
                false
            }
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        log.warn("platform availability: the proved epoch read failed", e)
        false
    }

    companion object {
        private val log = LoggerFactory.getLogger(SdkPlatformStatusQueries::class.java)
    }
}
