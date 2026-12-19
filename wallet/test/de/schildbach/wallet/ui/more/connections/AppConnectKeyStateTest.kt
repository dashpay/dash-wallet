package de.schildbach.wallet.ui.more.connections

import de.schildbach.wallet.ui.more.connections.AppConnectKeyState.KeyState
import de.schildbach.wallet.ui.more.connections.AppConnectKeyState.Presence.*
import kotlinx.coroutines.runBlocking
import org.dashfoundation.dashsdk.identity.KeyPurpose
import org.dashfoundation.dashsdk.identity.KeyType
import org.dashfoundation.dashsdk.identity.SecurityLevel
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import java.math.BigInteger

class AppConnectKeyStateTest {
    @Test fun `pending registrations choose a missing authentication ID as atomic fence`() {
        assertEquals(4, AppConnectKeyState.fenceId(listOf(KeyState(4, true, MISSING), KeyState(5, true, MISSING))))
        assertNull(AppConnectKeyState.fenceId(listOf(KeyState(4, true, CONFLICTING), KeyState(5, true, MISSING))))
        assertNull(AppConnectKeyState.fenceId(listOf(KeyState(4, false, MISSING))))
    }

    private fun encryption(id: Int, disabled: Long? = null, data: ByteArray = byteArrayOf(2, 3)) = ConnectKey(
        id, KeyType.ECDSA_SECP256K1, KeyPurpose.ENCRYPTION, SecurityLevel.MEDIUM, ConnectBounds.SingleContract(id32(3)),
        data, disabledAt = disabled)

    @Test fun `proved encryption index wins over highest live key ID`() {
        val olderId = encryption(4)
        val higherId = encryption(9)
        val derived = listOf(olderId.data)
        assertSame(olderId, AppConnectKeyState.currentEncryptionKey(4, listOf(olderId, higherId), derived, time))
        assertNull(AppConnectKeyState.currentEncryptionKey(9, listOf(olderId, encryption(9, time)), derived, time))
        assertNull(AppConnectKeyState.currentEncryptionKey(9, listOf(olderId, encryption(9, data = byteArrayOf(3, 4))), derived, time))
        assertNull(AppConnectKeyState.currentEncryptionKey(null, listOf(olderId), derived, time))
    }

    @Test fun `a later rotation this wallet derives is its current encryption key`() {
        val rotated = encryption(6, data = byteArrayOf(5, 5))
        assertSame(rotated, AppConnectKeyState.currentEncryptionKey(6, listOf(encryption(4, time), rotated),
            listOf(byteArrayOf(2, 3), byteArrayOf(5, 5)), time))
        // Another wallet's current key is never this wallet's.
        assertNull(AppConnectKeyState.currentEncryptionKey(6, listOf(rotated), listOf(byteArrayOf(2, 3)), time))
    }

    @Test fun `a retried approval only fills the encryption slots its saved record has`() {
        val app = id32(4)
        val saved = ConnectKey(8, KeyType.ECDSA_SECP256K1, KeyPurpose.ENCRYPTION, SecurityLevel.MEDIUM,
            ConnectBounds.SingleContract(app), byteArrayOf(1))
        assertTrue(AppConnectKeyState.recordsEncryptionBinding(null, app, KeyPurpose.ENCRYPTION))
        assertFalse(AppConnectKeyState.recordsEncryptionBinding(emptyList(), app, KeyPurpose.ENCRYPTION))
        assertTrue(AppConnectKeyState.recordsEncryptionBinding(listOf(saved), id32(4), KeyPurpose.ENCRYPTION))
        assertFalse(AppConnectKeyState.recordsEncryptionBinding(listOf(saved), app, KeyPurpose.DECRYPTION))
        assertFalse(AppConnectKeyState.recordsEncryptionBinding(listOf(saved), id32(5), KeyPurpose.ENCRYPTION))
        // Only a single-contract key is an encryption slot.
        val grouped = ConnectKey(8, KeyType.ECDSA_SECP256K1, KeyPurpose.ENCRYPTION, SecurityLevel.MEDIUM,
            ConnectBounds.ContractGroup(app), byteArrayOf(1))
        assertFalse(AppConnectKeyState.recordsEncryptionBinding(listOf(grouped), app, KeyPurpose.ENCRYPTION))
    }

    @Test fun `a response is not published once its encryption key is disabled`() {
        val key = encryption(7, data = byteArrayOf(9))
        assertTrue(AppConnectKeyState.stillCurrentEncryptionKey(7, key, listOf(key), time))
        assertFalse(AppConnectKeyState.stillCurrentEncryptionKey(7, key, listOf(encryption(7, time - 1, byteArrayOf(9))), time))
        assertFalse(AppConnectKeyState.stillCurrentEncryptionKey(8, key, listOf(key), time))
        assertFalse(AppConnectKeyState.stillCurrentEncryptionKey(null, key, listOf(key), time))
        assertFalse(AppConnectKeyState.stillCurrentEncryptionKey(7, key, listOf(encryption(7, data = byteArrayOf(42))), time))
        assertFalse(AppConnectKeyState.stillCurrentEncryptionKey(7, key, emptyList(), time))
    }

    // Kept for the legacy-client tests elsewhere (DashPay) that build the SWIG enums: supplies the
    // enum constants through a shadow so the host JVM does not need the Android JNI library.
    @Implements(className = "org.dashj.platform.sdk.dashsdkJNI", isInAndroidSdk = false)
    class ShadowSdkEnums {
        companion object {
            @JvmStatic @Implementation fun KeyType_ECDSA_SECP256K1_get(): Int = 0
            @JvmStatic @Implementation fun KeyType_BLS12_381_get(): Int = 1
            @JvmStatic @Implementation fun KeyType_ECDSA_HASH160_get(): Int = 2
            @JvmStatic @Implementation fun KeyType_BIP13_SCRIPT_HASH_get(): Int = 3
            @JvmStatic @Implementation fun KeyType_EDDSA_25519_HASH160_get(): Int = 4
            @JvmStatic @Implementation fun Purpose_AUTHENTICATION_get(): Int = 0
            @JvmStatic @Implementation fun Purpose_ENCRYPTION_get(): Int = 1
            @JvmStatic @Implementation fun Purpose_DECRYPTION_get(): Int = 2
            @JvmStatic @Implementation fun Purpose_TRANSFER_get(): Int = 3
            @JvmStatic @Implementation fun Purpose_SYSTEM_get(): Int = 4
            @JvmStatic @Implementation fun Purpose_VOTING_get(): Int = 5
            @JvmStatic @Implementation fun Purpose_OWNER_get(): Int = 6
            @JvmStatic @Implementation fun SecurityLevel_MASTER_get(): Int = 0
            @JvmStatic @Implementation fun SecurityLevel_CRITICAL_get(): Int = 1
            @JvmStatic @Implementation fun SecurityLevel_HIGH_get(): Int = 2
            @JvmStatic @Implementation fun SecurityLevel_MEDIUM_get(): Int = 3
        }
    }

    private val time = TIME

    private fun key(budget: Long = 1000, expiry: Long = time + 86_400_000,
                    data: ByteArray = ByteArray(20) { 1 }, disabledAt: Long? = null, id: Int = 2) =
        appKey(id, budget = budget, expiry = expiry, data = data, disabledAt = disabledAt)

    @Test fun `changed limits preserve revocation identity but fail exact grant confirmation`() {
        val stored = key()
        for (current in listOf(key(budget = 2000), key(expiry = time + 172_800_000))) {
            assertTrue(AppConnectKeyState.sameKeyIdentity(stored, current))
            assertFalse(AppConnectKeyState.sameKey(stored, current))
            val states = AppConnectKeyState.inspect(listOf(stored), listOf(current), time)
            assertEquals(LIVE, states.single().presence)
            assertEquals(listOf(stored.id), AppConnectKeyState.revocableIds(states))
        }
    }

    @Test fun `different bounds are a different key`() {
        val stored = key()
        val other = appKey(2, bounds = ConnectBounds.ContractGroup(id32(9)))
        assertFalse(AppConnectKeyState.sameKeyIdentity(stored, other))
        assertFalse(AppConnectKeyState.sameKeyIdentity(appKey(2, bounds = ConnectBounds.DocumentType(id32(9), "a")),
            appKey(2, bounds = ConnectBounds.DocumentType(id32(9), "b"))))
        assertFalse(AppConnectKeyState.sameKeyIdentity(appKey(2, bounds = ConnectBounds.SingleContract(id32(9))),
            appKey(2, bounds = ConnectBounds.ContractGroup(id32(9)))))
    }

    @Test fun `restored wallet must report surviving grants absent from local history`() = runBlocking {
        val oldGrant = key(data = ByteArray(20) { 7 })
        val newGrant = key(data = ByteArray(20) { 8 }, id = 3)
        assertEquals(listOf(oldGrant.id), AppConnectKeyState.unrecordedKeys(
            listOf(oldGrant, newGrant), listOf(newGrant)) { true })
        assertTrue(AppConnectKeyState.unrecordedKeys(listOf(oldGrant), emptyList()) { false }.isEmpty())
        assertTrue(AppConnectKeyState.unrecordedKeys(listOf(key(disabledAt = time)), emptyList()) { true }.isEmpty())
        assertTrue(AppConnectKeyState.unrecordedKeys(listOf(key(budget = 2000)), listOf(key())) { true }.isEmpty())
    }

    @Test fun `extended expired grant remains revocable and changed material remains foreign`() {
        val expired = key(expiry = time - 1)
        val renewed = key()
        assertEquals(listOf(2), AppConnectKeyState.revocableIds(
            AppConnectKeyState.inspect(listOf(expired), listOf(renewed), time)))
        val foreign = key(data = ByteArray(20) { 2 })
        val states = AppConnectKeyState.inspect(listOf(renewed), listOf(foreign), time)
        assertEquals(CONFLICTING, states.single().presence)
        assertTrue(AppConnectKeyState.revocableIds(states).isEmpty())
        assertEquals(DISABLED, AppConnectKeyState.inspect(listOf(renewed),
            listOf(key(budget = 2000, disabledAt = time)), time).single().presence)
    }

    @Test fun `missing submitted key remains unresolved`() {
        assertTrue(AppConnectKeyState.unresolved(listOf(KeyState(2, true, MISSING))))
    }

    @Test fun `conflicting ID proves atomic registration cannot land`() {
        assertFalse(AppConnectKeyState.unresolved(listOf(
            KeyState(2, true, CONFLICTING), KeyState(3, true, MISSING))))
    }

    @Test fun `permanently disabled keys are settled`() {
        assertFalse(AppConnectKeyState.unresolved(listOf(KeyState(2, true, DISABLED))))
    }

    @Test fun `unresolved and conflicting grants do not block other confirmed keys`() {
        val active = KeyState(1, true, LIVE)
        val pending = KeyState(2, true, MISSING)
        val collision = KeyState(3, true, CONFLICTING)
        val disabled = KeyState(4, true, DISABLED)
        assertEquals(listOf(1), AppConnectKeyState.revocableIds(listOf(active, pending, collision, disabled, active)))
        assertTrue(AppConnectKeyState.unresolved(listOf(pending)))
        assertFalse(AppConnectKeyState.unresolved(listOf(collision)))
    }

    @Test fun `never revoke foreign or shared encryption keys`() {
        assertEquals(emptyList<Int>(), AppConnectKeyState.revocableIds(listOf(
            KeyState(1, true, CONFLICTING), KeyState(3, false, LIVE))))
        assertFalse(AppConnectKeyState.unresolved(listOf(KeyState(3, false, MISSING))))
    }

    @Test fun `expired enabled keys require permanent revocation even when stored expiry differs`() {
        val recorded = key()
        val expired = key(expiry = time)
        val states = AppConnectKeyState.inspect(listOf(recorded), listOf(expired), time)
        assertEquals(EXPIRED, states.single().presence)
        assertEquals(listOf(expired.id), AppConnectKeyState.revocableIds(states))
        val disabled = AppConnectKeyState.inspect(listOf(recorded), listOf(expired.with(disabledAt = time)), time)
        assertEquals(DISABLED, disabled.single().presence)
        assertTrue(AppConnectKeyState.revocableIds(disabled).isEmpty())
    }

    @Test fun `expired unrecorded authorization cannot be overlooked during complete revocation`() = runBlocking {
        val expired = key(expiry = time - 1)
        assertEquals(listOf(expired.id), AppConnectKeyState.unrecordedKeys(listOf(expired), emptyList()) { true })
        assertTrue(AppConnectKeyState.unrecordedKeys(listOf(expired.with(disabledAt = time)), emptyList()) { true }.isEmpty())
    }

    @Test fun `expired missing submitted registration still requires a permanent fence`() {
        val expired = key(expiry = time - 1)
        val states = AppConnectKeyState.inspect(listOf(expired), emptyList(), time)
        assertTrue(AppConnectKeyState.unresolved(states))
        assertEquals(expired.id, AppConnectKeyState.fenceId(states))
    }

    /** The record format is the legacy model's (`IdentityPublicKey.toJSON`): grants recorded before the SDK still read. */
    @Test fun `grant records written by the legacy model read back as the same key`() {
        val legacy = JSONObject("""{"id":6,"type":2,"purpose":0,"securityLevel":2,"data":"KY+2VgG8tt4GFQ1Cl/HYzF9bxP8=",
            "readOnly":false,"version":1,"totalBudget":100000000,"expiresAt":1797393531070,
            "contractBounds":{"type":"documentType","identifier":"Bwr4WHCPz5rFVAD87RqTs3izo4zpzwsEdKPWUT1NS1C7","documentType":"profile"}}""")
        val key = ConnectKey.fromRecordJson(legacy)
        assertEquals(6, key.id)
        assertEquals(KeyType.ECDSA_HASH160, key.type)
        assertEquals(SecurityLevel.HIGH, key.securityLevel)
        assertEquals(BigInteger.valueOf(100_000_000), key.totalBudget)
        assertEquals("profile", (key.bounds as ConnectBounds.DocumentType).documentType)
        val written = key.toRecordJson()
        assertEquals(1, written.getInt("version"))
        assertTrue(AppConnectKeyState.sameKey(key, ConnectKey.fromRecordJson(JSONObject(written.toString()))))
        val encryptionKey = JSONObject("""{"id":7,"type":0,"purpose":1,"securityLevel":3,"data":"Aw83","readOnly":false,
            "contractBounds":{"type":"singleContract","identifier":"Bwr4WHCPz5rFVAD87RqTs3izo4zpzwsEdKPWUT1NS1C7"}}""")
        val read = ConnectKey.fromRecordJson(encryptionKey)
        assertNull(read.totalBudget)
        assertFalse(read.toRecordJson().has("version"))
        assertThrows(Exception::class.java) { ConnectKey.fromRecordJson(JSONObject("""{"id":1,"type":0,"data":"AA=="}""")) }
        assertThrows(Exception::class.java) { ConnectKey.fromRecordJson(JSONObject("""{"id":1,"type":99,"purpose":0,"securityLevel":0,"data":"AA=="}""")) }
    }
}
