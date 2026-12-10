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

package de.schildbach.wallet.service.platform

import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import io.mockk.verifyOrder
import org.bitcoinj.evolution.SimplifiedMasternodeListManager
import org.dashj.platform.dapiclient.DapiClient
import org.dashj.platform.sdk.platform.Platform
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

/**
 * [PlatformServiceImplementation] constructs the legacy `Platform` client (whose constructor
 * loads `libsdklib`) only on first use, exactly once under concurrency, and applies the latest
 * masternode-list manager before the client is visible.
 */
class PlatformServiceLazyClientTest {

    private val created = AtomicInteger(0)

    /** A fake legacy client. */
    private class FakeClient {
        val dapi = mockk<DapiClient>(relaxed = true)
        val platform = mockk<Platform>(relaxed = true)

        init {
            every { platform.client } returns dapi
        }
    }

    private val clients: MutableList<FakeClient> = Collections.synchronizedList(mutableListOf())

    /** The SDK-sourced bridge the default factory hands out, and how often it was built. */
    private val bridge = mockk<SimplifiedMasternodeListManager>()
    private val bridgesBuilt = AtomicInteger(0)
    private val countingBridgeFactory: () -> SimplifiedMasternodeListManager = {
        bridgesBuilt.incrementAndGet()
        bridge
    }

    private fun countingFactory(): (org.bitcoinj.core.NetworkParameters) -> Platform = {
        created.incrementAndGet()
        FakeClient().also { clients += it }.platform
    }

    private fun service(
        supported: Boolean = true,
        factory: (org.bitcoinj.core.NetworkParameters) -> Platform = countingFactory(),
        bridgeFactory: () -> SimplifiedMasternodeListManager = countingBridgeFactory
    ) = PlatformServiceImplementation(mockk(relaxed = true), mockk(relaxed = true), supported, factory, bridgeFactory)

    @Test
    fun constructingTheServiceCreatesNoClient() {
        service()
        assertEquals(0, created.get())
        assertEquals(0, bridgesBuilt.get())
    }

    @Test
    fun aClientCreatedWithNoManagerGetsTheSdkBridgeBeforeItIsReturned() {
        val svc = service()

        val platform = svc.platform

        verify(exactly = 1) { platform.setMasternodeListManager(bridge) }
        assertEquals(1, bridgesBuilt.get())
        svc.platform
        assertEquals(1, bridgesBuilt.get())
    }

    @Test
    fun aManagerDeliveredBeforeCreationIsStoredWithoutCreatingAndAppliedAtCreation() {
        val svc = service()
        val manager = mockk<SimplifiedMasternodeListManager>()

        svc.setMasternodeListManager(manager)
        assertEquals(0, created.get())

        val platform = svc.platform
        assertSame(clients.single().platform, platform)
        verify(exactly = 1) { platform.setMasternodeListManager(manager) }
        verify(exactly = 0) { platform.setMasternodeListManager(bridge) }
        assertEquals(0, bridgesBuilt.get())
    }

    @Test
    fun aManagerDeliveredAfterCreationIsAppliedToTheExistingClient() {
        val svc = service()
        val platform = svc.platform
        val manager = mockk<SimplifiedMasternodeListManager>()

        svc.setMasternodeListManager(manager)

        verifyOrder {
            platform.setMasternodeListManager(bridge)
            platform.setMasternodeListManager(manager)
        }
        assertEquals(1, created.get())
        assertEquals(1, bridgesBuilt.get())
    }

    @Test
    fun theLatestManagerWins() {
        val svc = service()
        val first = mockk<SimplifiedMasternodeListManager>()
        val second = mockk<SimplifiedMasternodeListManager>()

        svc.setMasternodeListManager(first)
        svc.setMasternodeListManager(second)
        val platform = svc.platform

        verify(exactly = 0) { platform.setMasternodeListManager(first) }
        verify(exactly = 1) { platform.setMasternodeListManager(second) }
    }

    @Test
    fun concurrentFirstCallersShareOneClient() {
        val enter = CountDownLatch(1)
        val release = CountDownLatch(1)
        val svc = service(factory = {
            created.incrementAndGet()
            enter.countDown()
            release.await(5, TimeUnit.SECONDS) // park the first creation
            FakeClient().also { clients += it }.platform
        })
        val seen: MutableList<Platform> = Collections.synchronizedList(mutableListOf())
        val readers = (1..8).map { i ->
            thread {
                when (i % 4) {
                    0 -> seen += svc.platform
                    1 -> { svc.dpp; seen += svc.platform }
                    2 -> { svc.profiles; seen += svc.platform }
                    else -> { svc.client; seen += svc.platform }
                }
            }
        }
        try {
            assertTrue(enter.await(5, TimeUnit.SECONDS))
        } finally {
            release.countDown()
        }
        readers.forEach { it.join(5_000) }

        assertEquals(1, created.get())
        assertEquals(1, bridgesBuilt.get())
        assertEquals(8, seen.size)
        val only = clients.single().platform
        seen.forEach { assertSame(only, it) }
    }

    @Test
    fun aFailingFactoryPropagatesAndTheNextCallRetries() {
        var calls = 0
        val svc = service(factory = {
            calls++
            if (calls == 1) throw IllegalStateException("native load failed")
            FakeClient().also { clients += it }.platform
        })

        assertThrows(IllegalStateException::class.java) { svc.platform }
        val platform = svc.platform

        assertEquals(2, calls)
        assertSame(clients.single().platform, platform)
        assertSame(platform, svc.platform)
    }

    @Test
    fun unsupportedPlatformNeverCreatesAndAccessorsThrow() {
        val svc = service(supported = false)

        assertThrows(NullPointerException::class.java) { svc.platform }
        assertThrows(NullPointerException::class.java) { svc.profiles }
        assertThrows(NullPointerException::class.java) { svc.dpp }
        svc.setMasternodeListManager(mockk())

        assertEquals(0, created.get())
        assertEquals(0, bridgesBuilt.get())
    }

    @Test
    fun aFailingBridgeFactoryPublishesNothingAndTheNextCallRetries() {
        var calls = 0
        val svc = service(bridgeFactory = {
            calls++
            if (calls == 1) throw IllegalStateException("bridge construction failed")
            bridge
        })

        assertThrows(IllegalStateException::class.java) { svc.platform }
        val platform = svc.platform

        assertEquals(2, calls)
        // the first client was built but never published; the second one is the client
        assertEquals(2, created.get())
        assertSame(clients.last().platform, platform)
        verify(exactly = 1) { platform.setMasternodeListManager(bridge) }
        assertSame(platform, svc.platform)
    }
}
