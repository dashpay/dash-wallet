/* Copyright 2026 Dash Core Group. SPDX-License-Identifier: GPL-3.0-or-later */
package de.schildbach.wallet.ui.more.connections

import de.schildbach.wallet.Constants
import de.schildbach.wallet.ui.more.connections.protocol.DashConnectUri
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.TestScope
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** DashConnect's cutover gate (temporary) and the scheme-only refusal of dash-key: and dash-st:. */
class ConnectCutoverGateTest {
    private val savedSupportsPlatform = Constants.SUPPORTS_PLATFORM

    @Before
    fun setUp() {
        Constants.SUPPORTS_PLATFORM = true
        ConnectAvailability.resetForTest()
    }

    @After
    fun tearDown() {
        ConnectAvailability.resetForTest()
        Constants.SUPPORTS_PLATFORM = savedSupportsPlatform
    }

    @Test
    fun unknownCutoverState_keepsDashConnectOff() = runBlocking {
        assertFalse(ConnectAvailability.isEnabled)
        assertFalse(ConnectAvailability.awaitEnabled(timeoutMs = 50))
        // A network running protocol 14 does not open it either.
        assertEquals(false, ConnectAvailability.isAvailable { ConnectAvailability.MIN_PROTOCOL_VERSION })
        assertFalse(ConnectAvailability.availability.first())
    }

    @Test
    fun beforeTheCutover_dashConnectIsOffAndTheVersionIsNotRead() = runBlocking {
        ConnectAvailability.setCutoverForTest(false)
        assertFalse(ConnectAvailability.isEnabled)
        var read = false
        assertEquals(false, ConnectAvailability.isAvailable { read = true; 15 })
        assertFalse(read)
    }

    /** The cutover can become unknown while the version read suspends: the read does not open DashConnect. */
    @Test
    fun cutoverLostDuringTheVersionRead_keepsDashConnectOff() = runBlocking {
        ConnectAvailability.setCutoverForTest(true)
        assertEquals(false, ConnectAvailability.isAvailable {
            ConnectAvailability.setCutoverForTest(null)
            ConnectAvailability.MIN_PROTOCOL_VERSION
        })
        assertFalse(ConnectAvailability.availability.first())
    }

    @Test
    fun enabled_followsTheCutoverState() = runBlocking {
        assertFalse(ConnectAvailability.enabled.first())
        ConnectAvailability.setCutoverForTest(true)
        assertTrue(ConnectAvailability.enabled.first())
        ConnectAvailability.setCutoverForTest(null)
        assertFalse(ConnectAvailability.enabled.first())
    }

    @Test
    fun afterTheCutover_theProtocolVersionDecides() = runBlocking {
        ConnectAvailability.setCutoverForTest(true)
        assertTrue(ConnectAvailability.isEnabled)
        assertNull(ConnectAvailability.isAvailable { null })
        assertEquals(false, ConnectAvailability.isAvailable { 13 })
        assertEquals(true, ConnectAvailability.isAvailable { 14 })
        assertTrue(ConnectAvailability.availability.first())
    }

    @Test
    fun awaitEnabled_waitsForTheFirstRead() = runBlocking {
        val scope = TestScope(UnconfinedTestDispatcher())
        val state = MutableStateFlow<Boolean?>(null)
        ConnectAvailability.bindCutoverState(scope) { state }
        state.value = true
        assertTrue(ConnectAvailability.awaitEnabled(timeoutMs = 1_000))
    }

    @Test
    fun legacySchemes_areRecognisedByTheSchemeAloneInAnyAsciiCase() {
        listOf("dash-key:", "DASH-KEY:abc", "Dash-St:xyz?n=m&v=1", "dash-st:", "dash-key:not base58 at all")
            .forEach { assertTrue(it, DashConnectUri.isLegacyUri(it)) }
        // Not a look-alike: U+212A (Kelvin sign) lowercases to 'k' outside ASCII.
        assertFalse(DashConnectUri.isLegacyUri("dash-Key:abc"))
        assertFalse(DashConnectUri.isLegacyUri("dashpay://connect?v=2"))
        assertFalse(DashConnectUri.isLegacyUri("dash:XyZ"))
        // Still routed to the Connections screen, which refuses them.
        assertTrue(DashConnectUri.isConnectUri("DASH-ST:abc"))
        assertTrue(DashConnectUri.isConnectUri("dashpay://connect?v=2&n=t&r=AA"))
        assertFalse(DashConnectUri.isConnectUri("dashpay://invite?x=1"))
    }
}
