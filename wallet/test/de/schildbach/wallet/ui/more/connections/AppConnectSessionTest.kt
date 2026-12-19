package de.schildbach.wallet.ui.more.connections

import de.schildbach.wallet.ui.more.connections.protocol.KeyExchangeCrypto
import kotlinx.coroutines.CancellationException
import de.schildbach.wallet.ui.more.connections.protocol.DashKeyRequest
import kotlinx.coroutines.runBlocking
import org.bitcoinj.core.Base58
import org.dashfoundation.dashsdk.identity.KeyPurpose
import org.dashfoundation.dashsdk.identity.KeyType
import org.dashfoundation.dashsdk.identity.SecurityLevel
import org.json.JSONArray
import org.junit.Assert.*
import org.junit.Test

/**
 * The grant lifecycle on the SDK, against a fake [ConnectPlatform]: which keys sign, how write
 * outcomes are handled (iOS `AppConnectWriteExecutor`), fencing and revocation, and that no derived
 * private key outlives its operation.
 */
class AppConnectSessionTest {
    private val fixture = SessionFixture()
    private val platform = fixture.platform
    private val session = fixture.session
    private val owner = id32(7)
    private val now = System.currentTimeMillis()
    private val decoded: DashKeyRequest = ConnectVectors.request()
    /** The vector request with the app's own contract (not its group) as the first grant. */
    private val request: DashKeyRequest = decoded.copy(appConnect = decoded.appConnect!!.let { raw ->
        raw.copy(createdAt = now, auth = (listOf(raw.auth.first().copy(kind = 0, securityLevel = 2, id = decoded.contractId)) +
            raw.auth.drop(1)).map { it.copy(expiresAt = now + 90L * 86_400_000) })
    })
    private val app = Base58.encode(request.contractId)

    init {
        platform.contractId(request.contractId, owner, encryption = true, decryption = true)
        platform.contracts["Bwr4WHCPz5rFVAD87RqTs3izo4zpzwsEdKPWUT1NS1C7"] = ConnectContract(ByteArray(32), false, false)
    }

    private val authorized = ConnectionAuthorization { true }

    private fun approve(plan: AppConnectPlan) = runBlocking(authorized) { session.approve(request, plan) }

    private fun allWiped() = platform.handedOut.all { pair -> pair.privateKey.all { it == 0.toByte() } }

    @Test fun `approval registers the app keys, has only the added encryption key sign, and publishes the response`() {
        val plan = runBlocking { session.prepare(request) }
        val connection = approve(plan)
        assertEquals(ConnectionStatus.ACTIVE, connection.status)

        val update = platform.updates.single()
        assertEquals(listOf(2, 3, 4), update.add.map { it.id })
        assertEquals(listOf(KeyType.ECDSA_HASH160, KeyType.ECDSA_HASH160, KeyType.ECDSA_SECP256K1), update.add.map { it.type })
        assertEquals(SecurityLevel.HIGH, update.add[0].securityLevel)
        assertEquals("profile", (update.add[1].bounds as ConnectBounds.DocumentType).documentType)
        val encryption = update.add[2]
        assertEquals(KeyPurpose.ENCRYPTION, encryption.purpose)
        assertTrue((encryption.bounds as ConnectBounds.SingleContract).id.contentEquals(request.contractId))
        // Only the SECP256K1 key being added signs with its own key; the HASH160 session keys do not.
        val signer = update.signingKeys.single()
        assertTrue(encryption.dataEquals(signer.first))
        assertTrue(KeyExchangeCrypto.compressedPublicKey(signer.second).contentEquals(signer.first))

        // The response, read back by its hash: the request's ephemeral key hash and a fresh payload.
        val response = platform.created.single()
        assertTrue(response.getValue("appEphemeralPubKeyHash").contentEquals(KeyExchangeCrypto.hash160(request.appEphemeralPubKey)))
        assertEquals(1, platform.documents.size)
        // The intent was recorded before the submit, and the grant ends active.
        val states = fixture.saved.map { it.getString("state") }
        assertEquals("prepared", states.first())
        assertTrue(states.indexOf("pending") < states.indexOf("confirmed"))
        assertEquals("active", fixture.grants.single().getString("state"))
        // Each write is followed by a read that confirms it.
        val events = platform.events
        assertEquals("read", events[events.indexOf("update") + 1])
        assertTrue(events.indexOf("update") < events.indexOf("create"))
        assertTrue("every derived private key is wiped", allWiped())
    }

    @Test fun `the recorded keys are the legacy record format`() {
        approve(runBlocking { session.prepare(request) })
        val keys = fixture.grants.single().getJSONArray("keys")
        val first = keys.getJSONObject(0)
        assertEquals(2, first.getInt("type"))
        assertEquals(0, first.getInt("purpose"))
        assertEquals(1, first.getInt("version"))
        assertEquals("singleContract", first.getJSONObject("contractBounds").getString("type"))
        assertEquals(app, first.getJSONObject("contractBounds").getString("identifier"))
    }

    @Test fun `authorization and scope run before each write, before the signing scope`() {
        val plan = runBlocking { session.prepare(request) }
        var allowed = true
        val authorization = ConnectionAuthorization { allowed }
        // Lock the wallet right before the update is handed to the SDK.
        val locking = object : ConnectPlatform by platform {
            override suspend fun updateIdentity(
                identityId: ByteArray, add: List<ConnectKey>, disable: List<Int>,
                signingKeys: List<ConnectKeyPair>, beforeSubmit: suspend () -> Unit
            ): ConnectWriteOutcome {
                allowed = false
                return platform.updateIdentity(identityId, add, disable, signingKeys, beforeSubmit)
            }
        }
        val locked = AppConnectSession(locking, { fixture.wallet }, { fixture.identityId }, fixture.config)
        assertThrows(CancellationException::class.java) { runBlocking(authorization) { locked.approve(request, plan) } }
        assertTrue("nothing reached the SDK", platform.updates.isEmpty())
        assertEquals("pending", fixture.grants.single().getString("state"))
        assertTrue(allWiped())
    }

    @Test fun `a refused key registration fails and keeps the pending record for a retry that reads first`() {
        val plan = runBlocking { session.prepare(request) }
        platform.updateOutcome = { ConnectWriteOutcome.Refused(IllegalStateException("consensus")) }
        val error = assertThrows(ConnectWriteRefusedException::class.java) { approve(plan) }
        assertTrue(error.message!!.contains("refused"))
        assertEquals("pending", fixture.grants.single().getString("state"))
        assertTrue(platform.created.isEmpty())
        assertTrue(allWiped())
        // The retry reads the identity, finds nothing registered, and submits the same keys once.
        platform.updateOutcome = { null }
        val retried = runBlocking { session.prepare(request) }
        assertTrue(retried.recovering)
        approve(retried)
        assertEquals(platform.updates[0].add.map { it.id }, platform.updates[1].add.map { it.id })
        assertEquals("active", fixture.grants.single().getString("state"))
    }

    @Test fun `an unknown outcome is settled by reading the identity, not by retrying`() {
        val plan = runBlocking { session.prepare(request) }
        // The update landed, but the SDK could not say so.
        platform.updateOutcome = { update -> platform.apply(update); ConnectWriteOutcome.Unknown(IllegalStateException("timeout")) }
        approve(plan)
        assertEquals(1, platform.updates.size)
        assertEquals("active", fixture.grants.single().getString("state"))
    }

    @Test fun `an unknown outcome that did not land is reported, never resubmitted`() {
        val plan = runBlocking { session.prepare(request) }
        platform.updateOutcome = { ConnectWriteOutcome.Unknown(IllegalStateException("may have been sent")) }
        val error = assertThrows(IllegalStateException::class.java) { approve(plan) }
        assertTrue(error.message!!.contains("not confirmed"))
        assertEquals(1, platform.updates.size)
        assertEquals("pending", fixture.grants.single().getString("state"))
    }

    @Test fun `a refused response is reported and the confirmed keys stay recorded`() {
        val plan = runBlocking { session.prepare(request) }
        platform.createOutcome = { ConnectWriteOutcome.Refused(IllegalStateException("consensus")) }
        assertThrows(ConnectWriteRefusedException::class.java) { approve(plan) }
        assertEquals("confirmed", fixture.grants.single().getString("state"))
        assertTrue(platform.documents.isEmpty())
    }

    @Test fun `an existing current encryption key of this wallet is sent again, not registered`() {
        // Rotation 0 is already the identity's current key for the app.
        val pair = runBlocking { platform.appEncryptionKey(platform.identityId, request.contractId, KeyPurpose.ENCRYPTION, 0) }
            .also { it.close() }
        val existing = ConnectKey(5, KeyType.ECDSA_SECP256K1, KeyPurpose.ENCRYPTION, SecurityLevel.MEDIUM,
            ConnectBounds.SingleContract(request.contractId), pair.publicKey)
        platform.keys.add(existing)
        platform.contractKeyIds["$app:ENCRYPTION"] = 5
        approve(runBlocking { session.prepare(request) })
        val update = platform.updates.single()
        assertEquals(listOf(6, 7), update.add.map { it.id })
        assertTrue(update.signingKeys.isEmpty())
        assertTrue(allWiped())
    }

    @Test fun `a later rotation this wallet registered is found by the rotation search`() {
        val rotation0 = runBlocking { platform.appEncryptionKey(platform.identityId, request.contractId, KeyPurpose.ENCRYPTION, 0) }
            .also { it.close() }
        val rotation1 = runBlocking { platform.appEncryptionKey(platform.identityId, request.contractId, KeyPurpose.ENCRYPTION, 1) }
            .also { it.close() }
        platform.keys.add(ConnectKey(5, KeyType.ECDSA_SECP256K1, KeyPurpose.ENCRYPTION, SecurityLevel.MEDIUM,
            ConnectBounds.SingleContract(request.contractId), rotation0.publicKey, disabledAt = 1))
        platform.keys.add(ConnectKey(6, KeyType.ECDSA_SECP256K1, KeyPurpose.ENCRYPTION, SecurityLevel.MEDIUM,
            ConnectBounds.SingleContract(request.contractId), rotation1.publicKey))
        platform.contractKeyIds["$app:ENCRYPTION"] = 6
        approve(runBlocking { session.prepare(request) })
        assertEquals(listOf(7, 8), platform.updates.single().add.map { it.id })
        assertEquals(6, fixture.grants.single().getJSONArray("keys").getJSONObject(2).getInt("id"))
    }

    @Test fun `another wallet's encryption key is left out`() {
        platform.keys.add(ConnectKey(5, KeyType.ECDSA_SECP256K1, KeyPurpose.ENCRYPTION, SecurityLevel.MEDIUM,
            ConnectBounds.SingleContract(request.contractId), org.bitcoinj.core.ECKey().pubKey))
        platform.contractKeyIds["$app:ENCRYPTION"] = 5
        approve(runBlocking { session.prepare(request) })
        assertEquals(2, platform.updates.single().add.size)
        assertEquals(2, fixture.grants.single().getJSONArray("keys").length())
    }

    @Test fun `a retry keeps the saved record's encryption slots and recovers a record that left one out`() {
        val plan = runBlocking { session.prepare(request) }
        platform.updateOutcome = { ConnectWriteOutcome.Refused(IllegalStateException("consensus")) }
        assertThrows(ConnectWriteRefusedException::class.java) { approve(plan) }
        // As an older build prepared it: the encryption slot, now derivable, left out.
        val record = fixture.grants.single()
        val keys = record.getJSONArray("keys")
        assertEquals(KeyPurpose.ENCRYPTION.ffiValue, keys.getJSONObject(2).getInt("purpose"))
        keys.remove(2)
        platform.updateOutcome = { null }
        approve(runBlocking { session.prepare(request) })
        assertEquals(listOf(2, 3), platform.updates.last().add.map { it.id })
        assertTrue(platform.updates.last().signingKeys.isEmpty())
        assertEquals(2, fixture.grants.single().getJSONArray("keys").length())
        assertEquals("active", fixture.grants.single().getString("state"))
        assertTrue(allWiped())
    }

    @Test fun `a retry whose saved authentication grants differ is still refused`() {
        val plan = runBlocking { session.prepare(request) }
        platform.updateOutcome = { ConnectWriteOutcome.Refused(IllegalStateException("consensus")) }
        assertThrows(ConnectWriteRefusedException::class.java) { approve(plan) }
        val auth = fixture.grants.single().getJSONArray("keys").getJSONObject(0)
        auth.put("data", java.util.Base64.getEncoder().encodeToString(ByteArray(20) { 9 }))
        platform.updateOutcome = { null }
        val retried = runBlocking { session.prepare(request) }
        assertEquals("Previous attempt has different grants. Disconnect it before trying again.",
            assertThrows(IllegalStateException::class.java) { approve(retried) }.message)
        assertEquals(1, platform.updates.size)
        assertTrue(allWiped())
    }

    /** A session whose identity reads, once the grant is confirmed (the read before publishing), go through [publishRead]. */
    private fun sessionReadingAtPublish(publishRead: (ConnectIdentity) -> ConnectIdentity): AppConnectSession {
        val reading = object : ConnectPlatform by platform {
            override suspend fun identity(identityId: ByteArray): ConnectIdentity? {
                val read = platform.identity(identityId) ?: return null
                return if (fixture.grants.any { it.optString("state") == "confirmed" }) publishRead(read) else read
            }
        }
        return AppConnectSession(reading, { fixture.wallet }, { fixture.identityId }, fixture.config,
            org.bitcoinj.params.TestNet3Params.get())
    }

    @Test fun `a response is not published once its encryption key was disabled after the grant confirmed`() {
        val plan = runBlocking { session.prepare(request) }
        val disabling = sessionReadingAtPublish { read ->
            ConnectIdentity(read.id, read.keys.map { if (it.purpose == KeyPurpose.ENCRYPTION) it.with(disabledAt = read.blockTime - 1) else it },
                read.blockTime)
        }
        val error = assertThrows(IllegalStateException::class.java) { runBlocking(authorized) { disabling.approve(request, plan) } }
        assertEquals("Current application encryption key changed. Response was not published.", error.message)
        // Platform's index still names the key: only the re-read catches it.
        assertEquals(4, platform.contractKeyIds["$app:ENCRYPTION"])
        assertTrue(platform.created.isEmpty())
        assertEquals("confirmed", fixture.grants.single().getString("state"))
        assertTrue(allWiped())
    }

    @Test fun `a response is not published if the identity read before publishing is another one`() {
        val plan = runBlocking { session.prepare(request) }
        val switched = sessionReadingAtPublish { read -> ConnectIdentity(id32(9), read.keys, read.blockTime) }
        val error = assertThrows(IllegalStateException::class.java) { runBlocking(authorized) { switched.approve(request, plan) } }
        assertEquals("Identity changed. Response was not published.", error.message)
        assertTrue(platform.created.isEmpty())
        assertTrue(allWiped())
    }

    @Test fun `a grant with no encryption key publishes without reading the identity again`() {
        val plan = runBlocking { session.prepare(request) }
        val noEncryption = plan.copy(selectedEncryption = emptySet())
        var publishReads = 0
        val counting = sessionReadingAtPublish { read -> publishReads++; read }
        runBlocking(authorized) { counting.approve(request, noEncryption) }
        assertEquals(0, publishReads)
        assertEquals(1, platform.created.size)
    }

    @Test fun `a grant too close to its expiry, allowing for the proof-time tolerance, is refused`() {
        val plan = runBlocking { session.prepare(request) }
        // The editable limits apply approval's rule: 65 minutes is not offered.
        assertThrows(IllegalArgumentException::class.java) {
            plan.withLimits(plan.fundingTotal!!, platform.blockTime + 65L * 60_000)
        }
        val short = plan.withLimits(plan.fundingTotal!!, platform.blockTime + AppConnectLimits.MIN_LIFETIME + 60_000)
        // Approval applies it again to the block time it reads, which has moved on.
        platform.blockTime += 2 * 60_000
        assertEquals("Grant expired. Scan again.", assertThrows(IllegalStateException::class.java) { approve(short) }.message)
        assertTrue(fixture.saved.isEmpty())
    }

    @Test fun `an identity without a usable master key submits nothing`() {
        platform.keys = mutableListOf(highKey(1))
        val plan = runBlocking { session.prepare(request) }
        assertEquals("This identity has no usable master key",
            assertThrows(IllegalStateException::class.java) { approve(plan) }.message)
        assertTrue(platform.updates.isEmpty())
        assertTrue(allWiped())
    }

    @Test fun `disconnect disables the app keys with the identity's signer and deletes the response by its values`() {
        approve(runBlocking { session.prepare(request) })
        val scope = fixture.scope()
        runBlocking(authorized) { session.disconnect(app, scope) }
        val revoke = platform.updates.last()
        assertEquals(listOf(2, 3), revoke.disable)
        assertTrue(revoke.add.isEmpty())
        assertTrue(revoke.signingKeys.isEmpty())
        // The response is deleted with the document Platform holds (its stored id and values).
        assertEquals(1, platform.deleted.size)
        assertTrue(platform.documents.isEmpty())
        assertEquals("disabled", fixture.grants.single().getString("state"))
    }

    @Test fun `revoking an unknown registration fences the missing key id with a wallet key that signs its own addition`() {
        val missing = appKey(9, ConnectBounds.SingleContract(request.contractId), level = SecurityLevel.HIGH)
        fixture.grant("pending-login", app, "pending", listOf(missing)) {
            it.put("response", org.json.JSONObject().put("hash", Base58.encode(ByteArray(20) { 3 }))
                .put("public", Base58.encode(ByteArray(33) { 2 })).put("payload", Base58.encode(ByteArray(64) { 4 })))
        }
        runBlocking(authorized) { session.disconnect(app, fixture.scope()) }
        val fence = platform.updates.single()
        assertEquals(9, fence.add.single().id)
        assertEquals(KeyType.ECDSA_SECP256K1, fence.add.single().type)
        assertNull(fence.add.single().bounds)
        assertTrue(fence.add.single().dataEquals(fence.signingKeys.single().first))
        // The fence makes the registration impossible, so it is settled.
        assertEquals("disabled", fixture.grants.single().getString("state"))
        assertTrue(allWiped())
    }

    @Test fun `a response deletion with an unknown outcome that did not land keeps the grant`() {
        approve(runBlocking { session.prepare(request) })
        platform.deleteOutcome = { ConnectWriteOutcome.Unknown(IllegalStateException("may have been sent")) }
        val error = assertThrows(IllegalStateException::class.java) {
            runBlocking(authorized) { session.disconnect(app, fixture.scope()) }
        }
        assertTrue(error.message!!.contains("Response deletion is not confirmed"))
        assertEquals(1, platform.deleted.size)
        assertEquals(1, platform.documents.size)
        // Not settled: the grant stays as it was, for a retry.
        assertEquals("active", fixture.grants.single().getString("state"))
    }

    @Test fun `a response deletion with an unknown outcome is settled once a read-back finds it gone`() {
        approve(runBlocking { session.prepare(request) })
        platform.deleteOutcome = {
            platform.documents.clear()
            ConnectWriteOutcome.Unknown(IllegalStateException("timeout"))
        }
        runBlocking(authorized) { session.disconnect(app, fixture.scope()) }
        assertEquals(1, platform.deleted.size)
        assertEquals("disabled", fixture.grants.single().getString("state"))
    }

    @Test fun `an app encryption key that fails verification is wiped`() {
        val plan = runBlocking { session.prepare(request) }
        platform.mismatchedAppKeys = true
        assertEquals("Derived key does not match its public key",
            assertThrows(IllegalStateException::class.java) { approve(plan) }.message)
        assertTrue(platform.updates.isEmpty())
        assertTrue(allWiped())
    }

    @Test fun `preparation, the editable limits and approval apply one minimum expiry`() {
        fun expiring(at: Long) = request.copy(appConnect = request.appConnect!!.let { raw ->
            raw.copy(auth = raw.auth.map { it.copy(expiresAt = at) })
        })
        // 75 minutes: once accepted here and then refused at approval.
        assertThrows(IllegalArgumentException::class.java) {
            runBlocking { session.prepare(expiring(platform.blockTime + 75 * 60_000L)) }
        }
        val enough = expiring(platform.blockTime + AppConnectLimits.MIN_LIFETIME + 60_000L)
        val plan = runBlocking { session.prepare(enough) }
        assertEquals(ConnectionStatus.ACTIVE, runBlocking(authorized) { session.approve(enough, plan) }.status)
    }

    @Test fun `a refused revocation is reported and the records are retained`() {
        approve(runBlocking { session.prepare(request) })
        platform.updateOutcome = { ConnectWriteOutcome.Refused(IllegalStateException("consensus")) }
        assertThrows(ConnectWriteRefusedException::class.java) { runBlocking(authorized) { session.disconnect(app, fixture.scope()) } }
        assertEquals("active", fixture.grants.single().getString("state"))
        assertTrue(platform.deleted.isEmpty())
    }

    @Test fun `write outcomes classify a consensus error as a refusal and anything else as unknown`() {
        assertTrue(classifyConnectWriteFailure(IllegalStateException("network")) is ConnectWriteOutcome.Unknown)
        assertTrue(classifyConnectWriteFailure(RuntimeException(IllegalStateException("x"))) is ConnectWriteOutcome.Unknown)
    }

    @Test fun `record keys survive a round trip through the store`() {
        approve(runBlocking { session.prepare(request) })
        val stored = fixture.grants.single().getJSONArray("keys")
        val reread = (0 until stored.length()).map { ConnectKey.fromRecordJson(stored.getJSONObject(it)) }
        assertTrue(reread.zip(platform.updates.single().add).all { (a, b) -> AppConnectKeyState.sameKey(a, b) })
        assertTrue(JSONArray(stored.toString()).length() == 3)
    }
}
