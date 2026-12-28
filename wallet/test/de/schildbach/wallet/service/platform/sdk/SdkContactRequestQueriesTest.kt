/*
 * Copyright 2026 Dash Core Group.
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program.  If not, see <http://www.gnu.org/licenses/>.
 */

package de.schildbach.wallet.service.platform.sdk

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.dashfoundation.dashsdk.errors.DashSdkError
import org.dashj.platform.dpp.identifier.Identifier
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64

/**
 * Host-JVM tests for the contact-request read: the SDK-JSON → [PlatformContactRequest] mapping,
 * the row the wallet stores from it, and what the read answers when the SDK cannot. No native
 * calls: the native query surface is faked via [SdkContactRequestSource].
 *
 * Fixture JSON mirrors the shape produced by the SDK's FFI layer
 * (`rs-sdk-ffi/src/document/queries/search.rs`): each document is dpp `to_object()` output,
 * `$id`/`$ownerId`/`toUserId` base58, `$createdAt` millis, the numbers as numbers and the byte
 * fields base64. The FFI wraps the array as `{"documents":[…],"total_count":N}`; the JNI docs
 * promise a bare array. Both shapes are accepted.
 */
class SdkContactRequestQueriesTest {

    private val ownId = "5DbLwAxGBzUzo81VewMUwn4b5P4bpv9FNFybi25XB5Bk"
    private val contactId = Identifier.from(ByteArray(32) { 2 }).toString()
    private val strangerId = Identifier.from(ByteArray(32) { 9 }).toString()

    private val encryptedKey = ByteArray(96) { 5 }
    private val encryptedKeyBase64 = Base64.getEncoder().encodeToString(encryptedKey)
    private val label = ByteArray(48) { 6 }
    private val proof = ByteArray(38) { 7 }

    /** One document, with [fields] replacing or removing (null) the default properties. */
    private fun requestJson(
        ownerId: String = ownId,
        toUserId: String = contactId,
        createdAt: Long = 1700000000000L,
        accountReference: Long = 3,
        fields: Map<String, String?> = emptyMap()
    ): String {
        val properties = linkedMapOf<String, String?>(
            "\$id" to "\"$strangerId\"",
            "\$ownerId" to "\"$ownerId\"",
            "\$createdAt" to "$createdAt",
            "toUserId" to "\"$toUserId\"",
            "accountReference" to "$accountReference",
            "encryptedPublicKey" to "\"$encryptedKeyBase64\"",
            "senderKeyIndex" to "4",
            "recipientKeyIndex" to "5"
        )
        properties.putAll(fields)
        return properties.entries.filter { it.value != null }
            .joinToString(",", "{", "}") { "\"${it.key}\":${it.value}" }
    }

    // ── SdkContactRequestMapping ─────────────────────────────────────────

    @Test
    fun whereClause_namesTheSenderAndTheRecipient() {
        assertEquals(
            """[{"field":"${'$'}ownerId","operator":"=","value":"$ownId"},""" +
                """{"field":"toUserId","operator":"=","value":"$contactId"}]""",
            SdkContactRequestMapping.whereSentTo(Identifier.from(ownId), Identifier.from(contactId))
        )
    }

    @Test
    fun requestJson_mapsEveryField_andTheStoredRow() {
        val json = requestJson(
            fields = mapOf(
                "encryptedAccountLabel" to "\"${Base64.getEncoder().encodeToString(label)}\"",
                "autoAcceptProof" to "\"${Base64.getEncoder().encodeToString(proof)}\""
            )
        )

        val requests = SdkContactRequestMapping.contactRequestsFromJson("[$json]")

        assertNotNull(requests)
        assertEquals(1, requests!!.size)
        val request = requests[0]
        assertEquals(Identifier.from(ownId), request.ownerId)
        assertEquals(Identifier.from(contactId), request.toUserId)
        assertEquals(3, request.accountReference)
        assertArrayEquals(encryptedKey, request.encryptedPublicKey)
        assertEquals(4, request.senderKeyIndex)
        assertEquals(5, request.recipientKeyIndex)
        assertEquals(1700000000000L, request.createdAt)
        assertArrayEquals(label, request.encryptedAccountLabel)
        assertArrayEquals(proof, request.autoAcceptProof)

        // The row the send path stores:
        val row = request.toDashPayContactRequest()
        assertEquals(ownId, row.userId)
        assertEquals(contactId, row.toUserId)
        assertEquals(3, row.accountReference)
        assertArrayEquals(encryptedKey, row.encryptedPublicKey)
        assertEquals(4, row.senderKeyIndex)
        assertEquals(5, row.recipientKeyIndex)
        assertEquals(1700000000000L, row.timestamp)
        assertArrayEquals(label, row.encryptedAccountLabel)
        assertArrayEquals(proof, row.autoAcceptProof)
    }

    @Test
    fun requestJson_wrappedObject_andDataNestedProperties_areRead() {
        val wrapped = """{"documents":[${requestJson()}],"total_count":1}"""
        assertEquals(1, SdkContactRequestMapping.contactRequestsFromJson(wrapped)!!.size)

        val nested = """[{"${'$'}ownerId":"$ownId","${'$'}createdAt":7,"data":{"toUserId":"$contactId",
            "accountReference":1,"encryptedPublicKey":"$encryptedKeyBase64","senderKeyIndex":2,
            "recipientKeyIndex":3}}]"""
        val request = SdkContactRequestMapping.contactRequestsFromJson(nested)!!.single()
        assertEquals(Identifier.from(contactId), request.toUserId)
        assertEquals(1, request.accountReference)
        assertEquals(2, request.senderKeyIndex)
        assertEquals(3, request.recipientKeyIndex)
    }

    @Test
    fun requestJson_theOptionalFields_areUnsetWhenMissingOrJsonNull() {
        val missing = SdkContactRequestMapping.contactRequestsFromJson("[${requestJson()}]")!!.single()
        assertNull(missing.encryptedAccountLabel)
        assertNull(missing.autoAcceptProof)

        val nulls = requestJson(fields = mapOf("encryptedAccountLabel" to "null", "autoAcceptProof" to "null"))
        val request = SdkContactRequestMapping.contactRequestsFromJson("[$nulls]")!!.single()
        assertNull(request.encryptedAccountLabel)
        assertNull(request.autoAcceptProof)
    }

    @Test
    fun requestJson_aRequiredFieldThatIsMissing_isUnknown_notADefault() {
        // Each of these is required by the contract. A row stored with a made-up 0 in its place
        // would name another account or another key than the request on Platform does.
        val required = listOf(
            "\$ownerId", "toUserId", "accountReference", "encryptedPublicKey",
            "senderKeyIndex", "recipientKeyIndex", "\$createdAt"
        )
        for (field in required) {
            assertNull(
                "missing $field",
                SdkContactRequestMapping.contactRequestsFromJson("[${requestJson(fields = mapOf(field to null))}]")
            )
            assertNull(
                "null $field",
                SdkContactRequestMapping.contactRequestsFromJson("[${requestJson(fields = mapOf(field to "null"))}]")
            )
        }
    }

    @Test
    fun requestJson_aFieldThatIsNotOfItsType_isUnknown() {
        val wrong = listOf(
            "\$ownerId" to "7",
            "\$ownerId" to "\"not base58 !!\"",
            "toUserId" to "\"not base58 !!\"",
            "toUserId" to "[1,2]",
            "accountReference" to "\"3\"",
            "accountReference" to "-1",
            "accountReference" to "4294967296",
            "accountReference" to "1.5",
            "senderKeyIndex" to "\"4\"",
            "senderKeyIndex" to "-1",
            "recipientKeyIndex" to "true",
            "recipientKeyIndex" to "4294967296",
            "encryptedPublicKey" to "5",
            "encryptedPublicKey" to "\"not base64 !!\"",
            "\$createdAt" to "\"1700000000000\"",
            "\$createdAt" to "1.5",
            "encryptedAccountLabel" to "\"not base64 !!\"",
            "encryptedAccountLabel" to "5",
            "autoAcceptProof" to "\"not base64 !!\"",
            "autoAcceptProof" to "{}"
        )
        for ((field, value) in wrong) {
            assertNull(
                "$field = $value",
                SdkContactRequestMapping.contactRequestsFromJson("[${requestJson(fields = mapOf(field to value))}]")
            )
        }
    }

    @Test
    fun requestJson_anUnsigned32BitNumber_isHeldAsTheRowHoldsIt() {
        // The row's columns are Ints: the top half of the unsigned range wraps, as it always has.
        val json = requestJson(fields = mapOf("senderKeyIndex" to "4294967295", "recipientKeyIndex" to "2147483648"))

        val request = SdkContactRequestMapping.contactRequestsFromJson("[$json]")!!.single()

        assertEquals(-1, request.senderKeyIndex)
        assertEquals(Int.MIN_VALUE, request.recipientKeyIndex)
    }

    @Test
    fun requestJson_anEntryThatCannotBeRead_makesTheWholeAnswerUnknown() {
        assertNull(SdkContactRequestMapping.contactRequestsFromJson("[${requestJson()},7]"))
        assertNull(
            SdkContactRequestMapping.contactRequestsFromJson(
                "[${requestJson()},${requestJson(fields = mapOf("toUserId" to null))}]"
            )
        )
    }

    @Test
    fun requestJson_malformed_isUnknown_andAnEmptyArrayIsNoRequests() {
        assertNull(SdkContactRequestMapping.contactRequestsFromJson("not json"))
        assertNull(SdkContactRequestMapping.contactRequestsFromJson("""{"error":"x"}"""))
        assertNull(SdkContactRequestMapping.contactRequestsFromJson("7"))
        assertEquals(emptyList<PlatformContactRequest>(), SdkContactRequestMapping.contactRequestsFromJson("[]"))
        assertEquals(
            emptyList<PlatformContactRequest>(),
            SdkContactRequestMapping.contactRequestsFromJson("""{"documents":[],"total_count":0}""")
        )
    }

    @Test
    fun requestsAreEqual_byContent_bytesIncluded() {
        fun request(key: Byte = 5, label: ByteArray? = null) = PlatformContactRequest(
            Identifier.from(ownId), Identifier.from(contactId), 3, ByteArray(96) { key }, 4, 5, 7L, label
        )
        assertEquals(request(), request())
        assertEquals(request().hashCode(), request().hashCode())
        assertNotEquals(request(), request(key = 6))
        assertNotEquals(request(), request(label = ByteArray(48)))
        assertEquals(request(label = ByteArray(48)), request(label = ByteArray(48)))
    }

    // ── SdkContactRequestQueries ─────────────────────────────────────────

    private class FakeSource(val answer: suspend () -> String?) : SdkContactRequestSource {
        val wheres = ArrayList<String>()
        val orders = ArrayList<String?>()
        override suspend fun searchContactRequests(whereJson: String, orderByJson: String?, limit: Int): String? {
            wheres.add(whereJson)
            orders.add(orderByJson)
            return answer()
        }
    }

    @Test
    fun theSentRequest_found_isPresent_andAskedForBySenderAndRecipient() = runBlocking {
        val source = FakeSource { """{"documents":[${requestJson()}],"total_count":1}""" }

        val answer = SdkContactRequestQueries(source).sentContactRequestOrNull(ownId, contactId)

        assertTrue(answer!!.isPresent)
        assertEquals(3, answer.get().accountReference)
        assertEquals(
            listOf(SdkContactRequestMapping.whereSentTo(Identifier.from(ownId), Identifier.from(contactId))),
            source.wheres
        )
        assertEquals(listOf<String?>(null), source.orders)
    }

    @Test
    fun theSentRequest_withSeveralOnPlatform_isTheNewest() = runBlocking {
        val older = requestJson(createdAt = 1000, accountReference = 0)
        val newer = requestJson(createdAt = 2000, accountReference = 8)
        val source = FakeSource { "[$older,$newer]" }

        val answer = SdkContactRequestQueries(source).sentContactRequestOrNull(ownId, contactId)

        assertEquals(8, answer!!.get().accountReference)
        assertEquals(2000L, answer.get().createdAt)
    }

    @Test
    fun theSentRequest_none_isADefiniteEmpty() = runBlocking {
        val answer = SdkContactRequestQueries(FakeSource { "[]" }).sentContactRequestOrNull(ownId, contactId)

        assertNotNull(answer)
        assertFalse(answer!!.isPresent)
    }

    @Test
    fun theSentRequest_noPayloadAtAll_isUnknown_notNoRequest() = runBlocking {
        assertNull(SdkContactRequestQueries(FakeSource { null }).sentContactRequestOrNull(ownId, contactId))
    }

    @Test
    fun theSentRequest_anAnswerWithARequestBetweenOtherIdentities_isUnknown() = runBlocking {
        // The query names both ends. A request from someone else, or to someone else, is not
        // the one that was sent, and stored it would name the wrong contact's keys.
        val fromAStranger = requestJson(ownerId = strangerId)
        val toAStranger = requestJson(toUserId = strangerId)

        assertNull(SdkContactRequestQueries(FakeSource { "[$fromAStranger]" }).sentContactRequestOrNull(ownId, contactId))
        assertNull(SdkContactRequestQueries(FakeSource { "[$toAStranger]" }).sentContactRequestOrNull(ownId, contactId))
        assertNull(
            SdkContactRequestQueries(FakeSource { "[${requestJson()},$toAStranger]" })
                .sentContactRequestOrNull(ownId, contactId)
        )
    }

    @Test
    fun theSentRequest_aFailedOrUnreadableAnswer_isUnknown() = runBlocking {
        val failed = FakeSource { throw DashSdkError.NetworkError("dapi unreachable") }
        assertNull(SdkContactRequestQueries(failed).sentContactRequestOrNull(ownId, contactId))
        assertNull(SdkContactRequestQueries(FakeSource { "not json" }).sentContactRequestOrNull(ownId, contactId))
    }

    @Test
    fun theSentRequest_withAMalformedId_isUnknown_withoutQuerying() = runBlocking {
        val source = FakeSource { "[]" }

        assertNull(SdkContactRequestQueries(source).sentContactRequestOrNull("not base58 !!", contactId))
        assertNull(SdkContactRequestQueries(source).sentContactRequestOrNull(ownId, "not base58 !!"))
        assertTrue(source.wheres.isEmpty())
    }

    @Test
    fun theRead_isBoundedPerRoundTrip_andATimeoutIsUnknown() = runBlocking {
        val slow = FakeSource {
            delay(300)
            "[${requestJson()}]"
        }

        assertNull(SdkContactRequestQueries(slow, timeoutMs = 20).sentContactRequestOrNull(ownId, contactId))
        assertTrue(SdkContactRequestQueries(slow, timeoutMs = 5_000).sentContactRequestOrNull(ownId, contactId)!!.isPresent)
        // No second client stands behind this read, so it takes the SDK-only budget.
        assertEquals(SDK_IDENTITY_READ_TIMEOUT_MS, SDK_CONTACT_REQUEST_READ_TIMEOUT_MS)
    }

    @Test
    fun cancellation_isRethrown_notReadAsUnknown() {
        val cancelled = FakeSource { throw CancellationException("scope cancelled") }

        assertThrows(CancellationException::class.java) {
            runBlocking { SdkContactRequestQueries(cancelled).sentContactRequestOrNull(ownId, contactId) }
        }
    }
}
