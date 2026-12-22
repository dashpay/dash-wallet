package de.schildbach.wallet.ui.more.connections

import de.schildbach.wallet.ui.more.connections.protocol.AuthBinding
import org.bitcoinj.core.Base58
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.math.BigInteger

/** Contract-group consent under the iOS model: the owner and admins are the approved scope, members are not read. */
class AppConnectGroupConsentTest {
    private val id = id32(1)
    private val other = id32(2)
    private val idString = Base58.encode(id)
    private fun group(owner: ByteArray = id, admins: List<ByteArray> = listOf(id, other), groupId: ByteArray = id) =
        ConnectGroup(groupId, owner, admins)
    private val plan = AppConnectPlan("request", "scope", "identity", listOf(
        AuthBinding(2, 1, id, BigInteger.ONE, 1_900_000_000_000)
    ), "Consent", groupScopes = mapOf(idString to group()))
    private fun record() = JSONObject().put("groupScopes", plan.groupScopesJson())
    private fun recovery(record: JSONObject = record()) = plan.copy(recovering = true,
        previousGroupScopes = readApprovedGroupScopes(record))

    @Test fun `fresh scope comparison accepts the same owner and admins in any order`() {
        plan.requireGroupScopes(mapOf(idString to group(admins = listOf(other, id))))
    }

    @Test fun `fresh scope comparison rejects owner or admin changes and missing scopes`() {
        for (changed in listOf(group(owner = other), group(admins = emptyList()), group(admins = listOf(id)))) {
            assertThrows(GroupScopeChangedException::class.java) { plan.requireGroupScopes(mapOf(idString to changed)) }
        }
        assertThrows(GroupScopeChangedException::class.java) { plan.requireGroupScopes(emptyMap()) }
        assertThrows(GroupScopeChangedException::class.java) { plan.copy(groupScopes = emptyMap()).requireGroupScopes(emptyMap()) }
        plan.copy(selectedAuth = emptySet()).requireGroupScopes(emptyMap())
    }

    @Test fun `a group with admins is administered and the sheet warns`() {
        assertTrue(plan.administeredGroupSelected)
        assertFalse(plan.copy(groupScopes = mapOf(idString to group(admins = emptyList()))).administeredGroupSelected)
        // A scope that could not be established counts as administered.
        assertTrue(plan.copy(groupScopes = emptyMap()).administeredGroupSelected)
        assertFalse(plan.copy(selectedAuth = emptySet()).administeredGroupSelected)
    }

    @Test fun `unchanged recovery accepts the saved approval regardless of admin ordering`() {
        val saved = record()
        saved.getJSONObject("groupScopes").getJSONObject(idString)
            .put("adminIds", JSONArray(listOf(Base58.encode(other), idString)))
        val restored = recovery(saved)
        assertFalse(restored.requiresGroupReapproval)
        restored.requireStoredGroupConsent(saved)
    }

    @Test fun `a record from before the iOS model reads its owner and admins and ignores its members`() {
        val legacy = JSONObject().put("groupScopes", JSONObject().put(idString, JSONObject()
            .put("ownerId", idString)
            .put("adminIds", JSONArray(listOf(idString, Base58.encode(other))))
            .put("contracts", JSONArray(listOf(idString)))
            .put("documentTypes", JSONArray().put(JSONObject().put("contractId", idString).put("documentType", "profile")))
            .put("tokens", JSONArray().put(JSONObject().put("contractId", idString).put("tokenPosition", 0)))))
        val restored = recovery(legacy)
        assertFalse(restored.requiresGroupReapproval)
        restored.requireStoredGroupConsent(legacy)
    }

    @Test fun `every owner or admin change requires new consent and acknowledgement`() {
        val saved = record()
        for (changed in listOf(group(owner = other), group(admins = emptyList()))) {
            val restored = recovery(saved).copy(groupScopes = mapOf(idString to changed))
            assertTrue(restored.requiresGroupReapproval)
            assertThrows(IllegalStateException::class.java) { restored.requireStoredGroupConsent(saved) }
            restored.copy(groupScopeChangeApproved = true).requireStoredGroupConsent(saved)
        }
    }

    @Test fun `missing saved scope cannot silently become a fresh approval`() {
        val legacy = JSONObject()
        val restored = recovery(legacy)
        assertTrue(restored.requiresGroupReapproval)
        assertThrows(IllegalStateException::class.java) { restored.requireStoredGroupConsent(legacy) }
        restored.copy(groupScopeChangeApproved = true).requireStoredGroupConsent(legacy)
        assertThrows(GroupScopeChangedException::class.java) { plan.requireStoredGroupConsent(legacy) }
    }

    @Test fun `stored approval changing after preparation invalidates even an acknowledged plan`() {
        val saved = record()
        val restored = recovery(saved).copy(groupScopeChangeApproved = true)
        val changed = plan.copy(groupScopes = mapOf(idString to group(admins = emptyList())))
        assertThrows(GroupScopeChangedException::class.java) {
            restored.requireStoredGroupConsent(JSONObject().put("groupScopes", changed.groupScopesJson()))
        }
        assertThrows(GroupScopeChangedException::class.java) { restored.requireStoredGroupConsent(null) }
    }

    @Test fun `new approvals and unselected groups do not need recovery acknowledgement`() {
        assertFalse(plan.requiresGroupReapproval)
        plan.requireStoredGroupConsent(null)
        val unselected = recovery().copy(selectedAuth = emptySet())
        assertFalse(unselected.requiresGroupReapproval)
        unselected.requireStoredGroupConsent(null)
    }

    @Test fun `malformed incomplete duplicate or invalid saved data fails closed`() {
        for (change in listOf<(JSONObject) -> Unit>(
            { it.remove("adminIds") },
            { it.remove("ownerId") },
            { it.put("adminIds", JSONArray(listOf(idString, idString))) },
            { it.put("ownerId", "invalid") },
            { it.put("adminIds", JSONArray(listOf("3mJr7AoUXx2Wqd"))) }
        )) {
            val saved = record()
            change(saved.getJSONObject("groupScopes").getJSONObject(idString))
            assertThrows(Exception::class.java) { readApprovedGroupScopes(saved) }
        }
    }

    @Test fun `recorded scopes keep the member lists an older wallet requires, empty`() {
        val written = record().getJSONObject("groupScopes").getJSONObject(idString)
        assertEquals(0, written.getJSONArray("contracts").length())
        assertEquals(0, written.getJSONArray("documentTypes").length())
        assertEquals(0, written.getJSONArray("tokens").length())
    }
}
