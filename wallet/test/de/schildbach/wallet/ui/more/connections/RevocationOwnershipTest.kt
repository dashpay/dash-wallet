package de.schildbach.wallet.ui.more.connections

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.bitcoinj.core.Base58
import org.junit.Assert.*
import org.junit.Test

class RevocationOwnershipTest {
    private val appId = id32(9)
    private val app = Base58.encode(appId)
    private val target = id32(11)
    private val owner = id32(13)
    private val fixture = SessionFixture()
    private val platform = fixture.platform
    private val session = fixture.session

    private fun setup(group: Boolean = false, expired: Boolean = false): ConnectIdentity {
        val key = appKey(7, if (group) ConnectBounds.ContractGroup(target) else ConnectBounds.SingleContract(target),
            budget = null, expiry = if (expired) 99 else null, data = ByteArray(20), level = org.dashfoundation.dashsdk.identity.SecurityLevel.HIGH)
        val recorded = appKey(8, ConnectBounds.SingleContract(appId), budget = 1000, expiry = 200, data = ByteArray(20) { 8 },
            level = org.dashfoundation.dashsdk.identity.SecurityLevel.HIGH)
        platform.keys = mutableListOf(masterKey(), key, recorded)
        platform.blockTime = 100
        platform.contractId(appId, owner)
        fixture.grant("recorded", app, "partialRevocation", listOf(recorded))
        fixture.saved.clear()
        return ConnectIdentity(platform.identityId, platform.keys.toList(), 100)
    }

    @Test fun `absent sibling ownership cannot establish complete revocation`() {
        val identity = setup()
        assertThrows(IllegalStateException::class.java) { runBlocking { session.unrecordedAppKeys(identity, app, session.scope()) } }
        val details = runBlocking { session.details(app, session.scope()) }
        assertTrue(details.contains("Key 8:"))
        assertTrue(details.contains("ownership checks are unavailable"))
        assertTrue(fixture.saved.isEmpty())
    }

    @Test fun `failed sibling proof cannot establish complete revocation`() {
        val identity = setup()
        platform.contractAnswer = { if (it.contentEquals(target)) throw IllegalStateException("invalid proof") else platform.contracts[Base58.encode(it)] }
        val error = assertThrows(IllegalStateException::class.java) { runBlocking { session.unrecordedAppKeys(identity, app, session.scope()) } }
        assertEquals("invalid proof", error.message)
        val details = runBlocking { session.details(app, session.scope()) }
        assertTrue(details.contains("Revoke access is still available"))
        assertTrue(details.contains("Complete revocation cannot be verified"))
        assertTrue(fixture.saved.isEmpty())
    }

    @Test fun `missing or unreadable group fails closed`() {
        val identity = setup(group = true)
        assertThrows(IllegalStateException::class.java) { runBlocking { session.unrecordedAppKeys(identity, app, session.scope()) } }
        assertTrue(runBlocking { session.details(app, session.scope()) }.contains("ownership checks are unavailable"))
        platform.groupError = IllegalStateException("proof failed")
        assertThrows(IllegalStateException::class.java) { runBlocking { session.unrecordedAppKeys(identity, app, session.scope()) } }
    }

    @Test fun `a group owned by the app owner counts as the app's, admins or not`() = runBlocking {
        val identity = setup(group = true)
        platform.groups[Base58.encode(target)] = ConnectGroup(target, owner, listOf(id32(20)))
        assertEquals(listOf(7), session.unrecordedAppKeys(identity, app, session.scope()))
    }

    @Test fun `proved same owner reports the surviving key`() = runBlocking {
        setup()
        platform.contractId(target, owner)
        assertTrue(session.details(app, session.scope()).contains("Other enabled application keys: 7"))
    }

    @Test fun `expired surviving keys are included in supplementary ownership checks`() = runBlocking {
        setup(expired = true)
        platform.contractId(target, owner)
        assertTrue(session.details(app, session.scope()).contains("Other enabled application keys: 7"))
    }

    @Test fun `missing app contract leaves details and revoke available`() = runBlocking {
        setup()
        platform.contracts.clear()
        assertTrue(session.details(app, session.scope()).contains("Revoke access is still available"))
    }

    @Test fun `ownership cancellation is never converted to a warning`() {
        setup()
        platform.contractAnswer = { if (it.contentEquals(target)) throw CancellationException("cancelled") else platform.contracts[Base58.encode(it)] }
        assertThrows(CancellationException::class.java) { runBlocking { session.details(app, session.scope()) } }
    }

    @Test fun `optional budget read failure cannot hide details`() = runBlocking {
        setup()
        platform.budgetError = IllegalStateException("budget unavailable")
        val details = session.details(app, session.scope())
        assertTrue(details.contains("Remaining budget unavailable"))
        assertTrue(details.contains("Revoke access is still available"))
    }

    @Test fun `budget cancellation is never converted to missing budget`() {
        setup()
        platform.budgetError = CancellationException("cancelled")
        assertThrows(CancellationException::class.java) { runBlocking { session.details(app, session.scope()) } }
    }

    @Test fun `supplementary failure cannot hide a wallet scope change`() {
        setup()
        val scope = session.scope()
        platform.contractAnswer = {
            if (it.contentEquals(target)) {
                fixture.watchingKey = ByteArray(33) { 2 }
                error("unavailable")
            } else platform.contracts[Base58.encode(it)]
        }
        val error = assertThrows(IllegalStateException::class.java) { runBlocking { session.details(app, scope) } }
        assertTrue(error.message!!.contains("Wallet, identity or network changed"))
    }
}
