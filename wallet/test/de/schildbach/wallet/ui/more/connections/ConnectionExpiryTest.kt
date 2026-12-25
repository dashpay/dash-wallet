package de.schildbach.wallet.ui.more.connections

import android.app.Application
import de.schildbach.wallet.data.WalletData
import de.schildbach.wallet.service.platform.IdentityRepository
import io.mockk.*
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.*
import org.dashj.platform.dashpay.BlockchainIdentity
import org.bitcoinj.core.Base58
import org.dashfoundation.dashsdk.identity.SecurityLevel
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [29], manifest = Config.NONE)
class ConnectionExpiryTest {
    private val platform = FakeConnectPlatform(identityId = id32(7), keys = mutableListOf())
    private val wallet = mockk<WalletData>(relaxed = true)
    private val identities = mockk<IdentityRepository>(relaxed = true)
    private val config = mockk<DashConnectConfig>()
    private val identityFlow = MutableStateFlow<BlockchainIdentity?>(null)
    private val records = MutableStateFlow<List<JSONObject>>(emptyList())
    private val changes = MutableStateFlow<Map<String, Int>>(emptyMap())
    private val repository: PlatformDashConnectRepository
    private val scope: String
    /** Platform's clock, which can differ from the device clock passed to observeConnections. */
    private var platformTime: () -> Long = { 2_000L }

    init {
        val identity = mockk<BlockchainIdentity>(relaxed = true)
        every { identity.uniqueIdString } returns Base58.encode(id32(7))
        identityFlow.value = identity
        every { identities.blockchainIdentity } answers { identityFlow.value }
        every { identities.blockchainIdentityFlow } returns identityFlow
        every { wallet.wallet!!.watchingKey.pubKey } returns ByteArray(33) { 1 }
        every { config.observeGrants() } returns records
        every { config.observeConnections() } returns MutableStateFlow(emptyList())
        every { config.observeChangedIdentities() } returns changes
        coEvery { config.getGrants() } answers { records.value }
        platform.blockTimeSource = { platformTime() }
        scope = AppConnectSession(platform, { wallet.wallet }, { identities.blockchainIdentity?.uniqueIdString }, config).scope()
        repository = PlatformDashConnectRepository(platform, wallet, identities, config)
        // Platform holds none of the recorded keys unless a test says otherwise.
        platformKeys()
    }

    // Expiry is verified by a Platform read on the IO dispatcher, outside the test scheduler.
    private fun TestScope.awaitStatus(expected: ConnectionStatus, status: () -> ConnectionStatus?) {
        repeat(200) {
            runCurrent()
            if (status() == expected) return
            Thread.sleep(10)
        }
        assertEquals(expected, status())
    }

    private fun grant(app: String, vararg expiries: Long, purpose: Int = 0, state: String = "active") =
        JSONObject().put("id", "$scope:$app").put("scope", scope).put("app", app).put("state", state)
            .put("keys", JSONArray(expiries.map { JSONObject().put("purpose", purpose).put("expiresAt", it) }))

    @Test fun `expiry updates idle collector and keeps app active until last authentication key expires`() = runTest {
        records.value = listOf(grant("app", 1_000, 2_000), grant("encryption", 500, purpose = 1))
        var connections = emptyList<DAppConnection>()
        backgroundScope.launch { repository.observeConnections { testScheduler.currentTime }.collect { connections = it } }
        runCurrent()
        assertEquals(ConnectionStatus.ACTIVE, connections.single { it.id == "app" }.status)
        assertEquals(0L, connections.single { it.id == "app" }.updatedAt)
        assertEquals(ConnectionStatus.APPROVED, connections.single { it.id == "encryption" }.status)
        advanceTimeBy(1_000)
        runCurrent()
        assertEquals(ConnectionStatus.ACTIVE, connections.single { it.id == "app" }.status)
        assertEquals(0L, connections.single { it.id == "app" }.updatedAt)
        advanceTimeBy(1_000)
        awaitStatus(ConnectionStatus.EXPIRED) { connections.single { it.id == "app" }.status }
        assertEquals(2_000L, connections.single { it.id == "app" }.updatedAt)
        // Expiry must not fabricate a confirmed app-wide revocation.
        assertFalse(records.value.first().optBoolean("appRevocationConfirmed"))
    }

    @Test fun `a connection shows when its latest login became active`() = runTest {
        // A newer login, an older one saved before connectedAt existed, and one that never became active.
        records.value = listOf(grant("app", 5_000).put("connectedAt", 300L).put("updatedAt", 400L),
            grant("app", 5_000, state = "disabled").put("updatedAt", 900L),
            grant("old", 5_000).put("updatedAt", 200L), grant("never", 5_000, state = "pending").put("updatedAt", 100L))
        var connections = emptyList<DAppConnection>()
        backgroundScope.launch { repository.observeConnections { testScheduler.currentTime }.collect { connections = it } }
        runCurrent()
        assertEquals(300L, connections.single { it.id == "app" }.connectedAt)
        assertEquals(200L, connections.single { it.id == "old" }.connectedAt)
        assertNull(connections.single { it.id == "never" }.connectedAt)
    }

    @Test fun `grant updates replace expiry schedule and disabled grants stay disconnected`() = runTest {
        records.value = listOf(grant("app", 1_000))
        var connections = emptyList<DAppConnection>()
        val collector = backgroundScope.launch {
            repository.observeConnections { testScheduler.currentTime }.collect { connections = it }
        }
        runCurrent()
        advanceTimeBy(500)
        records.value = listOf(grant("app", 3_000))
        runCurrent()
        advanceTimeBy(500)
        runCurrent()
        assertEquals(ConnectionStatus.ACTIVE, connections.single().status)
        advanceTimeBy(2_000)
        awaitStatus(ConnectionStatus.EXPIRED) { connections.single().status }
        records.value = listOf(grant("app", 4_000, state = "disabled")
            .put("permanentRevocationConfirmed", true).put("appRevocationConfirmed", true))
        runCurrent()
        assertEquals(ConnectionStatus.DISCONNECTED, connections.single().status)
        advanceTimeBy(1_000)
        runCurrent()
        assertEquals(ConnectionStatus.DISCONNECTED, connections.single().status)
        collector.cancel()
    }

    @Test fun `restart derives final expiry across grants without replacing later status writes`() = runTest {
        val old = grant("app", 1_000, 2_000).put("updatedAt", 10L)
        val recent = grant("app", 3_000).put("updatedAt", 20L)
        val encryption = grant("app", 9_000, purpose = 1).put("updatedAt", 15L)
        records.value = listOf(recent, encryption, old)
        val expired = repository.observeConnections { 4_000L }.first().single()
        assertEquals(ConnectionStatus.EXPIRED, expired.status)
        assertEquals(3_000L, expired.updatedAt)
        assertEquals(20L, recent.getLong("updatedAt"))
        records.value = listOf(old, encryption, recent, grant("app", 8_000, state = "pending").put("updatedAt", 5_000L))
        assertEquals(5_000L, repository.observeConnections { 6_000L }.first().single().updatedAt)
        // A newer login still registering may already hold live access, so the old expiry does not win.
        assertEquals(ConnectionStatus.APPROVED, repository.observeConnections { 6_000L }.first().single().status)
        records.value = listOf(grant("app", 9_000, state = "disabled").put("updatedAt", 6_000L)
            .put("permanentRevocationConfirmed", true).put("appRevocationConfirmed", true))
        val disconnected = repository.observeConnections { 10_000L }.first().single()
        assertEquals(ConnectionStatus.DISCONNECTED, disconnected.status)
        assertEquals(6_000L, disconnected.updatedAt)
    }

    private fun key(expiresAt: Long?, disabledAt: Long? = null, id: Int = 7, data: Int = 7, bound: Boolean = true) =
        appKey(id, if (bound) ConnectBounds.SingleContract(id32(9)) else ConnectBounds.SingleContract(id32(10)), budget = null,
            expiry = expiresAt, data = ByteArray(20) { data.toByte() }, disabledAt = disabledAt, level = SecurityLevel.HIGH)

    private fun recordedGrant(savedExpiry: Long) = JSONObject().put("id", "$scope:app").put("scope", scope).put("app", "app")
        .put("state", "active").put("keys", JSONArray(listOf(key(savedExpiry).toRecordJson())))

    private fun platformKeys(vararg keys: ConnectKey) {
        platform.identityError = null
        platform.keys = keys.toMutableList()
    }

    @Test fun `a key extended on Platform keeps the connection active until its new expiry`() = runTest {
        records.value = listOf(recordedGrant(1_000))
        platformKeys(key(5_000))
        var connections = emptyList<DAppConnection>()
        platformTime = { testScheduler.currentTime + 2_000 }
        backgroundScope.launch { repository.observeConnections { testScheduler.currentTime + 2_000 }.collect { connections = it } }
        awaitStatus(ConnectionStatus.ACTIVE) { connections.singleOrNull()?.status }
        // The schedule follows the verified expiry, then Platform is read again.
        advanceTimeBy(3_000)
        awaitStatus(ConnectionStatus.EXPIRED) { connections.singleOrNull()?.status }
    }

    @Test fun `a connection is expired only when Platform confirms no recorded key is live`() = runTest {
        records.value = listOf(recordedGrant(1_000))
        platformKeys(key(1_000))
        assertEquals(ConnectionStatus.EXPIRED, repository.observeConnections { 2_000L }.first().single().status)
        platformKeys(key(5_000, disabledAt = 1_500))
        assertEquals(ConnectionStatus.EXPIRED, repository.observeConnections { 2_000L }.first().single().status)
        // A different key in the recorded ID slot is not the recorded key.
        platformKeys(ConnectKey(7, org.dashfoundation.dashsdk.identity.KeyType.ECDSA_HASH160,
            org.dashfoundation.dashsdk.identity.KeyPurpose.AUTHENTICATION, SecurityLevel.HIGH,
            null, ByteArray(20) { 8 }, expiresAt = 5_000))
        assertEquals(ConnectionStatus.EXPIRED, repository.observeConnections { 2_000L }.first().single().status)
    }

    @Test fun `each key change is checked, and an unsettled login is not disconnected`() = runTest {
        val identity = Base58.encode(id32(7))
        records.value = listOf(recordedGrant(9_000))
        platformKeys(key(9_000))
        var connections = emptyList<DAppConnection>()
        backgroundScope.launch { repository.observeConnections { 2_000L }.collect { connections = it } }
        changes.value = mapOf(identity to 1)
        awaitStatus(ConnectionStatus.ACTIVE) { connections.singleOrNull()?.status }
        // The second change disables the app's only key.
        platformKeys(key(9_000, disabledAt = 1_500))
        changes.value = mapOf(identity to 2)
        awaitStatus(ConnectionStatus.DISCONNECTED) { connections.single().status }
        // Another login was registered but not confirmed here, so its key may be live.
        records.value += recordedGrant(9_000).put("id", "$scope:pending").put("state", "pending")
        awaitStatus(ConnectionStatus.APPROVED) { connections.single().status }
    }

    @Test fun `a signed request that shortens the expiry of the keys expires the connection`() = runTest {
        records.value = listOf(recordedGrant(9_000))
        platformKeys(key(1_000))
        changes.value = mapOf(Base58.encode(id32(7)) to 1)
        assertEquals(ConnectionStatus.EXPIRED, repository.observeConnections { 2_000L }.first().single().status)
        platform.identityError = IllegalStateException("unavailable")
        assertEquals(
            "the saved expiry is all there is",
            ConnectionStatus.ACTIVE, repository.observeConnections { 2_000L }.first().single().status
        )
    }

    @Test fun `a device clock ahead of Platform does not expire a key Platform still honours`() = runTest {
        records.value = listOf(recordedGrant(1_000))
        platformKeys(key(5_000))
        platformTime = { 2_000L }
        assertEquals(ConnectionStatus.ACTIVE, repository.observeConnections { 10_000L }.first().single().status)
        platformTime = { 6_000L }
        assertEquals(ConnectionStatus.EXPIRED, repository.observeConnections { 10_000L }.first().single().status)
    }

    @Test fun `a live key of the app the wallet has no record of keeps it from expiring`() = runTest {
        val app = Base58.encode(id32(9))
        records.value = listOf(recordedGrant(1_000).put("id", "$scope:$app").put("app", app))
        // Registered elsewhere for the same contract: another key, still enabled and unexpired.
        val other = key(5_000, id = 8, data = 8)
        platformKeys(key(1_000), other)
        assertEquals(ConnectionStatus.ACTIVE, repository.observeConnections { 2_000L }.first().single().status)
    }

    @Test fun `a key without an expiry leaves the connection without one`() {
        fun other(expiresAt: Long?) = key(expiresAt, id = 8, data = 8)
        assertEquals(5_000L, recordedTerms(listOf(key(5_000), other(3_000))).expiresAt)
        assertNull(recordedTerms(listOf(key(5_000), other(null))).expiresAt)
    }

    @Test fun `unreadable Platform never reports an expired connection`() = runTest {
        records.value = listOf(recordedGrant(1_000))
        platform.identityError = IllegalStateException("unavailable")
        assertEquals(ConnectionStatus.APPROVED, repository.observeConnections { 2_000L }.first().single().status)
    }

    @Test fun `a live connection is listed without reading Platform`() = runTest {
        records.value = listOf(recordedGrant(5_000))
        assertEquals(ConnectionStatus.ACTIVE, repository.observeConnections { 2_000L }.first().single().status)
        assertEquals(0, platform.identityReads)
    }

    @Test fun `unavailable identity never projects persisted grants as an empty list`() = runTest {
        records.value = listOf(grant("app", 9_000))
        identityFlow.value = null
        val error = assertThrows(IllegalStateException::class.java) {
            kotlinx.coroutines.runBlocking { repository.observeConnections { 0L }.first() }
        }
        assertEquals("Identity unavailable", error.message)
        assertEquals(1, records.value.size)
    }

    @Test fun `unavailable wallet never projects a successful empty list`() = runTest {
        records.value = listOf(grant("app", 9_000))
        every { wallet.wallet } returns null
        val error = assertThrows(IllegalStateException::class.java) {
            kotlinx.coroutines.runBlocking { repository.observeConnections { 0L }.first() }
        }
        assertEquals("Wallet unavailable", error.message)
        assertEquals(1, records.value.size)
    }
}
