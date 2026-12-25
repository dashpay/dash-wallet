package de.schildbach.wallet.ui.more.connections

import android.app.Application
import android.content.ContextWrapper
import androidx.datastore.preferences.core.stringPreferencesKey
import io.mockk.*
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.dash.wallet.common.WalletDataProvider
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.io.IOException

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [29], manifest = Config.NONE)
class DashConnectConfigTest {
    @get:Rule val temporaryFolder = TemporaryFolder()

    private fun config(files: File, provider: WalletDataProvider = mockk(relaxed = true)) = DashConnectConfig(
        object : ContextWrapper(RuntimeEnvironment.getApplication()) {
            override fun getApplicationContext() = this
            override fun getFilesDir() = files
        },
        provider
    )

    @Test fun `wallet wipe preserves scoped authorization and unknown purchase receipts but clears legacy rows`() = runBlocking {
        val files = temporaryFolder.newFolder()
        val listener = slot<suspend () -> Unit>()
        val provider = mockk<WalletDataProvider>(relaxed = true)
        every { provider.attachOnWalletWipedListener(capture(listener)) } just Runs
        val config = config(files, provider)
        config.saveGrant(JSONObject().put("id", "same-seed:grant").put("scope", "same-seed").put("app", "app").put("state", "active"))
        // Its own scope, so only the receipt can keep it among the retained scopes.
        config.saveLegacyPurchaseReceiptForTest(JSONObject().put("id", "receipt-seed:purchase").put("scope", "receipt-seed").put("status", "outcome-unknown"))
        config.upsertConnection(StoredConnection("old", "Old app", "", "approved", 1))
        val ordinary = File(files, "datastore/ordinary.preferences_pb").apply { writeText("settings") }
        val app = spyk(de.schildbach.wallet.WalletApplication())
        every { app.filesDir } returns files
        // The production teardown order: the live configs first, then the files they did not clear.
        app.clearDatastorePrefFiles(org.dash.wallet.common.data.BaseConfig.clearAllLiveInstances())
        listener.captured.invoke()
        assertFalse(ordinary.exists())
        assertTrue(File(files, "datastore/${DashConnectConfig.AUDIT_FILE_NAME}").isFile)
        assertEquals("same-seed:grant", config.getGrants().single().getString("id"))
        // The old purchase receipts are left in place: still counted as this seed's retained records.
        val retained = config.observeRetainedRecords().first().scopes
        assertTrue(retained.contains("receipt-seed"))
        assertTrue(retained.contains("same-seed"))
        // The receipt itself is intact, not only its scope: same purchase, outcome still unknown.
        val stored = config.getPreservingErrors(stringPreferencesKey("dash_st_purchases"))
        assertNotNull("the wipe cleared the purchase receipts", stored)
        val receipts = org.json.JSONArray(checkNotNull(stored))
        assertEquals(1, receipts.length())
        val receipt = receipts.getJSONObject(0)
        assertEquals("receipt-seed:purchase", receipt.getString("id"))
        assertEquals("receipt-seed", receipt.getString("scope"))
        assertEquals("outcome-unknown", receipt.getString("status"))
        assertTrue(config.getConnections().isEmpty())
    }

    @Test fun `every key change of an identity is told apart from the last one`() = runBlocking {
        val files = temporaryFolder.newFolder()
        val config = config(files)
        assertTrue(config.observeChangedIdentities().first().isEmpty())
        config.recordKeyChange("a")
        config.recordKeyChange("b")
        config.recordKeyChange("a")
        assertEquals(mapOf("a" to 2, "b" to 1), config.observeChangedIdentities().first())
    }

    @Test fun `local legacy removal cannot erase a grant audit`() = runBlocking {
        val config = config(temporaryFolder.newFolder())
        config.upsertConnection(StoredConnection("app", "Old app", "", "approved", 1))
        config.saveGrant(JSONObject().put("id", "grant").put("scope", "wallet").put("app", "app").put("state", "disabled"))
        assertThrows(IllegalStateException::class.java) { runBlocking { config.removeLegacyConnection("app", "wallet") } }
        assertEquals(1, config.getConnections().size)
        assertEquals(1, config.getGrants().size)
        config.upsertConnection(StoredConnection("legacy", "Old app", "", "approved", 1))
        config.removeLegacyConnection("legacy", "wallet")
        assertEquals(listOf("app"), config.getConnections().map { it.contractId })
        assertEquals(1, config.getGrants().size)
    }

    @Test fun `restored audit is visible only in its original wallet scope`() = runBlocking {
        val config = config(temporaryFolder.newFolder())
        val platform = FakeConnectPlatform(identityId = id32(7))
        val wallet = mockk<de.schildbach.wallet.data.WalletData>(relaxed = true)
        val identities = mockk<de.schildbach.wallet.service.platform.IdentityRepository>(relaxed = true)
        val identity = mockk<org.dashj.platform.dashpay.BlockchainIdentity>(relaxed = true)
        every { identity.uniqueIdString } returns org.bitcoinj.core.Base58.encode(id32(7))
        every { identities.blockchainIdentity } returns identity
        every { identities.blockchainIdentityFlow } returns kotlinx.coroutines.flow.MutableStateFlow(identity)
        var watchingKey = ByteArray(33) { 1 }
        every { wallet.wallet!!.watchingKey.pubKey } answers { watchingKey }
        val session = AppConnectSession(platform, { wallet.wallet }, { identities.blockchainIdentity?.uniqueIdString }, config)
        val scope = session.scope()
        config.saveGrant(JSONObject().put("id", "$scope:grant").put("scope", scope).put("app", "app")
            .put("state", "active").put("keys", org.json.JSONArray()))
        val repository = PlatformDashConnectRepository(platform, wallet, identities, config)
        assertEquals(listOf("app"), repository.observeConnections().first().map { it.id })
        watchingKey = ByteArray(33) { 2 }
        assertTrue(repository.observeConnections().first().isEmpty())
        watchingKey = ByteArray(33) { 1 }
        assertEquals(listOf("app"), repository.observeConnections().first().map { it.id })
        config.upsertConnection(StoredConnection("legacy", "Old app", "", "approved", 1))
        assertTrue(repository.observeConnections().first().single { it.id == "legacy" }.legacyOnly)
        repository.removeConnection("legacy", scope)
        assertEquals(listOf("app"), repository.observeConnections().first().map { it.id })
        assertThrows(IllegalStateException::class.java) { runBlocking { repository.removeConnection("app", scope) } }
        assertEquals(1, config.getGrants().size)
        val grant = config.getGrants().single().put("state", "disabled")
        config.saveGrant(grant)
        assertEquals(ConnectionStatus.APPROVED, repository.observeConnections().first().single().status)
        config.saveGrant(grant.put("permanentRevocationConfirmed", true))
        assertEquals(ConnectionStatus.APPROVED, repository.observeConnections().first().single().status)
        config.saveGrant(settleConfirmedRevocation(grant, emptyList()))
        assertEquals(ConnectionStatus.DISCONNECTED, repository.observeConnections().first().single().status)
    }

    @Test fun `request revocation cannot erase partial history or display a disconnected app`() = runBlocking {
        val config = config(temporaryFolder.newFolder())
        val platform = FakeConnectPlatform(identityId = id32(7))
        val wallet = mockk<de.schildbach.wallet.data.WalletData>(relaxed = true)
        val identities = mockk<de.schildbach.wallet.service.platform.IdentityRepository>(relaxed = true)
        val identity = mockk<org.dashj.platform.dashpay.BlockchainIdentity>(relaxed = true)
        every { identity.uniqueIdString } returns org.bitcoinj.core.Base58.encode(id32(7))
        every { identities.blockchainIdentity } returns identity
        every { identities.blockchainIdentityFlow } returns kotlinx.coroutines.flow.MutableStateFlow(identity)
        every { wallet.wallet!!.watchingKey.pubKey } returns ByteArray(33) { 1 }
        val scope = AppConnectSession(platform, { wallet.wallet }, { identities.blockchainIdentity?.uniqueIdString }, config).scope()
        val repository = PlatformDashConnectRepository(platform, wallet, identities, config)
        val grant = JSONObject().put("id", "$scope:grant").put("scope", scope).put("app", "app")
            .put("state", "active").put("keys", org.json.JSONArray())
        config.saveGrant(settleConfirmedRevocation(grant, listOf(77)))
        val partial = config.getGrants().single()
        config.saveGrant(settleConfirmedRevocation(partial, null))
        val afterRequest = config.getGrants().single()
        assertEquals("partialRevocation", afterRequest.getString("state"))
        assertEquals(77, afterRequest.getJSONArray("unrecordedKeyIds").getInt(0))
        assertFalse(afterRequest.getBoolean("appRevocationConfirmed"))
        assertEquals(ConnectionStatus.APPROVED, repository.observeConnections().first().single().status)
        config.saveGrant(settleConfirmedRevocation(afterRequest, emptyList()))
        assertEquals(ConnectionStatus.DISCONNECTED, repository.observeConnections().first().single().status)
    }

    @Test fun `grant reads observation and writes propagate storage IO failures`() = runBlocking {
        val files = temporaryFolder.newFolder()
        // An existing directory where the preferences file should be produces a read IOException,
        // rather than the valid empty state used for a genuinely missing file.
        val unreadable = File(files, "datastore/dash_connect.preferences_pb")
        assertTrue(unreadable.mkdirs())
        val config = config(files)
        assertThrows(IOException::class.java) { runBlocking { config.getGrants() } }
        assertThrows(IOException::class.java) { runBlocking { config.observeGrants().first() } }
        assertThrows(IOException::class.java) {
            runBlocking { config.saveGrant(JSONObject().put("id", "new")) }
        }
        Unit
    }

    @Test fun `grant updates retain other records and refuse malformed storage`() = runBlocking {
        val config = config(temporaryFolder.newFolder())
        assertTrue(config.getGrants().isEmpty())
        config.saveGrant(JSONObject().put("id", "old").put("state", "active"))
        config.saveGrant(JSONObject().put("id", "new").put("state", "pending"))
        config.saveGrant(JSONObject().put("id", "old").put("state", "disabled"))
        assertEquals(setOf("old", "new"), config.getGrants().map { it.getString("id") }.toSet())
        assertEquals("disabled", config.getGrants().single { it.getString("id") == "old" }.getString("state"))
        val grants = stringPreferencesKey("app_connect_grants_v2")
        config.set(grants, "not-json")
        assertThrows(Exception::class.java) { runBlocking { config.getGrants() } }
        assertThrows(Exception::class.java) { runBlocking { config.observeGrants().first() } }
        assertThrows(Exception::class.java) {
            runBlocking { config.saveGrant(JSONObject().put("id", "replacement")) }
        }
        assertEquals("not-json", config.get(grants))
        Unit
    }
}
