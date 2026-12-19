package de.schildbach.wallet.ui.more.connections

import de.schildbach.wallet.ui.more.connections.protocol.AppConnectRequest
import de.schildbach.wallet.ui.more.connections.protocol.AuthBinding
import de.schildbach.wallet.ui.more.connections.protocol.DashConnectNetwork
import de.schildbach.wallet.ui.more.connections.protocol.DashKeyRequest
import de.schildbach.wallet.ui.more.connections.protocol.KeyExchangeCrypto
import io.mockk.*
import kotlinx.coroutines.runBlocking
import org.bitcoinj.core.Base58
import org.dashfoundation.dashsdk.identity.SecurityLevel
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class AppConnectRegistrationRecoveryTest {
    private val config = mockk<DashConnectConfig>(relaxed = true)
    private val session = AppConnectSession(FakeConnectPlatform(), { null }, { null }, config)
    private val identityId = id32(3)
    private val appId = id32(4)
    private val time = System.currentTimeMillis()
    private fun key(data: Int = 1, disabledAt: Long? = null, expiry: Long? = null) = appKey(7,
        ConnectBounds.SingleContract(appId), budget = null, expiry = expiry, data = ByteArray(20) { data.toByte() },
        disabledAt = disabledAt, level = SecurityLevel.HIGH)

    private fun identity(vararg keys: ConnectKey) = ConnectIdentity(identityId, keys.toList(), time)

    private fun record(id: String = "other", scope: String = "wallet", app: String = "another-app",
                       connection: String = "another-connection", state: String = "pending",
                       confirmed: Boolean = false, stored: ConnectKey = key()) = JSONObject()
        .put("id", id).put("scope", scope).put("app", app).put("connection", connection).put("state", state)
        .put("permanentRevocationConfirmed", confirmed)
        .put("keys", JSONArray(listOf(stored.toRecordJson())))

    private fun requireSettled(records: List<JSONObject>, current: ConnectIdentity = identity()) = runBlocking {
        coEvery { config.getGrants() } returns records
        session.requireOtherRegistrationsSettled("wallet", "current", current, time)
    }

    @Test fun `pending registration for another app blocks new IDs`() {
        val saved = record()
        assertThrows(IllegalStateException::class.java) { requireSettled(listOf(saved)) }
        assertEquals("pending", saved.getString("state"))
        coVerify(exactly = 0) { config.saveGrant(any()) }
    }

    @Test fun `same app with another or absent connection ID also blocks`() {
        for (connection in listOf("another-connection", "")) {
            assertThrows(IllegalStateException::class.java) {
                requireSettled(listOf(record(app = "current-app", connection = connection)))
            }
        }
    }

    @Test fun `only current recovery and other wallet scopes are excluded`() {
        requireSettled(listOf(record(id = "current"), record(scope = "another-wallet")))
        assertThrows(IllegalStateException::class.java) {
            requireSettled(listOf(record(id = "current"), record(id = "another-pending-request")))
        }
    }

    @Test fun `unsubmitted prepared and permanently revoked records do not block`() {
        requireSettled(listOf(record(state = "prepared"), record(state = "disabled", confirmed = true)))
    }

    @Test fun `partial or unconfirmed revocation cannot settle a missing registration`() {
        for (state in listOf("pending", "confirmed", "active", "partialRevocation", "disabled")) {
            assertThrows(IllegalStateException::class.java) { requireSettled(listOf(record(state = state))) }
        }
    }

    @Test fun `proved present disabled expired or conflicting keys settle old registrations`() {
        for (current in listOf(key(), key(disabledAt = time), key(expiry = time - 1), key(data = 2))) {
            requireSettled(listOf(record()), identity(current))
        }
    }

    @Test fun `expiry cannot settle an absent submitted key`() {
        assertThrows(IllegalStateException::class.java) {
            requireSettled(listOf(record(stored = key(expiry = time - 1))))
        }
    }

    @Test fun `storage failure blocks rather than treating records as empty`() {
        coEvery { config.getGrants() } throws IllegalStateException("Storage unavailable")
        val error = assertThrows(IllegalStateException::class.java) {
            runBlocking { session.requireOtherRegistrationsSettled("wallet", "current", identity(), time) }
        }
        assertEquals("Storage unavailable", error.message)
    }

    @Test fun `approval checks other pending grants before derivation and saving a new record`() {
        val fixture = SessionFixture(FakeConnectPlatform(identityId = identityId, blockTime = time))
        val grant = AuthBinding(0, 2, appId, null, time + 86_400_000)
        val parsed = AppConnectRequest(byteArrayOf(2, 3), null, listOf(grant), emptyList(), null, false, time, null)
        val request = DashKeyRequest(ByteArray(33) { 2 }, appId, "App", DashConnectNetwork.TESTNET, parsed)
        fixture.platform.contractId(appId, identityId)
        val scope = fixture.scope()
        val plan = AppConnectPlan(Base58.encode(KeyExchangeCrypto.hash256(parsed.bytes)), scope,
            Base58.encode(identityId), listOf(grant), "Consent", blockTime = time).withRequestedLimits()
        fixture.grants += record(scope = scope)
        val error = assertThrows(IllegalStateException::class.java) {
            runBlocking(ConnectionAuthorization { true }) { fixture.session.approve(request, plan) }
        }
        assertTrue(error.message!!.contains("Registration outcome is still unknown"))
        assertTrue(fixture.saved.isEmpty())
        assertTrue(fixture.platform.handedOut.isEmpty())
    }
}
