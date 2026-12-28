package de.schildbach.wallet.ui.more.connections

import kotlinx.coroutines.runBlocking
import org.bitcoinj.core.Base58
import org.dashfoundation.dashsdk.identity.KeyPurpose
import org.dashfoundation.dashsdk.identity.KeyType
import org.dashfoundation.dashsdk.identity.SecurityLevel
import org.junit.Assert.*
import org.junit.Test
import java.math.BigInteger

class SharedProfileKeysTest {
    private val dashPay = Base58.decode("Bwr4WHCPz5rFVAD87RqTs3izo4zpzwsEdKPWUT1NS1C7")
    private val appId = id32(9)
    private val app = Base58.encode(appId)
    private val fixture = SessionFixture()
    private val platform = fixture.platform
    private val session = fixture.session

    private fun auth(id: Int, bounds: ConnectBounds, disabledAt: Long? = null, budget: Long? = null, expiry: Long? = null) =
        ConnectKey(id, KeyType.ECDSA_HASH160, KeyPurpose.AUTHENTICATION, SecurityLevel.HIGH, bounds, ByteArray(20) { id.toByte() },
            disabledAt = disabledAt, totalBudget = budget?.let { BigInteger.valueOf(it) }, expiresAt = expiry)

    private val unlinked = auth(20, ConnectBounds.DocumentType(dashPay, "profile"))
    private val disabled = auth(21, ConnectBounds.DocumentType(dashPay, "profile"), disabledAt = 50)
    private val inFlight = auth(22, ConnectBounds.DocumentType(dashPay, "profile"))
    private val otherDocument = auth(23, ConnectBounds.DocumentType(dashPay, "contactRequest"))
    private val appKey = auth(24, ConnectBounds.SingleContract(appId))

    private fun setup() {
        platform.keys = mutableListOf(masterKey(), unlinked, disabled, inFlight, otherDocument, appKey)
        // An approval still in flight records its keys before registering them.
        fixture.grant("pending", app, "prepared", listOf(inFlight))
    }

    @Test fun `only enabled DashPay profile keys without a record are listed`() = runBlocking {
        setup()
        assertEquals(listOf(20), session.sharedProfileKeys(session.scope()))
    }

    @Test fun `revoke submits nothing when no shown key is still unlinked`() = runBlocking(ConnectionAuthorization { true }) {
        setup()
        // Key 22 became recorded by an approval after the warning appeared; 99 was never shown as unlinked.
        session.revokeSharedProfileKeys(listOf(22, 99), session.scope())
        assertEquals(1, platform.identityReads)
        assertTrue(platform.updates.isEmpty())
    }

    @Test fun `revoke disables a still unlinked key with the identity's own signer`() = runBlocking(ConnectionAuthorization { true }) {
        setup()
        session.revokeSharedProfileKeys(listOf(20), session.scope())
        val update = platform.updates.single()
        assertEquals(listOf(20), update.disable)
        assertTrue(update.add.isEmpty())
        assertTrue(update.signingKeys.isEmpty())
        assertNotNull(platform.keys.single { it.id == 20 }.disabledAt)
    }

    @Test fun `a disconnected connection that kept its encryption key still shows what the app could do`() = runBlocking {
        val revoked = auth(40, ConnectBounds.SingleContract(appId), disabledAt = 60, budget = 50_000_000_000, expiry = 5_000L)
        // A disconnect keeps the shared encryption key enabled.
        val encryption = ConnectKey(41, KeyType.ECDSA_SECP256K1, KeyPurpose.ENCRYPTION, SecurityLevel.MEDIUM,
            ConnectBounds.SingleContract(appId), ByteArray(33) { 41 })
        platform.keys = mutableListOf(masterKey(), revoked, encryption)
        fixture.grant("login", app, "disabled", listOf(revoked, encryption)) {
            it.put("permanentRevocationConfirmed", true).put("appRevocationConfirmed", true)
        }
        val terms = session.terms(app, session.scope())!!
        assertEquals(BigInteger.valueOf(50_000_000_000), terms.fundingLimit)
        assertTrue(terms.capabilities.any { it.kind == AppCapabilityKind.ACT_IN_APP })
    }

    @Test fun `details read what is left on each enabled key of the connection`() = runBlocking {
        val own = auth(30, ConnectBounds.SingleContract(appId), budget = 50_800_000_000, expiry = 5_000L)
        val profile = auth(31, ConnectBounds.DocumentType(dashPay, "profile"), budget = 200_000_000, expiry = 5_000L)
        val revoked = auth(32, ConnectBounds.SingleContract(appId), budget = 1_000, expiry = 5_000L, disabledAt = 60)
        platform.keys = mutableListOf(masterKey(), own, profile, revoked)
        fixture.grant("login", app, "active", listOf(own, profile, revoked))
        platform.budgets[30] = BigInteger.valueOf(32_000_000_000)
        val reads = mutableListOf<Int>()
        val budgets = object : ConnectPlatform by platform {
            override suspend fun remainingBudget(identityId: ByteArray, keyId: Int): BigInteger? {
                reads += keyId
                if (keyId == 31) throw IllegalStateException("offline")
                return platform.remainingBudget(identityId, keyId)
            }
        }
        val terms = AppConnectSession(budgets, { fixture.wallet }, { fixture.identityId }, fixture.config)
            .terms(app, session.scope())!!
        // The revoked key authorizes nothing, so its budget is not part of the connection's limit.
        assertEquals(BigInteger.valueOf(51_000_000_000), terms.fundingLimit)
        assertEquals(listOf(
            KeyFunding(AppCapabilityKind.ACT_IN_APP, null, BigInteger.valueOf(50_800_000_000), BigInteger.valueOf(32_000_000_000)),
            KeyFunding(AppCapabilityKind.EDIT_DASHPAY_PROFILE, "profile", BigInteger.valueOf(200_000_000), null)
        ), terms.keyFunding)
        assertFalse(32 in reads)
    }

    @Test fun `a changed wallet cannot list or revoke keys`() {
        setup()
        val scope = session.scope()
        fixture.watchingKey = ByteArray(33) { 2 }
        assertThrows(IllegalStateException::class.java) { runBlocking { session.sharedProfileKeys(scope) } }
        assertThrows(IllegalStateException::class.java) {
            runBlocking(ConnectionAuthorization { true }) { session.revokeSharedProfileKeys(listOf(20), scope) }
        }
        assertEquals(0, platform.identityReads)
    }
}
