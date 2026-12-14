/* Copyright 2026 Dash Core Group. SPDX-License-Identifier: GPL-3.0-or-later */
package de.schildbach.wallet.ui.more.connections

import de.schildbach.wallet.service.platform.sdk.SdkContractBounds
import de.schildbach.wallet.service.platform.sdk.SdkIdentityJson
import de.schildbach.wallet.service.platform.sdk.SdkIdentityJsonException
import org.bitcoinj.core.Base58
import org.bitcoinj.core.Utils
import org.dashfoundation.dashsdk.identity.KeyPurpose
import org.junit.Assert.*
import org.junit.Test
import java.math.BigInteger

/** The SDK answers DashConnect reads, as captured on testnet with SDK 5.2.0-int05 (2026-12-13). */
class ConnectPlatformParsingTest {
    private val identity = "68VHegjpcafFYykF4A4jgaA1BiUoCnhTF31ccK2owGcU"

    @Test fun `identities fetchPublicKeys keyed by id, with bounds and limits`() {
        val json = """{"0":{"${'$'}formatVersion":"0","id":0,"purpose":0,"securityLevel":0,"contractBounds":null,"type":0,"readOnly":false,"data":"Al0wKR2n8kgjLlBIQ6PWsScA9T57/FEaVp7LZ502nb7u"},""" +
            """"4":{"${'$'}formatVersion":"0","id":4,"purpose":1,"securityLevel":3,"contractBounds":{"${'$'}type":"documentType","id":"Bwr4WHCPz5rFVAD87RqTs3izo4zpzwsEdKPWUT1NS1C7","documentTypeName":"contactRequest"},"type":0,"readOnly":false,"data":"AyI1Nn21V7NV3GvMT9mIz5BmcozetKezVfj8ZaZlvgIV"},""" +
            """"6":{"${'$'}formatVersion":"1","id":6,"purpose":0,"securityLevel":2,"contractBounds":{"${'$'}type":"singleContract","id":"D8benQGnycUTXbT8GRAaYf3GZMKVcWESiF9NyyW1Bi4e"},"type":2,"readOnly":false,"data":"KY+2VgG8tt4GFQ1Cl\/HYzF9bxP8=","totalBudget":100000000,"expiresAt":1797393531070}}"""
        val keys = SdkIdentityJson.parsePublicKeys(json)
        assertEquals(listOf(0, 4, 6), keys.map { it.id })
        assertEquals("contactRequest", (keys[1].contractBounds as SdkContractBounds.DocumentType).documentTypeName)
        assertEquals(BigInteger.valueOf(100_000_000), keys[2].totalBudget)
        assertEquals(1797393531070L, keys[2].expiresAt)
        assertEquals("D8benQGnycUTXbT8GRAaYf3GZMKVcWESiF9NyyW1Bi4e", keys[2].contractBounds!!.id.toString())
    }

    @Test fun `a key whose id differs from its name, or malformed keys, are refused`() {
        val key = """{"${'$'}formatVersion":"0","id":1,"purpose":0,"securityLevel":0,"contractBounds":null,"type":0,"readOnly":false,"data":"AA=="}"""
        assertThrows(SdkIdentityJsonException::class.java) { SdkIdentityJson.parsePublicKeys("""{"2":$key}""") }
        assertThrows(SdkIdentityJsonException::class.java) { SdkIdentityJson.parsePublicKeys("[$key]") }
        assertThrows(SdkIdentityJsonException::class.java) { SdkIdentityJson.parsePublicKeys("""{"1":{"id":1}}""") }
        assertEquals(1, SdkIdentityJson.parsePublicKeys("""{"1":$key}""").single().id)
    }

    @Test fun `fetchContractKeys gives the current key id, disabled or not, and null when none`() {
        val after = """{"$identity":{"encryption":{"id":7,"type":0,"data":"030f37","purpose":1,"security_level":3,"read_only":false,"disabled_at":null}}}"""
        assertEquals(7, parseContractKeyId(after, identity, KeyPurpose.ENCRYPTION))
        assertNull(parseContractKeyId("""{"$identity":{"encryption":null}}""", identity, KeyPurpose.ENCRYPTION))
        assertNull(parseContractKeyId(after, identity, KeyPurpose.DECRYPTION))
        assertNull(parseContractKeyId("{}", identity, KeyPurpose.ENCRYPTION))
        val disabled = after.replace("\"disabled_at\":null", "\"disabled_at\":1797393531070")
        assertEquals(7, parseContractKeyId(disabled, identity, KeyPurpose.ENCRYPTION))
        assertThrows(Exception::class.java) { parseContractKeyId("""{"$identity":{"encryption":{"type":0}}}""", identity, KeyPurpose.ENCRYPTION) }
    }

    @Test fun `documents search reads the stored id and the base64 byte fields`() {
        val json = """{"documents":[{"${'$'}formatVersion":"0","${'$'}id":"41QBFoL8S3Pmf6hqnYpJm1e7foWzsGx6UPbz3EYiVsWF","${'$'}ownerId":"$identity",""" +
            """"appEphemeralPubKeyHash":"saY8s2z5zOP5UmOEJ0M4aKrrJ8E=","encryptedPayload":"4rt2VEDRFrhh1P8FgrkyAd75DdjM",""" +
            """"walletEphemeralPubKey":"A2yWr3yPIoKRr2rrnCzi3GfiPoBihslsUIHKpAIFWM8i","${'$'}revision":null}],"total_count":1}"""
        val response = parseResponses(json).single()
        assertEquals("41QBFoL8S3Pmf6hqnYpJm1e7foWzsGx6UPbz3EYiVsWF", Base58.encode(response.id))
        assertEquals("b1a63cb36cf9cce3f952638427433868aaeb27c1", Utils.HEX.encode(response.fields.getValue("appEphemeralPubKeyHash")))
        assertEquals(33, response.fields.getValue("walletEphemeralPubKey").size)
        assertTrue(parseResponses("""{"documents":[],"total_count":0}""").isEmpty())
        assertThrows(Exception::class.java) { parseResponses("""{"documents":[{"${'$'}id":"41QBFoL8S3Pmf6hqnYpJm1e7foWzsGx6UPbz3EYiVsWF"}]}""") }
    }

    @Test fun `a contract's owner and its identity encryption key requirements`() {
        val contract = Base58.decode("D8benQGnycUTXbT8GRAaYf3GZMKVcWESiF9NyyW1Bi4e")
        val json = """{"${'$'}formatVersion":"1","id":"D8benQGnycUTXbT8GRAaYf3GZMKVcWESiF9NyyW1Bi4e","ownerId":"9ztDpZxNVaAcERKmBngufu1eskYMrWpdmZd6jv9XWx2b",""" +
            """"config":{"${'$'}formatVersion":"1","canBeDeleted":false,"requiresIdentityEncryptionBoundedKey":2,"requiresIdentityDecryptionBoundedKey":null}}"""
        val parsed = parseContract(json, contract)
        assertArrayEquals(Base58.decode("9ztDpZxNVaAcERKmBngufu1eskYMrWpdmZd6jv9XWx2b"), parsed.ownerId)
        assertTrue(parsed.requiresEncryptionKey)
        assertFalse(parsed.requiresDecryptionKey)
        assertFalse(parsed.isSystemContract)
        // Another contract's answer, or one without an owner, is refused.
        assertThrows(IllegalStateException::class.java) { parseContract(json, ByteArray(32)) }
        assertThrows(IllegalStateException::class.java) { parseContract("""{"config":{}}""", contract) }
        // No config: takes no encryption keys.
        assertFalse(parseContract("""{"ownerId":"9ztDpZxNVaAcERKmBngufu1eskYMrWpdmZd6jv9XWx2b"}""", contract).requiresEncryptionKey)
    }

    @Test fun `the create and delete property format is hex`() {
        assertEquals("""{"appEphemeralPubKeyHash":"0102"}""", hexProperties(mapOf("appEphemeralPubKeyHash" to byteArrayOf(1, 2))))
    }
}
