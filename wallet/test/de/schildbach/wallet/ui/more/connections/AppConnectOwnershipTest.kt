package de.schildbach.wallet.ui.more.connections

import de.schildbach.wallet.ui.more.connections.protocol.DashConnectUriException
import de.schildbach.wallet.ui.more.connections.protocol.DashKeyRequest
import kotlinx.coroutines.runBlocking
import org.bitcoinj.core.Base58
import org.dashfoundation.dashsdk.identity.SecurityLevel
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

/** Preparation: who owns what the app asks for, its limits, and the contract-group consent (iOS model). */
class AppConnectOwnershipTest {
    private val fixture = SessionFixture()
    private val platform = fixture.platform
    private val session = fixture.session
    private val owner = id32(7)
    private val admin = id32(8)
    private val now = System.currentTimeMillis()
    private val decoded: DashKeyRequest = ConnectVectors.request()
    private val groupRequest: DashKeyRequest = decoded.copy(appConnect = decoded.appConnect!!.let { raw ->
        raw.copy(createdAt = now, auth = raw.auth.map { it.copy(expiresAt = now + 90L * 86_400_000) })
    })
    private val groupId = groupRequest.appConnect!!.auth.first().id
    /** The app's own contract instead of its group as the first grant. */
    private val request: DashKeyRequest = groupRequest.copy(appConnect = groupRequest.appConnect!!.let { raw ->
        raw.copy(auth = listOf(raw.auth.first().copy(kind = 0, securityLevel = 2, id = groupRequest.contractId)) + raw.auth.drop(1))
    })
    private fun group(owner: ByteArray = this.owner, admins: List<ByteArray> = listOf(admin)) = ConnectGroup(groupId, owner, admins)

    init {
        platform.contractId(request.contractId, owner, encryption = true, decryption = true)
        // DashPay is a system contract: its profile document type is the one exception to ownership.
        platform.contracts["Bwr4WHCPz5rFVAD87RqTs3izo4zpzwsEdKPWUT1NS1C7"] = ConnectContract(ByteArray(32), false, false)
        platform.groups[Base58.encode(groupId)] = group()
    }

    @Test fun `owned contract plus exact DashPay profile exception prepare successfully`() = runBlocking {
        val plan = session.prepare(request)
        assertEquals(2, plan.grants.size)
        assertEquals("profile", plan.grants[1].documentType)
        assertEquals(Base58.encode(platform.identityId), plan.identityId)
        assertEquals(platform.blockTime, plan.blockTime)
        plan.requireMatches(request)
        assertTrue(Base58.encode(request.contractId) in platform.contractReads)
    }

    @Test fun `preparation reads nothing but Platform state and writes nothing`() = runBlocking {
        session.prepare(request)
        assertTrue(fixture.saved.isEmpty())
        assertTrue(platform.updates.isEmpty())
        assertTrue(platform.handedOut.isEmpty())
    }

    @Test fun `a version the network did not confirm or below 14 cannot prepare`() {
        platform.protocolVersion = null
        assertEquals(ConnectAvailability.VERSION_UNKNOWN_ERROR,
            assertThrows(IllegalStateException::class.java) { runBlocking { session.prepare(request) } }.message)
        platform.protocolVersion = 13
        assertEquals(ConnectAvailability.VERSION_TOO_OLD_ERROR,
            assertThrows(IllegalStateException::class.java) { runBlocking { session.prepare(request) } }.message)
    }

    @Test fun `an identity Platform proves absent cannot prepare`() {
        platform.identityFound = false
        assertEquals("Identity not found",
            assertThrows(IllegalStateException::class.java) { runBlocking { session.prepare(request) } }.message)
    }

    @Test fun `restart restores omitted grant selection before enforcing expiry`() = runBlocking {
        val start = platform.blockTime
        val raw = request.requireAppConnect()
        val bounded = request.copy(appConnect = raw.copy(auth = listOf(
            raw.auth[0].copy(expiresAt = start + 90L * 86_400_000),
            raw.auth[1].copy(expiresAt = start + 65L * 60_000))))
        val prepared = session.prepare(bounded).copy(selectedAuth = setOf(0), selectedEncryption = emptySet())
        val approved = prepared.grants.first().copy(totalBudget = java.math.BigInteger.ONE, expiresAt = start + 86_400_000)
        val key = savedKey(4, approved.id, approved.expiresAt!!)
        val record = JSONObject().put("id", "${prepared.scope}:${prepared.requestHash}").put("scope", prepared.scope)
            .put("keys", JSONArray().put(key.toRecordJson()))
            .put("authIndices", JSONArray(listOf(0))).put("encIndices", JSONArray())
        fixture.grants += record
        platform.blockTime = start + 6L * 60_000
        for (state in listOf("prepared", "pending", "confirmed", "active")) {
            fixture.grants.single().put("state", state)
            val restarted = session.prepare(bounded)
            assertTrue(restarted.recovering)
            assertEquals(setOf(0), restarted.selectedAuth)
            assertEquals(approved.totalBudget, restarted.grants[0].totalBudget)
            assertEquals(approved.expiresAt, restarted.grants[0].expiresAt)
            restarted.requireMatches(bounded)
        }
        fixture.grants.single().put("authIndices", JSONArray(listOf(0, 1)))
        val mismatch = assertThrows(IllegalStateException::class.java) { runBlocking { session.prepare(bounded) } }
        assertEquals("Stored grant does not match request", mismatch.message)
        // A restored second grant is held to its own approved expiry, here as short as the QR's.
        fixture.grants.single().put("keys", JSONArray().put(key.toRecordJson())
            .put(savedKey(5, approved.id, start + 65L * 60_000).toRecordJson()))
        val short = assertThrows(IllegalArgumentException::class.java) { runBlocking { session.prepare(bounded) } }
        assertEquals("Requested grant expires too soon", short.message)
        fixture.grants.clear()
        assertThrows(IllegalArgumentException::class.java) { runBlocking { session.prepare(bounded) } }
        assertTrue(fixture.saved.isEmpty())
    }

    private fun savedKey(id: Int, bound: ByteArray, expiresAt: Long) = appKey(id, ConnectBounds.SingleContract(bound),
        budget = 1, expiry = expiresAt, data = ByteArray(20), level = SecurityLevel.HIGH)

    @Test fun `legacy payloads fail before any identity read`() {
        val legacy = request.copy(appConnect = null)
        val plan = AppConnectPlan("hash", "scope", "identity", request.requireAppConnect().auth, "Consent")
        assertThrows(DashConnectUriException::class.java) { runBlocking { session.prepare(legacy) } }
        for (recovering in listOf(false, true)) {
            assertThrows(DashConnectUriException::class.java) {
                runBlocking(ConnectionAuthorization { true }) { session.approve(legacy, plan.copy(recovering = recovering)) }
            }
        }
        assertThrows(DashConnectUriException::class.java) { plan.requireMatches(legacy) }
        assertEquals(0, platform.identityReads)
        assertTrue(platform.handedOut.isEmpty())
        assertTrue(fixture.saved.isEmpty())
    }

    @Test fun `a group with admins prepares as administered and records its owner and admins only`() = runBlocking {
        val plan = session.prepare(groupRequest)
        val id = Base58.encode(groupId)
        assertTrue(plan.administeredGroupSelected)
        val description = plan.choices().first().description
        for (text in listOf(Base58.encode(owner), Base58.encode(admin), "contracts added later")) {
            assertTrue(description, description.contains(text))
        }
        plan.requireGroupScopes(mapOf(id to group()))
        val recorded = plan.groupScopesJson().getJSONObject(id)
        assertEquals(Base58.encode(owner), recorded.getString("ownerId"))
        assertEquals(Base58.encode(admin), recorded.getJSONArray("adminIds").getString(0))
        assertEquals(1, recorded.getJSONArray("adminIds").length())
    }

    @Test fun `a group without admins is not administered`() = runBlocking {
        platform.groups[Base58.encode(groupId)] = group(admins = emptyList())
        assertFalse(session.prepare(groupRequest).administeredGroupSelected)
    }

    @Test fun `changed group owner or admins block approval and retry before any key is derived or saved`() = runBlocking {
        val plan = session.prepare(groupRequest)
        for (changed in listOf(group(admins = emptyList()), group(admins = listOf(admin, id32(9))))) {
            platform.groups[Base58.encode(groupId)] = changed
            for (recovering in listOf(false, true)) {
                assertThrows(GroupScopeChangedException::class.java) {
                    runBlocking(ConnectionAuthorization { true }) { session.approve(groupRequest, plan.copy(recovering = recovering)) }
                }
            }
        }
        assertTrue(platform.handedOut.isEmpty())
        assertTrue(fixture.saved.isEmpty())
    }

    @Test fun `restart preparation compares the persisted approval across all recovery states`() = runBlocking {
        val prepared = session.prepare(groupRequest).copy(selectedEncryption = emptySet())
        val old = prepared.copy(groupScopes = mapOf(Base58.encode(groupId) to group(admins = emptyList())))
        val keys = prepared.grants.mapIndexed { index, grant ->
            val bounds = if (grant.kind == 2) ConnectBounds.ContractGroup(grant.id)
                else ConnectBounds.DocumentType(grant.id, grant.documentType!!)
            appKey(index + 4, bounds, budget = grant.totalBudget?.toLong(), expiry = grant.expiresAt,
                data = ByteArray(20) { index.toByte() },
                level = if (grant.securityLevel == 1) SecurityLevel.CRITICAL else SecurityLevel.HIGH).toRecordJson()
        }
        val record = JSONObject().put("id", "${prepared.scope}:${prepared.requestHash}").put("scope", prepared.scope)
            .put("keys", JSONArray(keys)).put("authIndices", JSONArray(prepared.selectedAuth.sorted()))
            .put("encIndices", JSONArray()).put("groupScopes", old.groupScopesJson())
        fixture.grants += record
        for (state in listOf("prepared", "pending", "confirmed", "active")) {
            fixture.grants.single().put("state", state)
            val restarted = session.prepare(groupRequest)
            assertTrue(state, restarted.recovering)
            assertTrue(state, restarted.requiresGroupReapproval)
            assertFalse(state, restarted.groupScopeChangeApproved)
            assertEquals(prepared.grants.map { it.totalBudget }, restarted.grants.map { it.totalBudget })
            assertThrows(IllegalStateException::class.java) {
                runBlocking(ConnectionAuthorization { true }) { session.approve(groupRequest, restarted) }
            }
        }
        fixture.grants.single().remove("groupScopes")
        assertTrue(session.prepare(groupRequest).requiresGroupReapproval)
        fixture.grants.single().put("groupScopes", prepared.groupScopesJson())
        assertFalse(session.prepare(groupRequest).requiresGroupReapproval)
        assertTrue(platform.handedOut.isEmpty())
        assertTrue(fixture.saved.isEmpty())
    }

    @Test fun `missing foreign or unreadable groups fail closed`() {
        platform.groups.clear()
        assertThrows(IllegalStateException::class.java) { runBlocking { session.prepare(groupRequest) } }
        platform.groups[Base58.encode(groupId)] = group(owner = admin)
        assertThrows(IllegalStateException::class.java) { runBlocking { session.prepare(groupRequest) } }
        platform.groupError = IllegalStateException("Invalid proof")
        assertThrows(IllegalStateException::class.java) { runBlocking { session.prepare(groupRequest) } }
        assertTrue(fixture.saved.isEmpty())
    }

    @Test fun `optional unselected group changes do not alter selected consent`() = runBlocking {
        val raw = request.appConnect!!
        val optionalGroup = groupRequest.appConnect!!.auth.first()
        val plan = session.prepare(request.copy(appConnect = raw.copy(auth = raw.auth + optionalGroup)))
        plan.copy(selectedAuth = setOf(0)).requireGroupScopes(emptyMap())
        assertThrows(GroupScopeChangedException::class.java) { plan.requireGroupScopes(emptyMap()) }
        Unit
    }

    @Test fun `foreign single contract ownership is still rejected`() {
        val raw = request.appConnect!!
        val foreign = raw.auth.first().copy(id = id32(3))
        platform.contractId(id32(3), admin)
        assertThrows(IllegalStateException::class.java) {
            runBlocking { session.prepare(request.copy(appConnect = raw.copy(auth = listOf(foreign) + raw.auth.drop(1)))) }
        }
    }

    @Test fun `DashPay exception does not permit contact requests or whole contract`() {
        val raw = request.appConnect!!
        val changed = raw.auth[1].copy(documentType = "contactRequest")
        assertThrows(IllegalStateException::class.java) {
            runBlocking { session.prepare(request.copy(appConnect = raw.copy(auth = listOf(raw.auth[0], changed)))) }
        }
        assertThrows(IllegalStateException::class.java) {
            runBlocking { session.prepare(request.copy(appConnect = raw.copy(auth = listOf(raw.auth[0], changed.copy(kind = 0, documentType = null))))) }
        }
    }

    @Test fun `encryption opt in and app binding are mandatory`() {
        platform.contractId(request.contractId, owner, encryption = false, decryption = true)
        assertThrows(IllegalStateException::class.java) { runBlocking { session.prepare(request) } }
        platform.contractId(request.contractId, owner, encryption = true, decryption = true)
        val raw = request.appConnect!!
        assertThrows(IllegalStateException::class.java) {
            runBlocking { session.prepare(request.copy(appConnect = raw.copy(encryption = listOf(raw.encryption[0].copy(contractId = ByteArray(32)))))) }
        }
    }

    @Test fun `system apps and different identity hints are rejected`() {
        assertThrows(IllegalStateException::class.java) {
            runBlocking { session.prepare(request.copy(contractId = Base58.decode(AppConnectSession.RESPONSE_CONTRACT))) }
        }
        // A contract owned by the all-zero identity is a system contract too.
        platform.contractId(request.contractId, ByteArray(32), encryption = true)
        assertThrows(IllegalStateException::class.java) { runBlocking { session.prepare(request) } }
        platform.contractId(request.contractId, owner, encryption = true, decryption = true)
        val mismatch = assertThrows(AppConnectIdentityMismatch::class.java) {
            runBlocking { session.prepare(request.copy(appConnect = request.appConnect!!.copy(identityHint = ByteArray(32)))) }
        }
        assertEquals(Base58.encode(ByteArray(32)), mismatch.requestedIdentityId)
        assertEquals(Base58.encode(platform.identityId), mismatch.walletIdentityId)
    }

    @Test fun `consent cannot remove limits exceed the wallet maximums or broaden bounds`() = runBlocking {
        val plan = session.prepare(request)
        val primary = plan.grants.first()
        for (bad in listOf(primary.copy(totalBudget = null), primary.copy(totalBudget = AppConnectLimits.MAX_BUDGET + java.math.BigInteger.ONE),
            primary.copy(expiresAt = null), primary.copy(expiresAt = plan.blockTime + AppConnectLimits.MAX_LIFETIME + 1),
            primary.copy(kind = 1, documentType = "profile"))) {
            assertThrows(IllegalArgumentException::class.java) {
                plan.copy(grants = listOf(bad) + plan.grants.drop(1)).requireMatches(request)
            }
        }
    }

    @Test fun `stale wallet scope cannot revoke or inspect a new wallet`() {
        assertThrows(IllegalStateException::class.java) { runBlocking { session.disconnect("app", "previous-wallet-scope") } }
        assertThrows(IllegalStateException::class.java) { runBlocking { session.details("app", "previous-wallet-scope") } }
        assertEquals(0, platform.identityReads)
    }
}
